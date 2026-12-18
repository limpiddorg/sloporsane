"""Worktree and turn navigation scenarios on the production UI and real daemon."""

from pathlib import Path
import re
import subprocess

from playwright.async_api import expect


async def command(page, name):
    draft = page.get_by_label('Discussion draft', exact=True)
    # A trailing space completes the command rather than accepting a suggestion.
    await draft.fill('/' + name + ' ')
    await draft.press('Enter')


async def check_worktrees(page, project, sent):
    dialog = page.get_by_role('dialog', name='Worktrees', exact=True)
    delete = dialog.get_by_role('button', name='Delete selected worktrees')
    toggle = page.get_by_role('switch', name='Slop mode', exact=True)
    await command(page, 'worktree')
    await expect(dialog.get_by_role('button', name='New worktree', exact=True)).to_be_disabled()
    await expect(dialog.get_by_text('Current · Primary')).to_be_visible()
    await dialog.get_by_role('button', name='Close', exact=True).click()
    await toggle.click()
    await expect(toggle).to_be_checked()
    await command(page, 'worktree')
    await expect(delete).to_have_count(0)
    await dialog.get_by_role('button', name='New worktree', exact=True).click()
    await dialog.get_by_label('Worktree name', exact=True).fill('browser-parity')
    await dialog.get_by_role('button', name='Create', exact=True).click()
    await expect(dialog).to_have_count(0)
    await expect(page.get_by_label('Discussion draft', exact=True)).to_be_enabled()
    await expect(page.get_by_role('button', name='New chat', exact=True)).to_be_enabled()
    # This empty session must survive refresh without attach, generation or another switch.
    attached = sum(item['type'] == 'session.attach' for item in sent)
    await page.reload()
    await expect(page.get_by_role('button', name='New chat', exact=True)).to_be_enabled()
    await expect(toggle).to_be_checked()
    await command(page, 'worktree')
    current = dialog.get_by_role('button', name='sos/browser-parity', exact=False)
    await expect(current).to_be_enabled()
    await expect(current).to_contain_text(re.compile(r'\d+ (MB|GB)'))
    selected = Path(await current.get_attribute('title'))
    assert selected != project and selected.is_dir(), selected
    await expect(dialog.get_by_label('Select sos/browser-parity')).to_be_enabled()
    dirty = selected / 'uncommitted.txt'
    dirty.write_text('Do not delete dirty worktrees.\n')
    await dialog.get_by_title(str(project), exact=True).click()
    await expect(dialog).to_have_count(0)
    await command(page, 'worktree')
    await dialog.get_by_label('Select sos/browser-parity').check()
    await delete.click()
    cancel = dialog.get_by_role('button', name='Cancel', exact=True)
    await expect(cancel).to_be_focused()
    await cancel.click()
    await delete.click()
    await dialog.get_by_role('button', name='Confirm deletion').click()
    await expect(dialog.get_by_text('Discard uncommitted changes?')).to_be_visible()
    await cancel.click()
    assert not any(item['type'] == 'worktree.remove' for item in sent)
    assert dirty.read_text() == 'Do not delete dirty worktrees.\n'
    dirty.unlink()
    await delete.click()
    await dialog.get_by_role('button', name='Confirm deletion').click()
    await expect(dialog.get_by_text('1 deleted', exact=False)).to_be_visible()
    assert not selected.exists()
    subprocess.run(['git', '-C', str(project), 'show-ref', '--verify', 'refs/heads/sos/browser-parity'],
                   check=True, capture_output=True, timeout=5)
    await dialog.get_by_role('button', name='Close', exact=True).click()
    assert sum(item['type'] == 'worktree.create' for item in sent) == 1
    assert sum(item['type'] == 'session.attach' for item in sent) == attached
    await page.get_by_role('button', name='New chat', exact=True).click()
    await expect(toggle).not_to_be_checked()


async def check_turn_navigation(page, project, provider, sent):
    provider.navigation = True
    draft = page.get_by_label('Discussion draft', exact=True)
    toggle = page.get_by_role('switch', name='Slop mode', exact=True)
    first = page.locator('.user-message').filter(has_text='Create a navigation fixture.')
    undo = first.get_by_role('button', name='Undo this turn', exact=True)
    redo = page.get_by_role('button', name='Redo last turn', exact=True)
    confirmation = page.get_by_role('dialog', name='Confirm action', exact=True)
    await toggle.click()
    await expect(toggle).to_be_checked()
    await draft.fill('Create a navigation fixture.')
    await draft.press('Enter')
    await expect(page.get_by_role('button', name='Allow once', exact=True)).to_be_enabled(timeout=15000)
    await expect(undo).to_be_disabled()
    await expect(redo).to_have_count(0)
    await page.get_by_role('button', name='Allow once', exact=True).click()
    await expect(page.get_by_text('Navigation fixture is ready.', exact=True)).to_be_visible(timeout=15000)
    await expect(page.get_by_role('button', name='Cancel execution', exact=True)).to_have_count(0)
    await expect(page.get_by_role('button', name='New chat', exact=True)).to_be_enabled()
    target = project / 'navigation.txt'
    original = target.read_text()
    await expect(undo).to_be_enabled()
    await expect(redo).to_have_count(0)
    explain = page.get_by_role('button', name='Explain changes', exact=True)
    await explain.click()
    await expect(explain).to_have_attribute('aria-expanded', 'false')
    await expect(explain).to_be_enabled(timeout=15000)
    await explain.click()
    await expect(page.get_by_text('Added a fixture to exercise undo and redo.', exact=True)).to_be_visible()
    await explain.click()
    assert sum(item['type'] == 'changes.explain' for item in sent) == 1
    # Deep worktrees shorten the visible path, but the tooltip always identifies the workspace.
    await expect(page.get_by_role('button', name=f'Choose workspace: {project}', exact=True)).to_have_attribute('title', str(project))
    await draft.fill('Keep this navigation draft')
    before = sum(item['type'] == 'session.undo' for item in sent)
    await undo.click()
    await expect(confirmation.get_by_role('button', name='Cancel', exact=True)).to_be_focused()
    await confirmation.get_by_role('button', name='Cancel', exact=True).click()
    await expect(draft).to_have_value('Keep this navigation draft')
    assert target.read_text() == original
    assert sum(item['type'] == 'session.undo' for item in sent) == before
    target.write_text('An unrelated human edit.\n')
    await undo.click()
    await confirmation.get_by_role('button', name='Continue', exact=True).click()
    await expect(page.get_by_role('alert')).to_be_visible()
    await expect(draft).to_have_value('Keep this navigation draft')
    assert target.read_text() == 'An unrelated human edit.\n'
    await expect(page.get_by_text('Navigation fixture is ready.', exact=True)).to_be_visible()
    target.write_text(original)
    # A fast reply is still retractable, without navigating or replaying the previous write.
    await draft.fill('Retract this quick reply.')
    await draft.press('Enter')
    await expect(page.get_by_text('Navigation fixture is ready.', exact=True)).to_have_count(2)
    await draft.fill('New typing')
    await page.get_by_role('button', name=re.compile(r'^Undo · [1-5]s$')).click(timeout=5000)
    await expect(draft).to_have_value('Retract this quick reply.\nNew typing')
    await expect(page.get_by_text('Navigation fixture is ready.', exact=True)).to_have_count(1)
    await expect(redo).to_have_count(0)
    assert target.read_text() == original
    await draft.fill('A later turn excluded from the fork.')
    await draft.press('Enter')
    await expect(page.get_by_text('Navigation fixture is ready.', exact=True)).to_have_count(2)
    await expect(undo).to_be_enabled()
    await expect(explain).to_have_count(1)
    calls = provider.calls
    await first.get_by_role('button', name='Fork from this turn', exact=True).click()
    fork = page.get_by_role('heading', name='Fork: Browser implementation', exact=True)
    await expect(fork).to_be_visible()
    await expect(explain).to_have_count(0)
    await expect(page.get_by_text('A later turn excluded from the fork.', exact=True)).to_have_count(0)
    await expect(page.get_by_text('Navigation fixture is ready.', exact=True)).to_have_count(1)
    assert target.read_text() == original
    assert provider.calls == calls
    await page.get_by_role('button', name='Browser implementation', exact=True).first.click()
    await expect(page.get_by_text('A later turn excluded from the fork.', exact=True)).to_be_visible()
    await undo.click()
    await confirmation.get_by_role('button', name='Continue', exact=True).click()
    try:
        await expect(draft).to_have_value('Create a navigation fixture.')
    except AssertionError as failure:
        raise AssertionError({'alerts': await page.get_by_role('alert').all_text_contents(),
                              'requests': [item['type'] for item in sent[-8:]]}) from failure
    assert not target.exists()
    await expect(page.get_by_text('Navigation fixture is ready.', exact=True)).to_have_count(0)
    await redo.click()
    await confirmation.get_by_role('button', name='Continue', exact=True).click()
    await expect(draft).to_have_value('')
    await expect(page.get_by_text('Navigation fixture is ready.', exact=True)).to_have_count(1)
    assert target.read_text() == original
    await expect(redo).to_be_enabled()
    await redo.click()
    await expect(page.get_by_text('Navigation fixture is ready.', exact=True)).to_have_count(2)
    await expect(redo).to_have_count(0)
    assert provider.calls == calls, 'Undo/redo must never invoke the model or tools again'
    await page.reload()
    await expect(page.get_by_text('Navigation fixture is ready.', exact=True)).to_have_count(2)
    assert sum(item['type'] == 'session.redo' for item in sent) == 2
    assert provider.calls == calls
    await command(page, 'undo')
    await expect(draft).to_have_value('A later turn excluded from the fork.')
    await undo.click()
    await confirmation.get_by_role('button', name='Continue', exact=True).click()
    await expect(draft).to_have_value('Create a navigation fixture.')
    assert not target.exists()
    await page.get_by_role('button', name='New chat', exact=True).click()
    await page.get_by_role('dialog', name='Confirm action').get_by_role('button', name='Continue', exact=True).click()
    await expect(draft).to_have_value('')
    await expect(toggle).not_to_be_checked()
    provider.navigation = False
