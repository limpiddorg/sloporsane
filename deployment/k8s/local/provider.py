from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
from uuid import uuid4


class Provider(BaseHTTPRequestHandler):
    def respond(self, document):
        data = json.dumps(document).encode()
        self.send_response(200)
        self.send_header('Content-Type', 'application/json')
        self.send_header('Content-Length', str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def do_GET(self):
        self.respond({'data': [{'id': 'test-model'}]})

    def do_POST(self):
        self.rfile.read(int(self.headers['Content-Length']))
        self.respond({'id': uuid4().hex, 'choices': [{'message': {'role': 'assistant', 'content': 'Fixture response'},
                                                     'finish_reason': 'stop'}],
                      'usage': {'prompt_tokens': 10, 'completion_tokens': 2}})


with ThreadingHTTPServer(('127.0.0.1', 0), Provider) as server:
    print(server.server_port, flush=True)
    server.serve_forever()
