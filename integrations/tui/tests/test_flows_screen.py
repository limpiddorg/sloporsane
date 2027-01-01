"""Keyboard editing of persistent flow memory never changes the conversation."""

from copy import deepcopy
import json
import unittest
from unittest.mock import AsyncMock, patch

from sos_tui.app import SosApp
from sos_tui.config import DEPTH_MD, MUTED_COLOR
from sos_tui.flows_screen import FlowsScreen
from sos_tui.message_input import MessageInput


FLOW = {"id": "f", "name": "Feature shipping", "graph": True, "stages": [[
    {"id": "input", "name": "Input", "input": True},
    {"id": "router", "name": "Switch", "switchNode": True, "conditions": [{"id": "build"}]},
    {"id": "a", "name": "A · Plan", "selection": {"model": "gpt-5.4", "reasoning": "medium"}},
    {"id": "check", "name": "Validate", "humanValidation": True, "humanValidationEnabled": False},
    {"id": "b", "name": "B · Build", "selection": {"model": "gpt-5.4", "reasoning": "high"},
     "inboxFailure": True, "memoryMode": "read_only"},
]]}
STATE = {"defaultMemoryMode": "off", "flows": [dict(FLOW, version=3, canDelete=True)]}


class FlowsScreenTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.app = SosApp()
        self.enterContext(patch.object(self.app, "listen"))
        self.pilot = await self.enterAsyncContext(self.app.run_test(size=(100, 30)))
        self.app.connected = True
        self.app.update_agent_info({"agent_flows": True, "memoryMode": "read_write"})
        self.send = self.app.client.send = AsyncMock()
        self.entry = self.app.query_one(MessageInput)
        self.entry.focus()
        await self.pilot.pause()

    async def open(self):
        self.entry.text = "/flows"
        await self.pilot.press("enter")
        self.screen = self.app.screen
        self.assertIsInstance(self.screen, FlowsScreen)
        self.assertEqual(self.send.call_args.args[0]["type"], "flow.list")

    async def reply(self, kind="flow.state", **fields):
        request = self.send.call_args.args[0]
        self.app.handle_event({"type": kind, "requestId": request["requestId"], **fields})
        await self.pilot.pause()

    async def test_only_agents_editable_save_confirmed_draft_and_round_trip(self):
        await self.open()
        await self.reply(state=STATE)
        await self.pilot.press("enter")
        rows = self.screen.listing
        self.assertEqual([row.disabled for row in rows.options], [True, True, False, True, False])
        self.assertEqual(rows.highlighted, 2)
        for label in ("Model", "Thinking", "Memory"):
            self.assertIn(label, self.screen.heading.render_line(0).text)
        for i, label, expected in ((2, "Off", MUTED_COLOR), (4, "Read only", DEPTH_MD)):
            line = rows.render_line(i)
            self.assertIn("gpt-5.4", line.text)
            color = next(part.style.color for part in line if label in part.text)
            self.assertEqual(color.get_truecolor().hex.lower(), expected.lower())
        await self.pilot.press("down", "enter")
        self.assertIn("Memory / B · Build / New jobs", self.screen.edit.content)
        self.assertEqual(self.screen.modes.highlighted, 1)
        self.assertIn("Current", self.screen.modes.render_line(1).text)
        await self.pilot.press("ctrl+r", "ctrl+t", "down", "enter")
        self.assertIn("Read & Write", rows.render_line(4).text)
        self.assertEqual(self.send.await_count, 1)
        await self.pilot.press("ctrl+s", "escape", "ctrl+s")
        self.assertEqual(self.send.await_count, 2)
        expected = deepcopy(FLOW)
        expected["stages"][0][4]["memoryMode"] = "read_write"
        saved = self.send.call_args.args[0]
        self.assertEqual(saved["type"], "flow.save")
        self.assertEqual(saved["flow"], dict(expected, switchSupport=True, memorySupport=True))
        await self.reply("request.failed", error="Cannot save flow")
        self.assertIn("Cannot save flow", self.screen.status.content)
        self.assertTrue(self.screen.save.display)
        await self.pilot.press("ctrl+s")
        self.assertEqual(self.send.call_args.args[0]["flow"], saved["flow"])
        await self.reply(flowId="f", state=dict(STATE, flows=[expected]))
        self.assertIn("saved", self.screen.status.content)
        await self.pilot.press("enter", "down", "enter")
        self.assertEqual(self.screen.modes.highlighted, 2)
        self.assertEqual(self.app.runtime_info["memoryMode"], "read_write")

    async def test_crewmate_check_is_read_only_and_preserved_on_memory_save(self):
        flow = deepcopy(FLOW)
        flow["stages"][0][3] = {
            "id": "check", "name": "Startup review", "crewmateCheck": True,
            "instructions": "Check Linux cold start times with me.",
            "rules": [{"agentId": "a", "event": "success"}],
        }
        flow["stages"][0][4]["rules"] = [{"agentId": "check", "event": "success"}]
        self.app.update_agent_info({"flow_crewmate_check": True})
        await self.open()
        await self.reply(state=dict(STATE, flows=[dict(flow, crewmateId="quality")]))
        await self.pilot.press("enter")
        self.assertTrue(self.screen.listing.options[3].disabled)
        await self.pilot.press("down", "enter", "down", "enter", "ctrl+s")
        expected = deepcopy(flow)
        expected["stages"][0][4]["memoryMode"] = "read_write"
        self.assertEqual(self.send.call_args.args[0]["flow"], dict(
            expected, switchSupport=True, memorySupport=True, crewmateCheckSupport=True))

    async def test_inherited_mode_is_not_saved_until_explicit_even_when_equal(self):
        await self.open()
        state = dict(STATE, defaultMemoryMode="read_only")
        encoded = json.dumps(state)
        for i, part in enumerate((encoded[:30], encoded[30:])):
            await self.reply("flow.chunk", partIndex=i, data=part)
            self.assertEqual(self.screen.catalog.option_count, 0)
        await self.reply(parts=2)
        await self.pilot.resize_terminal(40, 16)
        await self.pilot.press("enter", "enter")
        self.assertEqual(self.screen.modes.highlighted, 1)
        await self.pilot.press("up", "escape", "ctrl+s")
        self.assertFalse(self.screen.save.display)
        await self.pilot.press("enter", "up", "enter", "escape", "enter", "enter")
        self.assertEqual(self.screen.modes.highlighted, 1)
        self.assertEqual(self.send.await_count, 1)
        await self.pilot.press("enter", "ctrl+s")
        self.assertEqual(self.send.call_args.args[0]["flow"]["stages"][0][2]["memoryMode"], "read_only")

    async def test_save_button_preserves_stages_and_only_updates_selected_flow(self):
        stages = [[{"name": "First", "id": "1"}], [{"name": "Second", "id": "2"}]]
        other = {"name": "Other", "id": "g", "stages": stages}
        await self.open()
        await self.reply(state={"defaultMemoryMode": "read_only", "flows": [FLOW, other]})
        await self.pilot.press("down", "enter", "down", "enter", "up", "enter", "tab", "enter")
        expected = deepcopy(other)
        expected["stages"][1][0]["memoryMode"] = "off"
        self.assertEqual(self.send.call_args.args[0]["flow"], dict(expected, memorySupport=True))

    async def test_unsupported_daemon_and_incomplete_data_do_not_allow_edits(self):
        self.app.runtime_info.pop("agent_flows")
        self.entry.text = "/flows"
        await self.pilot.press("enter")
        self.send.assert_not_awaited()
        self.app.update_agent_info({"agent_flows": True})
        await self.open()
        await self.reply("flow.chunk", partIndex=1, data="{}")
        await self.reply(state=STATE)
        self.assertIn("Invalid", self.screen.status.content)
        await self.pilot.press("escape")
        await self.open()
        await self.reply(state={"flows": [FLOW]})
        await self.pilot.press("enter", "ctrl+s", "escape")
        self.assertTrue(self.entry.has_focus)
        self.assertEqual(self.send.await_count, 2)
