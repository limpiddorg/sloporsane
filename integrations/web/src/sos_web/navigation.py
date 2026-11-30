"""Local navigation between sample views, never session attachment or execution."""

from textual.widgets import Tab, Tabs
from sos_tui.discussion_preview import DiscussionPreview
from sos_tui.implementation import ImplementationConversations
from sos_tui.implementation_workspace import ImplementationWorkspace
from sos_tui.message_input import MessageInput
from sos_tui.mode_button import ModeButton
from sos_tui.objective_workspace import ImplementationPlanWorkspace, ObjectiveWorkspace


class PreviewConversations(ImplementationConversations):
    def desired_tab(self):
        return self.app.preview_tab

    async def sync(self):
        app = self.app
        fixture = app.preview_session
        has_implementation = fixture is not None and bool(fixture.branch_id)
        tabs = app.query_one("#tabs", Tabs)
        with tabs.prevent(Tabs.TabActivated):
            if has_implementation and not tabs.query("#implement"):
                await tabs.add_tab(Tab("Implement", id="implement"))
            elif not has_implementation and tabs.query("#implement"):
                await tabs.remove_tab("implement")
            if not has_implementation:
                app.preview_tab = "discussion"
            tabs.active = app.preview_tab
        implementing = app.preview_tab == "implement"
        inspecting = implementing and fixture.implementation is not None
        app.runtime_info["implementation_view"] = implementing
        app.query_one(ImplementationWorkspace).display = inspecting
        app.query_one("#discussion-body").display = not inspecting
        app.query_one("#agent-info").display = not inspecting
        app.query_one(DiscussionPreview).display = False
        app.query_one(ImplementationPlanWorkspace).sync()
        app.query_one("#message", MessageInput).disabled = False
        active_button = app.active_info_bar().query_one(ModeButton)
        for button in app.query(ModeButton):
            button.set_busy(app.busy and button is active_button)
        app.query_one(ObjectiveWorkspace).sync()
        self.sync_history_plans()
        app.browser.queue()

    async def select_tab(self, tab):
        if tab not in ("discussion", "implement"):
            return
        if tab == "implement" and not self.app.can_open_implementation():
            return
        self.app.clear_preview_notices()
        self.app.preview_tab = tab
        await self.sync()
        if tab == "implement" and self.app.preview_session.implementation is not None:
            self.app.query_one(ImplementationWorkspace).focus()
        else:
            self.app.query_one("#message", MessageInput).focus()

    async def request(self, kind, branch_id="", **kwargs):
        if kind == "implementation.view" and not kwargs.get("auto_plan_pace"):
            if branch_id and self.app.can_open_implementation(branch_id):
                await self.select_tab("implement")
                return
            if not branch_id:
                await self.select_tab("discussion")
                return
        self.app.allow_backend_action()

    async def show_plan(self, visible):
        self.app.query_one(ImplementationWorkspace).inspect_plan(visible)
