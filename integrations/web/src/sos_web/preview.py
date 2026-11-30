"""Child entry point: leave Textual's browser-driver environment intact."""

from .app import PreviewApp


def main():
    PreviewApp().run()


if __name__ == "__main__":
    main()
