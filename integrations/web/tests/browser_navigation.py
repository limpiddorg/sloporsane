"""Worktree, turn and flow navigation on the production UI and real daemon."""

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
    await expect(page.get_by_role('button', name='New session', exact=True)).to_be_enabled()
    # This empty session must survive refresh without attach, generation or another switch.
    attached = sum(item['type'] == 'session.attach' for item in sent)
    await page.reload()
    await expect(page.get_by_role('button', name='New session', exact=True)).to_be_enabled()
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
    await page.get_by_role('button', name='New session', exact=True).click()
    await expect(toggle).to_be_checked()


async def check_turn_navigation(page, project, provider, sent):
    provider.navigation = True
    draft = page.get_by_label('Discussion draft', exact=True)
    toggle = page.get_by_role('switch', name='Slop mode', exact=True)
    first = page.locator('.user-message').filter(has_text='Create a navigation fixture.')
    undo = first.get_by_role('button', name='Undo this turn', exact=True)
    redo = page.get_by_role('button', name='Redo last turn', exact=True)
    confirmation = page.get_by_role('dialog', name='Confirm action', exact=True)
    await expect(toggle).to_be_checked()
    await draft.fill('Create a navigation fixture.')
    await draft.press('Enter')
    await expect(page.get_by_role('button', name='Allow once', exact=True)).to_be_enabled(timeout=15000)
    await expect(undo).to_be_disabled()
    await expect(redo).to_have_count(0)
    await page.get_by_role('button', name='Allow once', exact=True).click()
    await expect(page.get_by_text('Navigation fixture is ready.', exact=True)).to_be_visible(timeout=15000)
    await expect(page.get_by_role('button', name='Cancel execution', exact=True)).to_have_count(0)
    await expect(page.get_by_role('button', name='New session', exact=True)).to_be_enabled()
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
    await page.get_by_role('button', name='New session', exact=True).click()
    await page.get_by_role('dialog', name='Confirm action').get_by_role('button', name='Continue', exact=True).click()
    await expect(draft).to_have_value('')
    await expect(toggle).to_be_checked()
    await toggle.click()
    await expect(toggle).not_to_be_checked()
    provider.navigation = False


async def check_flow_editor(page, command):
    graph = page.get_by_role('group', name='Flow nodes')
    links = graph.locator('.diagram > svg path')
    add = page.get_by_role('button', name='Add node', exact=True)
    menu = page.get_by_role('menu', name='Add node')
    settings = page.get_by_role('dialog', name='Node settings')
    done = settings.get_by_role('button', name='Done')
    save = page.get_by_role('button', name='Save flow')

    def button(name):
        return graph.get_by_role('button', name=name, exact=True)

    async def check_settings(name, is_input):
        await expect(settings.get_by_label('Name', exact=True)).to_have_value(name)
        await expect(settings.get_by_role('button', name='Choose icon and color')).to_be_visible()
        await expect(settings.get_by_role('switch')).to_have_count(0)
        await expect(settings.get_by_text('Input node', exact=True)).to_have_count(0)
        await expect(settings).not_to_contain_text('Disconnect this node to change its type.')
        await expect(settings.get_by_label('Instructions', exact=True)).to_have_count(0 if is_input else 1)
        await expect(settings.get_by_role('group', name='Agent mode')).to_have_count(0 if is_input else 1)
        for channel in ('Push notifications', 'Receive in Inbox'):
            group = settings.get_by_role('group', name=channel)
            await expect(group.get_by_role('checkbox')).to_have_count(0 if is_input else 3)
        await expect(settings.get_by_label('Show activity while running')).to_have_count(0 if is_input else 1)

    async def check_entry_settings():
        for name in ('Input', 'Implement'):
            await button(name).click()
            await check_settings(name, name == 'Input')
            await done.click()

    async def insert(kind):
        await add.click()
        await menu.get_by_role('menuitem', name=kind, exact=True).click()

    async def agent(name, mode='Slop'):
        await check_settings('New agent', False)
        await settings.get_by_label('Name', exact=True).fill(name)
        picker = settings.get_by_role('group', name='Agent mode')
        await expect(picker.get_by_role('radio', name='Slop')).to_be_checked()
        if mode != 'Slop':
            await picker.get_by_text(mode, exact=True).click()
            await expect(picker.get_by_role('radio', name=mode)).to_be_checked()
        await page.get_by_label('Instructions', exact=True).fill(f'Report the {name} verdict.')
        await done.click()

    async def toggle_entry():
        await button('Output from Input').click()
        await expect(button('Input of Input')).to_have_count(0)
        await button('Input of Implement').click()

    # Keep the composer in Sane. Only the Tests agent should ask for permission to write.
    await expect(page.get_by_role('switch', name='Slop mode', exact=True)).not_to_be_checked()
    await page.get_by_role('button', name='New flow', exact=True).click()
    await page.get_by_label('Flow name', exact=True).fill('Browser delivery')
    await expect(graph.locator('.node')).to_have_count(2)
    await expect(links).to_have_count(0)
    await add.click()
    await expect(menu.get_by_role('menuitem')).to_have_text(['Input', 'Agent', 'Human validation', 'Switch'])
    await page.keyboard.press('Escape')
    await expect(menu).to_have_count(0)
    await expect(settings).to_have_count(0)
    await expect(graph.locator('.node')).to_have_count(2)
    await button('New agent').click()
    await agent('Implement')
    await check_entry_settings()
    await save.click()
    await expect(page.get_by_role('alert')).to_contain_text('Connect an input node')
    await toggle_entry()
    await insert('Input')
    await check_settings('Input', True)
    await settings.get_by_label('Name', exact=True).fill('Spare')
    await done.click()
    await expect(graph.locator('.node')).to_have_count(3)
    await expect(links).to_have_count(1)
    await insert('Agent')
    await agent('Tests')
    await expect(graph.locator('.node')).to_have_count(4)
    await expect(links).to_have_count(1)
    await check_entry_settings()
    await toggle_entry()
    await expect(links).to_have_count(0)
    await check_entry_settings()
    await save.click()
    await expect(page.get_by_role('alert')).to_contain_text('Connect an input node')
    await button('Spare').click()
    await settings.get_by_role('button', name='Remove node').click()
    await toggle_entry()
    for name, mode in [('Review', 'Sane'), ('Handoff', 'Slop')]:
        await insert('Agent')
        await agent(name, mode)
    for source, target in [('Implement', 'Tests'), ('Implement', 'Review'), ('Tests', 'Handoff'), ('Review', 'Handoff')]:
        await button(f'Success from {source}').click()
        await button(f'Input of {target}').click()
    await save.click()
    await check_settings('Implement', False)
    await settings.get_by_role('button', name='Select model').click()
    catalog = page.get_by_role('dialog', name='Model catalog')
    await catalog.get_by_role('button', name='browser-test-model').click()
    await catalog.get_by_label('Context limit', exact=True).fill('65536')
    await catalog.get_by_role('button', name='Select model').click()
    await done.click()
    await button('Handoff').click()
    await expect(settings.get_by_role('button', name='Select model')).to_have_text('Same as input node')
    conditions = settings.get_by_role('region', name='When to trigger')
    await expect(conditions.get_by_role('button', name='Increase results from Tests')).to_be_visible()
    await expect(conditions.get_by_role('button', name=re.compile('Trigger scope|Same task|Across tasks'))).to_have_count(0)
    await done.click()
    await save.click()
    flow = page.get_by_role('navigation', name='Flows').get_by_role('button', name='Browser delivery')
    await expect(flow).to_have_attribute('aria-current', 'page')
    assert (await flow.bounding_box())['height'] < 48
    saved = next(item for item in (await command('flow.list'))['state']['flows'] if item['name'] == 'Browser delivery')
    nodes = {node['name']: node for node in saved['stages'][0]}
    assert nodes['Implement']['selection']['model'] == 'browser-test-model'
    assert all('selection' not in nodes[name] for name in ('Input', 'Tests', 'Review', 'Handoff'))
    assert [name for name, node in nodes.items() if node.get('input')] == ['Input']
    assert {name: [(r['agentId'], r['event']) for r in node['rules']] for name, node in nodes.items()} == {
        'Input': [], 'Implement': [(nodes['Input']['id'], 'input')],
        'Tests': [(nodes['Implement']['id'], 'success')], 'Review': [(nodes['Implement']['id'], 'success')],
        'Handoff': [(nodes['Tests']['id'], 'success'), (nodes['Review']['id'], 'success')],
    }
    edit = page.get_by_role('button', name='Edit flow')
    await edit.click()
    await expect(links).to_have_count(5)
    await expect(button('Output from Input')).to_be_visible()
    await expect(button('Success from Tests')).to_be_visible()
    await page.get_by_role('button', name='Cancel', exact=True).click()

    # A saved graph without explicit inputs must still start at Implement only.
    legacy = [dict(nodes['Implement'], rules=[]), nodes['Tests']]
    await command('flow.save', flow=dict(saved, id='', name='Legacy entry', stages=[legacy]))
    await page.get_by_role('navigation', name='Flows').get_by_role('button', name='Legacy entry').click()
    await edit.click()
    await expect(links).to_have_count(2)
    await button('Output from Input').click()
    await expect(button('Input of Implement')).to_have_attribute('title', 'Disconnect from Implement')
    await expect(button('Input of Tests')).to_have_attribute('title', 'Connect to Tests')
    await page.get_by_role('button', name='Cancel', exact=True).click()
    await flow.click()
    return flow, nodes, saved


async def check_flow_navigation(page, project, command):
    flow, nodes, saved = await check_flow_editor(page, command)
    # Wait for both verdicts before Handoff starts.
    nodes['Handoff']['trigger']['op'] = 'and'
    await command('flow.save', flow=saved)
    entry = page.get_by_role('button', name='Input', exact=True)
    add_task = page.get_by_role('button', name='Add task', exact=True)
    activity = page.get_by_role('group', name='Flow activity')
    heading = activity.get_by_role('heading')
    await expect(entry).to_have_attribute('aria-pressed', 'true')
    await expect(heading).to_have_accessible_name('Tasks 0')
    await expect(page.get_by_role('tablist')).to_have_count(0)
    await expect(page.get_by_text('No tasks yet.', exact=True)).to_be_visible()
    await expect(page.get_by_text('All Jobs', exact=False)).to_have_count(0)
    await expect(add_task).to_be_visible()
    await page.get_by_role('button', name='Show Implement jobs').click()
    await expect(entry).to_have_attribute('aria-pressed', 'false')
    await expect(add_task).to_have_count(0)
    await entry.click()
    await expect(entry).to_have_attribute('aria-pressed', 'true')
    await expect(page.get_by_text('No tasks yet.', exact=True)).to_be_visible()
    await add_task.click()
    dialog = page.get_by_role('dialog', name='Add task')
    await expect(dialog.locator('form')).to_have_text('What needs to be done?')
    await expect(dialog.get_by_role('button')).to_have_text(['Cancel', 'Add task'])
    request = dialog.get_by_label('What needs to be done?')
    await request.fill('Discard this task.')
    await dialog.get_by_role('button', name='Cancel').click()
    await add_task.click()
    await expect(request).to_have_value('')
    await request.fill('Deliver the browser fixture.')
    await dialog.get_by_role('button', name='Add task').click()

    def run(name, status='Success'):
        return page.get_by_role('button', name=re.compile(rf'^{name} · #.* · {status}$'))

    draft = page.get_by_label('Discussion draft', exact=True)
    conversation = page.locator('.conversation')

    async def check_context(*sources):
        history = page.get_by_role('region', name='Conversation history')
        previous = history.get_by_role('button', name='Previous context', exact=True)
        await expect(previous).to_have_attribute('aria-expanded', 'false')
        await expect(conversation.get_by_text('Deliver the browser fixture.', exact=True)).to_be_visible()
        await expect(history.locator('.flow-input')).to_have_count(0)
        await previous.click()
        await expect(history.locator('.flow-input > strong')).to_have_text(list(sources))
        await expect(history.locator('.flow-input p')).to_have_text([f'{source} result.' for source in sources])

    # Fork the running session before approving its tool. The fork gets no pending tool or later reply.
    target = project / 'flow-test.txt'
    allow = page.get_by_role('button', name='Allow once', exact=True)
    task = page.get_by_role('button', name=re.compile(r'^Input #1 Deliver the browser fixture\.'))
    await task.click()
    await expect(run('Jobs Review')).to_be_enabled(timeout=15000)
    await expect(run('Jobs Handoff')).to_have_count(0)
    await expect(heading).to_have_accessible_name('Tasks 1')
    await expect(entry).to_have_attribute('aria-pressed', 'true')
    await expect(run('Jobs Tests', 'Running')).to_be_visible()
    await expect(task).to_contain_text('3 jobs')
    await expect(page.get_by_text('Triggered by', exact=True)).to_have_count(0)
    await expect(page.get_by_text('Triggered', exact=True)).to_have_count(0)
    await page.get_by_role('button', name='Show Handoff jobs').click()
    await expect(heading).to_have_accessible_name('Jobs 0')
    await expect(page.get_by_text('No jobs in this tab.', exact=True)).to_be_visible()
    review = page.get_by_role('button', name='Show Review jobs')
    await review.click()
    await expect(heading).to_have_accessible_name('Jobs 1')
    await expect(review).to_have_attribute('aria-pressed', 'true')
    await expect(page.get_by_role('tab', selected=True)).to_have_accessible_name('Running 0')
    await expect(run('Review')).to_have_count(0)
    await page.get_by_role('tab', name='Success 1', exact=True).click()
    await expect(run('Review')).to_be_visible()
    await expect(run('Tests', 'Running')).to_have_count(0)
    await page.get_by_role('button', name='Show Tests jobs').click()
    await expect(heading).to_have_accessible_name('Jobs 1')
    await expect(activity.get_by_role('status')).to_have_accessible_name('1 running')
    await expect(page.get_by_role('tab', selected=True)).to_have_accessible_name('Running 1')
    await expect(run('Tests', 'Running')).to_be_visible()
    await expect(page.get_by_role('button', name=re.compile(r'^Triggered '))).to_have_count(0)
    await expect(run('Review')).to_have_count(0)
    await expect(page.get_by_text('Triggered by', exact=True)).to_have_count(0)
    run_rows = page.locator('.recent-session-title').filter(has_text=re.compile(r'^(Implement|Tests|Review|Handoff) · #'))
    await expect(run_rows).to_have_count(0)
    await entry.click()
    await expect(page.get_by_role('tablist')).to_have_count(0)
    await expect(run('Tests', 'Running')).to_have_count(0)
    await task.click()
    await run('Jobs Tests', 'Running').click()
    await check_context('Implement')
    await expect(allow).to_be_enabled(timeout=15000)
    await expect(conversation.get_by_role('img', name='Slop', exact=True)).to_have_count(2)
    await page.get_by_role('button', name='Fork to chat').click()
    await expect(page.get_by_role('heading', name='Fork: Tests')).to_be_visible()
    await expect(draft).to_be_enabled()
    await expect(allow).to_have_count(0)
    assert not target.exists()
    await flow.click()
    await task.click()
    await run('Jobs Tests', 'Running').click()
    await allow.click()
    await expect(conversation.get_by_text('Tests result.', exact=True)).to_be_visible(timeout=15000)
    assert target.read_text() == 'Tests agent fixture.\n'
    await flow.click()
    await task.click()
    await expect(run('Jobs Handoff')).to_be_enabled(timeout=15000)
    await expect(run_rows).to_have_count(0)
    await page.get_by_role('button', name=re.compile(r'^Fork: Tests · #')).click()
    await check_context('Implement')
    await expect(conversation).not_to_contain_text('Tests result.')
    await flow.click()
    await task.click()
    await page.get_by_role('button', name='Previous step').click()
    await run('Jobs Tests').click()
    await expect(conversation.get_by_text('Tests result.', exact=True)).to_be_visible()
    await expect(draft).to_have_count(0)
    await check_context('Implement')

    # Follow the outgoing edge to the join, then a different incoming edge back to Review.
    triggers = page.get_by_role('button', name='Triggers', exact=True)
    menu = page.get_by_role('menu', name='Triggers', exact=True)
    await triggers.click()
    await expect(menu.get_by_text('Triggered by', exact=True)).to_be_visible()
    await expect(menu.get_by_text('Triggered', exact=True)).to_be_visible()
    await menu.get_by_role('menuitem', name='Handoff #').click()
    await expect(conversation.get_by_text('Handoff result.', exact=True)).to_be_visible()
    # The shared ancestor is shown once; Review completed before the pending Tests approval.
    await check_context('Implement', 'Review', 'Tests')
    await triggers.click()
    await expect(menu.get_by_role('menuitem', name='Implement #')).to_have_count(0)
    await menu.get_by_role('menuitem', name='Review #').click()
    await expect(page.get_by_role('heading', name='Review #')).to_be_visible()
    await expect(conversation.get_by_text('Review result.', exact=True)).to_be_visible()
    await check_context('Implement')
    await expect(conversation.get_by_role('img', name='Sane', exact=True)).to_have_count(2)

    await page.get_by_role('button', name='Fork to chat').click()
    await expect(page.get_by_role('heading', name='Fork: Review')).to_be_visible()
    await expect(conversation.get_by_text('Review result.', exact=True)).to_be_visible()
    await check_context('Implement')
    await expect(triggers).to_have_count(0)
    await draft.fill('Continue in the fork only.')
    await draft.press('Enter')
    await expect(conversation.get_by_text('Independent chat reply.', exact=True)).to_be_visible(timeout=15000)
    # Only the historical flow turn uses compact glyphs, not the new chat turn.
    glyphs = conversation.locator('.user-message .mode-glyph')
    await expect(glyphs).to_have_count(2)
    assert (await glyphs.first.bounding_box())['width'] < (await glyphs.last.bounding_box())['width']
    await flow.click()
    await task.click()
    await page.get_by_role('button', name='Previous step').click()
    await run('Jobs Review').click()
    await expect(conversation.get_by_text('Review result.', exact=True)).to_be_visible()
    await expect(conversation).not_to_contain_text('Continue in the fork only.')
    await expect(conversation).not_to_contain_text('Independent chat reply.')
    await expect(draft).to_have_count(0)
    await page.get_by_role('button', name='New session', exact=True).click()
    await expect(draft).to_be_enabled()
