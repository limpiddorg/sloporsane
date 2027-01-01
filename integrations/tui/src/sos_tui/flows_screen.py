"""Edit only agent memory for new jobs in an existing persistent flow."""

from copy import deepcopy
import json

from rich.table import Table
from rich.text import Text
from textual.binding import Binding
from textual.containers import Vertical
from textual.widgets import Button, OptionList, Static
from textual.widgets.option_list import Option

from .agent_info_bar import MEMORY_MODES
from .config import DEPTH_MD, MISC_MD, MUTED_COLOR, TEXT_COLOR
from .dialog_screen import DialogScreen, dialog_row
from .turn_activity import reasoning_label


def agent_node(node):
    return not any(node.get(key) for key in ("input", "humanValidation", "crewmateCheck", "switchNode"))


def node_row(name, model, thinking, memory, *, heading=False):
    row = Table.grid(expand=True, padding=(0, 1))
    for ratio in (2, 1, 1):
        row.add_column(ratio=ratio, no_wrap=True, overflow="ellipsis")
    row.add_column(width=12, no_wrap=True)
    style = MUTED_COLOR if heading else ""
    row.add_row(name, Text(model, style=style), Text(thinking, style=style), memory)
    return row


def node_option(node, default):
    if not agent_node(node):
        return Option(Text(node["name"], style=MUTED_COLOR), disabled=True)
    selection = node.get("selection", {})
    mode = node.get("memoryMode", default)
    memory = Text(MEMORY_MODES[mode], style=MUTED_COLOR if mode == "off" else DEPTH_MD)
    return Option(node_row(Text(node["name"]), selection.get("model", "Inherited"),
                           reasoning_label(selection.get("reasoning", "Inherited")).capitalize(), memory))


class FlowsScreen(DialogScreen):
    BINDINGS = [Binding("escape", "back", show=False, priority=True),
                Binding("ctrl+s", "save", show=False, priority=True)]
    DEFAULT_CSS = """
    FlowsScreen .popup-dialog { height: 22; }
    FlowsScreen .popup-heading { color: $misc-md; margin-bottom: 1; }
    FlowsScreen .popup-list, FlowsScreen .popup-list:focus { height: 1fr; border: none; }
    FlowsScreen .popup-list:disabled { opacity: 100%; text-opacity: 100%; }
    FlowsScreen .popup-list:disabled > .option-list--option-highlighted { background: $background; }
    FlowsScreen .popup-list > .option-list--option-highlighted,
    FlowsScreen .popup-list:focus > .option-list--option-highlighted,
    FlowsScreen .popup-list > .option-list--option-hover-highlighted { background: $input-background; }
    FlowsScreen #flow-modes, FlowsScreen #flow-modes:focus { height: 3; }
    FlowsScreen #flow-edit { height: auto; margin-top: 1; }
    FlowsScreen Button, FlowsScreen .popup-status { margin-top: 1; }
    FlowsScreen.-compact .popup-dialog { width: 100%; max-height: 100%; padding: 0 1; }
    FlowsScreen.-compact .popup-heading, FlowsScreen.-compact .popup-status { margin: 0; }
    """

    def __init__(self):
        super().__init__()
        self.request_id = None
        self.draft = None
        self.flows = []
        self.fragments = []
        self.heading = Static("Flows", classes="popup-heading")
        self.catalog = OptionList(classes="popup-list", markup=False)
        self.listing = OptionList(classes="popup-list")
        self.edit = Static(id="flow-edit", classes="popup-heading", markup=False)
        self.modes = OptionList(id="flow-modes", classes="popup-list")
        self.save = Button("Save flow")
        self.status = Static(classes="popup-status", markup=False)
        self.help_text = Static(classes="popup-status")

    def compose(self):
        with Vertical(classes="popup-dialog"):
            yield self.heading
            yield self.catalog
            yield self.listing
            yield self.edit
            yield self.modes
            yield self.save
            yield self.status
            yield self.help_text

    async def on_mount(self):
        self.show_catalog()
        await self.request("list")

    def on_resize(self, event):
        self.set_class(event.size.height < 22 or event.size.width < 72, "-compact")

    async def request(self, kind, **fields):
        self.app.request_number += 1
        self.request_id = f"flow:{self.app.request_number}"
        self.save.disabled = True
        self.status.update("Saving…" if self.draft else "Loading…")
        try:
            await self.app.client.send({"type": "flow." + kind, "requestId": self.request_id, **fields})
        except (OSError, ValueError) as error:
            self.fail(str(error))

    def fail(self, error):
        self.request_id = None
        self.fragments.clear()
        self.save.disabled = False
        self.status.update(error)

    def unavailable(self, error):
        # Never submit the old daemon's definition after reconnecting.
        self.flows = []
        self.show_catalog()
        self.fail(error)

    def receive(self, event):
        if event["type"] == "flow.chunk":
            if event.get("partIndex") != len(self.fragments) or not isinstance(event.get("data"), str):
                self.fail("Invalid flow data.")
            else:
                self.fragments.append(event["data"])
            return
        if event["type"] != "flow.state":
            self.fail(event.get("error") or "Flow request failed.")
            return
        state = event.get("state")
        if self.fragments or "parts" in event:
            if not self.fragments or event.get("parts") != len(self.fragments):
                self.fail("Incomplete flow data.")
                return
            try:
                state = json.loads("".join(self.fragments))
            except ValueError:
                self.fail("Invalid flow data.")
                return
        if not isinstance(state, dict) or not isinstance(state.get("flows"), list):
            self.fail("Invalid flow data.")
            return
        self.request_id = None
        self.fragments.clear()
        self.default = state.get("defaultMemoryMode")
        if not isinstance(self.default, str) or self.default not in MEMORY_MODES:
            self.unavailable("Update the daemon to use flow memory.")
            return
        self.flows = state["flows"]
        self.show_catalog("Flow saved." if self.draft else "")

    def show_catalog(self, message=""):
        index = self.catalog.highlighted or 0
        self.draft = None
        self.heading.update("Flows")
        self.listing.display = self.save.display = self.edit.display = self.modes.display = False
        self.catalog.display = True
        self.catalog.set_options(flow["name"] for flow in self.flows)
        if self.flows:
            self.catalog.highlighted = min(index, len(self.flows) - 1)
        self.catalog.focus()
        self.status.update(message if self.flows else "No saved flows.")
        self.help_text.update("↑↓ Move · Enter Open · Esc Close" if self.flows else "Esc Close")

    def show_nodes(self, index):
        title = Text("Flows", style=MISC_MD)
        title.append(" / " + self.draft["name"], style=TEXT_COLOR)
        self.heading.update(node_row(title, "Model", "Thinking", Text("Memory", style=MUTED_COLOR), heading=True))
        self.edit.display = self.modes.display = self.catalog.display = False
        self.listing.display = True
        self.listing.disabled = False
        self.listing.set_options(node_option(node, self.default) for node in self.nodes)
        self.listing.highlighted = index
        self.listing.focus()
        self.status.update("No agent nodes." if index is None else "")
        self.save.display = self.draft != self.original
        self.save.disabled = False
        actions = "Ctrl+S Save flow · Esc Discard" if self.save.display else "Esc Back"
        self.help_text.update("↑↓ Move · Enter Memory · " + actions if index is not None else actions)

    def on_option_list_option_selected(self, event):
        if self.request_id or not event.option_list.display or event.option_list.disabled:
            return
        index = event.option_index
        if event.option_list is self.catalog:
            self.original = self.flows[index]
            self.draft = deepcopy(self.original)
            self.nodes = [node for stage in self.draft["stages"] for node in stage]
            self.show_nodes(next((i for i, node in enumerate(self.nodes) if agent_node(node)), None))
        elif event.option_list is self.listing:
            self.selected = index
            node = self.nodes[index]
            current = node.get("memoryMode", self.default)
            self.status.update("")
            self.edit.update(f"Memory / {node['name']} / New jobs")
            self.edit.display = self.modes.display = True
            self.save.display = False
            self.listing.disabled = True
            self.modes.set_options(Option(dialog_row(label, "Current" if key == current else ""), id=key)
                                   for key, label in MEMORY_MODES.items())
            self.modes.highlighted = tuple(MEMORY_MODES).index(current)
            self.modes.focus()
            self.help_text.update("↑↓ Move · Enter Choose · Esc Back")
        else:
            self.nodes[self.selected]["memoryMode"] = event.option_id
            self.show_nodes(self.selected)

    def action_back(self):
        if self.draft is None:
            self.dismiss()
        elif self.modes.display:
            self.show_nodes(self.selected)
        elif not self.request_id:
            self.show_catalog()

    async def on_button_pressed(self):
        await self.action_save()

    async def action_save(self):
        if self.request_id or not self.save.display:
            return
        flow = {key: self.draft[key] for key in ("id", "name", "graph", "stages") if key in self.draft}
        flow["memorySupport"] = True
        if any(node.get("switchNode") for node in self.nodes):
            flow["switchSupport"] = True
        if any(node.get("crewmateCheck") for node in self.nodes):
            flow["crewmateCheckSupport"] = True
        await self.request("save", flow=flow)
