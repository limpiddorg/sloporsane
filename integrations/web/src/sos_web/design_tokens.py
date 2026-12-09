"""Expose the shared palette to CSS without importing either UI host."""

from sos_tui.visual_tokens import PALETTE


def stylesheet() -> str:
    declarations = "\n".join(f"  --palette-{name}: {value};" for name, value in PALETTE.items())
    return f"/* Generated from sos_tui.visual_tokens; do not edit. */\n:root {{\n{declarations}\n}}\n"


if __name__ == "__main__":
    print(stylesheet(), end="")
