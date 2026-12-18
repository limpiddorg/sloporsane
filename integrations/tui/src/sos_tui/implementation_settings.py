"""Device-local choices for launching an implementation from Discussion."""

import json

from textual.containers import VerticalScroll
from textual.widgets import Button, Select, Static

from .daemon_targets import atomic_text, xdg
from .dialog_screen import DialogScreen


EXPLANATIONS = {
    "review": "Review and adjust the implementation plan before starting work.",
    "auto": "Start work as soon as the implementation plan is ready.",
    "step_by_step": "Wait for your validation after each step before building the next.",
    "everything": "Build all steps without pausing. You still validate each step before import.",
}


def preferences():
    return xdg("XDG_CONFIG_HOME", ".config") / "tui-implementation.json"


def implementation_defaults():
    try:
        data = json.loads(preferences().read_text(encoding="utf-8"))
    except (OSError, ValueError):
        data = {}
    if not isinstance(data, dict):
        data = {}
    return ("review" if data.get("planning") == "review" else "auto",
            "step_by_step" if data.get("pace") == "step_by_step" else "everything")


class ImplementationSettings(DialogScreen):
    BINDINGS = [("escape", "dismiss", "Back")]
    DEFAULT_CSS = """
    ImplementationSettings .popup-dialog { max-width: 82; }
    ImplementationSettings .popup-section, ImplementationSettings Button { margin-top: 1; }
    ImplementationSettings SelectCurrent { background: $input-background; }
    ImplementationSettings Select:focus SelectCurrent { background: $depth-md; }
    ImplementationSettings SelectOverlay { border: solid $muted; background: $background; }
    ImplementationSettings SelectOverlay > .option-list--option-highlighted { background: $depth-md; }
    """

    def compose(self):
        planning, pace = implementation_defaults()
        with VerticalScroll(classes="popup-dialog"):
            yield Static("Implementation settings", classes="popup-heading")
            yield Static("Planning", classes="popup-section")
            yield Select([("Review plan first", "review"), ("Auto plan", "auto")],
                         id="planning", value=planning, allow_blank=False, compact=True)
            yield Static(EXPLANATIONS[planning], id="planning-help", classes="popup-status")
            yield Static("Pace", classes="popup-section")
            yield Select([("Step by step", "step_by_step"), ("Everything", "everything")],
                         id="pace", value=pace, allow_blank=False, compact=True)
            yield Static(EXPLANATIONS[pace], id="pace-help", classes="popup-status")
            yield Button("Save", compact=True)
            yield Static("Tab Move · Enter Select or save · Esc Back", classes="popup-status")

    def on_mount(self):
        self.query_one(VerticalScroll).can_focus = False
        self.query_one(Button).focus()

    def on_select_changed(self, event: Select.Changed):
        self.query_one(f"#{event.select.id}-help", Static).update(EXPLANATIONS[event.value])

    def on_button_pressed(self, event: Button.Pressed):
        event.stop()
        data = {field.id: field.value for field in self.query(Select)}
        try:
            atomic_text(preferences(), json.dumps(data))
        except OSError as error:
            self.notify(str(error), title="Cannot save settings", severity="error", markup=False)
            return
        self.dismiss()
