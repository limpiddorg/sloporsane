"""Small browser/view bridge. It carries navigation metadata, never file contents."""

import re
from urllib.parse import parse_qsl, urlencode

from textual.drivers.web_driver import WebDriver
from textual.message import Message
from sos_tui.implementation_code import change_zones
from sos_tui.implementation_workspace import ImplementationWorkspace

from .fixtures import SessionFixture
from .sessions import SessionView


class BrowserNavigate(Message):
    def __init__(self, fragment, number):
        super().__init__()
        self.fragment, self.number = fragment, number


class PreviewWebDriver(WebDriver):
    def on_meta(self, packet_type, payload):
        if packet_type == "sos-navigate":
            self._app.post_message(BrowserNavigate(payload["fragment"], payload["number"]))
        else:
            super().on_meta(packet_type, payload)


def parse_view(fragment):
    if not isinstance(fragment, str) or len(fragment) > 2048:
        raise ValueError("Invalid preview URL.")
    pairs = parse_qsl(fragment.removeprefix("#"), keep_blank_values=True, max_num_fields=12)
    fields = dict(pairs)
    if len(fields) != len(pairs) or fields.keys() - {"session", "tab", "version", "step", "substep", "diff", "panel", "review"}:
        raise ValueError("Unknown or repeated preview URL fields.")
    if fields.get("tab", "discussion") not in ("discussion", "implement"):
        raise ValueError("Unknown preview tab.")
    if fields.get("panel", "step") not in ("step", "plan", "conclusion") or fields.get("review", "0") not in ("0", "1"):
        raise ValueError("Unknown preview panel.")
    for key in ("version", "step", "substep", "diff"):
        if key in fields:
            if not re.fullmatch(r"[1-9][0-9]{0,3}", fields[key]):
                raise ValueError("Invalid preview position.")
            fields[key] = int(fields[key])
    return fields


class BrowserView:
    def __init__(self, app):
        self.app = app
        self.number = 0
        self.restoring = False
        self.queued = False
        self.last = None

    def pause(self):
        self.last = None  # Even a rapid return to the same view must unblock the browser.
        driver = self.app._driver
        if isinstance(driver, PreviewWebDriver):
            driver.write_meta({"type": "sos-pending", "number": self.number})

    def snapshot(self):
        app = self.app
        fixture = app.preview_session
        if fixture is None:
            return None
        workspace = app.query_one(ImplementationWorkspace)
        fields = {"session": fixture.id, "tab": app.preview_tab}
        draft = "discussion"
        if app.preview_tab == "implement" and workspace.state:
            fields["version"] = workspace.version_index + 1
            if workspace.selection:
                step, substep = workspace.selection
                fields["step"] = step + 1
                if substep >= 0:
                    fields["substep"] = substep + 1
            if workspace.diff_index:
                fields["diff"] = workspace.diff_index
            fields["panel"] = "plan" if workspace.plan_visible else "conclusion" if workspace.conclusion_visible else "step"
            if workspace.chat_open and fields["panel"] == "step":
                fields["review"] = "1"
            draft = "review" if workspace.chat_open and workspace.review_available() else None
        return {"fragment": "#" + urlencode(fields), "title": fixture.title, "status": fixture.status,
                "draft": f"{fixture.id}/{draft}" if draft else None,
                "draft_label": f"{fixture.title} · {draft.capitalize()} draft" if draft else "Open a draft to attach files"}

    def queue(self):
        if self.queued or self.restoring or self.app.selecting_session:
            return
        self.queued = True
        self.app.call_after_refresh(self.publish)

    def publish(self, *, replace=False, error=""):
        self.queued = False
        if self.restoring or self.app.selecting_session:
            return
        snapshot = self.snapshot()
        driver = self.app._driver
        if snapshot is not None and isinstance(driver, PreviewWebDriver) and (snapshot != self.last or replace):
            self.last = snapshot
            driver.write_meta({"type": "sos-view", **snapshot, "number": self.number, "replace": replace, "error": error})

    async def navigate(self, fragment, number):
        self.number = number
        self.restoring = True
        error = ""
        try:
            await self.restore(parse_view(fragment))
        except ValueError as failure:
            error = str(failure)
            if self.app.preview_session is None and self.app.sessions:
                await self.app.select_session(next(iter(self.app.sessions)))
        finally:
            self.restoring = False
        self.app.call_after_refresh(lambda: self.publish(replace=True, error=error))

    async def restore(self, fields):
        app = self.app
        session = fields.get("session", next(iter(app.sessions), ""))
        fixture = app.sessions.get(session)
        fresh = re.fullmatch(r"preview-new-([1-9][0-9]{0,3})", session)
        if fixture is None and fresh:
            fixture = SessionFixture(session, f"New session {fresh[1]}")
        if fixture is None:
            raise ValueError("This preview session is unavailable.")
        tab = fields.get("tab", "discussion")
        state = None
        version = fields.get("version", len(fixture.versions) + 1) - 1
        step, substep = fields.get("step", 1) - 1, fields.get("substep", 0) - 1
        panel = fields.get("panel", "step")
        if tab == "implement":
            if not fixture.branch_id:
                raise ValueError("This session has no implementation.")
            if fixture.implementation:
                versions = [*fixture.versions, fixture.implementation]
                if not 0 <= version < len(versions):
                    raise ValueError("This implementation version is unavailable.")
                state = versions[version]
                if not 0 <= step < len(state["steps"]):
                    raise ValueError("This implementation step is unavailable.")
                built = state["steps"][step]
                if substep > len(built["substeps"]) or (substep >= 0 and not built["whole"]["complete"]):
                    raise ValueError("This substep is not ready for inspection.")
                if "diff" in fields:
                    diffs = built["substeps"][substep]["diffs"] if 0 <= substep < len(built["substeps"]) else []
                    if fields["diff"] > len(change_zones(diffs)):
                        raise ValueError("This historical diff is unavailable.")
                if panel == "conclusion" and not all(item["whole"]["complete"] for item in state["steps"]):
                    raise ValueError("The conclusion is not ready.")
        if session not in app.sessions:
            app.sessions[session] = fixture
            app.session_views[session] = SessionView()
            app.new_session_number = max(app.new_session_number, int(fresh[1]))
        await app.select_session(session)
        if state is not None:
            workspace = app.query_one(ImplementationWorkspace)
            if workspace.version_index != version:
                workspace.select_version(version)
            workspace.selection = (step, substep)
            workspace.expanded = {step} if substep >= 0 else set()
            workspace.plan_visible = panel == "plan"
            workspace.conclusion_visible = panel == "conclusion"
            workspace.chat_open = fields.get("review") == "1" and workspace.review_available()
            workspace.show_selection(diff_index=fields.get("diff", 1))
        await app.implementation.select_tab(tab)
