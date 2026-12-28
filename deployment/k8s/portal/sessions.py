"""Revocable portal logins and their live WebSocket deadlines."""

import asyncio
from collections import defaultdict
from contextlib import asynccontextmanager
import hashlib
import secrets
import sqlite3
from threading import Lock
import time


class PortalSessions:
    def __init__(self, path):
        # One portal process, with HTTP handlers running in FastAPI's thread pool.
        self.lock = Lock()
        self.db = sqlite3.connect(path, check_same_thread=False)
        self.db.execute('CREATE TABLE IF NOT EXISTS sessions (digest BLOB PRIMARY KEY, expires REAL NOT NULL)')
        self.sockets = defaultdict(set)

    @staticmethod
    def digest(key):
        return hashlib.sha256(key.encode()).digest()

    def sign_in(self, expires):
        key = secrets.token_hex(32)
        with self.lock, self.db:
            self.db.execute('DELETE FROM sessions WHERE expires <= ?', (time.time(),))
            if self.db.execute('SELECT count(*) FROM sessions').fetchone()[0] >= 4096:
                raise OverflowError('Too many portal sessions')
            self.db.execute('INSERT INTO sessions VALUES (?, ?)', (self.digest(key), expires))
        return key

    def expiry(self, key):
        with self.lock:
            row = self.db.execute('SELECT expires FROM sessions WHERE digest = ?', (self.digest(key),)).fetchone()
        return row[0] if row else 0

    def valid(self, key):
        return bool(key) and self.expiry(key) > time.time()

    def renew(self, key, duration):
        # Never upsert: a late response must not resurrect a logged-out session.
        with self.lock, self.db:
            now = time.time()
            expires = now + duration
            updated = self.db.execute('UPDATE sessions SET expires = ? WHERE digest = ? AND expires > ?',
                                      (expires, self.digest(key), now))
            return expires if updated.rowcount else None

    def revoke(self, key):
        with self.lock, self.db:
            self.db.execute('DELETE FROM sessions WHERE digest = ?', (self.digest(key),))

    def reschedule(self, key):
        # Only the event loop owns the timeouts. Read the current deadline rather
        # than trusting the order in which concurrent HTTP handlers finished.
        if timers := self.sockets.get(key):
            deadline = asyncio.get_running_loop().time() + max(0, self.expiry(key) - time.time())
            for timer in timers:
                if not timer.expired():
                    timer.reschedule(deadline)

    @asynccontextmanager
    async def watch(self, key):
        async with asyncio.timeout(None) as timer:
            self.sockets[key].add(timer)
            try:
                self.reschedule(key)
                yield
            finally:
                self.sockets[key].remove(timer)
                if not self.sockets[key]:
                    del self.sockets[key]
