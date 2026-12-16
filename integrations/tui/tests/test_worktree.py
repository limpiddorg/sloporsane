import unittest
from unittest.mock import AsyncMock, patch
from textual.widgets import Button, Input, OptionList, Static
from sos_tui.app import SosApp
from sos_tui.config import CONTENT_BACKGROUND_COLOR, TITLE_MD
from sos_tui.message_input import MessageInput
from sos_tui.worktree_screen import WorktreeScreen
from sos_tui.worktree_delete_screen import WorktreeDeleteScreen


class WorktreeTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.app = SosApp()
        self.enterContext(patch.object(self.app, 'listen'))
        self.pilot = await self.enterAsyncContext(self.app.run_test(size=(110, 40)))
        self.app.connected = True
        self.app.client.send = AsyncMock()
        entry = self.app.query_one(MessageInput)
        entry.disabled = False
        entry.text = '/worktree'
        entry.focus()
        await self.pilot.press('enter')
        await self.pilot.pause()
        self.screen = self.app.worktree_screen
        self.assertIsInstance(self.screen, WorktreeScreen)
        self.trees = [{'path': '/active', 'current': True, 'branch': 'refs/heads/sos/feature', 'selectable': True},
                      {'path': '/repo', 'primary': True, 'branch': 'refs/heads/develop'},
                      {'path': '/external', 'external': True}, {'path': '/other', 'selectable': True, 'opened': True},
                      {'path': '/bare', 'bare': True}]
        await self.reply({'type': 'worktree.listed', 'workspace': '/active', 'worktrees': self.trees})
        self.assertEqual(self.sent['type'], 'worktree.sizes')
        self.assertTrue(self.sent['progressive'])
        await self.reply({'type': 'worktree.sizes', 'scan': '1', 'sizes': {'/active': 2700000000, '/repo': None}, 'partial': ['/active']})
        self.assertEqual(self.sent['scan'], '1')
        self.assertEqual(self.screen.disk_size(['/active', '/repo', '/other']), '≈2.7 GB')
        self.assertEqual(self.screen.disk_size(['/active']), '≈2.7 GB')
        self.assertEqual(self.screen.disk_size(['/repo']), 'N/A')
        self.assertEqual(self.screen.disk_size(['/other']), '…')
        await self.reply({'type': 'worktree.sizes', 'sizes': {'/active': 2700000000, '/repo': 1000000, '/external': 1000000, '/other': 900000000}})

    @property
    def sent(self):
        return self.app.client.send.call_args.args[0]

    async def reply(self, event):
        event['requestId'] = self.sent['requestId']
        self.app.handle_event(event)
        await self.pilot.pause()

    async def test_picker_layout_and_focus(self):
        listing = self.screen.query_one(OptionList)
        self.assertEqual(str(listing.get_option_at_index(0).prompt), 'New…')
        current = listing.get_option_at_index(1).prompt
        self.assertEqual([col._cells[0].plain for col in current.columns], ['sos/feature', 'Current', 'Now', '2.7 GB'])
        self.assertEqual(current.columns[1]._cells[0].style, TITLE_MD)
        self.assertEqual(listing.option_count, 5)
        self.assertEqual(listing.highlighted, 1)
        columns = self.screen.query_one('#worktree-columns', Static)
        separator = self.screen.query_one('.popup-separator')
        self.assertEqual([col._cells[0].plain for col in columns.content.columns], ['Branch', 'Status', 'Last used ↓', 'Size'])
        self.assertEqual(columns.styles.background.hex.lower(), CONTENT_BACKGROUND_COLOR.lower())
        self.assertEqual(columns.content_region.x, listing.content_region.x)
        self.assertEqual(separator.region.y, columns.region.bottom)
        self.assertEqual(listing.region.y, separator.region.bottom)
        self.assertEqual(listing.styles.border.spacing.width, 0)
        self.assertEqual(str(self.screen.query_one('#worktree-left', Button).label), 'Switch')
        self.assertEqual(str(self.screen.query_one('#worktree-right', Button).label), 'Select')

    async def test_select_moves_conversation_and_preserves_draft(self):
        self.app.query_one(MessageInput).text = 'next draft'
        await self.pilot.press('down', 'enter')
        self.assertEqual(self.sent['path'], '/repo')
        await self.reply({'type': 'worktree.switched', 'sessionId': 'same', 'info': {'workspace': '/repo'}})
        self.assertEqual(self.app.workspace, '/repo')
        self.assertEqual(self.app.session_id, 'same')
        self.assertEqual(self.app.query_one(MessageInput).text, 'next draft')
        self.assertIsNone(self.app.worktree_screen)

    async def test_new_failure_retry_and_escape_back(self):
        await self.pilot.press('up', 'enter')
        field = self.screen.query_one(Input)
        self.assertIs(self.app.focused, field)
        self.assertFalse(self.screen.query_one('#worktree-picker').display)
        field.value = 'feature'
        await self.pilot.press('enter')
        self.assertEqual(self.sent['name'], 'feature')
        await self.reply({'type': 'request.failed', 'error': 'Name already exists'})
        self.assertEqual(field.value, 'feature')
        self.assertIn('Name already exists', str(self.screen.query_one('#worktree-status', Static).render()))
        await self.pilot.press('escape')
        self.assertTrue(self.screen.query_one('#worktree-picker').display)
        await self.pilot.press('escape')
        self.assertIsNone(self.app.worktree_screen)

    async def select_batch(self):
        await self.pilot.press('right', 'enter')
        self.assertTrue(self.screen.selecting)
        self.assertFalse(self.screen.marked)
        self.assertTrue(self.screen.query_one('#worktree-right', Button).disabled)
        self.assertEqual(self.screen.query_one(OptionList).option_count, 4)
        await self.pilot.press('space', 'down', 'space', 'down', 'space', 'down', 'space')
        self.assertEqual(self.screen.marked, {'/active', '/other'})
        self.assertIn('2 selected · 3.6 GB', str(self.screen.query_one('#worktree-total', Static).content))
        await self.pilot.press('right', 'enter')
        self.assertEqual(self.sent['type'], 'worktree.preview')
        self.assertEqual(self.sent['paths'], ['/active', '/other'])

    async def preview(self, risk=False):
        await self.reply({'type': 'worktree.previewed', 'targets': [dict(self.trees[0], dirty=risk), dict(self.trees[3], dirty=False)],
                          'primary': self.trees[1], 'confirmation': 'reviewed', 'requiresLoss': risk,
                          'conversations': [{'title': 'Fix deployment', 'current': True, 'running': True, 'remove': False},
                                            {'title': 'Check auth', 'current': False, 'running': False, 'remove': risk}]})
        self.assertIsInstance(self.app.screen, WorktreeDeleteScreen)
        self.assertIs(self.app.focused, self.app.screen.query_one('#worktree-delete-cancel'))

    async def test_batch_and_separate_permanent_loss_confirmation(self):
        await self.select_batch()
        await self.preview(True)
        await self.pilot.press('right', 'enter')
        self.assertEqual(self.sent['type'], 'worktree.preview')
        self.assertEqual(self.app.screen.heading, 'Confirm permanent deletion')
        self.assertIs(self.app.focused, self.app.screen.query_one('#worktree-delete-cancel'))
        await self.pilot.press('right', 'enter')
        self.assertEqual(self.sent['type'], 'worktree.remove')
        self.assertEqual(self.sent['confirmation'], 'reviewed')
        self.assertTrue(self.sent['acceptLoss'])
        self.assertFalse(self.sent['deleteSessions'])
        await self.reply({'type': 'worktree.deleted', 'workspace': '/repo', 'worktrees': self.trees[1:3], 'deleted': 2})
        self.assertFalse(self.screen.selecting)
        self.assertEqual(self.screen.query_one(OptionList).option_count, 3)

    async def test_optional_session_loss_and_close_during_removal(self):
        await self.select_batch()
        await self.preview()
        self.assertFalse(self.app.screen.query_one('#delete-sessions').value)
        await self.pilot.press('space')
        self.assertIn('permanently deleted', str(self.app.screen.query_one('#session-impact', Static).content))
        await self.pilot.press('right', 'enter')
        self.assertEqual(self.sent['type'], 'worktree.preview')
        self.assertEqual(self.app.screen.heading, 'Confirm permanent deletion')
        self.assertFalse(self.app.screen.query('#delete-sessions'))
        await self.pilot.press('right', 'enter')
        self.assertTrue(self.sent['deleteSessions'])
        self.assertTrue(self.sent['acceptLoss'])
        await self.pilot.press('escape')
        self.assertIsNone(self.app.worktree_screen)
        await self.reply({'type': 'worktree.deleted', 'info': {'workspace': '/repo'}, 'deleted': 2})
        self.assertEqual(self.app.workspace, '/repo')

    async def test_escape_during_preview_ignores_late_confirmation(self):
        await self.select_batch()
        await self.pilot.press('escape')
        self.assertIsNone(self.app.worktree_screen)
        await self.reply({'type': 'worktree.previewed'})
        self.assertNotIsInstance(self.app.screen, WorktreeDeleteScreen)

    async def test_cancel_then_clear_selection(self):
        await self.select_batch()
        await self.preview()
        await self.pilot.press('enter')
        self.assertIs(self.app.screen, self.screen)
        self.assertEqual(len(self.screen.marked), 2)
        await self.pilot.press('escape')
        self.assertFalse(self.screen.marked)
        self.assertFalse(self.screen.selecting)
        self.assertEqual(self.sent['type'], 'worktree.preview')

    async def test_lock_blocks_before_confirmation(self):
        await self.select_batch()
        await self.reply({'type': 'request.failed', 'error': 'This worktree is locked by Git.'})
        self.assertIs(self.app.screen, self.screen)
        self.assertEqual(len(self.screen.marked), 2)
        self.assertIn('locked by Git', str(self.screen.query_one('#worktree-status', Static).render()))

    async def test_new_session_uses_workspace_returned_by_daemon(self):
        self.app.workspace = '/old'
        await self.app.reset_session({'workspace': '/current', 'info': {}}).wait()
        self.assertEqual(self.app.workspace, '/current')
