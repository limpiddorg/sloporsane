"""Bounded real-Chromium smoke test; artifacts stay under build-ai/web-smoke.

Run with the web environment and PLAYWRIGHT_BROWSERS_PATH documented in README.
The browser runs the unmodified bundled renderer. pyte observes its real received
terminal frames for text assertions and mouse coordinates, not as a browser substitute.
"""

import asyncio
from contextlib import suppress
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


async def native_smoke():
    from playwright.async_api import expect
    from browser_features import native_browser_features
    from browser_implementation import native_implementation_features

    artifacts = ROOT / "build-ai/native-discussion-smoke"
    artifacts.mkdir(parents=True, exist_ok=True)
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        port = sock.getsockname()[1]
    origin = f"http://127.0.0.1:{port}"
    report, errors, requests, sent, sockets = {}, [], [], [], []
    held, received_frames = [], []
    delay_session = None
    syntax_gate = {'hold': False, 'messages': [], 'arrived': asyncio.Event()}
    with (artifacts / "server.log").open("w") as log:
        server = subprocess.Popen([sys.executable, "-m", "sos_web", "--port", str(port)], cwd=ROOT,
            env=dict(os.environ, PYTHONDONTWRITEBYTECODE="1"), stdout=log, stderr=subprocess.STDOUT)
        page = None
        try:
            async with async_playwright() as pw:
                browser = await pw.chromium.launch(headless=True)
                report["browser"] = browser.version
                context = await browser.new_context(viewport={"width": 1440, "height": 900}, permissions=["clipboard-read", "clipboard-write"])
                for _ in range(100):
                    try:
                        if (await context.request.get(origin + "/native/", timeout=500)).ok:
                            break
                    except Exception:
                        pass
                    assert server.poll() is None, "Native server exited"
                    await asyncio.sleep(.05)
                else:
                    raise AssertionError("Native server did not start")
                page = await context.new_page()
                page.on("pageerror", lambda error: errors.append(str(error)))
                page.on("console", lambda message: errors.append(message.text) if message.type == "error" else None)
                page.on("request", lambda request: requests.append(request.url))
                page.on("websocket", lambda ws: ws.on("framereceived", lambda payload: received_frames.append(payload)))

                # Delay a real server reply, not a fabricated controller or DOM simulation.
                async def route_socket(route):
                    upstream = route.connect_to_server()
                    sockets.append(route)
                    def received(payload):
                        envelope = json.loads(payload)
                        if envelope.get('type') == 'syntax' and syntax_gate['hold']:
                            syntax_gate['messages'].append((route, payload))
                            syntax_gate['arrived'].set()
                        elif envelope.get("id") is not None and envelope.get("type") == "state" and envelope["state"]["session"]["id"] == delay_session:
                            held.append((route, payload))
                        else:
                            route.send(payload)
                    upstream.on_message(received)
                    def sending(payload):
                        sent.append(json.loads(payload))
                        upstream.send(payload)
                    route.on_message(sending)
                await page.route_web_socket("**/native/ws", route_socket)
                started = time.monotonic()
                await page.goto(origin + "/native/")
                await expect(page.get_by_role("button", name="Objective plan · updated", exact=False)).to_be_visible()
                report["usable_ms"] = round((time.monotonic() - started) * 1000)
                assert not children(server), "Native route launched a child process"
                assert not any(item["type"] == "detail" for item in sent)
                rows = page.get_by_role("navigation", name="Session list", exact=True)
                await expect(rows.get_by_role("button")).to_have_count(12)
                await expect(page.locator(".planning-pane")).to_have_count(0)

                draft = page.get_by_label("Discussion draft", exact=True)
                await draft.fill("Browser draft")
                await draft.press("End")
                await draft.press("Enter")
                await draft.press_sequentially("Second line")
                await page.evaluate("navigator.clipboard.writeText(' + pasted')")
                modifier = "Meta" if sys.platform == "darwin" else "Control"
                await page.keyboard.press(modifier + "+v")
                await expect(draft).to_have_value("Browser draft\nSecond line + pasted")
                await page.get_by_role("button", name="Send", exact=True).click()
                await expect(page.locator("#browser-status")).to_contain_text("Preview only")
                await expect(draft).to_have_value("Browser draft\nSecond line + pasted")
                await draft.focus()
                await page.keyboard.press(modifier + "+a")
                await page.keyboard.press(modifier + "+c")
                assert "Second line + pasted" in await page.evaluate("navigator.clipboard.readText()")
                activity = page.get_by_role("button", name="Activity", exact=True)
                await activity.click()
                await expect(draft).to_be_focused()
                tool = page.get_by_role("button", name="grep · def search · Complete", exact=False)
                await expect(tool).to_be_visible()
                assert len([item for item in sent if item["type"] == "detail"]) == 1
                await tool.click()
                await expect(draft).to_be_focused()
                await expect(page.locator(".tool-text").last).to_contain_text("src/search.py:12")
                await page.get_by_role('region', name='Conversation history', exact=True).evaluate('el => el.scrollTop = el.scrollHeight')
                await page.get_by_role("button", name="Objective plan · updated", exact=False).click()
                await page.wait_for_function("Math.abs(document.querySelector('.reading-pane').scrollHeight - document.querySelector('.reading-pane').clientHeight - document.querySelector('.reading-pane').scrollTop) < 3")
                await expect(draft).to_be_focused()
                await expect(page.get_by_role("heading", name="Goal", exact=True)).to_be_visible()
                await page.screenshot(path=artifacts / "discussion-drawers.png")
                await rows.get_by_role("button", name="Check keyboard navigation").click()
                await expect(page.locator("#draft-label")).to_contain_text("Check keyboard navigation")
                await rows.get_by_role("button", name="Plan the search experience").click()
                await expect(draft).to_have_value("Browser draft\nSecond line + pasted")
                await expect(tool).to_have_attribute("aria-expanded", "true")
                assert len([item for item in sent if item["type"] == "detail"]) == 1
                await rows.get_by_role("button", name="Plan the search experience").focus()
                await page.keyboard.press("ArrowDown")
                await expect(rows.get_by_role("button", name="Improve search results")).to_be_focused()
                await page.keyboard.press("Enter")
                await expect(page.get_by_role("button", name="Implementation", exact=True)).to_be_visible()
                await expect(draft).to_be_disabled()
                await page.get_by_role("button", name="Implementation", exact=True).click()
                await expect(page.locator(".implementation-workspace")).to_be_visible()

                await rows.get_by_role("button", name="Review a refused action").click()
                await expect(page.locator('#draft-label')).to_contain_text('Review a refused action')
                await page.get_by_role("button", name="Activity", exact=True).click()
                await page.get_by_role("button", name="bash · Confidence 70%", exact=False).click()
                await expect(page.get_by_text("Sample refusal: no command was executed.", exact=True)).to_be_visible()
                await page.get_by_role("button", name="Approve", exact=True).click()
                await expect(page.locator("#browser-status")).to_contain_text("Preview only")
                assert "Needs attention" in await page.title()

                started = time.monotonic()
                await rows.get_by_role("button", name="Slop · Long conversation").click()
                await expect(page.locator(".conversation-message")).to_have_count(80)
                report["long_history_ms"] = round((time.monotonic() - started) * 1000)
                await expect(page.get_by_role("button", name="Activity", exact=True)).to_have_count(40)
                await expect(page.locator(".rich-content table")).to_have_count(40)
                await expect(page.locator(".rich-content pre code")).to_have_count(40)
                pane = page.get_by_role("region", name="Conversation history", exact=True)
                await pane.evaluate("el => el.scrollTop = 0")
                await page.get_by_role('button', name='Activity', exact=True).first.click()
                await expect(page.get_by_role('button', name='read · /preview/integrations/tui/src/sos_tui/app.py · Complete', exact=False).first).to_be_visible()
                assert await pane.evaluate("el => el.scrollTop") < 3
                await pane.evaluate("el => el.scrollTop = 1000")
                await page.wait_for_function("document.querySelector('.reading-pane').scrollTop === 1000")
                await rows.get_by_role("button", name="Check keyboard navigation").click()
                await expect(page.locator("#draft-label")).to_contain_text("Check keyboard navigation")
                await rows.get_by_role("button", name="Slop · Long conversation").click()
                await page.wait_for_function("Math.abs(document.querySelector('.reading-pane').scrollTop - 1000) < 2")
                await page.get_by_role("button", name="Compaction", exact=False).click()
                await expect(page.get_by_role("heading", name="Conversation checkpoint")).to_be_visible()
                before = await pane.evaluate("el => el.scrollTop")
                await draft.focus()
                await page.get_by_role("button", name="Compaction", exact=False).click()
                await expect(draft).to_be_focused()
                assert abs(await pane.evaluate("el => el.scrollTop") - before) < 3
                paragraph = page.locator(".conversation-message .rich-content p").last
                await paragraph.click(click_count=3)
                await page.keyboard.press(modifier + "+c")
                assert "Next, compare" in await page.evaluate("navigator.clipboard.readText()")

                for title in ("Sane · Discussion", "Sane · Plan draft"):
                    await rows.get_by_role("button", name=title).click()
                    await expect(page.locator("#draft-label")).to_contain_text(title)
                    if title == "Sane · Discussion":
                        await expect(page.locator(".planning-pane")).to_have_count(0)
                        await expect(page.get_by_role("button", name="Objective plan", exact=False)).to_have_count(0)
                    else:
                        await expect(page.locator(".planning-pane")).to_be_visible()
                        assert await page.get_by_role('region', name='Implementation plan content').evaluate('el => el.scrollTop') == 0
                        await expect(draft).to_be_editable()
                        await draft.fill("Planning draft stays local")
                        await page.locator(".planning-pane").get_by_role("button", name="Implement", exact=True).click()
                        await expect(draft).to_be_focused()
                        await expect(draft).to_have_value("Planning draft stays local")
                        await expect(page.locator("#browser-status")).to_contain_text("Preview only")
                        await page.get_by_role('region', name='Implementation plan content').evaluate('el => el.scrollTop = 0')
                    for width, height in ((1440, 900), (1100, 720)):
                        await page.set_viewport_size({"width": width, "height": height})
                        layout = await page.evaluate("""() => ({
                            overflow: document.documentElement.scrollWidth > innerWidth,
                            clipped: [...document.querySelectorAll('.control, textarea')].filter(el => {
                                const r = el.getBoundingClientRect(); return r.width && (r.right > innerWidth + 1 || r.x < -1 || el.scrollWidth > el.clientWidth + 1);
                            }).map(el => el.textContent),
                            historyHeight: document.querySelector('.reading-pane').clientHeight
                        })""")
                        assert not layout["overflow"] and not layout["clipped"] and layout["historyHeight"] > 100, layout
                        if title == 'Sane · Plan draft':
                            await page.wait_for_function("document.querySelector('.planning-pane .reading-pane').scrollTop === 0")
                        await page.screenshot(path=artifacts / f"{title.split(' · ')[1].replace(' ', '-')}-{width}.png")
                await page.set_viewport_size({"width": 1440, "height": 900})

                delay_session = "checks"
                await rows.get_by_role("button", name="Check keyboard navigation").click()
                await until(lambda: bool(held), "real delayed state reply")
                await rows.get_by_role("button", name="Review a refused action").click()
                await expect(page.locator("#draft-label")).to_contain_text("Review a refused action")
                for route, payload in held:
                    route.send(payload)
                await until(lambda: all(payload in received_frames for _, payload in held), 'delayed reply delivered to the browser')
                delay_session = None
                await expect(page.locator("#draft-label")).to_contain_text("Review a refused action")
                await native_browser_features(page, origin, artifacts)
                report["browser_features"] = "DOM inputs, limits, isolation, no-upload, history/reload and notification API branches"
                await native_implementation_features(page, artifacts, sent, report, syntax_gate)
                await page.get_by_role("button", name="New session", exact=True).click()
                await expect(page.locator("#draft-label")).to_contain_text("New session 1")
                await draft.fill("Discard on disconnect")
                async with page.expect_file_chooser() as chooser:
                    await page.get_by_role("button", name="Attach files", exact=True).click()
                await (await chooser.value).set_files({"name": "local.png", "mimeType": "image/png", "buffer": b"not a valid image"})
                await expect(page.locator('.attachment')).to_have_count(1)
                await page.evaluate("() => { window.revoked = 0; const revoke = URL.revokeObjectURL.bind(URL); URL.revokeObjectURL = url => { window.revoked++; revoke(url); }; }")
                connections = len(sockets)
                await page.get_by_role("button", name="Disconnect preview", exact=True).click()
                await expect(page.get_by_role("button", name="Restart preview", exact=True)).to_be_visible()
                await expect(page.locator(".attachment")).to_have_count(0)
                assert await page.evaluate("revoked") == 1
                assert len(sockets) == connections
                await page.get_by_role("button", name="Restart preview", exact=True).click()
                await expect(page.locator("#draft-label")).to_contain_text("New session 1")
                await expect(draft).to_have_value("")
                assert len(sockets) == connections + 1
                unavailable = await context.new_page()
                await unavailable.add_init_script("delete window.Notification")
                await unavailable.goto(origin + "/native/")
                await expect(unavailable.get_by_role("button", name="Notifications unavailable", exact=True)).to_be_disabled()
                await unavailable.close()
                assert not children(server)
                assert 'terminal' in await (await context.request.get(origin)).text()
                assert all(url.startswith(origin + "/") or url.startswith(f"blob:{origin}/") for url in requests), requests
                assert not errors, errors
                server.terminate()
                await until(lambda: server.poll() is not None, "native server shutdown")
                await expect(page.get_by_role("button", name="Restart preview", exact=True)).to_be_visible()
                report.update(result="passed", errors=errors, requests=sorted(set(requests)), native_child_processes=0,
                              notifications="Permission/API branches tested; OS delivery unverified")
                await browser.close()
        except BaseException:
            print("Native browser errors:", errors)
            with suppress(Exception):
                if page:
                    await page.screenshot(path=artifacts / "failure.png")
                    (artifacts / "failure.html").write_text(await page.content())
            raise
        finally:
            if server.poll() is None:
                server.terminate()
                server.wait(timeout=10)
            (artifacts / "report.json").write_text(json.dumps(report, indent=2) + "\n")
    print(json.dumps(report, indent=2))


if __name__ == "__main__":
    os.environ.setdefault("PLAYWRIGHT_BROWSERS_PATH", str(ROOT / "build-ai/playwright"))
    asyncio.run(asyncio.wait_for(native_smoke() if "--native" in sys.argv else smoke(), timeout=180))
