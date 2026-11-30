"""A rejecting boundary, not a simulated daemon or protocol implementation."""

PREVIEW_ONLY = "Preview only: no daemon is connected. Your draft is preserved."


class PreviewClient:
    async def connect(self) -> None:
        raise ValueError(PREVIEW_ONLY)

    async def send(self, message: dict) -> None:
        raise ValueError(PREVIEW_ONLY)

    async def receive(self) -> dict:
        raise ValueError(PREVIEW_ONLY)

    async def close(self) -> None:
        pass
