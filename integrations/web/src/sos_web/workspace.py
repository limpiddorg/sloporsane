"""Existing implementation presentation with fixture-backed data callbacks."""

from copy import deepcopy
from textual.containers import Horizontal
from textual.widgets import Button

from sos_tui.implementation_changes_tree import ImplementationChangesTree
from sos_tui.implementation_workspace import ImplementationWorkspace


class PreviewImplementationWorkspace(ImplementationWorkspace):
    DEFAULT_CSS = """
    #preview-inspection-controls { height: 1; padding: 0 1; }
    #preview-inspection-controls Button { height: 1; min-height: 1; width: auto;
        min-width: 0; border: none; margin-right: 1; background: $input-background; }
    #preview-inspection-controls Button:hover { background: $depth-md; }
    """

    def compose(self):
        yield from super().compose()
        with Horizontal(id="preview-inspection-controls"):
            for id, label in (("previous", "← Previous diff"), ("next", "Next diff →"),
                              ("explanation", "Toggle explanation")):
                button = Button(label, id=f"preview-diff-{id}", compact=True, disabled=True)
                button.can_focus = False
                yield button

    def show_selection(self, **kwargs):
        super().show_selection(**kwargs)
        self.query_one("#preview-diff-previous", Button).disabled = not self.zones or self.diff_index <= 1
        self.query_one("#preview-diff-next", Button).disabled = not self.zones or self.diff_index >= len(self.zones)
        self.query_one("#preview-diff-explanation", Button).disabled = not self.zones or self.chat_open
        self.app.browser.queue()

    async def on_button_pressed(self, event):
        if event.button.id and event.button.id.startswith("preview-diff-"):
            event.prevent_default()
            event.stop()
            action = event.button.id.removeprefix("preview-diff-")
            if action == "explanation":
                self.toggle_diff_explanation()
            else:
                self.navigate(-1 if action == "previous" else 1, diffs=True)

    def request_state(self):
        fixture = self.app.preview_session
        if fixture is not None and fixture.implementation is not None:
            self.step_reviews[fixture.implementation["review_step"]] = (deepcopy(fixture.review), False)
        self.apply_state(deepcopy(fixture.implementation) if fixture is not None else None)
        self.version_states = deepcopy(fixture.versions) if fixture is not None else []

    def on_implementation_changes_tree_directory_requested(self, event):
        event.prevent_default()
        event.stop()
        tree = self.query_one(ImplementationChangesTree)
        fixture = self.app.preview_session
        if fixture is not None and event.baseline == tree.baseline:
            tree.accept_directory(event.baseline, event.path, fixture.directories.get(event.path, []))
