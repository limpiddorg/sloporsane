"""Settings layout, keyboard access and secret lifetimes on synthetic screens."""
from playwright.async_api import expect


async def check_settings(page, url, artifacts):
    await page.set_viewport_size({'width': 1440, 'height': 900})
    await page.goto(url + '/__screens?screen=home')
    trigger = page.get_by_role('button', name='Settings', exact=True)
    dialog = page.get_by_role('dialog', name='Settings', exact=True)
    await page.get_by_label('Discussion draft', exact=True).fill('Preserve this unsent draft')
    await trigger.click()
    await expect(dialog).to_be_visible()
    await page.wait_for_function("!document.getAnimations().some(a => a.effect.getTiming().iterations !== Infinity)")
    bounds = await dialog.bounding_box()
    sections = dialog.get_by_role('navigation', name='Settings sections')

    async def screenshot(name):
        await page.mouse.move(0, 0)
        await page.evaluate('() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve)))')
        await page.wait_for_function("!document.getAnimations().some(a => a.effect.getTiming().iterations !== Infinity)")
        await page.screenshot(path=str(artifacts / name))

    async def section(name):
        await sections.get_by_role('button', name=name, exact=True).click()
        await expect(sections.get_by_role('button', name=name, exact=True)).to_have_attribute('aria-current', 'page')
        await expect(dialog.get_by_role('heading', name=name, exact=True)).to_have_count(0)

    # Navigation is a stable frame, with controls aligned independently of descriptions.
    for name in ('General', 'Permissions', 'Providers'):
        await section(name)
        assert await dialog.bounding_box() == bounds
        await expect(dialog.get_by_role('button', name='Close settings')).to_be_in_viewport()
        await screenshot(f'settings-{name.lower()}.png')
    await expect(sections.get_by_role('button', name='Models', exact=True)).to_have_count(0)
    await expect(dialog.get_by_text('Browser connection', exact=True)).to_have_count(0)
    await section('General')
    await expect(dialog.get_by_text('Implementation pace', exact=True)).to_have_count(0)
    toggle = dialog.get_by_role('switch', name='Subsessions', exact=True)
    depth = dialog.get_by_role('spinbutton', name='Maximum subsessions depth')
    await expect(toggle).to_be_checked()
    await expect(dialog.get_by_text('each agent to delegate up to 50 tasks at once')).to_be_visible()
    await expect(depth).to_have_value('1')
    await depth.fill('0')
    await expect(dialog.get_by_role('button', name='Save', exact=True)).to_be_disabled()
    await depth.fill('42')
    await depth.press('Enter')
    await expect(dialog.get_by_role('button', name='Save', exact=True)).to_have_count(0)
    await toggle.click()
    await expect(depth).to_have_count(0)
    await toggle.click()
    await expect(depth).to_have_value('42')
    await section('Permissions')
    await dialog.get_by_role('radio', name='AI Check', exact=True).click()
    await expect(dialog.get_by_role('slider', name='Minimum allow probability (%)')).to_be_visible()
    await dialog.get_by_role('button', name='Change model').click()
    await expect(page.get_by_role('dialog', name='Change decision model')).to_be_visible()
    await page.keyboard.press('Escape')
    await expect(dialog).to_be_visible()
    await dialog.get_by_role('radio', name='Danger', exact=True).click()
    await expect(dialog.get_by_role('alert')).to_contain_text('Actions can delete files.')
    await section('Providers')
    openai = dialog.get_by_role('button', name='OpenAI OpenAI API and ChatGPT', exact=False)
    openrouter = dialog.get_by_role('button', name='OpenRouter OpenRouter API', exact=False)
    key = dialog.get_by_label('API key', exact=True)
    await openai.click()
    await expect(key).to_have_attribute('type', 'password')
    await expect(dialog.get_by_role('button', name='Connect API key', exact=True)).to_be_disabled()
    await key.fill('synthetic-unsent-key')
    await openrouter.click()
    await expect(key).to_have_value('')
    await expect(openrouter).to_be_focused()
    await key.fill('synthetic-unsent-key')
    await section('General')
    await section('Providers')
    await openai.click()
    await expect(key).to_have_value('')
    await screenshot('settings-credentials.png')

    # Every category remains reachable in a narrow or short viewport, without page scroll.
    for width, height in ((390, 700), (320, 480), (700, 420), (1440, 900)):
        await page.set_viewport_size({'width': width, 'height': height})
        for name in ('General', 'Permissions', 'Providers'):
            await section(name)
            if name == 'Providers':
                await openai.click()
            assert await dialog.locator('.settings-body').evaluate('node => node.scrollWidth <= node.clientWidth')
            box = await dialog.bounding_box()
            assert box['x'] >= 0 and box['x'] + box['width'] <= width
            assert box['y'] >= 0 and box['y'] + box['height'] <= height
            await expect(sections).to_be_in_viewport()
            await expect(dialog.get_by_role('button', name='Close settings')).to_be_in_viewport()
            if width == 390:
                await screenshot(f'settings-{name.lower()}-mobile.png')
        await key.fill('synthetic-unsent-key')
    await page.keyboard.press('Escape')
    await expect(trigger).to_be_focused()
    await expect(page.get_by_label('Discussion draft', exact=True)).to_have_value('Preserve this unsent draft')
    await trigger.click()
    await section('Providers')
    await openai.click()
    await expect(key).to_have_value('')
    await dialog.get_by_role('button', name='Connect with device code', exact=True).click()
    await expect(dialog.get_by_text('Waiting for authorization…', exact=True)).to_be_visible()
    await expect(key).to_have_count(0)
    await expect(dialog.get_by_role('link', name='Open authorization page')).to_have_attribute('rel', 'noopener noreferrer')
    await screenshot('settings-authorization.png')
    await page.keyboard.press('Escape')
    await trigger.click()
    await expect(sections.get_by_role('button', name='Providers', exact=True)).to_have_attribute('aria-current', 'page')
    await expect(dialog.get_by_role('status')).to_have_text('Waiting for authorization…')
    await dialog.get_by_role('button', name='Cancel authorization').click()
    await expect(key).to_have_value('')
    await key.fill('synthetic-rejected-key')
    await dialog.get_by_role('button', name='Connect API key', exact=True).click()
    await expect(dialog.get_by_role('alert')).to_contain_text('Preview only')
    await expect(key).to_have_value('')
    await expect(dialog).not_to_contain_text('synthetic-rejected-key')
    await page.keyboard.press('Escape')

    # Existing feature flows are still reachable; opening them never executes their actions.
    await page.get_by_role('button', name='Select model', exact=True).click()
    slider = page.get_by_role('slider')
    await expect(slider).to_have_attribute('aria-valuetext', 'medium')
    await slider.press('End')
    await expect(slider).to_have_attribute('aria-valuetext', 'high')
    await slider.press('Escape')
    await expect(slider).not_to_be_visible()
    await page.get_by_role('button', name='Add to conversation', exact=True).click()
    await expect(page.get_by_role('menuitem')).to_have_text(['Attach image', 'Attach file'])
    await page.keyboard.press('Escape')

    await trigger.click()
    await section('General')
    await dialog.get_by_role('button', name='MCP servers', exact=True).click()
    await expect(dialog).not_to_be_visible()
    await expect(page.get_by_role('dialog', name='MCP servers', exact=True)).to_be_visible()
    await page.keyboard.press('Escape')

    # Historical glyphs use recorded modes and the same component/spacing for both authors.
    await page.goto(url + '/__screens?screen=slop-long')
    user = page.locator('.user-message > strong').first
    assistant = page.locator('.conversation-message:not(.user-message) > strong').first
    await expect(user.get_by_role('img', name='Slop', exact=True)).to_have_count(1)
    await expect(assistant.get_by_role('img', name='Slop', exact=True)).to_have_count(1)
    styles = []
    for heading in (user, assistant):
        styles.append(await heading.locator('.mode-glyph').evaluate('node => { const s = getComputedStyle(node); return [s.width, s.height, s.marginRight, s.verticalAlign]; }'))
    assert styles[0] == styles[1], styles
    await page.get_by_role('switch', name='Slop mode', exact=True).click()
    await expect(user.get_by_role('img', name='Slop', exact=True)).to_have_count(1)
    await user.scroll_into_view_if_needed()
    await screenshot('conversation-user-mode.png')
    # Old history without mode metadata must not be relabelled with today's mode.
    await page.goto(url + '/__screens?screen=overview')
    await expect(page.locator('.user-message')).not_to_have_count(0)
    await expect(page.locator('.user-message .mode-glyph')).to_have_count(0)
