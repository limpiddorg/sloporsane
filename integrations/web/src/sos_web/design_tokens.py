"""Generate browser CSS from packaged roles without importing either UI host."""

from sos_tui.visual_tokens import PALETTE, WEB_TOKENS


def css_variables() -> dict[str, str]:
    return {f"--sos-{role}": value for role, value in WEB_TOKENS.items()}


def stylesheet() -> str:
    declarations = "\n".join(f"  {name}: {value};" for name, value in css_variables().items())
    declarations += "\n" + "\n".join(f"  --palette-{name}: {value};" for name, value in PALETTE.items())
    return f"/* Generated from sos_tui.visual_tokens; do not edit. */\n:root {{\n{declarations}\n}}\n"


if __name__ == "__main__":
    print(stylesheet(), end="")
