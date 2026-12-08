"""Bounded planning and composer layout, using only synthetic screen snapshots."""
from playwright.async_api import expect


async def check_layout(page, url, artifacts):
    await page.set_viewport_size({'width': 1440, 'height': 900})
    await page.goto(url + '/__screens?screen=sane-planning')
    plan = page.locator('.live-plan')
    await expect(plan).to_be_visible()
    await plan.locator('.rich-content').evaluate('node => node.innerHTML = node.innerHTML.repeat(8)')
    scroll = plan.locator('.ds-panel-scroll')
    await scroll.evaluate('node => node.scrollTop = node.scrollHeight')
    before = await scroll.evaluate('node => node.scrollTop')
    picker = plan.locator('.pace-picker')
    for name in ('Everything', 'Step by step', 'Everything'):
        await picker.get_by_text(name, exact=True).click()
        assert await page.evaluate('scrollY === 0 && document.documentElement.scrollHeight === innerHeight')
        assert await scroll.evaluate('node => node.scrollTop') == before
    await picker.get_by_role('radio', name='Everything', exact=True).press('ArrowLeft')
    await expect(picker.get_by_role('radio', name='Step by step', exact=True)).to_be_checked()
    assert await scroll.evaluate('node => node.scrollTop') == before
    assert await page.evaluate('scrollY === 0 && document.documentElement.scrollHeight === innerHeight')
    for label in await picker.locator('label').all():
        await expect(label).to_have_css('padding', '0px 16px')

    handle = page.get_by_role('button', name='Resize implementation plan', exact=True)
    width = (await plan.bounding_box())['width']
    box = await handle.bounding_box()
    await page.mouse.move(box['x'] + box['width'] / 2, box['y'] + 100)
    await page.mouse.down()
    await page.mouse.move(box['x'] + box['width'] / 2 - 80, box['y'] + 100, steps=4)
    await page.mouse.up()
    assert abs((await plan.bounding_box())['width'] - width - 80) < 1
    await handle.press('ArrowRight')
    assert abs((await plan.bounding_box())['width'] - width - 72) < 1
    await handle.press('End')
    assert (await page.locator('.discussion-column').bounding_box())['width'] >= 320
    await page.set_viewport_size({'width': 1000, 'height': 900})
    await expect(plan).to_have_css('width', '420px')
    assert (await page.locator('.discussion-column').bounding_box())['width'] >= 320
    await page.screenshot(path=str(artifacts / 'planning-resized.png'))
    await page.set_viewport_size({'width': 390, 'height': 800})
    await expect(handle).not_to_be_visible()
    await scroll.evaluate('node => node.scrollTop = node.scrollHeight')
    await picker.get_by_text('Everything', exact=True).click()
    await expect(plan.locator('.planning-actions > button')).to_be_in_viewport()
    assert await page.evaluate('scrollY === 0 && document.documentElement.scrollHeight === innerHeight && document.documentElement.scrollWidth === innerWidth')
    await page.screenshot(path=str(artifacts / 'planning-bounded-mobile.png'))

    await page.goto(url + '/__screens?screen=queue')
    status = page.locator('.status-copy.inline')
    await expect(status).to_be_visible()
    await status.locator('.execution-meta > span').first.evaluate("node => node.textContent = 'provider/very-long-execution-model-name-with-extra-detail · high'")
    for width in (1440, 390):
        await page.set_viewport_size({'width': width, 'height': 900})
        boxes = await status.evaluate('''node => [node.querySelector('.ds-agent'), node.querySelector('.execution-meta > span'), node.querySelector('.statistics')]
            .map(item => item.getBoundingClientRect().toJSON())''')
        assert max(box['y'] + box['height'] / 2 for box in boxes) - min(box['y'] + box['height'] / 2 for box in boxes) < 1, boxes
        assert all(box['left'] >= 0 and box['right'] <= width for box in boxes), boxes
        await expect(page.get_by_role('button', name='Cancel execution').locator('.ds-icon')).to_have_css('width', '14px')
        assert await page.evaluate('document.documentElement.scrollWidth === innerWidth')
        await page.screenshot(path=str(artifacts / f'execution-line-{width}.png'))
    await page.set_viewport_size({'width': 1440, 'height': 1000})
