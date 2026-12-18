"""Response Markdown with an explicit code palette, independent of Textual's theme."""

from time import monotonic
from rich.text import Text
from textual.containers import Horizontal, Vertical
from textual.content import Content
from textual.widgets import Button, Markdown, Static
from textual.widgets._markdown import MarkdownFence, MarkdownBlock

from .config import MUTED_COLOR
from .code_colors import highlighted_code
from .turn_activity import ActivityToggle, format_duration, reasoning_label


class GenerationFooter(Static):
    DEFAULT_CSS = """
    GenerationFooter { height: 1; width: 1fr; text-align: right; color: $muted; margin: 0; padding: 0; }
    """

    def __init__(self, metadata: dict, started_at: float | None = None, prefix: Text | None = None) -> None:
        super().__init__()
        self.prefix = prefix
        self.started_at = started_at
        self.rendered_label: str | None = None
        self.set_generation(metadata)

    def set_generation(self, metadata: dict) -> None:
        self.metadata = dict(metadata)
        self.update_elapsed()

    def update_elapsed(self) -> None:
        duration = self.metadata.get("duration_ms")
        if self.started_at is not None:
            duration = int((monotonic() - self.started_at) * 1000)
        text = f"{self.metadata['model']} | {reasoning_label(self.metadata.get('reasoning'))}"
        if duration is not None:
            text += f" | {format_duration(duration)}"
        if text != self.rendered_label:
            self.rendered_label = text
            label = Text(text, style=MUTED_COLOR)
            if self.prefix is not None:
                label = self.prefix + Text(" | ", style=MUTED_COLOR) + label
            self.update(label)

    def finish_generation(self, metadata: dict | None = None) -> None:
        if metadata is not None:
            self.metadata = dict(metadata)
        if self.started_at is not None and (metadata is None or metadata.get("duration_ms") is None):
            self.metadata["duration_ms"] = int((monotonic() - self.started_at) * 1000)
        self.started_at = None
        self.update_elapsed()


class CodeFence(MarkdownFence):
    @classmethod
    def highlight(cls, code: str, language: str, ansi: bool = False, dark: bool = False) -> Content:
        return Content.from_rich_text(highlighted_code(code, language=language))


class ChangeExplanation(Vertical):
    """A private, on-demand explanation beside a completed Slop turn's metadata."""

    DEFAULT_CSS = """
    ChangeExplanation { height: auto; }
    ChangeExplanation > Horizontal { height: 1; }
    ChangeExplanation Button { height: 1; width: auto; min-width: 0; padding: 0; border: none; margin-right: 1; }
    ChangeExplanation ResponseMarkdown { height: auto; padding: 0 0 0 2; margin: 0; }
    """

    def __init__(self, footer: GenerationFooter):
        super().__init__()
        self.footer = footer
        self.turn_id = footer.metadata["explain_changes"]
        self.button = Button("Explain changes", classes="explain-changes", compact=True)
        self.button.FOCUS_ON_CLICK = False
        self.request_id = None
        self.spinner = None
        self.frame = 0
        self.text = ""
        self.body = None

    def compose(self):
        yield Horizontal(self.button, self.footer)

    async def on_button_pressed(self, event: Button.Pressed):
        event.stop()
        if self.text:
            if self.body is None:
                self.body = ResponseMarkdown(self.text)
                self.mount(self.body)
            else:
                self.body.display = not self.body.display
            self.button.label = ("▾" if self.body.display else "▸") + " Explain changes"
            return
        if self.request_id:
            return
        app = self.app
        if (not app.connected or not app.session_id or app.busy or app.pending_request or app.switch_request
                or app.history_loads or app.runtime_info.get("implementation_view")
                or app.runtime_info.get("active_implementation_id") or app.running_explanation):
            self.notify("Wait until Discussion is idle to explain changes.", severity="warning")
            return
        app.request_number += 1
        self.request_id = f"explain:{app.request_number}"
        self.session_id = app.session_id
        app.running_explanation = self
        self.advance_spinner()
        self.spinner = self.set_interval(1 / 8, self.advance_spinner)
        try:
            await app.client.send({"type": "changes.explain", "requestId": self.request_id,
                                   "sessionId": self.session_id, "turnId": self.turn_id})
        except (OSError, ValueError) as error:
            self.finish({"error": str(error)})

    def advance_spinner(self):
        if not self.request_id:
            return
        frames = ActivityToggle.SPINNER_FRAMES
        self.button.label = f"▸ Explain changes {frames[self.frame]}"
        self.frame = (self.frame + 1) % len(frames)

    def stop_loading(self):
        if self.spinner is not None:
            self.spinner.stop()
            self.spinner = None
            self.request_id = None
            self.app.running_explanation = None

    def on_unmount(self):
        self.stop_loading()

    def finish(self, event: dict):
        if not self.request_id:
            return
        self.stop_loading()
        if not self.is_attached or self.session_id != self.app.session_id:
            return
        if (event.get("type") == "changes.explained" and event.get("sessionId") == self.session_id
                and event.get("turnId") == self.turn_id and isinstance(event.get("text"), str) and event["text"].strip()):
            self.text = event["text"]
            self.button.label = "▸ Explain changes"
        else:
            self.button.label = "Explain changes"
            self.notify(event.get("error") or "Could not explain changes. Try again.", severity="error", markup=False)


class ResponseMarkdown(Markdown):
    BLOCKS = {**Markdown.BLOCKS, "fence": CodeFence, "code_block": CodeFence}

    def update(self, markdown):
        from .stable_scroll import StableScroll
        viewport = next((parent for parent in self.ancestors if isinstance(parent, StableScroll)), None)
        if viewport is not None and self.is_mounted and self.region.height:
            viewport.retain_reading_position()
        return super().update(markdown)

    def __init__(self, *args, generation: dict | None = None, footer_prefix: Text | None = None, **kwargs) -> None:
        self.generation = generation
        self.footer_prefix = footer_prefix
        self.external_footer: GenerationFooter | None = None
        super().__init__(*args, **kwargs)

    def separate_generation_footer(self) -> GenerationFooter | None:
        """Let the history place a turn drawer between the text and its metadata."""
        if self.generation is None:
            return None
        if self.external_footer is None:
            self.external_footer = GenerationFooter(self.generation, prefix=self.footer_prefix)
            for footer in self.query(GenerationFooter):
                footer.display = False
                footer.remove()
        return self.external_footer

    def on_markdown_table_of_contents_updated(self, event: Markdown.TableOfContentsUpdated) -> None:
        # This event arrives after Markdown has mounted its parsed blocks.
        # Keep spacing inside the document, but not outside its first/last block.
        if event.markdown is self and self.children:
            for block in self.query(MarkdownBlock):
                block.scroll_key = (self, type(block), block.source_range)
            first, last = self.children[0], self.children[-1]
            margin = first.styles.margin
            first.styles.margin = (0, margin.right, margin.bottom, margin.left)
            margin = last.styles.margin
            last.styles.margin = (margin.top, margin.right, 0, margin.left)
            if self.generation is not None and self.external_footer is None and not self.query(GenerationFooter):
                footer = GenerationFooter(self.generation, prefix=self.footer_prefix)
                turn_id = self.generation.get("explain_changes")
                if isinstance(turn_id, str) and turn_id and self.parent is not None and self.parent.id == "chat":
                    self.mount(ChangeExplanation(footer))
                else:
                    self.mount(footer)
