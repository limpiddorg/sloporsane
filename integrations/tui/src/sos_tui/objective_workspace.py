"""Inline plan surfaces in Discussion and implementation planning."""
from textual.containers import Vertical
from textual.widgets import Button, Collapsible

from .objective_drawer import PlanDrawer
from .response_markdown import ResponseMarkdown


class ImplementationPlanDrawer(PlanDrawer):
    """The current proposal, separate from the accepted construction snapshot."""
    DEFAULT_CSS = """
    .conversation-history ImplementationPlanDrawer CollapsibleTitle:focus,
    ImplementationPlanDrawer #implementation-plan-start:focus { text-style: bold underline; }
    """

    def __init__(self, plan):
        super().__init__("Implementation plan")
        self.plan = plan
        self._title.add_class("plan-control")
        self.start = Button("Implement", id="implementation-plan-start", classes="plan-control", compact=True, disabled=True)
        self.start.FOCUS_ON_CLICK = False

    def plan_text(self):
        return "\n".join(part["text"] for part in self.plan["content"] if part["type"] == "text")

    async def on_collapsible_expanded(self, event: Collapsible.Expanded):
        if event.collapsible is self and not self.start.is_attached:
            await self.query_one(Collapsible.Contents).mount(self.document(self.plan_text(), self.start))
            self.sync()

    def sync(self):
        info = self.app.runtime_info
        plan = info.get("implementation_plan")
        if plan and plan != self.plan:
            self.plan = plan
            self.collapsed = True
            if self.start.is_attached:
                self.query_one(ResponseMarkdown).update(self.plan_text())
        self.display = bool(plan and info.get("implementation_view") and not info.get("implementation_execution")
                            and not info.get("auto_plan_pending") and not self.app.implementation.discussion_preview)
        self.start.disabled = (not self.display or not info.get("implementation_plan_ready") or self.app.busy
                               or not self.app.connected or bool(info.get("implementation_archive")))

    def on_button_pressed(self, event: Button.Pressed):
        event.stop()
        self.sync()
        if event.button is self.start and not self.collapsed and not self.start.disabled:
            self.app.query_one("ImplementationWorkspace").start_reviewed_plan()


class ObjectiveWorkspace(Vertical):
    """Synchronize turn drawers without reserving any Discussion layout space."""
    DEFAULT_CSS = "ObjectiveWorkspace { display: none; }"

    def sync(self):
        from .history_viewport import HistoryViewport
        for viewport in self.app.query(HistoryViewport):
            viewport.sync_plan_drawers()

    def show_version(self):
        self.sync()
