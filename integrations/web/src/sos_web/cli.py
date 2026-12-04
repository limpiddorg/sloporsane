"""Unified Python launcher; importing the web command never starts Textual."""

import sys


def main(argv=None):
    arguments = list(sys.argv[1:] if argv is None else argv)
    if arguments and arguments[0] == '_web-update':
        from .updates import main as update_main
        update_main(arguments[1:])
    elif arguments and arguments[0] == 'web':
        from .server import main as web_main
        web_main(arguments[1:])
    else:
        from sos_tui.app import main as tui_main
        # Textual's launcher owns its existing argument parser.
        original = sys.argv
        try:
            sys.argv = [original[0], *arguments]
            tui_main()
        finally:
            sys.argv = original
