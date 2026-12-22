"""One Sane change and a correction, served only inside a disposable TestHome."""
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from itertools import count
import json
from pathlib import Path
import subprocess
import sys


class Provider(BaseHTTPRequestHandler):
    sequence = count()

    def reply(self, body):
        data = json.dumps(body).encode()
        self.send_response(200)
        self.send_header('Content-Type', 'application/json')
        self.send_header('Content-Length', str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def do_GET(self):
        self.reply({'data': [{'id': 'mock'}]})

    def do_POST(self):
        body = json.loads(self.rfile.read(int(self.headers['Content-Length'])))
        messages = body['messages']
        tools = {item['function']['name'] for item in body.get('tools', [])}
        user = max((i for i, m in enumerate(messages) if m['role'] == 'user'), default=0)
        output = {'role': 'assistant', 'content': 'Fixture response.'}

        def tool(name, **args):
            output['content'] = None
            output.setdefault('tool_calls', []).append({'type': 'function', 'id': f'call-{next(self.sequence)}',
                'function': {'name': name, 'arguments': json.dumps(args)}})

        if 'Generate a short session title' not in str(messages[0]['content']) and not any(m['role'] == 'tool' for m in messages[user + 1:]):
            if 'propose_step_rework' in tools:
                # No proposal unless the native review supplied the selected saved hunk.
                if 'Currently displayed hunk (zero-based 0)' in str(messages) and '+initial' in str(messages):
                    tool('propose_step_rework', request='- Replace the initial text with corrected text.')
            elif 'complete_implementation_step' in tools:
                revised = 'Correct or re-examine' in str(messages[user]['content'])
                if revised:
                    tool('report_implementation_progress', substep=0, status='correcting', explanation='Revise the original text.')
                text = 'corrected' if revised else 'initial'
                tool('write', filePath='state.txt', content=text + '\n', explanation=f'Store the {text} text.')
                tool('report_implementation_progress', substep=0, status='completed', explanation=f'Stored {text} text.')
                if revised:
                    tool('report_implementation_progress', substep=None, status='validating', explanation='No command is needed.')
                tool('complete_implementation_step', explanation='Updated state.txt.', substeps=[{}], conclusion=f'Saved {text} text.')
            elif 'submit_implementation_plan' in tools:
                tool('submit_implementation_plan', steps=[{'title': 'Update state', 'objective': 'Change state.txt.',
                    'substeps': [{'title': 'Write text', 'intention': 'Set known content.', 'changes': 'Replace state.txt.'}],
                    'validation': ['No command is needed for fixed text.']}])
            elif 'submit_objective_plan' in tools:
                tool('submit_objective_plan', plan='Store fixed text in state.txt.')
        self.reply({'choices': [{'message': output, 'finish_reason': 'tool_calls' if output.get('tool_calls') else 'stop'}]})


workspace = Path('workspace')
workspace.mkdir()
(workspace / 'state.txt').write_text('baseline\n')
for arguments in [('init', '--template=', '-q'), ('add', 'state.txt'),
                  ('-c', 'user.name=SOS', '-c', 'user.email=test@localhost', 'commit', '-qm', 'Baseline')]:
    subprocess.run([sys.argv[1], *arguments], cwd=workspace, check=True, timeout=5)
with ThreadingHTTPServer(('127.0.0.1', 0), Provider) as server:
    config = Path('.config/sos/config.json')
    config.parent.mkdir(parents=True, exist_ok=True)
    config.write_text(json.dumps({'provider': 'custom-test', 'model': 'mock', 'reasoning': 'none',
        'custom_providers': {'custom-test': {'name': 'Mock', 'base_url': f'http://127.0.0.1:{server.server_port}'}}}))
    config.chmod(0o600)
    Path('ready').touch()
    server.serve_forever()
