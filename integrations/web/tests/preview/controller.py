"""Test-only fixture navigation. Never included in the SOS application."""

from copy import deepcopy
from hashlib import sha256
from urllib.parse import urlencode

from sos_tui import presentation_state as rules
from sos_tui.presentation_diff import change_zones, change_signs
from sos_tui.presentation_changes import change_scope, changed_directories, display_path, bounded_children
from .fixtures import SessionFixture, sample_sessions
from .urls import parse_view, resolve_view
from .view_state import SessionView
from .content import project_messages, project_activity, render_markdown, text_content
from .implementation_content import menu_rows

MAX_LOCAL_SESSIONS = 100
PREVIEW_ONLY = "Preview only: no daemon is connected. Your draft is preserved."
UNAVAILABLE_ACTIONS = {"send", "approve", "validate", "cancel", "continue", "accept", "decline", "close", "settings", "implement"}
# Required fields, optional fields; values are validated before changing a view.
ACTION_FIELDS = {
    "navigate": ({"fragment"}, set()), "select_session": ({"session"}, set()),
    "new_session": (set(), set()), "select_tab": ({"tab"}, set()),
    "select_version": ({"version"}, set()), "select_item": ({"step"}, {"substep"}),
    "toggle_step": ({"step"}, set()), "select_panel": ({"panel"}, set()),
    "select_diff": ({"diff"}, set()), "set_review": ({"open"}, set()),
    "set_explanations": ({"visible"}, set()), "unavailable": ({"action"}, set()),
}


def validate_action(action, data):
    if not isinstance(action, str) or action not in ACTION_FIELDS or not isinstance(data, dict):
        raise ValueError("Unknown preview action.")
    required, optional = ACTION_FIELDS[action]
    if not required <= data.keys() or data.keys() - required - optional:
        raise ValueError("Invalid preview action fields.")
    for key, value in data.items():
        if key in ("step", "substep", "version", "diff"):
            valid = type(value) is int and 1 <= value <= 9999
        elif key in ("open", "visible"):
            valid = type(value) is bool
        else:
            valid = isinstance(value, str) and len(value) <= (2048 if key == "fragment" else 128)
        if not valid:
            raise ValueError("Invalid preview action value.")


class PreviewController:
    def __init__(self, sessions=None):
        fixtures = sample_sessions() if sessions is None else deepcopy(sessions)
        if not fixtures:
            raise ValueError("The preview needs an initial fixture.")
        self.sessions = {item.id: item for item in fixtures}
        self.views = {item.id: deepcopy(item.view) for item in fixtures}
        self.selected = fixtures[0].id
        self.new_number = 0
        self.local_sessions = 0
        self.details = {}
        self.syntax_sources = {}
        for item in fixtures:
            view = self.views[item.id]
            view.draft = view.review_draft = ""
            view.version_index = len(item.versions)
            if item.implementation and view.selection is None:
                work = item.implementation["work_step"]
                step = work if item.implementation["status"] in ("interrupted", "failed") and work < len(item.implementation["steps"]) else 0
                view.selection = (step, -1)
            self._remember_diff(item, view, view.diff_index or None)

    @property
    def fixture(self):
        return self.sessions[self.selected]

    @property
    def view(self):
        return self.views[self.selected]

    def implementation(self, fixture=None, view=None):
        fixture, view = fixture or self.fixture, view or self.view
        if fixture.implementation is None:
            return None
        return [*fixture.versions, fixture.implementation][view.version_index]

    def _zones(self, fixture=None, view=None):
        fixture, view = fixture or self.fixture, view or self.view
        state = self.implementation(fixture, view)
        if not state or view.selection is None:
            return []
        step, substep = view.selection
        built = state["steps"][step]
        return change_zones(built["substeps"][substep]["diffs"]) if 0 <= substep < len(built["substeps"]) else []

    def _remember_diff(self, fixture, view, explicit=None):
        state = self.implementation(fixture, view)
        if not state or view.selection is None:
            view.diff_index = 0
            return
        step, substep = view.selection
        zones = self._zones(fixture, view)
        key = rules.diff_position_key(view.version_index, state["steps"][step], step, substep)
        view.diff_index = rules.resolve_diff_position(zones, view.diff_positions.get(key), explicit)
        if view.diff_index:
            zone = zones[view.diff_index - 1]
            view.diff_positions[key] = (zone.path, zone.hunk, view.diff_index)

    def _add_session(self, fixture, number):
        if self.local_sessions >= MAX_LOCAL_SESSIONS:
            raise ValueError("The local preview session limit has been reached.")
        self.sessions[fixture.id] = fixture
        self.views[fixture.id] = SessionView(version_index=0)
        self.local_sessions += 1
        self.new_number = max(self.new_number, number)

    def dispatch(self, action, data):
        validate_action(action, data)
        if action == "unavailable":
            if data["action"] not in UNAVAILABLE_ACTIONS:
                raise ValueError("Unknown unavailable action.")
            return self.snapshot(), PREVIEW_ONLY
        if action == "navigate":
            target = resolve_view(parse_view(data["fragment"]), self.sessions)
            if target.fixture.id not in self.sessions:
                self._add_session(target.fixture, target.new_number)
            self.selected = target.fixture.id
            view = self.view
            view.tab = target.tab
            if target.state is not None:
                view.version_index = target.version
                view.selection = (target.step, target.substep)
                view.expanded = {target.step} if target.substep >= 0 else set()
                view.plan_visible = target.panel == "plan"
                view.conclusion_visible = target.panel == "conclusion"
                view.chat_open = target.review
                self._remember_diff(self.fixture, view, target.diff)
        elif action == "select_session":
            if data["session"] not in self.sessions:
                raise ValueError("This preview session is unavailable.")
            self.selected = data["session"]
        elif action == "new_session":
            if self.new_number >= 9999:
                raise ValueError("The local preview session limit has been reached.")
            number = self.new_number + 1
            fixture = SessionFixture(f"preview-new-{number}", f"New session {number}")
            self._add_session(fixture, number)
            self.selected = fixture.id
        elif action == "select_tab":
            if data["tab"] not in ("discussion", "implement") or (data["tab"] == "implement" and not self.fixture.branch_id):
                raise ValueError("This preview tab is unavailable.")
            self.view.tab = data["tab"]
        else:
            self._inspect(action, data)
        return self.snapshot(), ""

    def _inspect(self, action, data):
        state, view = self.implementation(), self.view
        if not state:
            raise ValueError("This session has no constructed implementation.")
        archive = rules.archived_version(view.version_index, len(self.fixture.versions) + 1)
        if action == "select_version":
            index = data["version"] - 1
            if not rules.version_available(index, len(self.fixture.versions) + 1, self.fixture.implementation):
                raise ValueError("This implementation version is unavailable.")
            target = [*self.fixture.versions, self.fixture.implementation][index]
            view.selection = rules.version_selection(state, target, view.selection)
            view.version_index = index
            view.expanded.clear()
            view.chat_open = view.conclusion_visible = False
        elif action in ("select_item", "toggle_step"):
            step, substep = data["step"] - 1, data.get("substep", 0) - 1
            if not 0 <= step < len(state["steps"]):
                raise ValueError("This implementation step is unavailable.")
            built = state["steps"][step]
            if action == "toggle_step":
                if not built["whole"]["complete"]:
                    raise ValueError("This step is not ready to expand.")
                if step in view.expanded:
                    view.expanded.remove(step)
                else:
                    view.expanded.add(step)
                    substep = next((i for i, part in enumerate(built["substeps"]) if part["complete"] and not rules.skipped(part)), -1)
            elif (step, substep, False) not in rules.inspection_rows(state, {step}, archive):
                raise ValueError("This substep is not ready for inspection.")
            if substep >= 0:
                view.expanded.add(step)
            view.selection = (step, substep)
            view.plan_visible = view.conclusion_visible = False
        elif action == "select_panel":
            panel = data["panel"]
            if panel not in ("step", "plan", "conclusion") or (panel == "conclusion" and not rules.conclusion_available(state)):
                raise ValueError("This implementation panel is unavailable.")
            view.plan_visible, view.conclusion_visible = panel == "plan", panel == "conclusion"
            view.chat_open = False
        elif action == "select_diff":
            if not 1 <= data["diff"] <= len(self._zones()) or view.plan_visible or view.conclusion_visible:
                raise ValueError("This historical diff is unavailable.")
            self._remember_diff(self.fixture, view, data["diff"])
            return
        elif action == "set_review":
            if data["open"] and not rules.review_available(state, view.selection, archive=archive,
                    plan_visible=view.plan_visible, conclusion_visible=view.conclusion_visible):
                raise ValueError("Review is only available for the first unvalidated step.")
            view.chat_open = data["open"]
        elif action == "set_explanations":
            view.explanations_visible = data["visible"]
        state = self.implementation()
        if not rules.review_available(state, view.selection, archive=rules.archived_version(view.version_index, len(self.fixture.versions) + 1),
                plan_visible=view.plan_visible, conclusion_visible=view.conclusion_visible):
            view.chat_open = False
        self._remember_diff(self.fixture, view)

    def _activity(self, key, records, *, entries=False):
        self.details[key] = records
        if entries:
            count = len(records)
            kinds = list(dict.fromkeys("reasoning" if item["kind"] == "reasoning" else "tools" for item in records))
            tools = [item for item in records if item["kind"] == "tool"]
        else:
            parts = [part for record in records for part in record.get("content", [])]
            count = len(parts)
            kinds = list(dict.fromkeys("tools" if part["type"] in ("tool_call", "tool_result") else "reasoning" for part in parts))
            tools = [part for part in parts if part["type"] == "tool_call"]
        return {"id": key, "count": count, "kinds": kinds, "tools": [
            {"id": tool["callId"], "name": tool["toolName"],
             "label": tool.get("arguments", {}).get("mainCommand", tool.get("arguments", {}).get("pattern", "")),
             "refused": bool(tool.get("result", {}).get("metadata", {}).get("refused_message_id"))} for tool in tools]}

    def _messages(self, records):
        result = []
        for record in records:
            if record["role"] == "activity":
                item = {key: deepcopy(value) for key, value in record.items() if key not in ("activities", "content")}
                item["detail"] = self._activity(f"{self.selected}/discussion/{record['id']}", record["activities"], entries=True)
            else:
                item = deepcopy(record)
            result.append(item)
        return result

    def _part(self, part, key):
        return {"complete": bool(part.get("complete")), "reviewed": bool(part.get("reviewed")),
                "finalized": bool(part.get("finalized")), "unnecessary": bool(part.get("unnecessary")),
                "started": bool(part.get("started")), "explanation": part.get("explanation", ""),
                 "performance": rules.performance_summary(part),
                 "explanation_html": render_markdown(rules.UNNECESSARY_DESCRIPTION if part.get("unnecessary") else part.get("explanation", "")),
                "activity": self._activity(key, part.get("activity", []))}

    def _implementation_view(self):
        state, view = self.implementation(), self.view
        if not state:
            return None
        archive = rules.archived_version(view.version_index, len(self.fixture.versions) + 1)
        prefix = f"{self.selected}/version/{view.version_index + 1}"
        steps = []
        for index, (plan, built) in enumerate(zip(state["plan"]["steps"], state["steps"])):
            built, correction = rules.construction_state(plan, built)
            done, total, validating = rules.step_progress(built, state["status"] == "running" and state["work_step"] == index)
            steps.append({"identity": built.get("identity", str(index)), "title": plan["title"], "objective": plan["objective"],
                "correction_html": render_markdown(correction),
                "overview_html": render_markdown(correction or built["whole"]["explanation"] or plan["objective"]),
                "validation_plan": deepcopy(plan.get("validation", [])), "expandable": bool(built["whole"]["complete"]),
                "whole": self._part(built["whole"], f"{prefix}/step/{index + 1}/whole"),
                "substeps": [{"title": definition["title"], **self._part(part, f"{prefix}/step/{index + 1}/substep/{i + 1}")}
                             for i, (definition, part) in enumerate(zip(plan["substeps"], built["substeps"]))],
                "validation": self._part(built.get("validation", {}), f"{prefix}/step/{index + 1}/validation"),
                "progress": {"done": done, "total": total, "validating": validating},
                "active": state["status"] == "running" and state["work_step"] == index})
        zones = self._zones()
        selected_zone = zones[view.diff_index - 1] if view.diff_index and not view.plan_visible and not view.conclusion_visible else None
        step, substep = view.selection
        kind = 'plan' if view.plan_visible else 'conclusion' if view.conclusion_visible else 'diff' if selected_zone else 'human' if substep == len(state['steps'][step]['substeps']) else 'step'
        return {"version": view.version_index + 1, "version_count": len(self.fixture.versions) + 1,
            "content_kind": kind,
            "archive": archive, "status": state["status"], "pace": state["pace"], "error": state.get("error", ""),
            "plan": state.get("accepted_plan_markdown", ""), "conclusion": state.get("conclusion", ""),
            "plan_html": render_markdown(state.get("accepted_plan_markdown", "")),
            "conclusion_html": render_markdown(state.get("conclusion", "")),
            "steps": steps, "menu": menu_rows(state, view.expanded, archive),
            "zones": [self._zone(zone, rows=False) for zone in zones],
            "diff": self._zone(selected_zone, rows=True) if selected_zone else None,
            "changes": self._changes(), "review": {
                "messages": project_messages(self.fixture.review, {"objective_plans": [], "objective_plan_turns": [], "implementation_branches": []}) if not archive else [],
                "proposal": state.get("proposed_rework", "") if not archive else "",
                "proposal_html": render_markdown(state.get("proposed_rework", "")) if not archive else ""}}

    def _zone(self, zone, *, rows):
        result = {"path": zone.path, "hunk": zone.hunk, "label": zone.label, "center": zone.center,
                  "end": zone.end, "explanation": zone.explanation}
        if rows:
            result["rows"] = [{"number": number, "text": text, "kind": kind} for number, text, kind in zone.rows]
            source = tuple((text, kind) for _, text, kind in zone.rows)
            digest = sha256(repr((zone.path, source)).encode()).hexdigest()[:24]
            key = f'{self.selected}/version/{self.view.version_index + 1}/syntax/{digest}'
            self.syntax_sources[key] = (zone.path, source)
            result['syntax'] = key
        return result

    def syntax_source(self, key):
        self.snapshot()
        if key not in self.syntax_sources:
            raise ValueError('This historical syntax source is unavailable.')
        return self.syntax_sources[key]

    def _changes(self):
        state, view = self.implementation(), self.view
        if not state or view.selection is None or view.plan_visible or view.conclusion_visible:
            return {"snapshot": None, "files": [], "initial_directories": [], "ancestors": []}
        step, substep = view.selection
        built = state["steps"][step]
        baseline = built if built.get("repository_tree") else next((item for item in state["steps"] if item.get("repository_tree")), built)
        label = lambda path: display_path(path, built.get("repository_root", ""))
        changes, zones, _, targets = change_scope(built, substep, self._zones(), view.diff_index, label)
        first = {}
        for index, zone in enumerate(zones, 1):
            first.setdefault(label(zone.path), targets[index])
        files = []
        for diff in changes:
            path = label(diff["path"])
            added, removed = change_signs(diff)
            target = first.get(path)
            files.append({"path": path, "added": added, "removed": removed,
                "target": {"step": step + 1, "substep": target[0] + 1, "diff": target[1]} if target else None})
        finals, ancestors = changed_directories([item["path"] for item in files])
        snapshot = f"{self.selected}/version/{view.version_index + 1}/step/{step + 1}/{baseline['repository_tree']}" if baseline.get("repository_tree") else None
        return {"snapshot": snapshot, "files": files,
                "initial_directories": sorted({"", *("" if path == "." else path for path in finals)}) if snapshot else [],
                "ancestors": sorted("" if path == "." else path for path in ancestors)}

    def detail(self, key):
        self.snapshot()  # Authorize only references from the current fixture/version.
        if key not in self.details:
            raise ValueError("This fixture detail is unavailable.")
        return project_activity(self.details[key])

    def directory(self, snapshot, path, show_all=False):
        changes = self._changes()
        if not changes["snapshot"] or snapshot != changes["snapshot"] or path not in self.fixture.directories:
            raise ValueError("This historical directory is unavailable.")
        entries = self.fixture.directories[path]
        paths = {item["path"] for item in changes["files"]}
        finals, ancestors = changed_directories(paths)
        indexes = list(range(len(entries)))
        required = {index for index, entry in enumerate(entries)
                    if (f"{path}/{entry['name']}" if path else entry["name"]) in (ancestors if entry["directory"] else paths)}
        visible = indexes if show_all or (path or ".") not in finals else bounded_children(indexes, required)
        return {"snapshot": snapshot, "path": path, "entries": deepcopy([entries[index] for index in visible]),
                "hidden": len(entries) - len(visible)}

    def snapshot(self):
        self.details.clear()
        self.syntax_sources.clear()
        fixture, view, state = self.fixture, self.view, self.implementation()
        archive = rules.archived_version(view.version_index, len(fixture.versions) + 1)
        review = rules.review_available(state, view.selection, archive=archive,
            plan_visible=view.plan_visible, conclusion_visible=view.conclusion_visible)
        fields = {"session": fixture.id, "tab": view.tab}
        draft = {"key": f"{fixture.id}/discussion", "label": "Discussion draft", "seed": fixture.view.draft}
        if view.tab == "implement" and state:
            fields["version"] = view.version_index + 1
            step, substep = view.selection
            fields["step"] = step + 1
            if substep >= 0:
                fields["substep"] = substep + 1
            if view.diff_index:
                fields["diff"] = view.diff_index
            fields["panel"] = "plan" if view.plan_visible else "conclusion" if view.conclusion_visible else "step"
            if view.chat_open and fields["panel"] == "step":
                fields["review"] = "1"
            identity = state["steps"][step].get("identity", str(step))
            draft = {"key": f"{fixture.id}/review/{identity}", "label": "Review draft", "seed": fixture.view.review_draft} if view.chat_open and review else None
        info = fixture.info()
        selected_step = view.selection[0] if view.selection else 0
        action = rules.construction_action(state, selected_step, archive)
        return {"synthetic": True, "sessions": [{"id": item.id, "title": item.title, "mode": item.mode, "status": item.status,
                    "has_implementation": bool(item.branch_id)} for item in self.sessions.values()],
            "session": {"id": fixture.id, "title": fixture.title, "mode": fixture.mode, "status": fixture.status},
            "view": {"fragment": "#" + urlencode(fields), "tab": view.tab,
                "discussion_readonly": fixture.implementation is not None,
                "selection": {"step": view.selection[0] + 1, "substep": view.selection[1] + 1 if view.selection[1] >= 0 else None} if view.selection else None,
                "panel": "plan" if view.plan_visible else "conclusion" if view.conclusion_visible else "step",
                "expanded": sorted(index + 1 for index in view.expanded), "diff": view.diff_index,
                "review_open": view.chat_open, "explanations_visible": view.explanations_visible},
            "draft": draft, "messages": project_messages(self._messages(fixture.messages), info), "objective_plans": deepcopy(info["objective_plans"]),
            "objective_plan_turns": deepcopy(info["objective_plan_turns"]), "implementation_branches": deepcopy(info["implementation_branches"]),
            "planning": dict(deepcopy(fixture.implementation_plan), html=render_markdown(text_content(fixture.implementation_plan))) if fixture.implementation_plan else None,
            "implementation": self._implementation_view(),
            "capabilities": {"review": bool(review), "conclusion": rules.conclusion_available(state),
                "previous_version": bool(state and rules.version_available(view.version_index - 1, len(fixture.versions) + 1, fixture.implementation)),
                "next_version": bool(state and rules.version_available(view.version_index + 1, len(fixture.versions) + 1, fixture.implementation)),
                "previous_diff": view.diff_index > 1, "next_diff": view.diff_index < len(self._zones())},
            "actions": {name: {"visible": visible, "enabled": False, "reason": PREVIEW_ONLY} for name, visible in {
                "send": draft is not None, "validate": rules.can_validate_step(state, selected_step, archive),
                "cancel": action == "cancel", "continue": action == "continue", "accept": bool(state and not archive and state.get("proposed_rework")),
                "decline": bool(state and not archive and state.get("proposed_rework")), "close": rules.finished_review(state) and not archive,
                "implement": fixture.implementation_plan is not None, "approve": True, "settings": True}.items()}}

    def close(self):
        self.details.clear()
        self.syntax_sources.clear()
        self.views.clear()
        self.sessions.clear()
