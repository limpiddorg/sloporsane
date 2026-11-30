"""Small browser/view bridge. It carries navigation metadata, never file contents."""

from urllib.parse import urlencode

from textual.drivers.web_driver import WebDriver
from textual.message import Message
from sos_tui.implementation_workspace import ImplementationWorkspace

from .sessions import SessionView
from .urls import parse_view, resolve_view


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
        resolved = resolve_view(fields, app.sessions)
        fixture, session = resolved.fixture, resolved.fixture.id
        if session not in app.sessions:
            app.sessions[session] = fixture
            app.session_views[session] = SessionView()
            app.new_session_number = max(app.new_session_number, resolved.new_number)
        await app.select_session(session)
        if resolved.state is not None:
            workspace = app.query_one(ImplementationWorkspace)
            if workspace.version_index != resolved.version:
                workspace.select_version(resolved.version)
            workspace.selection = (resolved.step, resolved.substep)
            workspace.expanded = {resolved.step} if resolved.substep >= 0 else set()
            workspace.plan_visible = resolved.panel == "plan"
            workspace.conclusion_visible = resolved.panel == "conclusion"
            workspace.chat_open = resolved.review
            workspace.show_selection(diff_index=resolved.diff)
        await app.implementation.select_tab(resolved.tab)
