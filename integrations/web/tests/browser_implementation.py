"""Implement scenarios for the existing real-Chromium smoke runner."""

import sys
import asyncio
import time
from playwright.async_api import expect


async def native_implementation_features(page, artifacts, sent, report, syntax_gate):
    rows = page.get_by_role('navigation', name='Session list', exact=True)
    menu = page.get_by_role('navigation', name='Implementation steps', exact=True)
    workspace = page.get_by_role('region', name='Implement workspace', exact=True)
    code = page.get_by_role('region', name='Historical code', exact=True)
    review = page.get_by_label('Review draft', exact=True)

    async def select(title):
        await rows.get_by_role('button', name=title).click()
        await expect(page.locator('.workspace-footer')).to_contain_text(title)

    async def item(step, substep=None):
        await menu.locator(f'[data-step="{step}"][data-substep="{substep or ""}"]').click()

    await select('Improve search results')
    tabs = page.get_by_role('navigation', name='Workspace tabs')
    await tabs.get_by_role('button', name='Implement', exact=True).click()
    await item(2)
    await expect(page.get_by_role('button', name='Expand step 2', exact=True)).to_have_count(0)
    await expect(page.locator('.step-overview')).to_contain_text('Check input cases')
    await page.get_by_role('button', name='Cancel', exact=True).click()
    await expect(page.get_by_role('dialog')).to_be_visible()
    await page.keyboard.press('Escape')
    await expect(page.get_by_role('dialog')).to_have_count(0)
    await expect(page.get_by_role('button', name='Cancel', exact=True)).to_be_focused()
    await menu.locator('[aria-current="true"]').focus()
    await page.keyboard.press('Enter')
    await page.get_by_role('button', name='Confirm cancel (preview)', exact=True).click()
    await expect(page.locator('#browser-status')).to_contain_text('Preview only')
    assert 'Running' in await page.title()

    await item(1)
    syntax_gate['hold'] = True
    await page.get_by_role('button', name='Expand step 1', exact=True).click()
    await expect(code).to_contain_text('query.strip().lower()')
    await asyncio.wait_for(syntax_gate['arrived'].wait(), 5)
    await expect(page.locator('.code-status')).to_contain_text('Preparing syntax')
    await code.evaluate('el => el.scrollTop = 30')
    before = await code.evaluate('el => ({top:el.scrollTop, height:el.scrollHeight, row:el.querySelector(".code-row").getBoundingClientRect().height})')
    syntax_gate['hold'] = False
    for route, payload in syntax_gate['messages']:
        route.send(payload)
    await expect(page.locator('.code-status')).to_contain_text('Syntax ready')
    assert await code.evaluate('el => ({top:el.scrollTop, height:el.scrollHeight, row:el.querySelector(".code-row").getBoundingClientRect().height})') == before
    await page.get_by_role('button', name='Next diff', exact=True).click()
    await expect(page.locator('.diff-explanation')).to_contain_text('Respect the requested limit')
    await item(1, 2)
    await expect(code).to_contain_text('def test_limit')
    await item(1, 1)
    await expect(page.locator('.diff-explanation')).to_contain_text('Respect the requested limit')
    await page.get_by_role('button', name='E Toggle explanation', exact=True).click()
    await expect(page.locator('.diff-explanation')).to_have_count(0)
    await menu.locator('[aria-current="true"]').focus()
    await page.keyboard.press('e')
    await expect(page.locator('.diff-explanation')).to_be_visible()
    await page.keyboard.press('ArrowLeft')
    await expect(page.locator('.diff-explanation')).to_contain_text('Normalize surrounding')
    await page.keyboard.press('ArrowRight')
    await expect(page.locator('.diff-explanation')).to_contain_text('Respect the requested limit')
    await item(1, 3)
    await expect(page.get_by_role('article', name='Human validation summary')).to_be_visible()
    await page.get_by_role('button', name='Validate', exact=True).click()
    await expect(page.locator('#browser-status')).to_contain_text('Preview only')
    assert 'Running' in await page.title()

    await select('Sane · Validation')
    await expect(page.get_by_text('Validating · synthetic', exact=True)).to_be_visible()
    await expect(page.get_by_role('heading', name='Validating the step', exact=True)).to_be_visible()
    await expect(page.get_by_role('progressbar', name='Finalized substeps')).to_have_attribute('value', '2')
    technical = page.locator('.technical-validation')
    await technical.get_by_role('button', name='Activity', exact=True).click()
    await expect(technical.get_by_role('button', name='bash · python · Running', exact=False)).to_be_visible()
    await page.get_by_role('button', name='Toggle review', exact=True).click()
    await expect(page.locator('#browser-status')).to_contain_text('Review is unavailable')
    await page.screenshot(path=artifacts / 'implementation-validation.png')

    await page.set_viewport_size({'width': 1100, 'height': 720})
    syntax_gate['hold'] = True
    syntax_gate['messages'].clear()
    syntax_gate['arrived'].clear()
    await select('Sane · Human review')
    await expect(review).to_be_editable()
    await expect(page.get_by_role('button', name='Accept', exact=True)).to_be_focused()
    await asyncio.wait_for(syntax_gate['arrived'].wait(), 5)
    await code.evaluate('el => el.scrollTop = 45')
    before = await code.evaluate('el => ({top:el.scrollTop, height:el.scrollHeight, row:el.querySelector(".code-row").getBoundingClientRect().height})')
    assert before['top'] > 0, before
    syntax_gate['hold'] = False
    for route, payload in syntax_gate['messages']:
        route.send(payload)
    await expect(page.locator('.code-status')).to_contain_text('Syntax ready')
    assert await code.evaluate('el => ({top:el.scrollTop, height:el.scrollHeight, row:el.querySelector(".code-row").getBoundingClientRect().height})') == before
    chat = page.get_by_role('region', name='Review conversation', exact=True)
    await menu.locator('[aria-current="true"]').focus()
    await chat.evaluate('el => el.scrollTop = 0')
    await page.keyboard.press('PageDown')
    await expect(chat).not_to_have_js_property('scrollTop', 0)
    await page.keyboard.press('PageUp')
    await expect(chat).to_have_js_property('scrollTop', 0)
    await page.get_by_role('button', name='Accept', exact=True).focus()
    await page.keyboard.press('ArrowRight')
    await expect(page.get_by_role('button', name='Decline', exact=True)).to_be_focused()
    await page.get_by_role('button', name='Accept', exact=True).click()
    await expect(page.locator('#browser-status')).to_contain_text('Preview only')
    await page.set_viewport_size({'width': 1440, 'height': 900})
    await review.fill('PRIVATE_REVIEW_DRAFT\nKeep the historical selection')
    await review.press('ArrowLeft')
    await review.press('ArrowUp')
    assert 'diff=1' in page.url
    await page.get_by_role('button', name='Next diff', exact=True).click()
    await expect(review).to_be_focused()
    await expect(review).to_have_value('PRIVATE_REVIEW_DRAFT\nKeep the historical selection')
    async with page.expect_file_chooser() as chooser:
        await page.get_by_role('button', name='Attach files', exact=True).click()
    await (await chooser.value).set_files({'name': 'review.txt', 'mimeType': 'text/plain', 'buffer': b'PRIVATE_REVIEW_ATTACHMENT'})
    await expect(page.locator('.attachment')).to_have_count(1)
    await tabs.get_by_role('button', name='Discussion', exact=True).click()
    await expect(page.get_by_label('Discussion draft', exact=True)).to_be_disabled()
    await expect(page.locator('.attachment')).to_have_count(0)
    await tabs.get_by_role('button', name='Implement', exact=True).click()
    await expect(review).to_have_value('PRIVATE_REVIEW_DRAFT\nKeep the historical selection')
    await expect(page.locator('.attachment')).to_have_count(1)
    await review.focus()
    await page.get_by_role('region', name='Historical Changes').get_by_role('button', name='search.py', exact=False).click()
    await expect(review).to_be_focused()
    await page.get_by_role('button', name='Send', exact=True).click()
    await expect(review).to_have_value('PRIVATE_REVIEW_DRAFT\nKeep the historical selection')
    await page.screenshot(path=artifacts / 'implementation-review.png')
    await review.press('Escape')
    await expect(review).to_have_count(0)
    await expect(page.locator('#attach-files')).to_be_disabled()
    await menu.locator('[aria-current="true"]').focus()
    await page.keyboard.press('/')
    await expect(review).to_be_focused()
    await expect(review).to_have_value('PRIVATE_REVIEW_DRAFT\nKeep the historical selection/')

    await select('Sane · Corrections')
    started = time.monotonic()
    await page.get_by_role('button', name='Next version', exact=True).click()
    await page.get_by_role('button', name='Expand step 1', exact=True).click()
    await expect(page.locator('.diff-explanation')).to_contain_text('Clamp negative limits')
    await expect(code).to_contain_text('return results[:max(0, limit)]')
    await expect(page.locator('.code-status')).to_contain_text('Syntax ready')
    report['historical_diff_ms'] = round((time.monotonic() - started) * 1000)
    await expect(page.locator('.code-row.added .diff-sign').first).to_have_text('+')
    await expect(page.locator('.code-row.removed .diff-sign').first).to_have_text('−')
    assert await page.locator('.code-row.active-hunk.context').count() == 0
    assert await page.locator('.code-row.active-hunk').count() > 0
    text = page.locator('.code-row.added .code-text').filter(has_text='return results').first
    await text.click(click_count=3)
    await page.keyboard.press(('Meta' if sys.platform == 'darwin' else 'Control') + '+c')
    assert 'return results[:max(0, limit)]' in await page.evaluate('navigator.clipboard.readText()')
    changes = page.get_by_role('region', name='Historical Changes')
    await expect(changes.get_by_text('3 hidden neighbors', exact=False)).to_be_visible()
    assert not any(item.get('path', '').startswith('src/support') for item in sent if item['type'] == 'directory')
    await changes.get_by_role('button', name='Show all', exact=True).click()
    await expect(changes.get_by_text('types.py', exact=True)).to_be_visible()
    await changes.get_by_role('button', name='support/', exact=False).click()
    await changes.get_by_role('button', name='helpers/', exact=False).click()
    await expect(changes.get_by_text('labels.py', exact=True)).to_be_visible()
    await changes.get_by_role('button', name='Compact', exact=True).click()
    await expect(changes.get_by_role('button', name='support/helpers/', exact=False)).to_be_visible()
    await expect(changes.get_by_text('types.py', exact=True)).to_have_count(0)

    # Empty review inputs navigate diffs; nonempty inputs retain native editing keys.
    await menu.locator('[aria-current="true"]').focus()
    await page.keyboard.press('Alt+r')
    await expect(review).to_be_focused()
    await review.fill('')
    await review.press('ArrowLeft')
    await expect(page.locator('.diff-explanation')).to_contain_text('Normalize surrounding')
    await expect(review).to_be_focused()
    await review.fill('editing')
    await review.press('ArrowRight')
    await expect(page.locator('.diff-explanation')).to_contain_text('Normalize surrounding')
    await review.press('Escape')
    await page.get_by_role('button', name='Next diff', exact=True).click()
    await item(1, 2)
    await item(1, 1)
    await expect(page.locator('.diff-explanation')).to_contain_text('Clamp negative limits')
    link = page.url
    await rows.get_by_role('button', name='Sane · Corrections').focus()
    await page.keyboard.press('ArrowDown')
    assert page.url == link

    await page.get_by_role('button', name='Previous version', exact=True).click()
    await item(1)
    await page.get_by_role('button', name='Expand step 1', exact=True).click()
    await expect(page.locator('.diff-explanation')).to_contain_text('Respect the requested limit')
    await expect(code).to_contain_text('return results[:limit]')
    await expect(code).not_to_contain_text('max(0, limit)')
    await expect(page.locator('#attach-files')).to_be_disabled()
    await page.get_by_role('button', name='Toggle review', exact=True).click()
    await expect(page.locator('#browser-status')).to_contain_text('Review is unavailable')
    await page.locator('.version-label').focus()
    await page.keyboard.press('ArrowRight')
    await expect(page.locator('.version-overview')).to_have_text('Version 2')
    await page.keyboard.press('ArrowDown')
    await expect(page.locator('.historical-pane')).to_contain_text('Implementation Plan')
    await expect(changes).to_contain_text('No changes in this view')
    await page.keyboard.press('ArrowDown')
    await expect(page.locator('.step-overview')).to_be_visible()
    await expect(menu.locator('[data-step="1"][data-substep=""]')).to_be_focused()
    await page.keyboard.press('Enter')
    await expect(page.locator('.diff-explanation')).to_contain_text('Clamp negative limits')
    await page.go_back()
    await expect(page.locator('.step-overview')).to_be_visible()
    await page.go_forward()
    await expect(page.locator('.diff-explanation')).to_contain_text('Clamp negative limits')
    # Native Tab focus does not silently select; Enter activates the focused document.
    await menu.get_by_role('button', name='Implementation plan', exact=True).focus()
    await page.keyboard.press('Enter')
    await expect(page.locator('.historical-pane')).to_contain_text('Implementation Plan')
    await page.keyboard.press('Tab')
    await expect(menu.locator('[data-step="1"][data-substep=""]')).to_be_focused()
    await page.keyboard.press('Enter')
    await expect(page.locator('.step-overview')).to_be_visible()
    await page.keyboard.press('Enter')
    await expect(page.get_by_role('button', name='Expand step 1', exact=True)).to_be_visible()
    await page.keyboard.press('Enter')
    await expect(page.locator('.diff-explanation')).to_contain_text('Clamp negative limits')

    for title in ('Sane · Interrupted', 'Sane · Completed'):
        await select(title)
        if title.endswith('Interrupted'):
            await expect(page.get_by_text('Sample interruption:', exact=False)).to_be_visible()
            await page.get_by_role('button', name='Continue', exact=True).click()
            await expect(page.locator('#browser-status')).to_contain_text('Preview only')
            assert 'Needs attention' in await page.title()
        else:
            await expect(page.get_by_role('heading', name='Search behavior', exact=True)).to_be_visible()
            await page.get_by_role('button', name='Close implementation', exact=True).click()
            await expect(page.locator('#browser-status')).to_contain_text('Preview only')
            await item(2)
            await page.get_by_role('button', name='Expand step 2', exact=True).click()
            await expect(code).to_contain_text('test_negative_limit')
            await menu.get_by_role('button', name='Conclusion', exact=True).click()
            await expect(page.get_by_role('heading', name='Search behavior', exact=True)).to_be_visible()
        await page.screenshot(path=artifacts / f'implementation-{title.split(" · ")[1].lower()}.png')

    # Both desktop widths retain native reachable controls and separate pane scrolling.
    await select('Sane · Human review')
    for width, height in ((1440, 900), (1100, 720)):
        await page.set_viewport_size({'width': width, 'height': height})
        layout = await page.evaluate('''() => ({
            overflow: document.documentElement.scrollWidth > innerWidth,
            panes: [...document.querySelectorAll('.code-viewport, .review-pane .reading-pane')].map(el => ({width:el.clientWidth, height:el.clientHeight})),
            clipped: [...document.querySelectorAll('.control, textarea')].filter(el => {
                const r = el.getBoundingClientRect(); return r.width && (r.right > innerWidth + 1 || r.left < -1 || el.scrollWidth > el.clientWidth + 1);
            }).map(el => el.textContent)
        })''')
        assert not layout['overflow'] and not layout['clipped'], layout
        assert all(pane['width'] >= 200 and pane['height'] >= 90 for pane in layout['panes']), layout
        await page.screenshot(path=artifacts / f'implementation-layout-{width}.png')
    await page.emulate_media(reduced_motion='reduce')
    assert await workspace.locator('*').evaluate_all("els => els.every(el => getComputedStyle(el).animationName === 'none')")
    await page.emulate_media(reduced_motion='no-preference')
    await page.set_viewport_size({'width': 1440, 'height': 900})
    assert not any(sentinel in str(item) for item in sent for sentinel in ('PRIVATE_REVIEW_DRAFT', 'PRIVATE_REVIEW_ATTACHMENT'))
    report['implementation'] = 'construction, technical validation, review, corrections v1/v2, interruption and conclusion; native keyboard/copy/layout'
