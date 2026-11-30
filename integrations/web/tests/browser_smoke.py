"""Bounded real-Chromium smoke test; artifacts stay under build-ai/web-smoke.

Run with the web environment and PLAYWRIGHT_BROWSERS_PATH documented in README.
The browser runs the unmodified bundled renderer. pyte observes its real received
terminal frames for text assertions and mouse coordinates, not as a browser substitute.
"""

import asyncio
import json
import os
from pathlib import Path
import platform
import socket
import subprocess
import sys
import time
from urllib.parse import urlsplit

import psutil
import pyte
from playwright.async_api import async_playwright
from browser_features import browser_features

ROOT = Path(__file__).resolve().parents[3]
ARTIFACTS = ROOT / "build-ai/web-smoke"


async def until(predicate, description, timeout=10):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if predicate():
            return
        await asyncio.sleep(.05)
    raise AssertionError(f"Timed out: {description}")


class Display:
    def __init__(self, page):
        self.page = page
        self.screen = pyte.Screen(80, 24)
        self.stream = pyte.ByteStream(self.screen)
        self.urls = []
        self.cell_height = None
        page.on("websocket", self.connected)

    def connected(self, ws):
        self.screen.reset()
        self.cell_height = None
        self.urls.append(ws.url)
        query = dict(item.split("=") for item in urlsplit(ws.url).query.split("&"))
        self.screen.resize(int(query["height"]), int(query["width"]))
        ws.on("framereceived", self.received)
        ws.on("framesent", self.sent)

    def received(self, payload):
        if isinstance(payload, bytes):
            self.stream.feed(payload)

    def sent(self, payload):
        message = json.loads(payload)
        if message[0] == "resize":
            data = message[1]
            self.screen.resize(data["height"], data["width"])

    @property
    def text(self):
        return "\n".join(self.screen.display)

    async def contains(self, text):
        await until(lambda: text in self.text, f"screen contains {text!r}")
        await self.page.evaluate("() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve)))")
        if self.cell_height is None:
            box = await self.page.locator(".xterm-screen").bounding_box()
            self.cell_height = box["height"] / self.screen.lines

    async def point(self, text, *, last=False):
        await self.contains(text)
        positions = [(line.index(text), row) for row, line in enumerate(self.screen.display) if text in line]
        col, row = positions[-1 if last else 0]
        box = await self.page.locator(".xterm-screen").bounding_box()
        return (box["x"] + (col + .5) * box["width"] / self.screen.columns,
                box["y"] + (row + .5) * self.cell_height)

    async def click(self, text, *, last=False):
        await self.page.mouse.click(*await self.point(text, last=last))

    async def click_tab(self, text):
        # Session content can arrive before its tab; don't click a message with the same word.
        await until(lambda: text in self.screen.display[0], f"tab {text!r} is visible")
        box = await self.page.locator(".xterm-screen").bounding_box()
        await self.page.mouse.click(box["x"] + (self.screen.display[0].index(text) + .5) * box["width"] / self.screen.columns,
                                    box["y"] + .5 * box["height"] / self.screen.lines)


def children(server):
    return [child for child in psutil.Process(server.pid).children(recursive=True)
            if child.is_running() and child.status() != psutil.STATUS_ZOMBIE]


def alive(pid):
    return psutil.pid_exists(pid) and psutil.Process(pid).status() != psutil.STATUS_ZOMBIE


async def smoke():
    ARTIFACTS.mkdir(parents=True, exist_ok=True)
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        port = sock.getsockname()[1]
    origin = f"http://127.0.0.1:{port}"
    requests, errors, console_errors = [], [], []
    report = {"platform": platform.platform(), "machine": platform.machine(),
              "python": platform.python_version(), "viewport": [1440, 900],
              "sample": "initial idle planning session; one browser connection", "idle_seconds": 3}
    with (ARTIFACTS / "server.log").open("w") as log:
        server = subprocess.Popen([sys.executable, "-m", "sos_web", "--port", str(port)],
            cwd=ROOT, env=dict(os.environ, PYTHONDONTWRITEBYTECODE="1"), stdout=log, stderr=subprocess.STDOUT)
        known_children = set()
        page = None
        try:
            async with async_playwright() as pw:
                browser = await pw.chromium.launch(headless=True)
                report["browser"] = browser.version
                context = await browser.new_context(viewport={"width": 1440, "height": 900},
                                                    permissions=["clipboard-read", "clipboard-write"])
                for _ in range(100):
                    try:
                        response = await context.request.get(origin, timeout=500)
                        if response.ok:
                            break
                    except Exception:
                        pass
                    assert server.poll() is None, "Preview server exited at startup"
                    await asyncio.sleep(.05)
                else:
                    raise AssertionError("Preview server did not start")
                page = await context.new_page()
                page.on("request", lambda request: requests.append(request.url))
                page.on("pageerror", lambda error: errors.append(str(error)))
                page.on("console", lambda msg: console_errors.append(msg.text) if msg.type == "error" else None)
                display = Display(page)
                started = time.monotonic()
                await page.goto(origin)
                await display.contains("Objective plan · updated")
                report["usable_ms"] = round((time.monotonic() - started) * 1000)
                await until(lambda: len(children(server)) == 1, "one preview child")
                app = children(server)[0]
                known_children.add(app.pid)
                report["app_command"] = app.cmdline()
                assert "sos_web.preview" in app.cmdline()
                report["assets"] = await page.evaluate("""() => [performance.getEntriesByType('navigation')[0],
                    ...performance.getEntriesByType('resource')].map(e => ({url:e.name, transfer:e.transferSize,
                    encoded:e.encodedBodySize, decoded:e.decodedBodySize}))""")
                processes = {"server": psutil.Process(server.pid), "app": app}
                cpu = {name: sum(process.cpu_times()[:2]) for name, process in processes.items()}
                begin = time.monotonic()
                await asyncio.sleep(3)
                elapsed = time.monotonic() - begin
                report["idle"] = {name: {"rss_mib": round(process.memory_info().rss / 1024**2, 1),
                    "cpu_percent_one_core": round((sum(process.cpu_times()[:2]) - cpu[name]) / elapsed * 100, 2)}
                    for name, process in processes.items()}
                await page.screenshot(path=ARTIFACTS / "discussion.png")

                # Actual browser typing and clipboard paste, not app-side injection.
                await display.click("Preview draft", last=True)
                await page.keyboard.type("Browser draft")
                await page.evaluate("navigator.clipboard.writeText('\\nSecond line')")
                paste_key = "Meta+v" if sys.platform == "darwin" else "Control+v"
                await page.keyboard.press(paste_key)
                await display.contains("Second line")
                await page.keyboard.press("Enter")
                await display.contains("Preview only")
                await display.contains("Browser draft")
                await display.click("Check keyboard")
                await display.contains("No test process")
                await display.click("Plan the search")
                await display.contains("Browser draft")
                await display.contains("Second line")
                assert display.text.count("Running") >= 2

                # Text selection uses the app's OSC52 -> browser clipboard route.
                x, y = await display.point("Browser draft", last=True)
                box = await page.locator(".xterm-screen").bounding_box()
                width = box["width"] / display.screen.columns
                await page.mouse.move(x, y)
                await page.mouse.down()
                await page.mouse.move(x + len("Browser draft") * width, y, steps=14)
                await page.mouse.up()
                await until(lambda: "Copied" in display.text, "copy feedback")
                assert "Browser draft" in await page.evaluate("navigator.clipboard.readText()")

                await display.click("Activity")
                await display.contains("grep")
                await display.click("grep")
                await display.contains("src/search.py:12")
                await display.click("Objective plan · updated")
                await display.contains("Normalize input")
                await page.screenshot(path=ARTIFACTS / "drawers.png")
                await display.click("Improve search")
                await display.contains("Open Implement")
                await display.click_tab("Implement")
                await display.contains("Bound search results")
                await display.click("1. Bound search results")
                await display.contains("Normalize surrounding whitespace")
                await display.click("Next diff")
                await display.contains("Respect the requested limit")
                await page.screenshot(path=ARTIFACTS / "implementation.png")
                await display.click_tab("Discussion")
                await display.contains("first step is ready")
                await display.click_tab("Implement")
                await display.contains("Respect the requested limit")
                assert children(server)[0].pid == app.pid, "Session switching launched another process"

                report["scenario_ms"] = {}
                started = time.monotonic()
                await display.click("Slop · Long")
                await display.contains("Round 01")
                report["scenario_ms"]["long_slop_open"] = round((time.monotonic() - started) * 1000)
                await display.click("Let's make the long", last=True)
                started = time.monotonic()
                await page.keyboard.type("Browser typing check ")
                await display.contains("Browser typing check")
                report["scenario_ms"]["long_slop_typing"] = round((time.monotonic() - started) * 1000)
                await page.mouse.move(1000, 350)
                previous = display.text
                started = time.monotonic()
                await page.mouse.wheel(0, 1200)
                await until(lambda: display.text != previous, "long conversation scrolls")
                report["scenario_ms"]["long_slop_scroll_frame"] = round((time.monotonic() - started) * 1000)
                await page.screenshot(path=ARTIFACTS / "long-slop.png")
                await page.set_viewport_size({"width": 1100, "height": 720})
                await until(lambda: display.screen.columns < 150 and "Slop · Long conversation" in display.screen.display[-1],
                            "long conversation resize is rendered")
                await display.contains("Browser typing check")
                await page.set_viewport_size({"width": 1440, "height": 900})
                await until(lambda: display.screen.columns == 180 and "Slop · Long conversation" in display.screen.display[-1],
                            "wide conversation layout is rendered")
                for title, expected, screenshot in (
                    ("Sane · Plan draft", "Discuss it here", "planning"),
                    ("Sane · Validation", "Validating the step", "validation"),
                    ("Sane · Human review", "Accept step corrections?", "review"),
                    ("Sane · Corrections", "return results[:max(0, limit)]", "corrections"),
                    ("Sane · Interrupted", "Sample interruption", "interrupted"),
                    ("Sane · Completed", "Search behavior", "completed"),
                ):
                    started = time.monotonic()
                    await display.click(title)
                    await until(lambda: title in display.screen.display[-1], f"selected session {title!r}")
                    await display.contains(expected)
                    report["scenario_ms"][screenshot] = round((time.monotonic() - started) * 1000)
                    await page.screenshot(path=ARTIFACTS / f"{screenshot}.png")
                assert len(children(server)) == 1 and children(server)[0].pid == app.pid

                previous_pid = app.pid
                await browser_features(page, display, origin, ARTIFACTS)
                await until(lambda: not alive(previous_pid), "reload stops previous preview child")
                await until(lambda: len(children(server)) == 1, "one reloaded preview child")
                app = children(server)[0]
                known_children.add(app.pid)
                report["browser_features"] = "drop/pick/remove, local isolation, deep links, history, reload, notification API checks"

                await page.set_viewport_size({"width": 1100, "height": 720})
                await until(lambda: display.screen.columns < 150, "browser resize reaches app")
                await display.contains("Search behavior")
                await display.click("New session")
                await display.contains("New session 1")
                assert "Browser draft" not in display.text
                await page.screenshot(path=ARTIFACTS / "resized.png")

                await page.keyboard.press("Control+q")
                await page.get_by_text("Preview ended", exact=True).wait_for()
                await until(lambda: not alive(app.pid), "app exits after Quit")
                await page.set_viewport_size({"width": 1200, "height": 760})
                await page.get_by_role("button", name="Restart preview").click()
                await display.contains("New session 1")
                await display.contains("Preview draft")
                await until(lambda: len(children(server)) == 1, "fresh restarted app")
                restarted = children(server)[0].pid
                known_children.add(restarted)
                assert restarted != app.pid and "Browser draft" not in display.text
                await page.close()
                await until(lambda: not alive(restarted), "browser close stops preview child")
                page = await context.new_page()
                closing_display = Display(page)
                await page.goto(origin)
                await closing_display.contains("Objective plan · updated")
                await until(lambda: len(children(server)) == 1, "final app started")
                final_pid = children(server)[0].pid
                known_children.add(final_pid)
                server.terminate()
                await until(lambda: server.poll() is not None, "server shutdown", timeout=10)
                await until(lambda: not alive(final_pid), "server shutdown stops child")
                await page.get_by_text("Preview ended", exact=True).wait_for()
                report["websockets"] = display.urls + closing_display.urls
                report["requests"] = sorted(set(requests))
                assert all(urlsplit(url).hostname == "127.0.0.1" or url.startswith(f"blob:{origin}/")
                           for url in requests + report["websockets"])
                assert not errors, errors
                assert not console_errors, console_errors
                report.update(passed=True, browser_errors=errors, console_errors=console_errors,
                              cleanup="quit, restart, browser close, and server SIGTERM verified")
                await browser.close()
        except BaseException:
            if page:
                (ARTIFACTS / "failed-screen.txt").write_text(display.text)
            raise
        finally:
            if server.poll() is None:
                server.terminate()
                try:
                    server.wait(timeout=10)
                except subprocess.TimeoutExpired:
                    server.kill()
                    server.wait(timeout=5)
            for pid in known_children:
                if alive(pid):
                    psutil.Process(pid).kill()
            (ARTIFACTS / "report.json").write_text(json.dumps(report, indent=2) + "\n")
    print(json.dumps(report, indent=2))


if __name__ == "__main__":
    asyncio.run(asyncio.wait_for(smoke(), timeout=180))
