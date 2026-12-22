"""Deterministic local Chat Completions provider for the real-daemon browser test."""

import asyncio
import json
import re
from aiohttp import web


class LocalProvider:
    def __init__(self):
        self.objective = False
        self.plan = False
        self.calls = 0
        self.construction = 0
        self.large_diff = False
        self.navigation = False
        self.navigation_writes = 0
        self.parity = False
        self.parity_ready: asyncio.Event | None = None
        self.parity_error = False
        self.catalog = ['browser-test-model', 'browser-second-model', 'browser-third-model', 'browser-older-model']
        self.catalog_error = False
        self.catalog_ready: asyncio.Event | None = None
        self.review_ready: asyncio.Event | None = None
        self.review_error = False
        self.review_reply = 'Review found no further changes necessary.'
        self.propose_revision = False
        self.fixture_plan = {'steps': [{'title': 'Create the fixture',
            'objective': 'Create a small file through the normal isolated implementation.',
            'substeps': [{'title': 'Write the fixture', 'intention': 'Make the requested file available.',
                          'changes': 'Create feature.txt with fixed text.'}],
            'validation': ['The fixed-text fixture needs no command; inspect its preserved diff.']}]}

    async def models(self, request):
        if self.catalog_ready:
            await self.catalog_ready.wait()
        if self.catalog_error:
            raise web.HTTPServiceUnavailable(text='Catalog unavailable')
        return web.json_response({'data': [{'id': model} for model in self.catalog]})

    async def complete(self, request):
        body = await request.json()
        self.calls += 1
        tools = {item['function']['name'] for item in body.get('tools', [])}
        messages = body['messages']
        instructions = '\n'.join(str(item['content']) for item in messages if item['role'] == 'system')
        content, calls = 'Review found no further changes necessary.', []

        def tool(name, arguments):
            calls.append({'id': f'call-{self.calls}-{len(calls)}', 'type': 'function',
                          'function': {'name': name, 'arguments': json.dumps(arguments)}})

        if 'Generate a short session title' in str(messages[0].get('content')):
            content = 'Browser implementation'
        elif role := re.search(r'Report the (\w+) verdict\.', instructions):
            if role[1] == 'Tests' and not any(message['role'] == 'tool' for message in messages):
                tool('write', {'filePath': 'flow-test.txt', 'content': 'Tests agent fixture.\n'})
            if role[1] == 'Handoff':
                prompt = '\n'.join(str(message['content']) for message in messages if message['role'] == 'user')
                assert 'Tests result.' in prompt and 'Review result.' in prompt and 'Implement result.' not in prompt
            content = json.dumps({'success': True, 'output': f'{role[1]} result.'})
        elif 'Continue in the fork only.' in str(messages[-1].get('content')):
            # A fork must retain history but drop the agent's run-only instructions.
            content = 'Independent chat reply.'
        elif self.parity:
            if self.parity_ready:
                await self.parity_ready.wait()
            if self.parity_error:
                return web.json_response({'error': {'message': 'Controlled rejection', 'type': 'invalid_request_error'}}, status=400)
            content = 'The parity conversation is ready.'
        elif self.navigation:
            if not tools:
                content = 'Added a **fixture** to exercise undo and redo.'
            elif not self.navigation_writes:
                self.navigation_writes += 1
                tool('write', {'filePath': 'navigation.txt', 'content': 'Created once for undo and redo.\n'})
            else:
                content = 'Navigation fixture is ready.'
        elif 'complete_implementation_step' in tools:
            self.construction += 1
            if self.large_diff and self.construction == 1:
                tool('read', {'filePath': 'large-diff.txt', 'limit': 1})
            elif self.construction == (2 if self.large_diff else 1):
                if self.large_diff:
                    anchor = re.search(r'\[.*large-diff\.txt#[A-F0-9]{32}\]', messages[-1]['content'])
                    assert anchor and '1: Before marker' in messages[-1]['content']
                    tool('edit', {'edits': f'{anchor[0]}\nPUT 1\n+After marker',
                                  'explanation': 'Change one short line next to a large line of historical context.'})
                else:
                    tool('write', {'filePath': 'feature.txt', 'content': 'Created in an isolated implementation.\n',
                                   'explanation': 'Add the requested browser integration fixture.'})
                tool('report_implementation_progress', {'substep': 0, 'status': 'completed', 'explanation': 'Created the requested fixture.'})
                tool('report_implementation_progress', {'substep': None, 'status': 'validating', 'explanation': 'The exact fixture contents require no additional command.'})
                tool('complete_implementation_step', {'explanation': 'The fixture is ready for human inspection.',
                      'substeps': [{'explanation': 'Created feature.txt.'}], 'conclusion': 'The requested fixture is complete.'})
            else:
                content = 'Unexpected additional construction call.'
        elif 'submit_implementation_plan' in tools:
            if not self.plan:
                self.plan = True
                tool('submit_implementation_plan', self.fixture_plan)
            else:
                content = 'The implementation plan is ready.'
        elif 'submit_objective_plan' in tools:
            if not self.objective:
                self.objective = True
                tool('submit_objective_plan', {'plan': 'Create feature.txt with a fixed line, then inspect and validate the isolated result.', 'stack': 'Plain text'})
            else:
                content = 'The objective is ready for implementation planning.'
        else:
            if self.review_ready:
                await self.review_ready.wait()
            if self.review_error:
                return web.json_response({'error': {'message': 'Review provider rejected this request.',
                    'type': 'invalid_request_error', 'code': 'invalid_request_error'}}, status=400)
            if self.propose_revision:
                self.propose_revision = False
                tool('propose_implementation_revision', {'request': 'Clarify the fixture plan before import.',
                    'plan': self.fixture_plan, 'retained_steps': [0], 'substep_owners': [[0]]})
            else:
                content = self.review_reply
        message = {'role': 'assistant', 'content': None if calls else content}
        if calls:
            message['tool_calls'] = calls
        return web.json_response({'id': f'chat-{self.calls}', 'choices': [{'message': message, 'finish_reason': 'tool_calls' if calls else 'stop'}],
                                  'usage': {'prompt_tokens': 100, 'completion_tokens': 20}})

    def app(self):
        app = web.Application()
        app.router.add_get('/v1/models', self.models)
        app.router.add_post('/v1/chat/completions', self.complete)
        return app
