"""Browser-native feature checks, called by the real-renderer smoke test."""

from playwright.async_api import expect


async def browser_features(page, display, origin, artifacts):
    sent = []
    # The existing socket predates this helper; record outgoing frames through CDP.
    cdp = await page.context.new_cdp_session(page)
    await cdp.send("Network.enable")
    cdp.on("Network.webSocketFrameSent", lambda event: sent.append(event["response"]["payloadData"]))

    await display.click("Plan the search")
    await page.wait_for_url("**#session=overview&tab=discussion")
    await expect(page.locator("#attach-files")).to_be_enabled()
    await page.evaluate("""() => {
        const transfer = new DataTransfer();
        transfer.items.add(new File(['PRIVATE_FILE_CONTENT_SENTINEL'], 'notes.txt', {type:'text/plain'}));
        const bytes = Uint8Array.from(atob('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aP9sAAAAASUVORK5CYII='), c => c.charCodeAt(0));
        transfer.items.add(new File([bytes], 'sample.png', {type:'image/png'}));
        transfer.items.add(new File(['<svg onload="alert(1)"/>'], '<unsafe>.svg', {type:'image/svg+xml'}));
        document.querySelector('#terminal').dispatchEvent(new DragEvent('drop', {bubbles:true, cancelable:true, dataTransfer:transfer}));
    }""")
    await expect(page.locator(".attachment")).to_have_count(3)
    await expect(page.locator(".attachment img")).to_have_count(1)
    await page.wait_for_function("document.querySelector('.attachment img')?.naturalWidth > 0")
    assert not await page.locator("#attachments svg").count()
    await page.evaluate("""() => {
        const transfer = new DataTransfer();
        transfer.items.add(new File([new Uint8Array(11 * 1024 * 1024)], 'too-large.bin'));
        document.body.dispatchEvent(new DragEvent('drop', {bubbles:true, cancelable:true, dataTransfer:transfer}));
    }""")
    await expect(page.locator("#browser-status")).to_contain_text("Not added: too-large.bin")
    await expect(page.locator(".attachment")).to_have_count(3)
    await page.get_by_role("button", name="Remove <unsafe>.svg", exact=True).click()
    async with page.expect_file_chooser() as chooser:
        await page.get_by_role("button", name="Attach files", exact=True).click()
    await (await chooser.value).set_files({"name": "picked.txt", "mimeType": "text/plain", "buffer": b"PICKER_CONTENT_SENTINEL"})
    await expect(page.locator(".attachment")).to_have_count(3)
    await page.get_by_role("button", name="Remove picked.txt", exact=True).click()
    await page.screenshot(path=artifacts / "attachments.png")

    await display.click("Check keyboard")
    await page.wait_for_url("**#session=checks&tab=discussion")
    await expect(page.locator(".attachment")).to_have_count(0)
    await page.go_back()
    await page.wait_for_url("**#session=overview&tab=discussion")
    await expect(page.locator(".attachment")).to_have_count(2)
    await page.go_forward()
    await expect(page.locator("#draft-label")).to_contain_text("Check keyboard navigation")
    await expect(page.locator(".attachment")).to_have_count(0)

    await display.click("Sane · Human review")
    await expect(page.locator("#draft-label")).to_contain_text("Review draft")
    async with page.expect_file_chooser() as chooser:
        await page.get_by_role("button", name="Attach files", exact=True).click()
    await (await chooser.value).set_files({"name": "review.txt", "mimeType": "text/plain", "buffer": b"Review sample"})
    await display.click_tab("Discussion")
    await expect(page.locator("#draft-label")).to_contain_text("Discussion draft")
    await display.contains("This snapshot shows")
    await expect(page.locator(".attachment")).to_have_count(0)
    await display.click_tab("Implement")
    await expect(page.locator("#draft-label")).to_contain_text("Review draft")
    await expect(page.locator(".attachment")).to_have_count(1)
    await display.contains("Normalize surrounding whitespace")
    await display.click("Sane · Corrections")
    await display.contains("return results[:max(0, limit)]")
    await page.wait_for_url("**diff=2*")
    link = page.url
    assert "version=2" in link and "substep=1" in link
    await expect(page.locator("#attach-files")).to_be_disabled()
    assert "Needs attention" in await page.title()
    assert not any("PRIVATE_FILE_CONTENT_SENTINEL" in frame or "PICKER_CONTENT_SENTINEL" in frame for frame in sent)

    # Reload restores a historical view, not files or draft contents.
    await page.reload()
    await display.contains("return results[:max(0, limit)]")
    await expect(page).to_have_url(link)
    await expect(page.locator(".attachment")).to_have_count(0)
    await page.evaluate("location.hash = 'session=overview&tab=discussion'")
    await expect(page.locator("#draft-label")).to_contain_text("Plan the search experience")
    await expect(page.locator(".attachment")).to_have_count(0)
    await display.contains("Preview draft")
    assert "Browser draft" not in display.text
    await page.go_back()
    await display.contains("Clamp negative limits")
    await page.evaluate("location.hash = 'session=sane-corrections&tab=implement&version=1&step=1&substep=1&diff=2'")
    await display.contains("Respect the requested limit")
    await page.go_back()
    await display.contains("Clamp negative limits")
    await page.evaluate("location.hash = 'session=does-not-exist'")
    await expect(page.locator("#browser-status")).to_contain_text("unavailable")
    assert "session=sane-corrections" in page.url

    # macOS headless Chromium reports Notification.permission=denied even when
    # Playwright grants notifications and permissions.query reports granted.
    # Use an explicit double for permission branches, not as proof of OS delivery.
    await page.evaluate("""() => {
        window.notificationCalls = [];
        window.permissionRequests = 0;
        window.Notification = class {
            static permission = 'default';
            static async requestPermission() { window.permissionRequests++; return this.permission = 'granted'; }
            constructor(title, options) { window.notificationCalls.push({title, ...options}); }
            close() {}
        };
    }""")
    assert await page.evaluate("permissionRequests") == 0
    await page.get_by_role("button", name="Enable notifications", exact=True).click()
    assert await page.evaluate("permissionRequests") == 1
    assert await page.evaluate("notificationCalls.length") == 0
    await page.get_by_role("button", name="Test notification", exact=True).click()
    calls = await page.evaluate("notificationCalls")
    assert len(calls) == 1 and calls[0]["title"] == "SOS preview · test"
    assert "not a task result" in calls[0]["body"]
    await page.get_by_role("button", name="Notifications: on", exact=True).click()
    await expect(page.locator("#test-notification")).to_be_disabled()
    await page.evaluate("Notification.permission = 'denied'")
    await page.get_by_role("button", name="Enable notifications", exact=True).click()
    await expect(page.locator("#browser-status")).to_contain_text("blocked")
    assert await page.evaluate("permissionRequests") == 1
    await expect(page.locator("#test-notification")).to_be_disabled()
    await page.screenshot(path=artifacts / "browser-controls.png")
    await page.evaluate("location.hash = 'session=sane-completed&tab=implement&panel=conclusion'")
    await display.contains("Search behavior")
    await cdp.detach()


async def native_browser_features(page, origin, artifacts):
    """The same browser-local contract, exercised through native controls."""
    sent = []
    cdp = await page.context.new_cdp_session(page)
    await cdp.send("Network.enable")
    cdp.on("Network.webSocketFrameSent", lambda event: sent.append(event["response"]["payloadData"]))

    async def select(title):
        await page.get_by_role("navigation", name="Session list", exact=True).get_by_role("button", name=title).click()
        await expect(page.locator("#draft-label")).to_contain_text(title)

    async def drop_files(specs):
        await page.evaluate("""specs => {
            const transfer = new DataTransfer();
            for (const spec of specs) transfer.items.add(new File([spec.size ? new Uint8Array(spec.size) : spec.text || 'sample'], spec.name, {type: spec.type || 'text/plain'}));
            document.body.dispatchEvent(new DragEvent('drop', {bubbles:true, cancelable:true, dataTransfer:transfer}));
        }""", specs)

    await select("Plan the search experience")
    await page.get_by_label("Discussion draft", exact=True).fill("PRIVATE_DRAFT_SENTINEL")
    await page.evaluate("""() => {
        window.revokedUrls = [];
        const revoke = URL.revokeObjectURL.bind(URL);
        URL.revokeObjectURL = url => { window.revokedUrls.push(url); revoke(url); };
        const transfer = new DataTransfer();
        transfer.items.add(new File(['PRIVATE_FILE_CONTENT_SENTINEL'], 'notes.txt', {type:'text/plain'}));
        const bytes = Uint8Array.from(atob('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aP9sAAAAASUVORK5CYII='), c => c.charCodeAt(0));
        transfer.items.add(new File([bytes], 'sample.png', {type:'image/png'}));
        transfer.items.add(new File(['<svg onload="alert(1)"/>'], '<unsafe>.svg', {type:'image/svg+xml'}));
        transfer.items.add(new File(['<script>alert(1)</script>'], '<unsafe>.html', {type:'text/html'}));
        document.body.dispatchEvent(new DragEvent('drop', {bubbles:true, cancelable:true, dataTransfer:transfer}));
    }""")
    await expect(page.locator(".attachment")).to_have_count(4)
    await expect(page.locator(".attachment img")).to_have_count(1)
    await page.wait_for_function("document.querySelector('.attachment img')?.naturalWidth > 0")
    assert not await page.locator("#attachments svg, #attachments script, #attachments iframe").count()
    await drop_files([{"name": "too-large.bin", "size": 11 * 1024**2}])
    await expect(page.locator("#browser-status")).to_contain_text("Not added: too-large.bin")
    await expect(page.locator(".attachment")).to_have_count(4)
    await page.get_by_role("button", name="Remove <unsafe>.svg", exact=True).click()
    await page.get_by_role("button", name="Remove <unsafe>.html", exact=True).click()
    async with page.expect_file_chooser() as chooser:
        await page.get_by_role("button", name="Attach files", exact=True).click()
    await (await chooser.value).set_files({"name": "picked.txt", "mimeType": "text/plain", "buffer": b"PICKER_CONTENT_SENTINEL"})
    await expect(page.locator(".attachment")).to_have_count(3)
    await page.get_by_role("button", name="Remove picked.txt", exact=True).click()
    await page.screenshot(path=artifacts / "attachments.png")
    await page.get_by_role("button", name="Send", exact=True).click()
    await expect(page.get_by_label("Discussion draft", exact=True)).to_have_value("PRIVATE_DRAFT_SENTINEL")
    await expect(page.locator(".attachment")).to_have_count(2)

    await select("Check keyboard navigation")
    await expect(page.locator(".attachment")).to_have_count(0)
    await page.go_back()
    await expect(page.locator("#draft-label")).to_contain_text("Plan the search experience")
    await expect(page.locator(".attachment")).to_have_count(2)
    await expect(page.get_by_label("Discussion draft", exact=True)).to_have_value("PRIVATE_DRAFT_SENTINEL")
    await page.go_forward()
    await expect(page.locator("#draft-label")).to_contain_text("Check keyboard navigation")
    await expect(page.locator(".attachment")).to_have_count(0)

    # Planning shares its Discussion draft, not another session's files.
    await select("Sane · Plan draft")
    await drop_files([{"name": "plan.txt"}])
    await page.get_by_role("navigation", name="Workspace tabs").get_by_role("button", name="Discussion", exact=True).click()
    await expect(page.locator(".attachment")).to_have_count(1)
    await page.get_by_role("navigation", name="Workspace tabs").get_by_role("button", name="Implement", exact=True).click()
    await expect(page.locator(".attachment")).to_have_count(1)
    await page.get_by_role("button", name="Remove plan.txt", exact=True).click()

    # Remove revokes the raster URL; disconnect clears URLs from every draft.
    await select("Plan the search experience")
    await page.get_by_role("button", name="Remove sample.png", exact=True).click()
    assert await page.evaluate("revokedUrls.length") == 1
    await page.get_by_role("button", name="Remove notes.txt", exact=True).click()
    await drop_files([{"name": f"count-{index}.txt"} for index in range(11)])
    await expect(page.locator(".attachment")).to_have_count(10)
    await expect(page.locator("#browser-status")).to_contain_text("Not added: count-10.txt")
    for index in range(10):
        await page.get_by_role("button", name=f"Remove count-{index}.txt", exact=True).click()
    await drop_files([{"name": "ten-a.bin", "size": 10 * 1024**2}, {"name": "ten-b.bin", "size": 10 * 1024**2}])
    await expect(page.locator(".attachment")).to_have_count(2)
    await select("Check keyboard navigation")
    await drop_files([{"name": "five.bin", "size": 5 * 1024**2}, {"name": "over-page.txt"}])
    await expect(page.locator(".attachment")).to_have_count(1)
    await expect(page.locator("#browser-status")).to_contain_text("Not added: over-page.txt")
    await page.evaluate("""() => {
        const transfer = new DataTransfer(); transfer.items.add(new File(['x'], 'folder'));
        const getEntry = DataTransferItem.prototype.webkitGetAsEntry;
        DataTransferItem.prototype.webkitGetAsEntry = () => ({isDirectory:true});
        document.body.dispatchEvent(new DragEvent('drop', {bubbles:true, cancelable:true, dataTransfer:transfer}));
        DataTransferItem.prototype.webkitGetAsEntry = getEntry;
    }""")
    await expect(page.locator("#browser-status")).to_contain_text("Drop files, not folders")
    assert not any(sentinel in frame for frame in sent for sentinel in ("PRIVATE_FILE_CONTENT_SENTINEL", "PICKER_CONTENT_SENTINEL", "PRIVATE_DRAFT_SENTINEL", "ten-a.bin"))
    assert await page.evaluate("localStorage.length + sessionStorage.length") == 0

    link = page.url
    await page.reload()
    await expect(page).to_have_url(link)
    await expect(page.locator("#draft-label")).to_contain_text("Check keyboard navigation")
    await expect(page.locator(".attachment")).to_have_count(0)
    await select("Plan the search experience")
    await expect(page.get_by_label("Discussion draft", exact=True)).not_to_have_value("PRIVATE_DRAFT_SENTINEL")
    await page.evaluate("location.hash = 'session=does-not-exist'")
    await expect(page.locator("#browser-status")).to_contain_text("unavailable")
    await page.wait_for_url("**#session=overview&tab=discussion")
    # Reload restores the immutable historical view, never a review draft or files.
    deep = "#session=sane-corrections&tab=implement&version=1&step=1&substep=1&diff=2&panel=step"
    await page.evaluate("hash => location.hash = hash", deep)
    await expect(page.locator(".inspection-header")).to_contain_text("Version 1")
    await expect(page.get_by_role('region', name='Historical code')).to_contain_text('return results[:limit]')
    assert "Needs attention" in await page.title()
    await expect(page.locator("#attach-files")).to_be_disabled()
    await page.reload()
    await expect(page.locator(".inspection-header")).to_contain_text("Version 1")
    assert "version=1" in page.url and "diff=2" in page.url

    # Test the API branches, not OS delivery, which remains unverified headlessly.
    await page.evaluate("""() => {
        window.notificationCalls = []; window.permissionRequests = 0;
        window.Notification = class {
            static permission = 'default';
            static async requestPermission() { window.permissionRequests++; return this.permission = 'granted'; }
            constructor(title, options) { window.notificationCalls.push({title, ...options}); }
            close() {}
        };
    }""")
    assert await page.evaluate("permissionRequests") == 0
    await page.get_by_role("button", name="Enable notifications", exact=True).click()
    assert await page.evaluate("permissionRequests") == 1
    assert await page.evaluate("notificationCalls.length") == 0
    await page.get_by_role("button", name="Test notification", exact=True).click()
    calls = await page.evaluate("notificationCalls")
    assert len(calls) == 1 and calls[0]["title"] == "SOS preview · test"
    assert "not a task result" in calls[0]["body"]
    await select("Sane · Plan draft")
    assert await page.evaluate("notificationCalls.length") == 1
    await page.get_by_role("button", name="Notifications: on", exact=True).click()
    await expect(page.locator("#test-notification")).to_be_disabled()
    await page.evaluate("Notification.permission = 'denied'")
    await page.get_by_role("button", name="Enable notifications", exact=True).click()
    await expect(page.locator("#browser-status")).to_contain_text("blocked")
    assert await page.evaluate("permissionRequests") == 1
    await page.evaluate("() => { Notification.permission = 'default'; Notification.requestPermission = async () => { throw Error('unavailable'); }; }")
    await page.get_by_role("button", name="Enable notifications", exact=True).click()
    await expect(page.locator("#browser-status")).to_contain_text("unavailable")
    await page.screenshot(path=artifacts / "browser-controls.png")
    await cdp.detach()
