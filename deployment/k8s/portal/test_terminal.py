import asyncio
import json
import time
from types import SimpleNamespace
import unittest
from unittest.mock import AsyncMock, patch

import asyncssh

from sessions import PortalSessions
from terminal import TerminalSessions
from vm import ssh_identity


class VMTerminalTest(unittest.IsolatedAsyncioTestCase):
    async def test_pinned_host_and_pty_without_daemon(self):
        identity = ssh_identity()
        cloud = json.loads(identity['userdata'].split('\n', 1)[1])
        host_key = asyncssh.import_private_key(cloud['ssh_keys']['ed25519_private'])
        client_key = asyncssh.import_public_key(cloud['users'][0]['ssh_authorized_keys'][0])

        class Server(asyncssh.SSHServer):
            def public_key_auth_supported(self):
                return True

            def validate_public_key(self, username, key):
                return username == 'sos' and key == client_key

        async def shell(process):
            process.stdout.write(b'guest shell')
            process.exit(0)

        socket = AsyncMock()
        socket.receive.side_effect = asyncio.Event().wait
        worker = SimpleNamespace(vm=SimpleNamespace(guest='127.0.0.1'),
                                 terminal_keys=lambda: (identity['identity'].encode(), identity['known_hosts'].encode()))
        sessions = PortalSessions(':memory:')
        self.addCleanup(sessions.db.close)
        sid = sessions.sign_in(time.time() + 5)
        connect = asyncssh.connect
        async with asyncssh.listen('127.0.0.1', 0, server_factory=Server, server_host_keys=[host_key],
                                   process_factory=shell, encoding=None) as server:
            with patch('terminal.asyncssh.connect', lambda host, **kw: connect(host, server.get_port(), **kw)):
                await TerminalSessions(sessions).open(socket, worker, sid)
                socket.send_text.assert_awaited_once_with('ready')
                socket.send_bytes.assert_awaited_once_with(b'guest shell')
                socket.close.assert_awaited_once_with(1000, 'Terminal closed.')
                socket.reset_mock()
                identity['known_hosts'] = ssh_identity()['known_hosts']
                with self.assertLogs('terminal', 'WARNING'):
                    await TerminalSessions(sessions).open(socket, worker, sid)
                socket.send_text.assert_not_awaited()
                socket.close.assert_awaited_once_with(1011, 'Could not reach the VM terminal.')
