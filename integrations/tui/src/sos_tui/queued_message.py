"""One next-turn message, not yet part of the session history."""

import base64

from rich.text import Text
from textual.widgets import Static

from .config import MISC_MD
from .images import snapshot


class QueuedMessage(Static):
    DEFAULT_CSS = "QueuedMessage { height: auto; margin-top: 1; padding: 0 1; background: $content-background; }"

    def __init__(self, text: str, images=(), *, interpret_commands: bool = True) -> None:
        self.text = text
        self.images = images
        self.interpret_commands = interpret_commands
        self.revisions: dict[str, tuple[int, int]] = {}
        self.confirmed_id = ""
        self.recall_id: str | None = None
        super().__init__(self.formatted_text())

    @property
    def queue_id(self) -> str:
        return next(reversed(self.revisions), "")

    def track(self, request_id: str) -> None:
        self.revisions[request_id] = (len(self.text), len(self.images))

    @classmethod
    def from_live(cls, data: dict) -> "QueuedMessage":
        images = tuple(snapshot(base64.b64decode(image["data"]), image["name"], image["origin"])
                       for image in data["images"])
        queued = cls(data["text"], images, interpret_commands=data["interpretCommands"])
        if "requestId" in data:
            queued.track(data["requestId"])
            queued.confirmed_id = data["requestId"]
        return queued

    def formatted_text(self) -> Text:
        content = Text()
        content.append("[Pending]\n", style=MISC_MD)
        content.append(self.text)
        return content

    def append(self, text: str) -> None:
        self.text += "\n" + text
        self.update(self.formatted_text())
