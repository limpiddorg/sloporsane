"""Browse and maintain shared memories independently of the conversation mode."""

from datetime import datetime

from rich.console import Group
from rich.text import Text
from textual import events
from textual.binding import Binding
from textual.containers import Horizontal, Vertical, VerticalScroll
from textual.widgets import Button, Input, OptionList, Static, TextArea
from textual.widgets.option_list import Option

from .config import MUTED_COLOR
from .dialog_screen import DialogScreen, dialog_row


def memory_date(item):
    return datetime.fromisoformat(item["date"]).strftime("%d %b %Y")


def memory_option(item):
    title = " ".join(item["title"].splitlines())
    summary = " ".join(item["description"].splitlines())
    return Option(Group(dialog_row(title, memory_date(item), status_width=11),
                        Text(summary, style=MUTED_COLOR, no_wrap=True, overflow="ellipsis")), id=item["id"])


class MemoryContent(TextArea):
    def on_key(self, event: events.Key) -> None:
        # Keep Enter ordered with preceding typed characters, like the composer.
        if event.key in ("enter", "shift+enter", "ctrl+j", "shift+\r"):
            event.stop()
            event.prevent_default()
            if event.key == "enter":
                self.screen.query_one("#memory-save", Button).press()
            else:
                self.replace("\n", *self.selection)


class MemoryScreen(DialogScreen):
    BINDINGS = [Binding("escape", "back", show=False, priority=True),
                Binding("left", "choose(0)", show=False, priority=True),
                Binding("right", "choose(1)", show=False, priority=True),
                Binding("enter", "confirm", show=False, priority=True)]
    DEFAULT_CSS = """
    MemoryScreen .popup-dialog { height: 24; }
    MemoryScreen .popup-heading, MemoryScreen #memory-scopes { margin-bottom: 1; }
    MemoryScreen Horizontal { height: 1; }
    MemoryScreen Button { margin-right: 1; }
    MemoryScreen Button.chosen { background: $depth-md !important; }
    MemoryScreen #memory-delete { color: $slop !important; }
    MemoryScreen #memory-delete.chosen { color: $foreground !important; }
    MemoryScreen .popup-picker, MemoryScreen .popup-list { height: 1fr; }
    MemoryScreen .popup-columns { height: auto; }
    MemoryScreen #memory-actions, MemoryScreen #memory-help, MemoryScreen #memory-status { margin-top: 1; }
    MemoryScreen #memory-detail Static, MemoryScreen #memory-edit Static { height: auto; margin-bottom: 1; }
    MemoryScreen #memory-edit Horizontal { height: auto; margin-bottom: 1; }
    MemoryScreen #memory-edit Horizontal Static { width: 9; margin: 0; color: $muted; }
    MemoryScreen #memory-edit Input, MemoryScreen #memory-edit Input:focus {
        width: 1fr; height: 1; border: none; padding: 0 1; }
    MemoryScreen MemoryContent { height: 5; border: solid $muted; background: $input-background; }
    MemoryScreen.-compact .popup-dialog { width: 100%; max-height: 100%; padding: 0 1; }
    MemoryScreen.-compact .popup-heading, MemoryScreen.-compact #memory-edit Horizontal,
    MemoryScreen.-compact #memory-edit Static { margin-bottom: 0; }
    MemoryScreen.-compact #memory-help, MemoryScreen.-compact #memory-status { margin-top: 0; }
    """

    def __init__(self):
        super().__init__()
        self.scope = "global"
        self.page = "list"
        self.request_id = None
        self.memory = None
        self.listing = OptionList(classes="popup-list")
        self.status = Static(classes="popup-status", markup=False, id="memory-status")
        self.help_text = Static(classes="popup-status", id="memory-help")
        self.title_input = Input(id="memory-title")
        self.summary = Input(id="memory-summary")
        # A horizontal scrollbar would replace the single visible row on narrow screens.
        self.title_input.styles.scrollbar_size_horizontal = self.summary.styles.scrollbar_size_horizontal = 0
        self.body = MemoryContent(id="memory-content", tab_behavior="focus")

    def compose(self):
        with Vertical(classes="popup-dialog"):
            yield Static("Memory", classes="popup-heading")
            with Vertical(id="memory-list"):
                with Horizontal(id="memory-scopes"):
                    yield Button("Global", id="global")
                    yield Button("Repository", id="repository")
                with Vertical(classes="popup-picker"):
                    yield Static(classes="popup-columns")
                    yield self.listing
            with VerticalScroll(id="memory-detail"):
                yield Static(id="memory-name", classes="popup-section", markup=False)
                yield Static(id="memory-meta", classes="popup-status", markup=False)
                yield Static(id="memory-text", markup=False)
            with Horizontal(id="memory-actions"):
                yield Button("Edit", id="memory-edit-button")
                yield Button("Delete memory", id="memory-delete")
            with VerticalScroll(id="memory-edit"):
                yield Static(classes="popup-section", id="memory-edit-heading")
                for label, field in (("Title", self.title_input), ("Summary", self.summary), ("Content", self.body)):
                    with Horizontal():
                        yield Static(label)
                        yield field
                yield Static("Updates this memory for all sessions.", classes="popup-status")
                yield Button("Save", id="memory-save", classes="chosen")
            yield self.status
            yield self.help_text

    async def on_mount(self):
        for button in self.query("#memory-scopes Button, #memory-actions Button"):
            button.can_focus = False
        await self.load_list(self.scope)

    def on_resize(self, event: events.Resize):
        self.set_class(event.size.height < 22 or event.size.width < 72, "-compact")

    def show_page(self, page, help_text):
        self.page = page
        self.status.display = False
        self.help_text.update(help_text)
        self.query_one("#memory-list").display = page == "list"
        self.query_one("#memory-detail").display = page in ("detail", "delete")
        self.query_one("#memory-actions").display = page == "detail" and bool(self.memory)
        self.query_one("#memory-edit").display = page == "edit"

    def notice(self, text):
        self.status.display = bool(text)
        self.status.update(text)

    async def request(self, kind, **fields):
        self.app.request_number += 1
        self.request_id = f"memory:{self.app.request_number}"
        self.query_one("#memory-edit").disabled = kind == "update"
        self.notice({"update": "Saving…", "delete": "Deleting…"}.get(kind, "Loading…"))
        try:
            await self.app.client.send({"type": "memory." + kind, "requestId": self.request_id, **fields})
        except (OSError, ValueError) as error:
            self.fail(str(error))

    def fail(self, error):
        self.request_id = None
        self.query_one("#memory-edit").disabled = False
        self.notice(error)
        if self.page == "edit":
            self.title_input.focus()
        elif self.page == "list":
            self.help_text.update("←→ Scope · Enter Retry · Esc Close")
        elif self.page == "detail" and not self.memory:
            self.help_text.update("Enter Retry · Esc Back")

    def receive(self, event):
        self.request_id = None
        self.notice("")
        kind = event["type"]
        if kind == "memory.listed" and self.page == "list" and event["scope"] == self.scope:
            self.listing.set_options(memory_option(item) for item in event["memories"])
            if self.listing.option_count:
                self.listing.highlighted = 0
            else:
                self.notice("No memories in this scope.")
            self.listing.focus()
        elif ((kind, self.page) in (("memory.detail", "detail"), ("memory.saved", "edit"))
              and event["memory"]["id"] == self.read_id and event["memory"]["scope"] == self.scope):
            self.memory = event["memory"]
            self.query_one("#memory-edit").disabled = False
            self.show_detail()
        elif kind == "memory.deleted" and self.page == "delete" and event["id"] == self.read_id:
            self.run_worker(self.load_list(self.scope))
        else:
            self.fail(event.get("error") or "Memory request failed.")

    async def load_list(self, scope):
        self.scope = scope
        self.memory = None
        self.show_page("list", "←→ Scope · ↑↓ Select · Enter Open · Esc Close")
        for button in self.query("#memory-scopes Button"):
            button.set_class(button.id == scope, "chosen")
        label = "All repositories and workspaces" if scope == "global" else "Current repository · All worktrees"
        self.query_one(".popup-columns", Static).update(label)
        self.listing.clear_options()
        self.listing.focus()
        await self.request("list", scope=scope)

    async def read_memory(self, memory_id):
        self.show_page("detail", "Esc Back")
        self.query_one("#memory-name", Static).update("")
        self.query_one("#memory-meta", Static).update("")
        self.query_one("#memory-text", Static).update("")
        self.read_id = memory_id
        await self.request("read", id=memory_id)

    def show_detail(self, *, delete=False):
        item = self.memory
        self.show_page("delete" if delete else "detail", "Enter Confirm deletion · Esc Cancel" if delete else
                       "←→ Action · Enter Select · Esc Back")
        self.query_one("#memory-name", Static).update(f"{self.scope.title()} / {item['title']}")
        if delete:
            meta = "Delete memory?"
            scope = "all repositories" if self.scope == "global" else "all worktrees in this repository"
            text = (f"This deletes the shared memory for all sessions across {scope}.\n\n"
                    "This cannot be undone. Conversation history stays intact.")
        else:
            meta = f"{memory_date(item)} · Session: {item['sourceSession']}\n\n{item['description']}"
            text = item["content"]
            self.select_action(0)
        self.query_one("#memory-meta", Static).update(meta)
        self.query_one("#memory-text", Static).update(text)
        detail = self.query_one("#memory-detail")
        detail.focus()
        detail.scroll_home(animate=False)

    def edit(self):
        self.show_page("edit", "Tab Next field · Shift+Enter Newline · Enter Save · Esc Cancel")
        self.query_one("#memory-edit-heading", Static).update("Edit memory / " + self.scope.title())
        self.title_input.value = self.memory["title"]
        self.summary.value = self.memory["description"]
        self.body.load_text(self.memory["content"])
        self.title_input.focus()

    async def save(self):
        if self.page == "edit" and not self.request_id:
            await self.request("update", id=self.memory["id"], title=self.title_input.value,
                               description=self.summary.value, content=self.body.text)

    def check_action(self, action, parameters):
        if action in ("confirm", "choose"):
            return self.page != "edit"
        return super().check_action(action, parameters)

    def select_action(self, index):
        self.delete_selected = bool(index)
        self.query_one("#memory-edit-button").set_class(not index, "chosen")
        self.query_one("#memory-delete").set_class(bool(index), "chosen")

    async def action_choose(self, index):
        if self.page == "list":
            scope = ("global", "repository")[index]
            if self.scope != scope:
                await self.load_list(scope)
        elif self.page == "detail" and self.memory:
            self.select_action(index)

    async def action_confirm(self):
        if self.request_id:
            return
        if self.page == "list":
            index = self.listing.highlighted
            if index is None:
                await self.load_list(self.scope)
            else:
                await self.read_memory(self.listing.get_option_at_index(index).id)
        elif self.page == "delete":
            await self.request("delete", id=self.memory["id"])
        elif not self.memory:
            await self.read_memory(self.read_id)
        elif self.delete_selected:
            self.show_detail(delete=True)
        else:
            self.edit()

    async def action_back(self):
        if self.page == "list":
            self.dismiss()
        elif self.page == "detail":
            await self.load_list(self.scope)
        elif not self.request_id:
            self.show_detail()

    async def on_option_list_option_selected(self, event):
        if self.page == "list" and not self.request_id:
            await self.read_memory(event.option.id)

    async def on_input_submitted(self):
        await self.save()

    async def on_button_pressed(self, event):
        button = event.button.id
        if button in ("global", "repository"):
            await self.load_list(button)
        elif button == "memory-save":
            await self.save()
        elif button == "memory-delete":
            self.show_detail(delete=True)
        else:
            self.edit()
