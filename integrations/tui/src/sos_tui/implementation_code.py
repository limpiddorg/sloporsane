"""Immutable historical code, grouped by unified-diff zones (three context lines)."""
from dataclasses import replace
from threading import Lock
from rich.text import Text
from .stable_scroll import StableScroll
from .historical_document import HistoricalDocument
from textual import work
from textual.worker import get_current_worker
from textual.geometry import Size
from textual.widgets import Static
from .config import ALGAE_MD, BOLD_MD, MUTED_COLOR, SLOP_COLOR, MISC_MD
from .code_colors import highlighted_lines, ADDED_BACKGROUND, REMOVED_BACKGROUND

from .presentation_diff import ChangeZone, change_signs  # noqa: F401 - re-exported for existing importers
from .presentation_diff import patch_rows as semantic_patch_rows, change_zones as semantic_change_zones


def patch_rows(patch):
    return terminal_rows(semantic_patch_rows(patch))


def terminal_rows(rows):
    colors = {"added": ALGAE_MD, "removed": BOLD_MD, "context": ""}
    return [(number, text, colors[kind]) for number, text, kind in rows]


def change_zones(diffs):
    rows, result = {}, []
    for zone in semantic_change_zones(diffs):
        key = id(zone.rows)
        if key not in rows:
            rows[key] = terminal_rows(zone.rows)
        result.append(replace(zone, rows=rows[key]))
    return result


class HistoricalCode(StableScroll):
    """Render a bounded window inside the measured full-document extent."""
    DEFAULT_CSS = "HistoricalCode { scrollbar-gutter: stable; }"
    WINDOW = 40

    def __init__(self, **kwargs):
        super().__init__(**kwargs)
        self.zone = None
        self.start = self.end = 0
        self.loading = False
        self.offsets = []
        self.rendered_width = None
        self.document = None
        self.prepared = None
        self.documents = []
        self.syntax_lock = Lock()

    def show_zone(self, zone):
        with self.app.batch_update():
            self._show_zone(zone)

    def _show_zone(self, zone):
        self.remove_class("description", "centered")
        self.zone = zone
        self.prepared = next((doc for doc in self.documents if doc.path == zone.path and doc.rows == zone.rows), None)
        if self.prepared is None:
            self.prepared = HistoricalDocument(zone.path, zone.rows)
            self.documents.append(self.prepared)
            self.documents = self.documents[-4:]
        self.loading = True
        # Fill even a tall pane before the first paint, with enough margin not
        # to trigger successive extensions just because the hunk was opened.
        margin = max(self.WINDOW, (self.content_size.height or self.parent.content_size.height) + 6)
        self.start = max(0, zone.center - margin)
        self.end = min(len(zone.rows), zone.center + margin +
                       (self.content_size.height or self.parent.content_size.height))
        self.render_window()
        self.refresh(layout=True)
        # Make the new extent available before the hunk scroll is clamped;
        # the normal layout pass will confirm this size on the next refresh.
        self.virtual_size = Size(self.rendered_width, self.document.total)
        self.scroll_to(y=self.document.offsets[zone.center], animate=False, immediate=True, force=True)
        def positioned():
            if self.zone is not zone:
                return
            self._scroll_update(self.virtual_size)
            self.scroll_to(y=self.document.offsets[zone.center], animate=False, immediate=True, force=True)
            self.loading = False
            self.call_after_refresh(self.on_resize)
        self.call_after_refresh(positioned)
        if self.prepared.syntax is None and not self.prepared.preparing:
            self.prepared.preparing = True
            self.prepare_syntax(self.prepared)

    @work(thread=True, group="historical-syntax")
    def prepare_syntax(self, document):
        # Lex the complete immutable source away from the UI thread. Starting
        # mid-file would lose multiline string/comment state.
        with self.syntax_lock:
            if get_current_worker().is_cancelled or document not in self.documents:
                document.preparing = False
                return
            lines = highlighted_lines(document.path, "\n".join(document.source))
            if not get_current_worker().is_cancelled:
                self.app.call_from_thread(self.syntax_ready, document, lines)

    def syntax_ready(self, document, lines):
        document.set_syntax(lines)
        document.preparing = False
        if self.zone is not None and self.prepared is document:
            self.paint_window()

    def show_description(self, text, *, centered=False):
        self.zone = None
        self.loading = False
        self.add_class("description")
        self.set_class(centered, "centered")
        text.no_wrap = False
        text.overflow = "fold"
        self.query_one(Static).styles.padding = 0
        self.query_one(Static).update(text)
        self.scroll_home(animate=False)

    def render_window(self):
        # The hidden pane has no region yet. Its column already has the final
        # width: don't first wrap the entire file at one character per line.
        width = max(1, self.content_size.width or self.parent.content_size.width)
        self.code_width, (self.document, self.wrap_cache) = self.prepared.layout(width)
        self.rendered_width = width
        self.paint_window()

    def paint_window(self):
        width, digits = self.rendered_width, self.prepared.digits
        text, self.offsets = Text(no_wrap=True), []
        visual = 0
        for index in range(self.start, self.end):
            number, line, style = self.zone.rows[index]
            self.offsets.append(visual)
            sign = "+" if style == ALGAE_MD else "-" if style == BOLD_MD else " "
            background = ADDED_BACKGROUND if sign == "+" else REMOVED_BACKGROUND if sign == "-" else None
            wrapped = self.prepared.wrapped(index, self.code_width, self.wrap_cache, self.app.console)
            for continuation, code in enumerate(wrapped or [Text()]):
                row = Text(style=f"on {background}" if background else "")
                current = sign in ("+", "-") and self.zone.center <= index < (
                    self.zone.end if self.zone.end is not None else self.zone.center + 1)
                row.append(f'{str(number) if number is not None and not continuation else "":>{digits}} ',
                           style=f"{MISC_MD} on #3A4655" if current else MUTED_COLOR)
                row.append((sign if not continuation else " ") + "  ", style=ALGAE_MD if sign == "+" else SLOP_COLOR if sign == "-" else "")
                row.append_text(code)
                row.pad_right(max(0, width - row.cell_len))
                text.append_text(row)
                text.append("\n")
                visual += 1
        self.offsets.append(visual)
        top, bottom = self.document.padding(self.start, self.end)
        self.query_one(Static).styles.padding = (top, 0, bottom, 0)
        self.query_one(Static).update(text[:-1] if text else text)

    def on_resize(self):
        if self.zone:
            if not self.loading and self.content_size.width != self.rendered_width:
                anchor = self.document.anchor(self.scroll_y)
                self.render_window()
                self.virtual_size = Size(self.rendered_width, self.document.total)
                self.scroll_to(y=self.document.position(anchor), animate=False, immediate=True, force=True)
            self.call_after_refresh(self.extend_window)

    def watch_scroll_y(self, old_value, new_value):
        super().watch_scroll_y(old_value, new_value)
        if self.zone and not self.loading:
            self.call_after_refresh(self.extend_window)

    def extend_window(self):
        if not self.zone or self.loading:
            return
        start, end = self.document.around(self.scroll_y, self.content_size.height, self.WINDOW)
        if start >= self.start and end <= self.end:
            return
        self.loading = True
        self.start, self.end = start, end
        self.render_window()
        self.loading = False
