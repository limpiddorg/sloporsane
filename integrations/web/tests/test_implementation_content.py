"""Native Implement projections remain immutable, renderer-free and snapshot-only."""

from copy import deepcopy
from pathlib import Path
import unittest
from unittest.mock import patch

from preview.controller import PreviewController
from preview.protocol import parse_request
from preview.syntax import syntax_lines


class ImplementationContentTest(unittest.TestCase):
    def setUp(self):
        self.controller = PreviewController()

    def act(self, name, **data):
        return self.controller.dispatch(name, data)[0]

    def test_menu_progress_and_technical_validation_are_separate(self):
        current = self.act('select_session', session='sane-validation')
        implementation = current['implementation']
        self.assertEqual(implementation['content_kind'], 'step')
        self.assertEqual(implementation['steps'][0]['progress'], {'done': 2, 'total': 2, 'validating': True})
        self.assertEqual(implementation['menu'][0]['status'], 'active')
        self.assertFalse(implementation['menu'][0]['expandable'])
        self.assertFalse(current['actions']['validate']['visible'])
        current = self.act('select_session', session='building')
        current = self.act('toggle_step', step=1)
        human = next(row for row in current['implementation']['menu'] if row['kind'] == 'human')
        current = self.act('select_item', step=human['step'], substep=human['substep'])
        self.assertEqual(current['implementation']['content_kind'], 'human')
        self.assertTrue(current['actions']['validate']['visible'])
        self.assertFalse(current['actions']['validate']['enabled'])

    def test_whole_version_content_review_and_hunk_memory(self):
        current = self.act('select_session', session='sane-corrections')
        self.assertIn('Clamp negative', current['implementation']['steps'][0]['overview_html'])
        self.assertIn('max(0, limit)', str(current['implementation']['diff']))
        self.act('select_version', version=1)
        current = self.act('select_item', step=1, substep=1)
        self.assertTrue(current['implementation']['archive'])
        self.assertNotIn('max(0, limit)', str(current['implementation']['diff']))
        self.assertFalse(current['capabilities']['review'])
        self.assertIsNone(current['draft'])
        self.act('select_version', version=2)
        current = self.act('select_item', step=1, substep=1)
        self.assertEqual(current['view']['diff'], 2)
        current = self.act('select_session', session='sane-review')
        self.assertIn('<p>', current['implementation']['review']['messages'][0]['html'])
        self.assertIn('Clamp negative', current['implementation']['review']['proposal_html'])
        self.assertEqual(current['draft']['key'], 'sane-review/review/search')

    def test_plan_conclusion_and_unavailable_actions_do_not_mutate(self):
        fixtures = deepcopy(self.controller.sessions)
        current = self.act('navigate', fragment='#session=sane-completed&tab=implement&panel=conclusion')
        self.assertEqual(current['implementation']['content_kind'], 'conclusion')
        self.assertIn('<h2>Search behavior</h2>', current['implementation']['conclusion_html'])
        self.assertTrue(all(row['status'] == 'validated' for row in current['implementation']['menu']))
        self.assertTrue(current['actions']['close']['visible'])
        self.assertEqual(self.act('unavailable', action='close'), current)
        current = self.act('select_panel', panel='plan')
        self.assertIn('Implementation Plan', current['implementation']['plan_html'])
        self.assertIsNone(current['implementation']['changes']['snapshot'])
        current = self.act('select_session', session='sane-interrupted')
        self.assertTrue(current['actions']['continue']['visible'])
        self.assertEqual(self.act('unavailable', action='continue'), current)
        self.assertEqual(self.controller.sessions, fixtures)

    def test_shallow_directory_compaction_and_explicit_neighbors(self):
        current = self.act('select_session', session='sane-corrections')
        snapshot = current['implementation']['changes']['snapshot']
        self.assertEqual(current['implementation']['changes']['initial_directories'], ['', 'src'])
        compact = self.controller.directory(snapshot, 'src')
        self.assertEqual(len(compact['entries']), 5)
        self.assertEqual(compact['hidden'], 3)
        self.assertIn('search.py', [entry['name'] for entry in compact['entries']])
        full = self.controller.directory(snapshot, 'src', True)
        self.assertEqual(len(full['entries']), 8)
        self.assertNotIn('labels.py', str(full))
        self.assertEqual(self.controller.directory(snapshot, 'src/support')['entries'], [{'name': 'helpers', 'directory': True}])

    def test_syntax_only_accepts_authorized_immutable_rows(self):
        current = self.act('select_session', session='sane-corrections')
        key = current['implementation']['diff']['syntax']
        with patch.object(Path, 'read_text', side_effect=AssertionError('No checkout reads')):
            path, rows = self.controller.syntax_source(key)
            lines = syntax_lines(path, rows)
        self.assertEqual([''.join(span['text'] for span in line) for line in lines], [text for text, _ in rows])
        self.assertTrue(any(span['role'] == 'keyword' for line in lines for span in line))
        self.act('select_version', version=1)
        with self.assertRaises(ValueError):
            self.controller.syntax_source(key)
        with self.assertRaises(ValueError):
            self.controller.syntax_source('/preview/src/search.py')
        self.assertEqual(parse_request({'v': 1, 'id': 1, 'type': 'syntax', 'syntax': key}).type, 'syntax')
        for request in ({'v': 1, 'id': 1, 'type': 'syntax', 'syntax': key, 'source': 'private'},
                        {'v': 1, 'id': 1, 'type': 'syntax', 'syntax': 'x' * 257}):
            with self.assertRaises(ValueError):
                parse_request(request)

    def test_syntax_preserves_multiline_context_and_literal_text(self):
        rows = (('value = """first', 'context'), ('old', 'removed'), ('new', 'added'), ('<script>literal</script>"""', 'context'), ('\treturn value', 'context'))
        lines = syntax_lines('example.py', rows)
        self.assertEqual([''.join(span['text'] for span in line) for line in lines], [text for text, _ in rows])
        self.assertTrue(all(span['role'] == 'string' for span in lines[1] + lines[2]))
        self.assertIn('<script>', ''.join(span['text'] for span in lines[3]))
