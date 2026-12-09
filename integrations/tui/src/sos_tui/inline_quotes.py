"""Display-only coloring for inline quotations in user text."""

import re
from collections.abc import Sequence

from rich.text import Text

from .config import TITLE_MD


_CLOSERS = {'"': '"', "'": "'", '“': '”', '‘': '’'}
_TOKENS = re.compile(r"""\\[^\n]|["'“”‘’\n]""")


def highlight_inline_quotes(text: Text, *, unfinished: bool = False,
                            opaque: Sequence[tuple[int, int]] = ()) -> None:
    plain = text.plain
    if opaque:
        # Attachment labels may contain quotes, but must not open or close a span.
        chars = list(plain)
        for start, end in opaque:
            chars[start:end] = " " * (end - start)
        plain = "".join(chars)

    opening = None
    closer = None
    for token in _TOKENS.finditer(plain):
        quote, index = token[0], token.start()
        if quote == "\n":
            if unfinished and opening is not None:
                text.stylize(TITLE_MD, opening, index)
            opening = closer = None
            continue
        after_word = index > 0 and (plain[index - 1].isalnum() or plain[index - 1] == "_")
        if opening is None:
            if quote in _CLOSERS and not after_word:
                opening, closer = index, _CLOSERS[quote]
        elif quote == closer:
            # An apostrophe within a word is not a closing delimiter.
            if (quote in ("'", "’") and after_word and index + 1 < len(plain)
                    and plain[index + 1].isalnum()):
                continue
            text.stylize(TITLE_MD, opening, token.end())
            opening = closer = None
    if unfinished and opening is not None:
        text.stylize(TITLE_MD, opening, len(text))
