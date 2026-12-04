"""Safe native content, immutable turn association and lazy detail projections."""

from copy import deepcopy
from html.parser import HTMLParser
import unittest

from preview.content import project_activity, project_messages, render_markdown
from preview.controller import PreviewController
from preview.fixtures import message, sample_sessions


class Tags(HTMLParser):
    def __init__(self, text):
        super().__init__()
        self.tags = []
        self.feed(text)

    def handle_starttag(self, tag, attrs):
        self.tags.append((tag, dict(attrs)))


class ContentTest(unittest.TestCase):
    def test_markdown_code_and_tables(self):
        html = render_markdown('# Title\n\n**bold** and `literal <x>`\n\n```python\nprint("<script>")\n```\n\n| A | B |\n| --- | --- |\n| one | two |')
        for tag in ('h1', 'strong', 'code', 'pre', 'table', 'th', 'td'):
            self.assertIn(tag, [name for name, _ in Tags(html).tags])
        self.assertIn('&lt;script&gt;', html)

    def test_raw_html_unsafe_links_images_and_attributes(self):
        html = render_markdown('<script>alert(1)</script>\n\n<img src=x onerror=alert(1)>\n\n'
            '[bad](javascript:alert%281%29) [data](data:text/html,hello) [local](file:///tmp/private) '
            '[relative](/execute) [protocol-relative](//evil.example) [credentials](https://user:secret@example.org) '
            '[safe](https://example.org/path?q=%22) ![remote](https://example.org/image.png)\n\n'
            '<https://example.org/safe>')
        tags = Tags(html).tags
        self.assertNotIn('script', [name for name, _ in tags])
        self.assertNotIn('img', [name for name, _ in tags])
        links = [attrs for name, attrs in tags if name == 'a']
        self.assertEqual(len(links), 2)
        for link in links:
            self.assertTrue(link['href'].startswith('https://example.org/'))
            self.assertEqual(link['rel'], 'noopener noreferrer')
            self.assertEqual(link['target'], '_blank')
        self.assertIn('&lt;script&gt;', html)
        self.assertIn('[Image: remote]', html)

    def test_literal_user_text_and_filenames(self):
        info = {'objective_plans': [], 'objective_plan_turns': [], 'implementation_branches': []}
        records = [message('u', 'user', '**not bold**\n<unsafe>.svg & README.md')]
        html = project_messages(records, info)[0]['html']
        self.assertIn('**not bold**', html)
        self.assertIn('&lt;unsafe&gt;.svg &amp; README.md', html)
        self.assertNotIn('strong', [tag for tag, _ in Tags(html).tags])
        details = project_activity([{'kind': 'tool', 'callId': 'read', 'toolName': 'read',
            'arguments': {'filePath': '<img onerror=alert(1)>.txt'}, 'result': {'output': '<script>literal</script>'}}])
        self.assertIn('<img onerror=alert(1)>.txt', details[0]['arguments'])
        self.assertEqual(details[0]['output'], '<script>literal</script>')
        self.assertNotIn('html', details[0])

    def test_plans_belong_only_to_completed_turns_without_mutation(self):
        old, new = message('old', 'assistant', 'Old plan'), message('new', 'assistant', 'New plan')
        records = [message(name, 'assistant', name) for name in ('intermediate', 'answer-1', 'answer-2', 'answer-3')]
        info = {'objective_plans': [old, new], 'objective_plan_turns': [
            {'message_id': 'answer-1', 'objective_id': 'old', 'updated': True},
            {'message_id': 'answer-2', 'objective_id': 'old', 'updated': False},
            {'message_id': 'answer-3', 'objective_id': 'new', 'updated': True}],
            'implementation_branches': [{'id': 'existing', 'objective_id': 'old'}]}
        before = deepcopy((records, info))
        result = project_messages(records, info)
        self.assertIsNone(result[0]['objective'])
        self.assertEqual([item['objective']['title'] for item in result[1:]],
                         ['Objective plan · updated', 'Objective plan', 'Objective plan · updated'])
        self.assertEqual(result[1]['objective']['branch'], 'existing')
        self.assertEqual(result[3]['objective']['branch'], '')
        self.assertEqual((records, info), before)

    def test_fixture_projections_keep_lazy_details_and_fixed_states(self):
        controller = PreviewController()
        fixtures = deepcopy(controller.sessions)
        for fixture in sample_sessions():
            state, _ = controller.dispatch('select_session', {'session': fixture.id})
            self.assertEqual(state['view']['discussion_readonly'], fixture.implementation is not None)
            self.assertNotIn('Ran 16 sample tests', str(state['messages']))
            for record in state['messages']:
                if record['kind'] == 'activity':
                    self.assertTrue(controller.detail(record['detail']['id']))
                elif record['role'] == 'assistant':
                    self.assertIn('html', record)
        self.assertEqual(controller.sessions, fixtures)
        state, _ = controller.dispatch('select_session', {'session': 'attention'})
        tool = controller.detail(state['messages'][1]['detail']['id'])[0]
        self.assertEqual((tool['status'], tool['confidence']), ('Refused', 'Confidence 70%'))
        state, _ = controller.dispatch('select_session', {'session': 'slop-long'})
        self.assertEqual(len([r for r in state['messages'] if r['kind'] == 'compaction']), 1)
        state, _ = controller.dispatch('select_session', {'session': 'sane-planning'})
        self.assertIn('Bound search results', state['planning']['html'])
        self.assertIsNone(state['implementation'])
