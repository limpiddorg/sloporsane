"""Headless fixture/navigation coverage, without constructing a terminal app."""

from copy import deepcopy
from pathlib import Path
import subprocess
import sys
import unittest
from unittest.mock import patch

from preview.controller import PreviewController, UNAVAILABLE_ACTIONS
from preview.fixtures import sample_sessions
from preview.urls import parse_view


class HeadlessImportTest(unittest.TestCase):
    def test_controller_has_no_renderer_or_live_client_dependency(self):
        source = '''
import sys
class NoLiveHost:
    def find_spec(self, name, *args):
        if name.split('.')[0] in ('textual', 'rich') or name in ('sos_tui.app', 'sos_tui.client', 'sos_tui.daemon_startup'):
            raise AssertionError(name)
sys.meta_path.insert(0, NoLiveHost())
from preview.controller import PreviewController
controller = PreviewController()
assert len(controller.snapshot()['sessions']) == 12
controller.dispatch('navigate', {'fragment':'#session=sane-corrections&tab=implement&version=1&step=1&substep=1&diff=2'})
assert controller.snapshot()['implementation']['archive']
controller.close()
assert not controller.sessions
'''
        subprocess.run([sys.executable, "-c", source], cwd=Path(__file__).parent, check=True, capture_output=True, timeout=10)


class ControllerTest(unittest.TestCase):
    def setUp(self):
        for name in ("read_text", "read_bytes", "iterdir", "open"):
            self.enterContext(patch.object(Path, name, side_effect=AssertionError("No checkout access")))
        for name in ("builtins.open", "os.system", "subprocess.Popen", "socket.socket.connect"):
            self.enterContext(patch(name, side_effect=AssertionError("No IO or execution")))
        self.controller = PreviewController()

    def act(self, name, **data):
        return self.controller.dispatch(name, data)[0]

    def test_twelve_defaults_and_independent_fixed_statuses(self):
        initial = self.controller.snapshot()
        self.assertEqual(len(initial["sessions"]), 12)
        expected = {item["id"]: item["status"] for item in initial["sessions"]}
        for fixture in sample_sessions():
            current = self.act("select_session", session=fixture.id)
            self.assertEqual(current["view"]["tab"], fixture.view.tab)
            self.assertEqual({item["id"]: item["status"] for item in current["sessions"]}, expected)
            self.assertEqual(current["session"]["mode"], fixture.mode)
        current = self.act("select_session", session="sane-validation")
        self.assertEqual(current["implementation"]["steps"][0]["progress"], {"done": 2, "total": 2, "validating": True})
        self.assertIsNone(current["draft"])
        current = self.act("select_session", session="sane-planning")
        self.assertIsNotNone(current["planning"])
        self.assertIsNone(current["implementation"])
        self.assertEqual(current["draft"]["key"], "sane-planning/discussion")
        current = self.act("select_session", session="sane-interrupted")
        self.assertEqual(current["view"]["selection"]["step"], 2)
        self.assertTrue(current["actions"]["continue"]["visible"])
        self.assertFalse(current["actions"]["continue"]["enabled"])

    def test_url_archive_diff_plan_conclusion_round_trip(self):
        current = self.act("navigate", fragment="#session=sane-corrections&tab=implement&version=2&step=1&substep=1&diff=2")
        fragment = current["view"]["fragment"]
        self.assertIn("max(0, limit)", str(current["implementation"]["diff"]["rows"]))
        self.act("select_session", session="overview")
        self.assertEqual(self.act("select_session", session="sane-corrections")["view"]["fragment"], fragment)
        current = self.act("navigate", fragment=fragment.replace("version=2", "version=1"))
        self.assertTrue(current["implementation"]["archive"])
        self.assertNotIn("max(0, limit)", str(current["implementation"]["diff"]["rows"]))
        self.assertFalse(current["capabilities"]["review"])
        current = self.act("navigate", fragment="#session=building&tab=implement&panel=plan")
        self.assertEqual(current["view"]["panel"], "plan")
        self.assertEqual(current["implementation"]["changes"]["files"], [])
        current = self.act("navigate", fragment="#session=sane-completed&tab=implement&panel=conclusion")
        self.assertEqual(current["view"]["panel"], "conclusion")
        self.assertIsNone(current["draft"])
        self.assertTrue(current["capabilities"]["conclusion"])

    def test_diff_positions_are_per_version_and_substep(self):
        self.act("select_session", session="sane-corrections")
        self.act("select_item", step=1, substep=2)
        self.assertEqual(self.act("select_item", step=1, substep=1)["view"]["diff"], 2)
        self.act("select_version", version=1)
        self.assertEqual(self.act("select_item", step=1, substep=1)["view"]["diff"], 1)
        self.act("select_version", version=2)
        self.assertEqual(self.act("select_item", step=1, substep=1)["view"]["diff"], 2)

    def test_invalid_links_and_actions_leave_the_view_unchanged(self):
        before = self.controller.snapshot()
        invalid = ("#session=missing", "#session=overview&tab=implement", "#session=building&tab=implement&version=99",
                   "#session=building&tab=implement&step=99", "#session=building&tab=implement&step=2&substep=1",
                   "#session=building&tab=implement&panel=conclusion", "#session=building&tab=implement&diff=99",
                   "#session=preview-new-7&tab=implement", "#command=run", "#tab=a&tab=b", "#version=0", "x" * 2049)
        for fragment in invalid:
            with self.subTest(fragment=fragment[:60]), self.assertRaises(ValueError):
                self.act("navigate", fragment=fragment)
            self.assertEqual(self.controller.snapshot(), before)
        for action, data in (("new_session", {"draft": "private"}), ("select_version", {"version": True}),
                             ("select_item", {"step": -1}), ("send", {"text": "private"})):
            with self.assertRaises(ValueError):
                self.controller.dispatch(action, data)
            self.assertEqual(self.controller.snapshot(), before)

    def test_review_keys_and_fixture_draft_seeds_do_not_accept_user_text(self):
        current = self.act("select_session", session="sane-review")
        key = current["draft"]["key"]
        self.assertEqual(key, "sane-review/review/search")
        self.assertTrue(current["draft"]["seed"])
        current = self.act("select_tab", tab="discussion")
        self.assertEqual(current["draft"]["key"], "sane-review/discussion")
        self.assertEqual(self.act("select_tab", tab="implement")["draft"]["key"], key)
        with self.assertRaises(ValueError):
            self.act("unavailable", action="send", text="private draft sentinel")
        self.assertNotIn("private draft sentinel", str(self.controller.snapshot()))
        self.assertTrue(all(not view.draft and not view.review_draft for view in self.controller.views.values()))

    def test_local_new_sessions_and_connection_isolation(self):
        other = PreviewController()
        current = self.act("navigate", fragment="#session=preview-new-7&tab=discussion")
        self.assertEqual(current["session"]["title"], "New session 7")
        self.assertEqual(current["messages"], [])
        self.assertEqual(current["draft"]["seed"], "")
        self.assertEqual(self.act("new_session")["session"]["id"], "preview-new-8")
        self.assertEqual(len(other.snapshot()["sessions"]), 12)
        with patch("preview.controller.MAX_LOCAL_SESSIONS", 2), self.assertRaises(ValueError):
            self.act("new_session")
        self.controller.close()
        self.assertFalse(self.controller.sessions)
        self.assertFalse(self.controller.views)
        self.assertFalse(self.controller.details)
        self.assertEqual(other.snapshot()["session"]["id"], "overview")

    def test_unavailable_actions_do_not_change_fixture_or_view(self):
        fixtures = deepcopy(self.controller.sessions)
        before = self.act("select_session", session="sane-review")
        for name in UNAVAILABLE_ACTIONS:
            current, feedback = self.controller.dispatch("unavailable", {"action": name})
            self.assertEqual(current, before)
            self.assertIn("Preview only", feedback)
        self.assertEqual(self.controller.sessions, fixtures)

    def test_lazy_activity_details_preserve_lightweight_tool_labels(self):
        current = self.act("select_session", session="slop-long")
        activities = [item for item in current["messages"] if item["role"] == "activity"]
        self.assertEqual(len(activities), 40)
        self.assertNotIn("Ran 16 sample tests", str(current))
        detail = activities[0]["detail"]
        self.assertIn("python", [tool["label"] for tool in detail["tools"]])
        records = self.controller.detail(detail["id"])
        self.assertIn("Ran 16 sample tests", str(records))
        records.clear()
        self.assertTrue(self.controller.detail(detail["id"]))
        self.act("select_session", session="overview")
        with self.assertRaises(ValueError):
            self.controller.detail(detail["id"])

    def test_shallow_historical_directories_and_stale_snapshot_rejection(self):
        current = self.act("select_session", session="sane-corrections")
        changes = current["implementation"]["changes"]
        self.assertEqual(changes["initial_directories"], ["", "src"])
        root = self.controller.directory(changes["snapshot"], "")
        self.assertEqual([item["name"] for item in root["entries"]], ["src", "tests", "README.md"])
        self.assertNotIn("search.py", str(root))
        src = self.controller.directory(changes["snapshot"], "src")
        self.assertEqual(src["entries"][0]["name"], "search.py")
        for path in ("../", "/preview/search", "src/search.py", "missing"):
            with self.assertRaises(ValueError):
                self.controller.directory(changes["snapshot"], path)
        self.act("select_version", version=1)
        with self.assertRaises(ValueError):
            self.controller.directory(changes["snapshot"], "src")

    def test_shared_menu_eligibility_and_unavailable_review(self):
        self.act("select_session", session="building")
        with self.assertRaises(ValueError):
            self.act("toggle_step", step=2)
        current = self.act("toggle_step", step=1)
        self.assertEqual(current["view"]["selection"], {"step": 1, "substep": 1})
        self.assertTrue(current["capabilities"]["review"])
        self.act("select_item", step=2)
        with self.assertRaises(ValueError):
            self.act("set_review", open=True)
        current = self.act("select_item", step=1, substep=3)
        self.assertTrue(current["actions"]["validate"]["visible"])
        self.assertFalse(current["actions"]["validate"]["enabled"])
