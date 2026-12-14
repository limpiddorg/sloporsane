"""Exercise dictation through sosd without network access, weights or API keys."""

from contextlib import contextmanager
import json
import os
from pathlib import Path
import socket
import tempfile

from daemon_service_test import daemon, wait_for_socket


@contextmanager
def connect(path):
    with socket.socket(socket.AF_UNIX) as client:
        client.settimeout(8)
        client.connect(str(path))
        with client.makefile('rb') as stream:
            def receive():
                while True:
                    event = json.loads(stream.readline())
                    if event['type'] != 'integration.ping':
                        return event
                    client.sendall(json.dumps({'type': 'integration.pong', 'pingId': event['pingId']}).encode() + b'\n')

            def request(kind, expected='voice.state', **fields):
                message = {'type': 'voice.' + kind, 'requestId': 'test:' + kind, **fields}
                client.sendall(json.dumps(message).encode() + b'\n')
                reply = receive()
                assert reply['requestId'] == message['requestId'] and reply['type'] == expected, reply
                assert 'pcm' not in reply
                return reply

            ready = receive()
            assert ready['type'] == 'daemon.ready' and ready['info']['voice']['version'] == 1
            yield ready['info']['voice'], request


def main():
    with tempfile.TemporaryDirectory(dir='.') as directory:
        root = Path(directory).resolve()
        env = dict(os.environ, XDG_DATA_HOME=str(root / 'data'), XDG_CONFIG_HOME=str(root / 'config'),
                   XDG_STATE_HOME=str(root / 'state'), XDG_CACHE_HOME=str(root / 'cache'))
        path = Path(directory) / 's.sock'
        arguments = [path, root / 'sessions']
        with daemon(arguments, env) as process:
            wait_for_socket(path, process)
            with connect(path) as (voice, request):
                assert voice['model'] == '' and voice['language'] == 'auto'
                catalog = request('get')
                assert catalog['info']['voice'] == voice and not catalog['downloading']
                models = {model['id']: model for model in catalog['models']}
                assert not models['base']['installed'] and models['openai']['cloud']
                request('download', 'request.failed', model='../other')
                request('select', 'request.failed')
                request('select', 'request.failed', model='base')
                request('select', 'request.failed', model='openai')
                request('select', 'request.failed', model='', language='xx')
                request('transcribe', 'request.failed', model='base', pcm='AQA=')
                # A file of the right size is not sufficient to enter the inference library.
                model = root / 'data/sos/models/voice/ggml-base.bin'
                model.parent.mkdir(parents=True, exist_ok=True)
                with model.open('wb') as file:
                    file.truncate(models['base']['bytes'])
                request('select', model='base', language='fr')
                with connect(path) as (shared, second):
                    assert shared['model'] == 'base' and shared['language'] == 'fr'
                    second('delete', 'request.failed', model='base')
                    second('transcribe', 'request.failed', model='openai', pcm='AQA=')
                    for pcm in (None, '', 'not base64', 'AA==', 'AAA=', 'A' * 2560004):
                        error = request('transcribe', 'request.failed', model='base', pcm=pcm)
                        assert 'not base64' not in error['error']
                    error = request('transcribe', 'request.failed', model='base', pcm='AQA=')
                    assert 'verification failed' in error['error'], error
                    second('abort', 'voice.aborted')
            assert process.wait(timeout=5) == 0
        with daemon(arguments, env) as process:
            wait_for_socket(path, process)
            with connect(path) as (voice, request):
                assert voice == shared
                request('select', model='', language='auto')
                request('delete', model='base')
                assert not model.exists()
                assert not any((root / 'sessions').glob('*/session.sqlite'))


if __name__ == '__main__':
    main()
