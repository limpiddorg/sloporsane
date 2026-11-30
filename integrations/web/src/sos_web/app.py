"""Shared Textual composition for the browser visual preview."""

import asyncio
from copy import deepcopy
from urllib.parse import urlsplit

from textual.containers import Horizontal, Vertical
from textual.screen import ModalScreen
from textual.drivers.web_driver import WebDriver
from textual.widgets import Button, OptionList, Static

from sos_tui.app import SosApp
from sos_tui.agent_info_bar import AgentInfoBar
from sos_tui.history_viewport import HistoryViewport
from sos_tui.implementation_workspace import ImplementationWorkspace
from sos_tui.confirmation_bar import ConfirmationBar
from sos_tui.message_input import MessageInput
from sos_tui.mode_button import ModeButton

from .client import PREVIEW_ONLY, PreviewClient
from .browser import BrowserView, PreviewWebDriver
from .fixtures import SessionFixture, sample_sessions
from .navigation import PreviewConversations
from .sessions import SessionSidebar, SessionView
from .workspace import PreviewImplementationWorkspace


class PreviewApp(SosApp):
    """Reuse the terminal widgets and styling without a second UI implementation."""

    local_input_enabled = False

    DEFAULT_CSS = """
    #preview-indicator { height: 1; width: auto; padding: 0 1; color: $misc-md; }
    #preview-body { height: 1fr; }
    #preview-workspace { width: 1fr; min-width: 1; height: 1fr; }
    """

    def __init__(self, *, sessions=None):
        self.preview_session: SessionFixture | None = None
        self.sessions = {session.id: session for session in (sample_sessions() if sessions is None else sessions)}
        self.session_views = {id: deepcopy(session.view) for id, session in self.sessions.items()}
        self.preview_tab = "discussion"
        self.session_lock = asyncio.Lock()
        self.selecting_session = False
        self.new_session_number = 0
        self.browser = BrowserView(self)
        super().__init__()
        self.implementation = PreviewConversations(self)

    def compose(self):
        with Horizontal(id="preview-body"):
            yield SessionSidebar()
            with Vertical(id="preview-workspace"):
                yield from super().compose()

    def create_implementation_workspace(self):
        return PreviewImplementationWorkspace()

    def get_driver_class(self):
        driver = super().get_driver_class()
        return PreviewWebDriver if driver is WebDriver else driver

    async def on_browser_navigate(self, event):
        await self.browser.navigate(event.fragment, event.number)

    async def on_tabs_tab_activated(self, event):
        # A deep link may finish before the mount's initial Discussion event arrives.
        event.prevent_default()
        if event.tab.id == event.tabs.active:
            await super().on_tabs_tab_activated(event)

    async def load_fixture(self, fixture: SessionFixture) -> None:
        self.preview_session = fixture
        self.session_id = fixture.id
        self.runtime_info = fixture.info()
        self.set_mode(fixture.mode)
        self.history_window.invalidate()
        await self.query_one("#chat", HistoryViewport).replace(fixture.history())
        await self.query_one(ImplementationWorkspace).attach(fixture.id)
        self.busy = fixture.status == "Running"
        for bar in self.query(AgentInfoBar):
            bar.update_info(self.runtime_info)
            bar.set_mode(fixture.mode if bar.id == "agent-info" else "sane")
        self.query_one("#session-title", Static).update(fixture.title)

    def remember_session_view(self):
        if self.preview_session is None:
            return
        view = self.session_views[self.preview_session.id]
        view.draft = self.query_one("#message", MessageInput).expanded_text
        view.tab = self.preview_tab
        workspace = self.query_one(ImplementationWorkspace)
        view.review_draft = workspace.query_one("#implementation-review-input", MessageInput).expanded_text
        view.selection = workspace.selection
        view.diff_index = workspace.diff_index
        view.expanded = set(workspace.expanded)
        view.plan_visible = workspace.plan_visible
        view.conclusion_visible = workspace.conclusion_visible
        view.explanations_visible = workspace.explanations_visible
        view.chat_open = workspace.chat_open

    async def select_session(self, session_id):
        async with self.session_lock:
            if session_id not in self.sessions or self.preview_session is self.sessions[session_id]:
                return
            self.browser.pause()
            self.clear_preview_notices()
            self.remember_session_view()
            self.selecting_session = True
            try:
                await self.load_fixture(self.sessions[session_id])
                view = self.session_views[session_id]
                self.preview_tab = view.tab
                self.query_one("#message", MessageInput).text = view.draft
                workspace = self.query_one(ImplementationWorkspace)
                workspace.query_one("#implementation-review-input", MessageInput).text = view.review_draft
                workspace.expanded = set(view.expanded)
                workspace.plan_visible = view.plan_visible
                workspace.conclusion_visible = view.conclusion_visible
                workspace.explanations_visible = view.explanations_visible
                workspace.chat_open = view.chat_open
                if view.selection is not None and workspace.state is not None:
                    workspace.selection = view.selection
                if workspace.state is not None:
                    workspace.show_selection(diff_index=view.diff_index or None)
                self.query_one(SessionSidebar).sync(self.sessions, session_id)
                await self.implementation.sync()
            finally:
                self.selecting_session = False
            self.browser.queue()

    async def new_preview_session(self):
        self.new_session_number += 1
        id = f"preview-new-{self.new_session_number}"
        self.sessions[id] = SessionFixture(id, f"New session {self.new_session_number}")
        self.session_views[id] = SessionView()
        await self.select_session(id)
        self.query_one("#message", MessageInput).focus()

    async def on_option_list_option_selected(self, event: OptionList.OptionSelected):
        if event.option_list.id == "preview-sessions":
            event.stop()
            await self.select_session(event.option.id)

    def get_terminal_identity(self):
        return None

    def create_client(self, socket_path):
        return PreviewClient()

    def start_services(self) -> None:
        # Mount presentation only. In particular, do not start SosApp's workers/timer.
        self.starting = False
        self.history_input_disabled = False
        self.query_one("#top-bar").mount(
            Static("Preview", id="preview-indicator", markup=False),
            before=self.query_one("#app-version"),
        )
        self.query_one("#workspace", Static).update("Visual preview")
        self.query_one("#session-title", Static).update("No daemon connected")
        self.query_one("#message", MessageInput).placeholder = "Preview draft · sending is unavailable"
        self.query_one(SessionSidebar).sync(self.sessions, None)
        if self.sessions and not isinstance(self._driver, PreviewWebDriver):
            self.call_later(self.select_session, next(iter(self.sessions)))

    def check_action(self, action, parameters):
        if action == "request_cancel" and isinstance(self.screen, ModalScreen):
            return False
        if self.sidebar_has_focus() and action in (
            "implementation_move", "implementation_enter", "implementation_control_move",
            "permission_choice", "implementation_slash", "implementation_explanation", "scroll_chat_page",
        ):
            return False
        return super().check_action(action, parameters)

    def sidebar_has_focus(self):
        return self.focused is not None and any(isinstance(widget, SessionSidebar) for widget in self.focused.ancestors_with_self)

    def focus_composer(self):
        if self.selecting_session or self.sidebar_has_focus():
            return
        super().focus_composer()

    def action_tab_key(self, direction=1):
        if self.sidebar_has_focus():
            (self.screen.focus_next if direction > 0 else self.screen.focus_previous)()
        else:
            super().action_tab_key(direction)

    def can_open_implementation(self, branch_id=""):
        return (self.preview_session is not None and bool(self.preview_session.branch_id)
                and (not branch_id or branch_id == self.preview_session.branch_id))

    def allow_backend_action(self) -> bool:
        self.call_later(self.show_input_error, PREVIEW_ONLY, warning=True)
        return False

    def clear_preview_notices(self):
        for notice in self.screen.query("InputErrorNotice, CopiedNotice"):
            notice.hide()

    async def show_input_error(self, message, warning=False):
        self.clear_preview_notices()
        await super().show_input_error(message, warning=warning)

    async def show_copied_notice(self, screen):
        self.clear_preview_notices()
        await super().show_copied_notice(screen)

    async def on_message_input_submitted(self, event: MessageInput.Submitted) -> None:
        event.prevent_default()
        event.stop()
        self.allow_backend_action()

    async def on_button_pressed(self, event: Button.Pressed) -> None:
        if event.button.id == "preview-new-session":
            event.prevent_default()
            event.stop()
            await self.new_preview_session()
            return
        if isinstance(event.button, (ModeButton, ConfirmationBar)):
            event.prevent_default()
            event.stop()
            self.allow_backend_action()

    async def open_settings_command(self, command, entry) -> bool:
        self.allow_backend_action()
        return True

    async def send_user_message(self, text, images=(), **kwargs) -> None:
        self.allow_backend_action()

    async def request_execution_cancel(self, *, confirmed=False) -> None:
        self.allow_backend_action()

    async def action_edit_external(self) -> None:
        self.allow_backend_action()

    async def action_next_reasoning(self) -> None:
        self.allow_backend_action()

    def action_toggle_mode(self) -> None:
        if isinstance(self.screen, ModalScreen):
            self.screen.focus_next()
        else:
            self.allow_backend_action()

    def check_updates(self) -> None:
        self.allow_backend_action()

    def update_decided(self, accepted, version) -> None:
        self.allow_backend_action()

    async def copy_native_clipboard(self, text: str) -> None:
        # Textual's clipboard path still supports the web driver; never call host utilities.
        pass

    def open_url(self, url: str, *, new_tab: bool = True) -> None:
        try:
            target = urlsplit(url)
            safe = target.scheme in ("http", "https") and bool(target.hostname) and not target.username
        except ValueError:
            safe = False
        if safe and self._driver is not None and self._driver.is_web:
            super().open_url(url, new_tab=True)
        else:
            self.allow_backend_action()
