"""Visual review coverage for production dialogs with development-only data."""
from playwright.async_api import expect


async def check_feature_screens(page, url, artifacts):
    async def open_screen(identifier, title=None):
        await page.goto(f'{url}/__screens?screen={identifier}')
        await expect(page.locator('.screen-stage .live-shell')).to_be_visible()
        if title:
            dialog = page.get_by_role('dialog', name=title, exact=True)
            await expect(dialog).to_be_visible()
            return dialog

    async def capture(name):
        assert await page.evaluate('document.documentElement.scrollWidth <= innerWidth')
        await page.wait_for_function("!document.getAnimations().some(a => a.effect.getTiming().iterations !== Infinity)")
        await page.screenshot(path=str(artifacts / f'feature-{name}.png'))

    async def check_resize(dialog, selector, *, anchored=False, reduced=False):
        # Sample rendered geometry while exercising the real control and observer.
        # Never wait for the control to move or replace a dialog with test markup.
        samples = await dialog.evaluate('''async (dialog, selector) => {
            const wrapper = dialog.querySelector('.ds-dialog-resize');
            const snapshot = () => ({ height: dialog.getBoundingClientRect().height,
                policies: [...dialog.querySelectorAll('.policy')].map(n => {
                    const r = n.getBoundingClientRect(); return [r.x, r.y, r.width, r.height];
                }), animated: wrapper.getAnimations().length > 0 });
            const samples = [snapshot()];
            dialog.querySelector(selector).click();
            // ResizeObserver runs after rAF and before paint. Start sampling on
            // the following frame rather than measuring the unpainted layout.
            await new Promise(resolve => requestAnimationFrame(resolve));
            for (let frame = 0; frame < 90; frame++) {
                await new Promise(resolve => requestAnimationFrame(resolve));
                samples.push(snapshot());
                if (!wrapper.getAnimations().length) break;
            }
            return samples;
        }''', selector)
        first, last = samples[0]['height'], samples[-1]['height']
        assert abs(last - first) > 2, samples
        assert not samples[-1]['animated'], samples
        if reduced:
            assert not any(item['animated'] for item in samples), samples
        else:
            assert any(item['animated'] and min(first, last) < item['height'] < max(first, last)
                       for item in samples), samples
        if anchored:
            assert all(item['policies'] == samples[0]['policies'] for item in samples), samples
        assert await dialog.locator('.ds-dialog-resize').evaluate('node => !node.style.height && !node.getAnimations().length')

    async def check_policy_geometry(dialog):
        boxes = await dialog.locator('.policy').evaluate_all('nodes => nodes.map(n => n.getBoundingClientRect().toJSON())')
        assert all(box['height'] >= 44 for box in boxes), boxes
        assert all(right['left'] - left['right'] >= 12 or right['top'] - left['bottom'] >= 4
                   for left, right in zip(boxes, boxes[1:])), boxes
        await check_resize(dialog, 'input[value="ask"]', anchored=True)
        await expect(dialog.get_by_role('button', name='Save', exact=True)).to_be_visible()
        await check_resize(dialog, 'input[value="auto"]', anchored=True)
        await expect(dialog.get_by_role('button', name='Save', exact=True)).to_be_visible()
        await check_resize(dialog, 'input[value="danger"]', anchored=True)
        await expect(dialog.get_by_role('button', name='Save', exact=True)).to_be_visible()
        await expect(dialog.get_by_role('button', name='Select policy', exact=True)).to_have_count(0)
        await page.emulate_media(reduced_motion='reduce')
        await check_resize(dialog, 'input[value="auto"]', anchored=True, reduced=True)
        await page.emulate_media(reduced_motion='no-preference')

    permissions = await open_screen('permissions', 'Permissions')
    await expect(permissions.get_by_role('radio', name='AI Check', exact=True)).to_be_checked()
    await expect(permissions.get_by_role('radio')).to_have_count(3)
    await expect(permissions.get_by_label('Minimum allow probability (%)')).to_have_attribute('type', 'range')
    await capture('permissions-ai-check')
    await check_policy_geometry(permissions)
    await expect(permissions).to_contain_text('Model: Preview decision model')
    await permissions.get_by_role('button', name='Change model', exact=True).click()
    model = page.get_by_role('dialog', name='Change decision model', exact=True)
    await capture('permission-api')
    await check_resize(model, '.feature-actions button')
    await expect(model.get_by_label('API key', exact=True)).to_have_attribute('type', 'password')
    await capture('permission-model')
    await page.keyboard.press('Escape')
    await expect(model.get_by_label('API', exact=True)).to_be_visible()
    await page.keyboard.press('Escape')
    await permissions.get_by_role('radio', name='Danger', exact=True).check()
    await expect(permissions.get_by_role('alert')).to_contain_text('Actions can delete files')
    await capture('permissions-danger')
    # Rapid keyboard changes retarget an in-flight resize; disabling motion also
    # finishes it immediately without changing the selected policy or focus.
    await permissions.get_by_role('radio', name='Danger', exact=True).focus()
    await page.keyboard.press('ArrowLeft')
    await page.keyboard.press('ArrowLeft')
    await page.keyboard.press('ArrowRight')
    await page.emulate_media(reduced_motion='reduce')
    await expect(permissions.get_by_role('radio', name='AI Check', exact=True)).to_be_checked()
    await expect(permissions.get_by_role('radio', name='AI Check', exact=True)).to_be_focused()
    await page.wait_for_function("!document.querySelector('.feature-dialog .ds-dialog-resize').getAnimations().length")
    await page.emulate_media(reduced_motion='no-preference')

    providers = await open_screen('providers', 'Connect provider')
    await expect(providers.get_by_role('button', name='Local development', exact=False)).to_be_visible()
    await expect(providers).to_have_css('transform', 'none')
    await providers.get_by_role('button', name='Add custom provider', exact=True).click()
    await expect(providers.get_by_label('API key (optional)', exact=True)).to_have_attribute('type', 'password')
    await providers.get_by_label('Name', exact=True).fill('Preview custom provider')
    await providers.get_by_label('API base URL', exact=True).fill('http://127.0.0.1:8001/v1')
    await capture('custom-provider')
    await providers.get_by_role('button', name='Create provider', exact=True).click()
    await expect(providers.get_by_role('alert')).to_contain_text('Preview only. No action was executed')
    await capture('provider-error')
    auth = await open_screen('provider-auth', 'Connect provider')
    await expect(auth.get_by_role('link', name='Open authorization page')).to_have_attribute('href', 'https://authorization.example.invalid/preview')
    await capture('provider-authorization')

    catalog = await open_screen('models', 'Model catalog')
    await expect(catalog.get_by_role('listitem')).to_have_count(4)
    await catalog.get_by_label('Search models', exact=True).fill('local')
    await expect(catalog.get_by_role('listitem')).to_have_count(1)
    await catalog.get_by_role('listitem').get_by_role('button').click()
    await expect(catalog.get_by_label('Context limit', exact=True)).to_have_value('65536')
    await capture('model-context')
    empty = await open_screen('models-empty', 'Model catalog')
    await expect(empty).to_contain_text('No matching models.')
    await capture('models-empty')
    partial = await open_screen('models-error', 'Model catalog')
    await expect(partial.get_by_role('alert')).to_contain_text('Synthetic catalog timeout')
    await expect(partial.get_by_role('listitem')).to_have_count(4)
    await capture('models-partial-error')

    mcps = await open_screen('mcps', 'MCP servers')
    await expect(mcps.get_by_label('MCP server')).to_contain_text('private-api')
    await mcps.get_by_label('MCP server').select_option('local-tools')
    await mcps.get_by_role('button', name='Connect', exact=True).click()
    trust = page.get_by_role('dialog', name='Approve MCP configuration', exact=True)
    await expect(trust.locator('pre')).to_contain_text('preview-mcp-server')
    await capture('mcp-trust')
    await trust.get_by_role('button', name='Approve and connect', exact=True).click()
    await expect(mcps.get_by_role('button', name='Disconnect', exact=True)).to_be_enabled()
    await mcps.get_by_label('MCP server').select_option('private-api')
    await mcps.get_by_role('button', name='Connect', exact=True).click()
    token = page.get_by_role('dialog', name='MCP bearer token', exact=True)
    await expect(token.get_by_label('Bearer token')).to_have_attribute('type', 'password')
    await capture('mcp-token')
    oauth = await open_screen('mcp-auth', 'MCP authorization')
    await expect(oauth.get_by_role('link', name='Open in Browser')).to_have_attribute('href', 'https://authorization.example.invalid/preview')
    await capture('mcp-authorization')

    resume = await open_screen('resume', 'Resume Session')
    await expect(resume.locator('.sessions section')).to_have_count(2)
    await resume.get_by_role('radio').first.check()
    await expect(resume.locator('.request-preview')).to_contain_text('Bound search results')
    # Read both controls in the same frame while the preview changes height.
    positions = await resume.locator('footer').evaluate('node => [...node.querySelectorAll("button")].map(button => button.getBoundingClientRect().y)')
    assert len(positions) == 2 and positions[0] == positions[1], positions
    await expect(resume.get_by_role('heading', name='Resume Session', exact=True)).to_be_in_viewport()
    await expect(resume).not_to_contain_text('Invalid Date')
    await capture('session-preview')

    btw = await open_screen('btw', 'BTW conversations')
    await expect(btw).to_contain_text('It avoids an accidental full listing.')
    await capture('btw-completed')
    await btw.get_by_role('combobox').select_option('btw-2')
    await expect(btw.get_by_role('status')).to_have_text('Working on your side conversation…')
    await capture('btw-running')
    await btw.get_by_role('combobox').select_option('btw-3')
    await expect(btw.get_by_role('alert')).to_contain_text('Synthetic provider failure')
    await capture('btw-failed')

    worktrees = await open_screen('worktrees', 'Worktrees')
    await expect(worktrees).to_contain_text('Open in another session')
    await expect(worktrees).to_have_css('transform', 'none')
    await check_resize(worktrees, 'header button')
    await expect(worktrees.get_by_label('Worktree name')).to_be_focused()
    await capture('worktree-create')
    await page.keyboard.press('Escape')
    await worktrees.get_by_label('Select sos/search-ui').check()
    await worktrees.get_by_role('button', name='Delete selected worktrees').click()
    await expect(worktrees).to_contain_text('/preview/workspaces/search-ui')
    await capture('worktree-delete')
    sessions = worktrees.get_by_role('checkbox', name='Delete sessions on those worktrees')
    await expect(sessions).not_to_be_checked()
    await expect(worktrees).to_contain_text('will move to Primary')
    await sessions.check()
    await expect(worktrees).not_to_contain_text('will move to Primary')
    await worktrees.get_by_role('button', name='Confirm deletion').click()
    await expect(worktrees).to_contain_text('Confirm permanent deletion')
    await expect(worktrees).to_contain_text('Search layout')
    await worktrees.get_by_role('button', name='Cancel').click()
    await worktrees.get_by_role('button', name='Delete selected worktrees').click()
    await expect(sessions).not_to_be_checked()

    text = await open_screen('attachment-text', 'Attachment details')
    await expect(text.locator('pre')).to_contain_text('# Search notes')
    await capture('attachment-text')
    image = await open_screen('attachment-image', 'Attachment details')
    await expect(image.get_by_role('img')).to_be_visible()
    assert await image.get_by_role('img').evaluate('node => node.complete && node.naturalWidth > 0')
    await capture('attachment-image')

    await open_screen('queue')
    await expect(page.get_by_label('Pending message', exact=True)).to_be_visible()
    await page.get_by_role('button', name='Pending message', exact=True).click()
    await expect(page.get_by_label('Pending message', exact=True)).to_contain_text('After this response')
    await capture('pending-message')
    await page.get_by_role('button', name='Restore pending draft', exact=True).click()
    await expect(page.get_by_label('Discussion draft', exact=True)).to_have_value('After this response, explain the empty-query edge case.')
    await page.get_by_label('Discussion draft', exact=True).fill('')
    await open_screen('retry')
    await expect(page.locator('.composer-notices .status-box').filter(has_text='Retry 2/3')).to_be_visible()
    await capture('retry')
    await open_screen('compaction')
    compaction = page.locator('.conversation .live-compaction')
    await expect(compaction.get_by_role('button', name='Compaction 2 / 3', exact=True)).to_be_visible()
    buoy = compaction.locator('.loading-buoy')
    await expect(buoy).to_be_visible()
    await expect(buoy).to_have_css('background-color', 'rgb(245, 29, 83)')
    await expect(buoy).to_have_css('mask-size', '1000% 2000%')
    await expect(buoy).to_have_css('width', '32px')
    await expect(buoy).to_have_css('height', '24px')
    poses = await buoy.evaluate('''async node => {
        const { buoyPosition, milliseconds } = await import('/src/lib/ui/motion.ts');
        const period = milliseconds(node, 'buoy-duration');
        return Array.from({length: 401}, (_, tick) => {
            const [x, y] = buoyPosition(tick * 6.25, period).split(' ').map(parseFloat);
            return Math.round(y * 19 / 100) * 10 + Math.round(x * 9 / 100);
        });
    }''')
    assert poses == [tick // 2 % 200 for tick in range(401)]
    await expect(page.locator('.composer-notices .status-box')).to_have_count(0)
    await capture('compaction')
    await open_screen('recap')
    recap = page.locator('.recap-message')
    await expect(recap).to_be_visible()
    await expect(recap).to_have_css('border-top-width', '1px')
    await expect(recap.get_by_text('Conversation Recap', exact=True)).to_have_css('color', 'rgb(129, 216, 208)')
    await expect(recap.locator('p').first).to_have_css('color', 'rgb(230, 237, 243)')
    await capture('recap')
    await open_screen('wait')
    await expect(page.locator('.wait-label')).to_have_text('Waiting for CI completion')
    await capture('wait')

    await open_screen('update-offer')
    await page.get_by_role('button', name='Review update', exact=True).click()
    update = page.get_by_role('dialog', name='Update SOS', exact=True)
    await expect(update.get_by_role('button', name='Not now', exact=True)).to_be_focused()
    await expect(update.get_by_role('button', name='Close', exact=True)).to_have_count(0)
    await expect(update.get_by_role('button')).to_have_count(2)
    await expect(update).to_contain_text('All your SOS terminal and web instances')
    await capture('update-confirmation')
    await page.keyboard.press('Escape')
    for identifier, text in [('update-progress', 'Preparing the web image'), ('update-ready', 'Reload to use the new interface'), ('update-failed', 'Synthetic image preparation failure')]:
        await open_screen(identifier)
        await expect(page.locator('.composer-notices')).to_contain_text(text)
        await capture(identifier)

    await open_screen('update-ready')
    await page.get_by_label('Discussion draft', exact=True).fill('Keep this draft')
    await page.get_by_role('button', name='Reload interface', exact=True).click()
    discard = page.get_by_role('dialog', name='Confirm action', exact=True)
    await expect(discard).to_contain_text('Unsent drafts and attachments will be discarded')
    await discard.get_by_role('button', name='Cancel', exact=True).click()
    await expect(page.get_by_label('Discussion draft', exact=True)).to_have_value('Keep this draft')
    native_prompts = []
    async def accept_unexpected(prompt):
        native_prompts.append(prompt.type)
        await prompt.accept()
    page.on('dialog', accept_unexpected)
    await page.get_by_role('button', name='Reload interface', exact=True).click()
    async with page.expect_navigation():
        await discard.get_by_role('button', name='Continue', exact=True).click()
    await expect(page.get_by_label('Discussion draft', exact=True)).to_have_value('')
    page.remove_listener('dialog', accept_unexpected)
    assert not native_prompts, 'Explicit discard confirmation must not ask a second time'

    # A running update disables sending without removing the page-local draft.
    await open_screen('update-progress')
    await page.get_by_label('Discussion draft', exact=True).fill('Keep this draft')
    await expect(page.get_by_role('button', name='Send', exact=True)).to_be_disabled()
    await page.get_by_label('Discussion draft', exact=True).fill('')

    # These are actual dialogs, not screenshots or separate mock markup.
    await page.set_viewport_size({'width': 390, 'height': 800})
    for identifier, title in [('permissions', 'Permissions'), ('providers', 'Connect provider'), ('models', 'Model catalog'),
                              ('mcps', 'MCP servers'), ('mcp-auth', 'MCP authorization'), ('resume', 'Resume Session'),
                              ('btw', 'BTW conversations'), ('worktrees', 'Worktrees'), ('attachment-image', 'Attachment details')]:
        dialog = await open_screen(identifier, title)
        bounds = await dialog.bounding_box()
        assert bounds['x'] >= 0 and bounds['x'] + bounds['width'] <= 391, (identifier, bounds)
        await capture(f'{identifier}-mobile')
        if identifier == 'permissions':
            await check_policy_geometry(dialog)
            await page.set_viewport_size({'width': 390, 'height': 400})
            await dialog.get_by_role('button', name='Close', exact=True).scroll_into_view_if_needed()
            await expect(dialog.get_by_role('button', name='Close', exact=True)).to_be_in_viewport()
            await capture('permissions-short-viewport')
            await page.set_viewport_size({'width': 390, 'height': 800})
    await page.set_viewport_size({'width': 1440, 'height': 1000})
