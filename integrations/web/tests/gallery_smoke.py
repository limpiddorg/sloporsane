"""Short native-gallery smoke using the preview's installed Playwright Chromium.

The production build is served locally; no terminal frames, DOM simulation or
backend protocol are involved. Artifacts stay in build-ai/web-gallery-smoke.
"""

import asyncio
import json
import os
from pathlib import Path
import re
import socket
import subprocess
import sys

from playwright.async_api import async_playwright, expect
from test_design_tokens import contrast

ROOT = Path(__file__).resolve().parents[3]
ARTIFACTS = ROOT / "build-ai/web-gallery-smoke"


def hex_color(rgb):
    return "#" + "".join(f"{int(value):02x}" for value in re.findall(r"\d+", rgb)[:3])


async def smoke():
    ARTIFACTS.mkdir(parents=True, exist_ok=True)
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        port = sock.getsockname()[1]
    origin = f"http://127.0.0.1:{port}"
    requests, errors, websockets = [], [], []
    report = {}
    with (ARTIFACTS / "server.log").open("w") as log:
        server = subprocess.Popen([sys.executable, "-m", "http.server", str(port), "--bind", "127.0.0.1",
                                   "--directory", str(ROOT / "build-ai/web-dist")],
                                  cwd=ROOT, stdout=log, stderr=subprocess.STDOUT)
        try:
            async with async_playwright() as pw:
                browser = await pw.chromium.launch(headless=True)
                report["browser"] = browser.version
                page = await browser.new_page(viewport={"width": 1440, "height": 900})
                page.on("request", lambda request: requests.append(request.url))
                page.on("pageerror", lambda error: errors.append(str(error)))
                page.on("console", lambda message: errors.append(message.text) if message.type == "error" else None)
                page.on("websocket", lambda ws: websockets.append(ws.url))
                for _ in range(100):
                    try:
                        if (await page.request.get(origin, timeout=500)).ok:
                            break
                    except Exception:
                        pass
                    assert server.poll() is None, "Static server exited"
                    await asyncio.sleep(.05)
                else:
                    raise AssertionError("Static server did not start")
                await page.goto(origin)
                await expect(page.get_by_role("heading", name="SOS · Component workbench")).to_be_visible()
                await expect(page.get_by_role("button", name="Unavailable action", exact=True)).to_be_disabled()
                await expect(page.get_by_role("button", name="Loading sample…", exact=True)).to_have_attribute("aria-busy", "true")
                await expect(page.get_by_role("button", name="Loading sample…", exact=True)).to_be_disabled()
                await page.locator("#primary-control").focus()
                await page.keyboard.press("Tab")
                toggle = page.locator("#toggle-control")
                await expect(toggle).to_be_focused()
                focus = await toggle.evaluate("el => ({visible: el.matches(':focus-visible'), width: getComputedStyle(el).outlineWidth, color: getComputedStyle(el).outlineColor})")
                assert focus["visible"] and focus["width"] == "2px", focus
                await page.keyboard.press("Space")
                await expect(toggle).to_have_attribute("aria-pressed", "true")
                report["focus"] = focus
                await page.get_by_role("button", name="Improve search results", exact=False).click()
                await expect(page.get_by_role("button", name="Improve search results", exact=False)).to_have_attribute("aria-current", "true")

                draft = page.get_by_label("Discussion draft", exact=True)
                await draft.fill("Native draft")
                await draft.press("Enter")
                await draft.press_sequentially("Second line")
                activity = page.locator('#activity-toggle')
                await expect(page.locator("#activity-content pre")).to_have_count(0)
                await activity.click()
                await expect(draft).to_be_focused()
                await expect(activity).to_have_attribute("aria-expanded", "true")
                await expect(page.locator("#activity-content pre")).to_be_visible()
                await activity.focus()
                await page.keyboard.press("Enter")
                await expect(activity).to_have_attribute("aria-expanded", "false")
                await expect(page.locator("#activity-content pre")).to_have_count(0)
                await page.locator("#draft-heading").locator("..").locator("..").get_by_role("button", name="Send", exact=True).click()
                await expect(draft).to_have_value("Native draft\nSecond line")
                await expect(draft).to_have_attribute("aria-invalid", "true")
                await expect(page.get_by_role("alert").filter(has_text="message not sent")).to_be_visible()
                await page.get_by_role("button", name="Clear feedback").click()
                await expect(draft).to_have_attribute("aria-invalid", "false")
                await expect(page.get_by_label("Historical draft", exact=True)).to_be_disabled()
                await expect(page.get_by_label("Next draft", exact=True)).to_be_editable()
                await page.get_by_role("button", name="Unavailable detail sample", exact=True).click()
                await expect(page.locator("#failed-details-content").get_by_role("alert")).to_be_visible()

                heading = page.locator(".sessions-heading")
                colors = await heading.evaluate("el => ({text: getComputedStyle(el).color, background: getComputedStyle(el).backgroundColor})")
                ratio = contrast(hex_color(colors["text"]), hex_color(colors["background"]))
                assert ratio >= 4.5, colors
                report["sessions_heading"] = {**colors, "contrast": round(ratio, 2)}
                assert await page.locator(".spinner").first.evaluate("el => getComputedStyle(el).animationName") == "spin"
                await page.emulate_media(reduced_motion="reduce")
                assert await page.locator(".spinner").evaluate_all("els => els.every(el => getComputedStyle(el).animationName === 'none')")
                report["reduced_motion"] = "All spinners static; loading labels retained"

                report["viewports"] = []
                for width, height in ((1440, 900), (1100, 720)):
                    await page.set_viewport_size({"width": width, "height": height})
                    await page.evaluate("window.scrollTo(0, 0)")
                    layout = await page.evaluate("""() => ({
                        overflow: document.documentElement.scrollWidth > innerWidth,
                        clipped: [...document.querySelectorAll('button, textarea')].filter(el => {
                            const r = el.getBoundingClientRect();
                            return r.width > 0 && (r.x < 0 || r.right > innerWidth + 1 ||
                                (!el.classList.contains('session-row') && el.scrollWidth > el.clientWidth + 1));
                        }).map(el => el.textContent),
                        effects: [...document.querySelectorAll('*')].some(el => {
                            const s = getComputedStyle(el);
                            return s.boxShadow !== 'none' || s.backgroundImage.includes('gradient');
                        }),
                        rowGaps: [...document.querySelectorAll('.session-row')].slice(1).map(el =>
                            el.getBoundingClientRect().top - el.previousElementSibling.getBoundingClientRect().bottom),
                        columns: getComputedStyle(document.querySelector('.pane-group.split')).gridTemplateColumns,
                    })""")
                    assert all(abs(gap) <= 1 for gap in layout["rowGaps"]), layout
                    assert not layout["overflow"] and not layout["clipped"] and not layout["effects"], layout
                    report["viewports"].append({"width": width, "height": height, **layout})
                    await page.screenshot(path=ARTIFACTS / f"gallery-{width}.png", full_page=True)
                examples = page.locator('#conversation-examples')
                await examples.get_by_role('button', name='Activity', exact=True).click()
                await expect(examples.get_by_role('button', name='grep · def search · Complete', exact=False)).to_be_visible()
                await examples.get_by_role('button', name='Review a refused action', exact=True).click()
                await examples.get_by_role('button', name='Activity', exact=True).click()
                await expect(examples.get_by_role('heading', name='Refused tools', exact=True)).to_be_visible()
                await examples.get_by_role('button', name='Sane · Plan draft', exact=True).click()
                await expect(examples.locator('.planning-pane')).to_be_visible()
                await expect(examples.get_by_label('Fixture discussion draft', exact=True)).to_be_editable()
                implementations = page.locator('#implementation-examples')
                await implementations.get_by_role('button', name='Correction version 2', exact=True).click()
                await expect(implementations.get_by_role('region', name='Historical code')).to_contain_text('max(0, limit)')
                await expect(implementations.locator('.code-row.added .diff-sign').first).to_have_text('+')
                await implementations.get_by_role('button', name='Review proposal', exact=True).click()
                await expect(implementations.get_by_label('Review draft', exact=True)).to_be_editable()
                await expect(implementations.get_by_role('heading', name='Accept step corrections?', exact=True)).to_be_visible()
                await implementations.get_by_role('button', name='Technical validation', exact=True).click()
                await expect(implementations.get_by_text('Validating · synthetic', exact=True)).to_be_visible()
                assert not errors, errors
                assert not websockets, websockets
                assert requests and all(url.startswith(origin + "/") for url in requests), requests
                report["requests"] = requests
                report["errors"] = errors
                report["result"] = "passed"
                await browser.close()
        finally:
            if errors:
                print("Gallery browser errors:", errors)
            server.terminate()
            server.wait(timeout=5)
    (ARTIFACTS / "report.json").write_text(json.dumps(report, indent=2) + "\n")
    print(json.dumps(report, indent=2))


if __name__ == "__main__":
    os.environ.setdefault("PLAYWRIGHT_BROWSERS_PATH", str(ROOT / "build-ai/playwright"))
    asyncio.run(smoke())
