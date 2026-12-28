"""Inline planning and composer layout, using only synthetic screen snapshots."""
from playwright.async_api import expect


async def check_layout(page, url, artifacts):
    await page.emulate_media(reduced_motion='reduce')
    for width in (1440, 390):
        await page.set_viewport_size({'width': width, 'height': 800})
        await page.goto(url + '/__screens?screen=sane-planning')
        history = page.get_by_role('region', name='Conversation history', exact=True)
        plan = history.locator('.live-plan')
        toggle = plan.get_by_role('button', name='Implementation plan', exact=True)
        await expect(toggle).to_have_attribute('aria-expanded', 'false')
        await expect(plan.locator('.rich-content, .planning-actions')).to_have_count(0)
        await expect(page.locator('.workspace-body .ds-resizable, .workspace-body .ds-resize-handle')).to_have_count(0)
        workspace = await page.locator('.workspace-body').bounding_box()
        assert await page.locator('.discussion-column').bounding_box() == workspace
        answer = await history.locator('.conversation-message').last.bounding_box()
        assert (await toggle.bounding_box())['y'] >= answer['y'] + answer['height']

        draft = page.get_by_label('Planning draft', exact=True)
        await draft.fill('Clarify the validation cases.')
        await toggle.press('Enter')
        await expect(toggle).to_have_attribute('aria-expanded', 'true')
        await expect(plan.get_by_role('heading', name='1. Bound search results')).to_be_visible()
        await plan.locator('.rich-content').evaluate('node => node.innerHTML = node.innerHTML.repeat(8)')
        await expect(toggle).to_be_in_viewport()
        await history.evaluate('node => node.scrollTop = node.scrollHeight')
        before = await history.evaluate('node => node.scrollTop')
        assert before > 0
        picker = plan.locator('.pace-picker')
        await picker.get_by_text('Everything', exact=True).click()
        await picker.get_by_role('radio', name='Everything', exact=True).press('ArrowLeft')
        await expect(picker.get_by_role('radio', name='Step by step', exact=True)).to_be_checked()
        assert await history.evaluate('node => node.scrollTop') == before
        assert await history.evaluate('node => node.scrollWidth <= node.clientWidth')
        for label in await picker.locator('label').all():
            await expect(label).to_have_css('padding', '0px 16px')
        await expect(plan.get_by_role('button', name='Implement', exact=True)).to_be_in_viewport()
        await expect(draft).to_be_in_viewport()
        await draft.click()
        await expect(draft).to_be_focused()
        assert await page.locator('.discussion-column').bounding_box() == workspace
        assert await page.evaluate('scrollY === 0 && document.documentElement.scrollHeight === innerHeight && document.documentElement.scrollWidth === innerWidth')
        await page.screenshot(path=str(artifacts / f'planning-inline-{width}.png'))
        await toggle.press('Space')
        await expect(toggle).to_have_attribute('aria-expanded', 'false')
        await expect(picker).to_have_count(0)
        await expect(draft).to_have_value('Clarify the validation cases.')

    await page.emulate_media(reduced_motion='no-preference')
    await page.goto(url + '/__screens?screen=queue')
    for width in (1440, 390):
        await page.set_viewport_size({'width': width, 'height': 900})
        await expect(page.get_by_role('button', name='Cancel execution')).to_be_visible()
        await expect(page.locator('.composer-notices .status-copy.inline')).to_have_count(0)
        await expect(page.get_by_role('button', name='Cancel execution').locator('.ds-icon')).to_have_css('width', '14px')
        assert await page.evaluate('document.documentElement.scrollWidth === innerWidth')
        await page.screenshot(path=str(artifacts / f'execution-line-{width}.png'))
    await page.set_viewport_size({'width': 1440, 'height': 1000})
