"""Real daemon + local OpenAI-compatible server, with isolated XDG storage."""

import asyncio
import json
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

from textual.widgets import Input, OptionList

from sos_tui.client import DaemonClient
from sos_tui.app import SosApp
from sos_tui.message_input import MessageInput
from sos_tui.history_transfer import HistoryTransfer


DAEMON = Path(__file__).resolve().parents[3] / "build-ai/bin/sosd"


@unittest.skipUnless(DAEMON.is_file(), "Build build-ai/bin/sosd first")
class CustomProviderDaemonTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.directory = tempfile.TemporaryDirectory(prefix="sos-custom-", dir="/tmp")
        self.addCleanup(self.directory.cleanup)
        self.root = Path(self.directory.name)
        (self.root / "sample.txt").write_text("A local tool result", encoding="utf-8")
        self.requests = []
        self.http = await asyncio.start_server(self.serve_http, "127.0.0.1", 0)
        self.addAsyncCleanup(self.close_http)
        self.base_url = f"http://127.0.0.1:{self.http.sockets[0].getsockname()[1]}/v1"
        self.environment = {**os.environ, **{f"XDG_{kind}_HOME": str(self.root / kind.lower())
                                           for kind in ("STATE", "CONFIG", "DATA", "CACHE")}}
        self.processes = []
        self.addAsyncCleanup(self.close_daemons)
        self.client = None
        await self.start_daemon()

    async def close_http(self):
        self.http.close()
        await self.http.wait_closed()

    async def close_daemons(self):
        if self.client:
            await self.client.close()
        for process in self.processes:
            if process.returncode is None:
                process.terminate()
            await asyncio.wait_for(process.wait(), 5)

    async def start_daemon(self):
        path = str(self.root / "daemon.sock")
        process = await asyncio.create_subprocess_exec(str(DAEMON), path, str(self.root / "sessions"),
                                                      env=self.environment, stdout=asyncio.subprocess.DEVNULL,
                                                      stderr=asyncio.subprocess.DEVNULL)
        self.processes.append(process)
        for _ in range(100):
            if Path(path).exists():
                break
            await asyncio.sleep(0.02)
        self.client = DaemonClient(path)
        await self.client.connect_existing()
        await self.command({"type": "integration.configure", "workspace": str(self.root), "mode": "sane"})

    async def serve_http(self, reader, writer):
        try:
            header = (await reader.readuntil(b"\r\n\r\n")).decode()
            length = next((int(line.split(":", 1)[1]) for line in header.splitlines()
                           if line.lower().startswith("content-length:")), 0)
            body = json.loads(await reader.readexactly(length)) if length else None
            self.requests.append((header, body))
            if header.startswith("GET /v1/models "):
                response = {"data": [{"id": "local-model"}]}
            elif header.startswith("POST /v1/chat/completions "):
                if getattr(self, 'both_started', None) and body.get('tools') and not any(
                        tool['function']['name'] == 'create_subsession' for tool in body['tools']):
                    # The first delegate cannot return until the second one is actually generating.
                    await asyncio.wait_for(self.both_started.wait(), 5)
                response = self.generation_reply(body, responses=False)
            elif header.startswith("POST /v1/responses "):
                response = self.generation_reply(body, responses=True)
            else:
                response = {"error": "Unexpected endpoint"}
            data = json.dumps(response).encode()
            writer.write(f"HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {len(data)}\r\nConnection: close\r\n\r\n".encode() + data)
            await writer.drain()
        finally:
            writer.close()
            await writer.wait_closed()

    def generation_reply(self, body, *, responses):
        items = body["input" if responses else "messages"]
        if "Generate a short session title" in str(items[0].get("content")):
            text = "Local test"
        elif not body.get("tools"):
            text = "Summary of the local file inspection."
        elif any(item.get("type") == "function_call_output" or item.get("role") == "tool" for item in items):
            text = "Read the local file successfully."
        else:
            text = None
        function = {"name": "read", "arguments": json.dumps({"filePath": str(self.root / "sample.txt")})}
        sequence = len(self.requests)
        if responses:
            item = ({"type": "message", "id": f"msg-{sequence}", "role": "assistant",
                     "content": [{"type": "output_text", "text": text}]} if text else
                    {"type": "function_call", "id": f"fc-{sequence}", "call_id": "call-read", **function})
            return {"id": f"resp-{sequence}", "status": "completed", "output": [item],
                    "usage": {"input_tokens": 100, "output_tokens": 20}}
        message = {"role": "assistant", "content": text}
        if not text:
            message["tool_calls"] = [{"id": "call-read", "type": "function", "function": function}]
        return {"id": f"chat-{sequence}", "choices": [{"message": message, "finish_reason": "stop" if text else "tool_calls"}],
                "usage": {"prompt_tokens": 100, "completion_tokens": 20}}

    async def receive_until(self, predicate):
        events = []
        for _ in range(100):
            event = await asyncio.wait_for(self.client.receive(), 10)
            events.append(event)
            self.assertNotEqual(event["type"], "request.failed", event)
            self.assertNotEqual(event["type"], "execution.failed", event)
            if predicate(event):
                return event, events
        self.fail("Expected daemon event not received")

    async def command(self, payload):
        request_id = f"request-{len(self.requests)}-{payload['type']}"
        await self.client.send({**payload, "requestId": request_id})
        reply, _ = await self.receive_until(lambda event: event.get("requestId") == request_id)
        return reply

    async def test_tool_loop_compaction_restart_resume_and_delete(self):
        await self.exercise_provider()

    async def test_responses_tool_loop_compaction_restart_resume_and_delete(self):
        await self.exercise_provider("responses")

    async def test_parallel_subsessions_follow_up_and_history(self):
        self.both_started = asyncio.Barrier(2)
        original = self.generation_reply
        parent_requests = []
        child_requests = []

        def generate(body, *, responses):
            if not body.get('tools'):
                return original(body, responses=responses)
            sequence = len(self.requests)
            messages = body['messages']
            calls = []
            if any(tool['function']['name'] == 'create_subsession' for tool in body['tools']):
                parent_requests.append(messages)
                context = str(messages)
                if len(parent_requests) == 1:
                    calls = [('create_subsession', {'name': name, 'message': 'Inspect ' + name}) for name in ('Alpha', 'Beta')]
                elif 'Resume delegation' in context and 'Check again' not in context:
                    calls = [('send_message_to_subsession', {'id': 'sub_1', 'message': 'Check again'})]
                elif 'Alpha result' in context and 'Beta result' in context and 'read_subsession' not in context:
                    calls = [('read_subsession', {'id': 'sub_1', 'last_messages': 1}),
                             ('send_message_to_subsession', {'id': 'sub_1', 'message': 'Follow up'})]
                answer = 'Finished' if 'Follow-up result' in context else 'Waiting for replies.'
            else:
                child_requests.append(messages)
                self.both_started = None
                context = str(messages)
                if 'Check again' in context:
                    answer = 'Resumed result'
                elif 'Follow up' in context:
                    answer = 'Follow-up result'
                elif 'Inspect Alpha' in context:
                    if not any(m['role'] == 'tool' for m in messages):
                        calls = [('read', {'filePath': str(self.root / 'sample.txt')})]
                    answer = 'Alpha result'
                else:
                    if not any(m['role'] == 'tool' for m in messages):
                        calls = [('write', {'filePath': str(self.root / 'not-allowed.txt'), 'content': 'Forbidden'})]
                    answer = 'Beta result'
            message = {'role': 'assistant', 'content': None if calls else answer}
            if calls:
                message['tool_calls'] = [{'id': f'call-{sequence}-{i}', 'type': 'function',
                    'function': {'name': name, 'arguments': json.dumps(args)}} for i, (name, args) in enumerate(calls)]
            return {'id': f'chat-{sequence}', 'choices': [{'message': message, 'finish_reason': 'tool_calls' if calls else 'stop'}]}

        self.generation_reply = generate
        created = await self.command({'type': 'provider.create', 'name': 'Local test', 'base_url': self.base_url})
        await self.command({'type': 'provider.select', 'provider': created['created_provider']})
        await self.client.send({'type': 'message.send', 'requestId': 'turn', 'text': 'Delegate', 'workspace': str(self.root), 'mode': 'sane'})
        _, events = await self.receive_until(lambda event: event['type'] == 'execution.completed')
        updates = [event['subsessions'] for event in events if event['type'] == 'subsessions.updated']
        self.assertTrue(any(update['running'] for update in updates), str(events)[-1500:])
        final = updates[-1]
        self.assertFalse(final['running'])
        self.assertEqual(final['messages'], 6, final)
        self.assertEqual([row['messages'] for row in final['items']], [4, 2])
        self.assertLessEqual(final['duration_ms'], sum(item['duration_ms'] for item in final['items']) + 2)
        self.assertNotIn('A local tool result', str(parent_requests))
        self.assertIn('Forbidden in Sane mode', str(child_requests))
        self.assertFalse((self.root / 'not-allowed.txt').exists())
        self.assertIn('A local tool result', str(child_requests))
        snippets = [json.loads(m['content']) for m in parent_requests[-1] if m['role'] == 'tool' and '"messages"' in m['content']]
        self.assertEqual(snippets[0]['messages'], [{'role': 'assistant', 'content': 'Alpha result'}])
        self.assertIn('Follow-up result', str(parent_requests[-1]))
        self.assertIn('Finished', str(events))
        session = (await self.command({'type': 'session.list'}))['sessions'][0]['id']
        await self.client.close()
        await asyncio.wait_for(self.processes[-1].wait(), 5)
        await self.start_daemon()

        async def history(kind, **fields):
            transfer = HistoryTransfer(await self.command(dict(type=kind, sessionId=session, **fields)))
            while True:
                event = await asyncio.wait_for(self.client.receive(), 5)
                if event.get('requestId') == transfer.request_id and (page := transfer.accept(event)):
                    return page['messages']

        records = await history('session.attach')
        self.assertEqual(next(row['subsessions'] for row in records if row['role'] == 'user'), final)
        transcript = await history('session.subsession', anchor=final['turn'], groupId='sub_1')
        self.assertIn('A local tool result', str(transcript))
        self.assertNotIn('Beta result', str(transcript))
        self.assertEqual([row['role'] for row in transcript], ['user', 'assistant', 'tool', 'assistant', 'user', 'assistant'])
        delta = await history('session.subsession', anchor=final['turn'], groupId='sub_1', offset=5)
        self.assertEqual(delta, transcript[5:])
        await self.client.send({'type': 'message.send', 'requestId': 'resume', 'text': 'Resume delegation',
                                'workspace': str(self.root), 'mode': 'sane'})
        _, events = await self.receive_until(lambda event: event['type'] == 'execution.completed')
        resumed = [event['subsessions'] for event in events if event['type'] == 'subsessions.updated'][-1]
        self.assertIn('Follow-up result', str(child_requests[-1]))
        self.assertIn('Resumed result', str(parent_requests[-1]))
        self.assertNotEqual(resumed['turn'], final['turn'])
        self.assertEqual(await history('session.subsession', anchor=final['turn'], groupId='sub_1'), transcript)
        delta = await history('session.subsession', anchor=resumed['turn'], groupId='sub_1', offset=len(transcript))
        self.assertEqual([row['role'] for row in delta], ['user', 'assistant'])

    async def test_recursive_subsessions_are_scoped_and_can_be_disabled(self):
        original = self.generation_reply
        requests = {}
        leaf_id = None

        def generate(body, *, responses):
            if not body.get('tools'):
                return original(body, responses=responses)
            messages = body['messages']
            task = next(item['content'].splitlines()[0] for item in reversed(messages) if item['role'] == 'user'
                        and item['content'].startswith(('Root', 'Branch', 'Leaf ', 'Disabled')))
            first = task not in requests
            requests[task] = body
            calls = []
            if first and task == 'Root':
                calls = [('create_subsession', {'name': 'Branch', 'message': 'Branch'})]
            if first and task == 'Branch':
                calls = [('read_subsession', {'id': 'sub_1', 'last_messages': 1})]
                calls += [('create_subsession', {'name': f'Leaf {i}', 'message': f'Leaf {i}'}) for i in range(9)]
            if first and task == 'Root follow-up':
                calls = [('send_message_to_subsession', {'id': leaf_id, 'message': 'Bypass'}),
                         ('send_message_to_subsession', {'id': 'sub_1', 'message': 'Branch follow-up'})]
            if first and task == 'Branch follow-up':
                calls = [('send_message_to_subsession', {'id': leaf_id, 'message': 'Leaf follow-up'})]
            sequence = len(self.requests)
            message = {'role': 'assistant', 'content': None if calls else f'{task} done'}
            if calls:
                message['tool_calls'] = [{'id': f'call-{sequence}-{i}', 'type': 'function',
                    'function': {'name': name, 'arguments': json.dumps(args)}} for i, (name, args) in enumerate(calls)]
            return {'id': f'chat-{sequence}', 'choices': [{'message': message, 'finish_reason': 'tool_calls' if calls else 'stop'}]}

        self.generation_reply = generate
        created = await self.command({'type': 'provider.create', 'name': 'Local test', 'base_url': self.base_url})
        selected = await self.command({'type': 'provider.select', 'provider': created['created_provider']})
        self.assertTrue(selected['info']['subsessions_enabled'])
        self.assertEqual(selected['info']['max_subsession_depth'], 1)
        for invalid in [0, -1, 1.5, True]:
            await self.client.send({'type': 'subsessions.configure', 'max_depth': invalid, 'requestId': 'bad'})
            self.assertEqual((await self.client.receive())['type'], 'request.failed')
        await self.command({'type': 'subsessions.configure', 'max_depth': 2})

        async def turn(text):
            await self.client.send({'type': 'message.send', 'requestId': text, 'text': text,
                                    'workspace': str(self.root), 'mode': 'sane'})
            _, events = await self.receive_until(lambda event: event['type'] == 'execution.completed')
            return [event['subsessions'] for event in events if event['type'] == 'subsessions.updated']

        final = (await turn('Root'))[-1]
        self.assertEqual(len(final['items']), 9)
        self.assertFalse(final['running'])
        self.assertEqual(sum(row.get('parentId') == 'sub_1' for row in final['items']), 8)
        self.assertIn('Unknown subsession id', str(requests['Branch']['messages']))
        self.assertIn('eight outstanding', str(requests['Branch']['messages']))
        self.assertIn('Leaf 0 done', str(requests['Branch']['messages']))
        self.assertNotIn('Leaf 0 done', str(requests['Root']['messages']))
        self.assertIn('Branch done', str(requests['Root']['messages']))
        await self.command({'type': 'subsessions.configure', 'enabled': False})
        self.assertEqual(await turn('Disabled'), [])
        delegation = {'create_subsession', 'send_message_to_subsession', 'read_subsession'}
        for task, body in requests.items():
            available = {tool['function']['name'] for tool in body['tools']}
            self.assertEqual(available & delegation, delegation if task in ('Root', 'Branch') else set(), task)
        restored = await self.command({'type': 'subsessions.configure', 'enabled': True})
        self.assertEqual(restored['info']['max_subsession_depth'], 2)
        leaf_id = next(item['id'] for item in final['items'] if item['name'] == 'Leaf 0')
        resumed = (await turn('Root follow-up'))[-1]
        self.assertEqual({item['id'] for item in resumed['items']}, {'sub_1', leaf_id})
        self.assertIn('Unknown subsession id', str(requests['Root follow-up']['messages']))
        self.assertIn('Leaf 0 done', str(requests['Leaf follow-up']['messages']))
        self.assertIn('Leaf follow-up done', str(requests['Branch follow-up']['messages']))

    async def test_cancelling_parent_stops_subsession_awaiting_permission(self):
        original = self.generation_reply
        target = self.root / 'pending.txt'

        def generate(body, *, responses):
            if not body.get('tools') or any(item.get('type') == 'function_call_output' for item in body['input']):
                return original(body, responses=responses)
            parent = any(tool['name'] == 'create_subsession' for tool in body['tools'])
            name, args = (('create_subsession', {'name': 'Writer', 'message': 'Write a file'}) if parent else
                          ('write', {'filePath': str(target), 'content': 'pending'}))
            return {'id': f'resp-{name}', 'status': 'completed', 'output': [
                {'type': 'function_call', 'id': f'fc-{name}', 'call_id': f'call-{name}',
                 'name': name, 'arguments': json.dumps(args)}]}

        self.generation_reply = generate
        created = await self.command({'type': 'provider.create', 'name': 'Local test', 'base_url': self.base_url,
                                      'api_type': 'responses'})
        await self.command({'type': 'provider.select', 'provider': created['created_provider']})
        await self.command({'type': 'mode.set', 'mode': 'slop'})
        await self.command({'type': 'subsessions.configure', 'max_depth': 3})
        await self.client.send({'type': 'message.send', 'requestId': 'turn', 'text': 'Delegate',
                                'workspace': str(self.root), 'mode': 'slop'})
        await self.receive_until(lambda event: event['type'] == 'permission.requested')
        await self.client.send({'type': 'execution.cancel', 'requestId': 'cancel'})
        _, events = await self.receive_until(lambda event: event['type'] == 'execution.cancelled')
        self.assertIn('permission.dismissed', [event['type'] for event in events])
        summary = [event['subsessions'] for event in events if event['type'] == 'subsessions.updated'][-1]
        self.assertFalse(summary['running'])
        self.assertEqual(len(summary['items']), 3)
        self.assertFalse(any(item['running'] for item in summary['items']))
        self.assertFalse(target.exists())

    async def exercise_provider(self, api_type=None):
        payload = {"type": "provider.create", "name": "Local test", "base_url": self.base_url, "key": "fake-key"}
        if api_type is not None:
            payload["api_type"] = api_type
        created = await self.command(payload)
        provider = created["created_provider"]
        expected_type = api_type or "chat_completions"
        self.assertEqual(next(row["api_type"] for row in created["providers"] if row["id"] == provider), expected_type)
        config_path = self.root / "config/sos/config.json"
        self.assertEqual(json.loads(config_path.read_text())["custom_providers"][provider]["api_type"], expected_type)
        selected = await self.command({"type": "provider.select", "provider": provider})
        self.assertEqual(selected["info"]["provider"], provider)
        await self.command({"type": "model.list"})
        await self.command({"type": "model.select", "provider": provider, "model": "local-model", "context_limit": 65536})
        await self.client.send({"type": "message.send", "requestId": "turn", "text": "Read sample.txt", "workspace": str(self.root), "mode": "sane"})
        _, events = await self.receive_until(lambda event: event["type"] == "execution.completed")
        serialized = json.dumps(events)
        self.assertIn("A local tool result", serialized)
        self.assertIn("Read the local file successfully", serialized)
        self.assertNotIn("fake-key", serialized)
        sessions = await self.command({"type": "session.list"})
        session = sessions["sessions"][0]["id"]
        await self.client.send({"type": "session.compact", "requestId": "compact"})
        await self.receive_until(lambda event: event["type"] == "compaction.completed")
        await self.client.close()
        await asyncio.wait_for(self.processes[-1].wait(), 5)
        if api_type is None:
            # A definition saved before api_type was introduced still generates with Chat Completions.
            legacy = json.loads(config_path.read_text())
            del legacy["custom_providers"][provider]["api_type"]
            config_path.write_text(json.dumps(legacy))
        await self.start_daemon()
        self.assertEqual(self.client.info["provider"], provider)
        self.assertEqual(self.client.info["context_limit"], 65536)
        listed = await self.command({"type": "provider.list"})
        self.assertEqual(next(row["api_type"] for row in listed["providers"] if row["id"] == provider), expected_type)
        await self.command({"type": "session.attach", "sessionId": session})
        await self.client.send({"type": "message.send", "requestId": "resume-turn", "text": "Continue", "workspace": str(self.root), "mode": "sane"})
        await self.receive_until(lambda event: event["type"] == "execution.completed")
        # Switch to a second configured instance before deleting the first.
        second = await self.command({"type": "provider.create", "name": "Second local", "base_url": self.base_url})
        await self.command({"type": "provider.select", "provider": second["created_provider"]})
        deleted = await self.command({"type": "provider.delete", "provider": provider})
        self.assertNotIn(provider, [item["id"] for item in deleted["providers"]])
        self.assertNotIn(provider, json.loads((self.root / "data/sos/auth.json").read_text()))
        self.assertTrue((self.root / "sessions" / session / "session.sqlite").is_file())
        generations = [(header, body) for header, body in self.requests if header.startswith("POST ")]
        endpoint = "responses" if api_type == "responses" else "chat/completions"
        self.assertTrue(generations)
        self.assertTrue(all(header.startswith(f"POST /v1/{endpoint} ") for header, _ in generations))
        self.assertTrue(all("Authorization: Bearer fake-key\r\n" in header for header, _ in generations))
        bodies = [body for _, body in generations]
        if api_type == "responses":
            self.assertTrue(any(item.get("type") == "function_call_output" and "A local tool result" in item["output"]
                                for body in bodies for item in body["input"]))
            self.assertTrue(any(tool["type"] == "function" and tool["name"] == "read"
                                for body in bodies for tool in body.get("tools", [])))
            self.assertTrue(all(body["stream"] is False and body["store"] is False for body in bodies))
            self.assertTrue(all(not any(field in body for field in ("messages", "reasoning", "include")) for body in bodies))
        else:
            self.assertTrue(any(message["role"] == "tool" for body in bodies for message in body["messages"]))
            self.assertTrue(all(not any(field in body for field in ("input", "reasoning", "store")) for body in bodies))

    async def test_invalid_custom_fields_keep_connection_open_for_retry(self):
        for fields, error in (
            ({"base_url": "localhost:11434/v1"}, "HTTP(S) base URL"),
            ({"name": ""}, "name"),
            ({"api_type": "unsupported"}, "API type"),
            ({"api_type": None}, "API type"),
        ):
            await self.client.send({"type": "provider.create", "requestId": "invalid", "name": "Local test",
                                    "base_url": self.base_url, **fields})
            reply = await asyncio.wait_for(self.client.receive(), 10)
            self.assertEqual(reply["type"], "request.failed")
            self.assertEqual(reply["requestId"], "invalid")
            self.assertIn(error, reply["error"])
            listed = await self.command({"type": "provider.list"})
            self.assertEqual(listed["type"], "provider.listed")
            self.assertFalse(any(row["custom"] for row in listed["providers"]))
        self.assertEqual(self.requests, [])
        created = await self.command({"type": "provider.create", "name": "Local test", "base_url": self.base_url})
        self.assertIn("created_provider", created)

    async def test_tui_connect_closes_dialog_and_restores_composer(self):
        app = SosApp()
        app.client = self.client
        with patch.object(app, "listen"):
            async with app.run_test(size=(100, 40)) as pilot:
                app.connected = True
                await app.on_message_input_submitted(MessageInput.Submitted("/connect"))
                await pilot.pause()
                app.handle_event(await asyncio.wait_for(self.client.receive(), 10))
                await pilot.pause()
                screen = app.connect_screen
                options = screen.query_one("#connect-providers", OptionList)
                options.highlighted = options.option_count - 1
                await pilot.press("enter")
                screen.query_one("#connect-name", Input).value = "Local test"
                screen.query_one("#connect-url", Input).value = self.base_url
                await pilot.press("tab", "tab", "down", "enter", "enter")
                created = await asyncio.wait_for(self.client.receive(), 10)
                app.handle_event(created)
                await pilot.pause()
                self.assertEqual(screen.providers[created["created_provider"]]["api_type"], "responses")
                self.assertEqual(screen.highlighted_provider(), created["created_provider"])
                await pilot.press("enter", "enter")
                app.handle_event(await asyncio.wait_for(self.client.receive(), 10))
                await pilot.pause()
                self.assertIsNone(app.connect_screen)
                self.assertIsNone(app.switch_request)
                self.assertFalse(app.query_one(MessageInput).disabled)
                self.assertTrue(app.query_one(MessageInput).has_focus)
