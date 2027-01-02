"""Bounded, durable handoff from concurrent HTTP requests to one portal dispatcher."""

import asyncio
from contextlib import asynccontextmanager, closing, contextmanager, suppress
import json
import logging
import sqlite3
import time


LOGGER = logging.getLogger(__name__)
RETENTION = 86400
MAX_EVENTS = 4096


class Inbox:
    def __init__(self, path):
        self.path = path
        self.ready = asyncio.Event()
        with self.transaction() as db:
            db.execute('''CREATE TABLE IF NOT EXISTS inbox (
                scope TEXT NOT NULL, event TEXT NOT NULL, policy TEXT NOT NULL,
                conversation TEXT, message TEXT, created REAL NOT NULL, due REAL, attempts INTEGER DEFAULT 0,
                PRIMARY KEY (scope, event))''')
            db.execute('CREATE INDEX IF NOT EXISTS ordering ON inbox(scope, conversation) WHERE due IS NOT NULL')
            db.execute('CREATE INDEX IF NOT EXISTS scheduling ON inbox(due)')

    @contextmanager
    def transaction(self):
        with closing(sqlite3.connect(self.path, timeout=1)) as db, db:
            db.execute('PRAGMA synchronous=FULL')
            db.execute('PRAGMA secure_delete=ON')
            db.execute('BEGIN IMMEDIATE')
            yield db

    def enqueue(self, scope, policy, message):
        now = time.time()
        with self.transaction() as db:
            inserted = db.execute('''INSERT INTO inbox(scope, event, policy, conversation, message, created, due)
                VALUES (?, ?, ?, ?, ?, ?, ?) ON CONFLICT(scope, event) DO NOTHING''',
                (scope, message['eventId'], policy, json.dumps(message['conversation']),
                 json.dumps(message, ensure_ascii=False), now, now))
            if inserted.rowcount and db.execute('SELECT count(*) FROM inbox').fetchone()[0] > MAX_EVENTS:
                raise OverflowError

    def next_event(self):
        with self.transaction() as db:
            expired = db.execute('DELETE FROM inbox WHERE created <= ? AND due IS NOT NULL', (time.time() - RETENTION,))
            if expired.rowcount:
                LOGGER.warning('Expired %d undelivered webhook events', expired.rowcount)
            db.execute('DELETE FROM inbox WHERE created <= ?', (time.time() - RETENTION,))
            # Do not let a reply pass its root during worker downtime or a busy retry.
            return db.execute('''SELECT rowid, scope, policy, message, due, attempts FROM inbox AS i
                WHERE due IS NOT NULL AND NOT EXISTS (
                    SELECT 1 FROM inbox WHERE scope=i.scope AND conversation=i.conversation
                    AND due IS NOT NULL AND rowid<i.rowid)
                ORDER BY due, rowid LIMIT 1''').fetchone()

    def finish(self, row, retry):
        with self.transaction() as db:
            if retry:
                db.execute('UPDATE inbox SET attempts=attempts+1, due=? WHERE rowid=?', (time.time() + retry, row))
            else:
                # Retain only a deduplication receipt until expiry.
                db.execute('UPDATE inbox SET due=NULL, message=NULL, conversation=NULL WHERE rowid=?', (row,))

    async def dispatch(self, deliver):
        while True:
            self.ready.clear()
            try:
                item = await asyncio.to_thread(self.next_event)
                if not item or item[4] > time.time():
                    delay = min(60, item[4] - time.time()) if item else 60
                    with suppress(TimeoutError):
                        await asyncio.wait_for(self.ready.wait(), delay)
                    continue
                row, scope, policy, message, _, attempts = item
                done = await deliver(scope, policy, json.loads(message))
                await asyncio.to_thread(self.finish, row, 0 if done else 2 ** min(attempts + 1, 8))
            except sqlite3.Error:
                LOGGER.warning('Webhook inbox temporarily unavailable')
                await asyncio.sleep(2)

    @asynccontextmanager
    async def running(self, deliver):
        # The portal uses one process and Recreate. No DB lock spans a network call.
        task = asyncio.create_task(self.dispatch(deliver))
        try:
            yield
        finally:
            task.cancel()
            with suppress(asyncio.CancelledError):
                await task
