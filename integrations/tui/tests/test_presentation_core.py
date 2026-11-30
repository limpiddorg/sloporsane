"""Shared projections can run without importing a terminal renderer."""

import subprocess
import sys
import unittest

from sos_tui import presentation_state as state
from sos_tui.presentation_diff import change_zones
from sos_tui.presentation_changes import bounded_children, changed_directories


class PresentationCoreTest(unittest.TestCase):
    def test_core_imports_and_runs_without_textual_or_rich(self):
        source = '''
import sys
class NoRenderer:
    def find_spec(self, name, *args):
        if name.split('.')[0] in ('textual', 'rich'):
            raise AssertionError(name)
sys.meta_path.insert(0, NoRenderer())
from sos_tui.presentation_diff import change_zones
from sos_tui.presentation_state import substep_progress, performance_summary
from sos_tui.presentation_changes import changed_directories
assert change_zones([{'path':'saved.py','patch':'@@ -1 +1 @@\\n-old\\n+new','after':'new'}])[0].rows == [(None, 'old', 'removed'), (1, 'new', 'added')]
assert substep_progress([{'complete':False,'finalized':True}]) == (1, 1)
assert performance_summary({'complete':True,'duration_ms':61000}) == '1m 01s'
assert changed_directories(['src/a.py'])[0] == {'src'}
'''
        subprocess.run([sys.executable, "-c", source], check=True, capture_output=True, timeout=10)

    def test_terminal_adapter_keeps_colors_and_shared_historical_rows(self):
        from sos_tui.config import ALGAE_MD, BOLD_MD
        from sos_tui.implementation_code import change_zones as terminal_zones
        diffs = [{"path": "saved.py", "after": "one\ntwo\nthree\n", "patch": "@@ -1 +1 @@\n-old\n+one\n@@ -3 +3 @@\n-old\n+three\n",
                  "hunk_order": [2, 1], "hunk_explanations": ["First", "Second"]}]
        semantic, terminal = change_zones(diffs), terminal_zones(diffs)
        colors = {"context": "", "added": ALGAE_MD, "removed": BOLD_MD}
        for pure, tui in zip(semantic, terminal):
            self.assertEqual((pure.hunk, pure.center, pure.end, pure.explanation), (tui.hunk, tui.center, tui.end, tui.explanation))
            self.assertEqual(tui.rows, [(n, text, colors[kind]) for n, text, kind in pure.rows])
        self.assertIs(semantic[0].rows, semantic[1].rows)
        self.assertIs(terminal[0].rows, terminal[1].rows)

    def test_validation_progress_and_pending_correction_are_presentation_only(self):
        built = {"whole": {"complete": False}, "substeps": [{"complete": False, "finalized": True}],
                 "validation": {"started": True, "complete": False}, "pending_correction": "Keep the behavior"}
        self.assertEqual(state.step_progress(built, True), (1, 1, True))
        self.assertEqual(state.step_progress(built, False), (1, 1, False))
        projected, request = state.construction_state({"substeps": [{}]}, built)
        self.assertEqual(request, "Keep the behavior")
        self.assertTrue(projected["preparing"])
        self.assertNotIn("preparing", built)

    def test_neighbor_bounds_never_hide_required_changes(self):
        self.assertEqual(bounded_children(list(range(8)), {6, 7}), [0, 1, 2, 6, 7])
        self.assertEqual(bounded_children(list(range(8)), set(range(7))), list(range(7)))
        self.assertEqual(changed_directories(["a/b/file.py"]), ({"a/b"}, {"a/b", "a", "."}))
