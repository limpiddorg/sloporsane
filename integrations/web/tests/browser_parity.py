"""Parity journeys against the production page and an isolated real daemon."""
import asyncio
import json
from pathlib import Path
import sys

from playwright.async_api import expect
from browser_navigation import command

ROOT = Path(__file__).resolve().parents[3]


async def check_mcp_auth(page, project):
    peers = []
    config = project / '.sos/mcps.json'
    original = config.read_text()
    try:
        endpoints = {}
        for kind in ('http', 'oauth'):
            peer = await asyncio.create_subprocess_exec(sys.executable, '-B', str(ROOT / f'tests/fixtures/mcp_{kind}.py'),
                stdin=asyncio.subprocess.PIPE, stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.DEVNULL, cwd=project)
            peers.append(peer)
            ready = json.loads(await asyncio.wait_for(peer.stdout.readline(), 5))
            endpoints[kind] = ready.get('url') or f"http://127.0.0.1:{ready['port']}"
        data = json.loads(original)
        data['mcpServers'].update({
            'browser-token': {'url': endpoints['http'] + '/token', 'authentication': 'token', 'enabled': False},
            'browser-oauth': {'url': endpoints['oauth'] + '/mcp', 'authentication': 'oauth', 'enabled': False},
        })
        config.write_text(json.dumps(data))
        await command(page, 'mcps')
        mcps = page.get_by_role('dialog', name='MCP servers', exact=True)
        await expect(mcps.get_by_label('MCP server')).to_contain_text('browser-token')
        for name in ('browser-token', 'browser-oauth'):
            await mcps.get_by_label('MCP server').select_option(name)
            await mcps.get_by_role('button', name='Connect', exact=True).click()
            trust = page.get_by_role('dialog', name='Approve MCP configuration', exact=True)
            await trust.get_by_role('button', name='Approve and connect', exact=True).click()
            if name == 'browser-token':
                auth = page.get_by_role('dialog', name='MCP bearer token', exact=True)
                await expect(auth.get_by_label('Bearer token')).to_have_attribute('type', 'password')
                await auth.get_by_label('Bearer token').fill('fixture-token')
                await auth.get_by_role('button', name='Connect', exact=True).click()
            else:
                auth = page.get_by_role('dialog', name='MCP authorization', exact=True)
                await expect(auth.get_by_role('link', name='Open in Browser')).to_be_visible(timeout=15000)
                await auth.get_by_role('button', name='Close', exact=True).click()
                await expect(auth).to_have_count(0)
                await expect(mcps.get_by_role('button', name='Connect', exact=True)).to_be_enabled()
                await mcps.get_by_role('button', name='Connect', exact=True).click()
                await expect(auth.get_by_role('link', name='Open in Browser')).to_be_visible(timeout=15000)
                # Reload keeps the host flow, but cannot replay OAuth start or approval.
                await page.reload()
                await expect(page.get_by_label('Discussion draft', exact=True)).to_be_enabled(timeout=10000)
                await command(page, 'mcps')
                async with page.expect_popup() as popup:
                    await auth.get_by_role('link', name='Open in Browser').click(timeout=15000)
                authorization = await popup.value
                await authorization.wait_for_load_state()
                await authorization.close()
            await expect(mcps.get_by_role('button', name='Disconnect', exact=True)).to_be_enabled(timeout=15000)
            await mcps.get_by_role('button', name='Disconnect', exact=True).click()
            await expect(mcps.get_by_role('button', name='Connect', exact=True)).to_be_enabled()
        await mcps.get_by_role('button', name='Close', exact=True).click()
        await expect(mcps).to_have_count(0)
    finally:
        config.write_text(original)
        for peer in peers:
            if peer.returncode is None:
                peer.terminate()
            try:
                await asyncio.wait_for(peer.wait(), 5)
            except TimeoutError:
                peer.kill()
                await peer.wait()


async def check_parity(page, project, provider, provider_port, sent):
    provider.parity = True
    draft = page.get_by_label('Discussion draft', exact=True)
    dialog = lambda name: page.get_by_role('dialog', name=name, exact=True)

    print('Parity: production syntax worker under the native CSP', flush=True)
    worker = next((ROOT / 'build-ai/web-dist/assets').glob('syntax.worker-*.js')).name
    colors = await page.evaluate('''path => new Promise((resolve, reject) => {
      const worker = new Worker('/assets/' + path, {type:'module'});
      const timeout = setTimeout(() => { worker.terminate(); reject(new Error('Syntax worker timeout')); }, 5000);
      worker.onmessage = event => { clearTimeout(timeout); worker.terminate(); resolve(event.data); };
      worker.onerror = event => { clearTimeout(timeout); worker.terminate(); reject(new Error(event.message)); };
      worker.postMessage({code:'/* comment\\n<script>literal</script>\\n*/\\nconst x = 1;', path:'example.cpp'});
    })''', worker)
    assert 'hljs-comment' in colors[1] and '&lt;script&gt;' in colors[1]

    print('Parity: permission drafts and atomic settings', flush=True)
    await command(page, 'permissions')
    permissions = dialog('Settings')
    before = len([item for item in sent if item['type'] == 'permissions.select'])
    await permissions.get_by_role('radio', name='AI Check', exact=True).check()
    await permissions.get_by_role('button', name='Change model', exact=True).click()
    model = dialog('Change decision model')
    await model.get_by_label('API', exact=True).select_option('openai_decisions')
    await model.get_by_role('button', name='Continue', exact=True).click()
    await model.get_by_label('Endpoint URL', exact=True).fill(f'http://127.0.0.1:{provider_port}/decisions')
    await model.get_by_label('Model ID', exact=True).fill('decision-fixture')
    await model.get_by_label('API key', exact=True).fill('temporary-not-saved')
    await page.keyboard.press('Escape')
    await expect(model.get_by_label('API', exact=True)).to_be_visible()
    await model.get_by_role('button', name='Continue', exact=True).click()
    await expect(model.get_by_label('API key', exact=True)).to_have_value('')
    await model.get_by_label('API key', exact=True).fill('temporary-not-saved')
    await model.get_by_role('button', name='Use model', exact=True).click()
    await permissions.get_by_role('button', name='Close settings', exact=True).click()
    assert len([item for item in sent if item['type'] == 'permissions.select']) == before
    await command(page, 'permissions')
    await permissions.get_by_role('radio', name='AI Check', exact=True).check()
    await permissions.get_by_label('Minimum allow probability (%)').press('Home')
    await permissions.get_by_role('button', name='Save', exact=True).click()
    await expect(permissions).not_to_be_visible()
    saved = [item for item in sent if item['type'] == 'permissions.select'][-1]
    assert saved['confidence'] == 0 and saved['check_version'] == 1 and not saved['key']
    await command(page, 'permissions')
    await expect(permissions.get_by_label('Minimum allow probability (%)')).to_have_value('0')
    await permissions.get_by_role('radio', name='Ask before', exact=True).check()
    await permissions.get_by_role('button', name='Save', exact=True).click()
    await expect(permissions).not_to_be_visible()

    print('Parity: MCP trust, connect, disable without disconnect, disconnect', flush=True)
    config = project / '.sos' / 'mcps.json'
    config.parent.mkdir(parents=True, exist_ok=True)
    config.write_text(json.dumps({'mcpServers': {'browser-fixture': {
        'command': sys.executable, 'args': ['-B', str(ROOT / 'tests/fixtures/mcp_stdio.py')], 'enabled': False}}}))
    await command(page, 'mcps')
    mcps = dialog('MCP servers')
    await expect(mcps.get_by_role('button', name='Connect', exact=True)).to_be_enabled(timeout=10000)
    await mcps.get_by_role('button', name='Connect', exact=True).click()
    trust = dialog('Approve MCP configuration')
    await expect(trust).to_contain_text('browser-fixture')
    await trust.get_by_role('button', name='Approve and connect', exact=True).click()
    await expect(mcps.get_by_role('button', name='Disconnect', exact=True)).to_be_enabled(timeout=10000)
    await expect(mcps).to_contain_text('4 tools')
    await mcps.get_by_role('button', name='Enable', exact=True).click()
    await expect(mcps.get_by_role('button', name='Disable', exact=True)).to_be_enabled()
    await mcps.get_by_role('button', name='Disable', exact=True).click()
    await expect(mcps.get_by_role('button', name='Disconnect', exact=True)).to_be_enabled()
    await mcps.get_by_role('button', name='Disconnect', exact=True).click()
    await expect(mcps.get_by_role('button', name='Connect', exact=True)).to_be_enabled()
    await mcps.get_by_role('button', name='Close', exact=True).click()
    await expect(mcps).to_have_count(0)

    print('Parity: MCP token and real loopback OAuth, including cancellation', flush=True)
    await check_mcp_auth(page, project)

    print('Parity: custom provider lifecycle and full searchable model catalog', flush=True)
    await command(page, 'connect')
    accounts = dialog('Settings')
    await expect(accounts.get_by_role('button', name='Browser test', exact=False)).to_be_visible()
    await accounts.get_by_role('button', name='Add custom provider', exact=True).click()
    await accounts.get_by_label('Name', exact=True).fill('Disposable browser provider')
    await accounts.get_by_label('API base URL', exact=True).fill(f'http://127.0.0.1:{provider_port}/v1')
    await accounts.get_by_role('button', name='Create provider', exact=True).click()
    await expect(accounts.get_by_role('button', name='Delete provider', exact=True)).to_be_enabled()
    await accounts.get_by_role('button', name='Delete provider', exact=True).click()
    await dialog('Confirm action').get_by_role('button', name='Continue', exact=True).click()
    await expect(accounts.get_by_role('button', name='Disposable browser provider', exact=False)).to_have_count(0)
    await accounts.get_by_role('button', name='Close settings', exact=True).click()
    await expect(accounts).not_to_be_visible()
    provider.catalog = ['browser-test-model', 'browser-second-model', 'browser-third-model', 'browser-older-model']
    await command(page, 'model')
    catalog = dialog('Model catalog')
    await catalog.get_by_role('button', name='Refresh models').click()
    await expect(catalog.get_by_role('listitem')).to_have_count(4)
    await expect(catalog.get_by_role('listitem').first).to_contain_text('Browser test · Custom')
    await catalog.get_by_label('Search models', exact=True).fill('older')
    await expect(catalog.get_by_role('listitem')).to_have_count(1)
    await catalog.get_by_role('listitem').get_by_role('button').click()
    await catalog.get_by_label('Context limit', exact=True).fill('65536')
    await catalog.get_by_role('button', name='Select model', exact=True).click()
    await expect(catalog).to_have_count(0)
    await command(page, 'model')
    await catalog.get_by_label('Search models', exact=True).fill('older')
    await catalog.get_by_role('listitem').get_by_role('button').click()
    await expect(catalog.get_by_label('Context limit', exact=True)).to_have_value('65536')
    await catalog.get_by_role('button', name='Back to catalog', exact=True).click()
    await catalog.get_by_label('Search models', exact=True).fill('browser-test-model')
    await catalog.get_by_role('listitem').get_by_role('button').click()
    await catalog.get_by_label('Context limit', exact=True).fill('65536')
    await catalog.get_by_role('button', name='Select model', exact=True).click()
    await expect(catalog).to_have_count(0)

    print('Parity: pending message merge, successful dispatch and failure restoration', flush=True)
    toggle = page.get_by_role('switch', name='Slop mode', exact=True)
    await toggle.click()
    await expect(toggle).to_be_checked()
    await expect(toggle).to_be_enabled()
    provider.parity_ready = asyncio.Event()
    queue = page.get_by_role('button', name='Queue message', exact=True)
    await draft.fill('Hold the first parity response.')
    await draft.press('Enter')
    await expect(page.get_by_role('button', name='Cancel execution', exact=True)).to_be_visible(timeout=10000)
    await draft.fill('Queued one')
    await expect(queue).to_be_enabled()
    await draft.press('Enter')
    await expect(page.get_by_label('Pending message', exact=True)).to_be_visible()
    await draft.fill('Queued two')
    await expect(queue).to_be_enabled()
    await draft.press('Enter')
    await expect(draft).to_have_value('')
    queued = [item for item in sent if item['type'] == 'message.queue']
    assert queued[-1]['text'] == 'Queued one\nQueued two'
    assert queued[-1]['previousQueueId'] == queued[-2]['requestId']
    new_chat = page.get_by_role('button', name='New session', exact=True)
    await new_chat.click()
    await expect(page.get_by_label('Pending message', exact=True)).to_have_count(0)
    original = page.locator('.recent-session-row').filter(has=page.locator('#session-status-' + queued[-1]['sessionId']))
    await expect(original).to_have_attribute('data-activity', 'working')
    await original.locator('.recent-session').click()
    await expect(page.get_by_label('Pending message', exact=True)).to_be_visible()
    await page.reload()
    await expect(page.get_by_label('Pending message', exact=True)).to_be_visible(timeout=10000)
    await page.get_by_role('button', name='Restore pending draft', exact=True).click()
    await expect(draft).to_have_value('Queued one\nQueued two')
    assert next(item for item in reversed(sent) if item['type'] == 'message.unqueue')['previousQueueId'] == queued[-1]['requestId']
    await draft.press('Enter')
    await expect(page.get_by_label('Pending message', exact=True)).to_be_visible()
    await new_chat.click()
    await expect(page.get_by_label('Pending message', exact=True)).to_have_count(0)
    provider.parity_ready.set()
    await expect(original).to_have_attribute('data-activity', 'unseen', timeout=15000)
    await original.locator('.recent-session').click()
    await expect(page.get_by_label('Pending message', exact=True)).to_have_count(0, timeout=10000)
    await expect(page.get_by_role('button', name='Cancel execution', exact=True)).to_have_count(0, timeout=15000)
    await expect(page.get_by_text('Queued one\nQueued two', exact=True)).to_be_visible()
    await expect(page.get_by_role('button', name='Cancel execution', exact=True)).to_have_count(0, timeout=15000)
    await expect(page.get_by_role('switch', name='Slop mode', exact=True)).to_be_enabled()
    assert not any(item['type'] == 'message.send' and item['text'] == 'Queued one\nQueued two' for item in sent)
    provider.parity_ready = asyncio.Event()
    await draft.fill('Hold a rejected parity response.')
    await draft.press('Enter')
    try:
        await expect(page.get_by_role('button', name='Cancel execution', exact=True)).to_be_visible()
    except AssertionError as failure:
        raise AssertionError({'draft': await draft.input_value(), 'alerts': await page.get_by_role('alert').all_text_contents(),
                              'sent': [item.get('text') for item in sent if item['type'] == 'message.send'][-3:]}) from failure
    await draft.fill('Restore this pending message')
    await expect(queue).to_be_enabled()
    await draft.press('Enter')
    await expect(page.get_by_label('Pending message', exact=True)).to_be_visible()
    provider.parity_error = True
    provider.parity_ready.set()
    try:
        await expect(draft).to_have_value('Restore this pending message', timeout=15000)
    except AssertionError as failure:
        raise AssertionError({'alerts': await page.get_by_role('alert').all_text_contents(),
                              'pending': await page.get_by_label('Pending message', exact=True).all_text_contents(),
                              'sent': [item.get('text') for item in sent if item['type'] == 'message.send'][-5:]}) from failure
    assert not any(item['type'] == 'message.send' and item['text'] == 'Restore this pending message' for item in sent)
    provider.parity_error = False
    provider.parity_ready = None
    await draft.fill('')

    provider.parity_ready = asyncio.Event()
    await draft.fill('Hold for cancellation.')
    await draft.press('Enter')
    await expect(page.get_by_role('button', name='Cancel execution', exact=True)).to_be_visible()
    await draft.fill('Restore after cancellation')
    await expect(queue).to_be_enabled()
    await draft.press('Enter')
    await expect(page.get_by_label('Pending message', exact=True)).to_be_visible()
    await page.get_by_role('button', name='Cancel execution', exact=True).click()
    await dialog('Confirm action').get_by_role('button', name='Continue', exact=True).click()
    await expect(draft).to_have_value('Restore after cancellation', timeout=15000)
    provider.parity_ready.set()
    provider.parity_ready = None
    await draft.fill('')

    print('Parity: BTW, recap, compact, reload and resume preview', flush=True)
    await command(page, 'btw Explain the saved context')
    btw = dialog('BTW conversations')
    await expect(btw.get_by_text('The parity conversation is ready.', exact=True)).to_be_visible(timeout=15000)
    await btw.get_by_role('button', name='Close', exact=True).click()
    await command(page, 'recap')
    await expect(page.get_by_text('Conversation Recap', exact=True)).to_be_visible(timeout=15000)
    await expect(page.get_by_role('button', name='Cancel execution', exact=True)).to_have_count(0, timeout=15000)
    await command(page, 'compact')
    await expect(page.get_by_role('button', name='Cancel execution', exact=True)).to_have_count(0, timeout=15000)
    checkpoint = page.locator('.conversation-record[data-message-id]').get_by_role('button', name='Compaction', exact=True)
    await expect(checkpoint).to_have_attribute('aria-expanded', 'false')
    await checkpoint.click()
    await expect(page.locator('.live-compaction .rich-content')).to_be_visible()
    await page.reload()
    await expect(draft).to_be_enabled(timeout=10000)
    await expect(checkpoint).to_have_attribute('aria-expanded', 'false')
    await expect(page.get_by_role('button', name='btw-1 · completed', exact=True)).to_be_visible()
    await command(page, 'resume')
    resume = dialog('Resume Session')
    await expect(resume.get_by_label('Title · Last activity')).to_be_visible()
    await resume.get_by_role('radio').first.check()
    await expect(resume.locator('.request-preview p')).not_to_have_text('Loading…')
    await resume.get_by_role('button', name='Close', exact=True).click()

    print('Parity: clipboard images, folded pasted text and attachment inspection', flush=True)
    await draft.evaluate('''node => {
      const data = new DataTransfer();
      data.items.add(new File([new Uint8Array([0,1,2])], 'clipboard.png', {type:'image/png'}));
      node.dispatchEvent(new ClipboardEvent('paste', {bubbles:true, cancelable:true, clipboardData:data}));
    }''')
    await expect(page.get_by_role('button', name='View clipboard.png', exact=True)).to_be_visible()
    await page.get_by_role('button', name='View clipboard.png', exact=True).click()
    await expect(dialog('Attachment details')).to_contain_text('3 bytes')
    await dialog('Attachment details').get_by_role('button', name='Close', exact=True).click()
    await page.get_by_role('button', name='Remove clipboard.png', exact=True).click()
    await draft.evaluate('''node => {
      const data = new DataTransfer(); data.setData('text/plain', 'pasted line\\n'.repeat(12));
      node.dispatchEvent(new ClipboardEvent('paste', {bubbles:true, cancelable:true, clipboardData:data}));
    }''')
    await expect(page.get_by_role('button', name='View Pasted text (13 lines)', exact=True)).to_be_visible()
    await page.get_by_role('button', name='View Pasted text (13 lines)', exact=True).click()
    await expect(dialog('Attachment details').locator('pre')).to_have_text('pasted line\n' * 12)
    await dialog('Attachment details').get_by_role('button', name='Close', exact=True).click()
    await page.get_by_role('button', name='Remove Pasted text (13 lines)', exact=True).click()

    # A pasted slash is literal only for that draft, not for the next conversation.
    await draft.evaluate('''node => {
      const data = new DataTransfer(); data.setData('text/plain', '/literal pasted draft');
      node.dispatchEvent(new ClipboardEvent('paste', {bubbles:true, cancelable:true, clipboardData:data}));
    }''')
    await draft.fill('/literal pasted draft')
    await page.get_by_role('button', name='New session', exact=True).click()
    await dialog('Confirm action').get_by_role('button', name='Continue', exact=True).click()
    await expect(toggle).to_be_checked()
    await toggle.click()
    await expect(toggle).not_to_be_checked()
    await expect(draft).to_have_value('')
    await command(page, 'permissions')
    await expect(permissions).to_be_visible()
    await permissions.get_by_role('button', name='Close settings', exact=True).click()
    provider.parity = False
    print('Parity journeys passed', flush=True)
