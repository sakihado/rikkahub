import io
import json
import runpy
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

flash = runpy.run_path(str(Path(__file__).parents[1] / 'context-flash.py'))


class FlashBoundary(unittest.TestCase):
    def test_approval(self):
        env = dict(GITHUB_EVENT_NAME='workflow_dispatch', GITHUB_RUN_ATTEMPT='1', GITHUB_REPOSITORY='sakihado/rikkahub',
                   GITHUB_REF='refs/heads/main', GITHUB_ACTOR='sakihado', GITHUB_SHA='a'*40, GITHUB_RUN_ID='12',
                   BATCH='C071D0-96', APPROVED='a'*40)
        flash['authorize'](env)
        for key in env:
            with self.assertRaises(ValueError):
                flash['authorize'](dict(env, **{key: '2' if key != 'GITHUB_RUN_ID' else ''}))

    def test_wire_guard(self):
        good = request()
        flash['check_request'](json.dumps(good).encode())
        for k, v in dict(model='other', stream=True, max_tokens=1025, temperature=1, n=2, tools=[],
                         thinking={'type': 'enabled'}, messages=['fixture-key-never-export']).items():
            with self.assertRaises(ValueError):
                flash['check_request'](json.dumps(dict(good, **{k: v})).encode())

    def test_fail_closed(self):
        wire = json.dumps(request()).encode()
        frame = len(wire).to_bytes(4, 'big') + wire
        valid = simulate(wire, 1)
        for response in (None, b'{}', valid.replace(b'prompt_tokens', b'absent'), valid.replace(b'2237', b'2238'), valid.replace(b'stop', b'length'), valid):
            with tempfile.TemporaryDirectory() as tmp, patch('socket.socket') as client, \
                    patch.dict(flash['serve'].__globals__, LIMIT=1):
                client.makefile.return_value = io.BytesIO(b'x'*64 + frame*2)
                sent = []
                def send(body, timeout):
                    sent.append(body)
                    if response is None:
                        raise ConnectionError()
                    return response
                with self.assertRaises((ValueError, KeyError, ConnectionError)):
                    flash['serve'](client, 'x'*64, Path(tmp), send)
                self.assertEqual([wire], sent)
                log = (Path(tmp) / 'attempts.jsonl').read_text()
                self.assertEqual(1, log.count('"attempt"'))
                self.assertNotIn('content', log)

    def test_exact_body_and_key_isolation(self):
        wire = json.dumps(request()).encode()
        with patch('http.client.HTTPSConnection') as factory:
            conn = factory.return_value
            response = conn.getresponse.return_value
            response.status = 200
            response.read.return_value = b'{}'
            self.assertEqual(b'{}', flash['post']('fake', wire, 10))
            conn.request.assert_called_once_with('POST', '/chat/completions', wire,
                                                 {'Authorization': 'Bearer fake', 'Content-Type': 'application/json'})
            response.read.return_value = b'{"content":"fake"}'
            with self.assertRaises(ValueError):
                flash['post']('fake', wire, 10)

    def test_no_follow_or_retry(self):
        for status in (302, 429, 503):
            with patch('http.client.HTTPSConnection') as factory:
                conn = factory.return_value
                conn.getresponse.return_value.status = status
                with self.assertRaises(ValueError):
                    flash['post']('fake', b'{}', 10)
                factory.assert_called_once_with('api.deepseek.com', timeout=10)
                conn.request.assert_called_once()


def request():
    return dict(model=flash['MODEL'], stream=False, max_tokens=1024, temperature=0,
                messages=[dict(role='assistant', content='probe')], thinking={'type': 'disabled'},
                tools=[dict(type='function', function=dict(name=name)) for name in flash['TOOLS']])


def simulate(wire, timeout):
    # Probe the real bridge with two calls in one choice, a nonzero cold hit and a deliberately wrong answer.
    messages = json.loads(wire)['messages']
    message = {'role': 'assistant', 'content': '[]'}
    if len([m for m in messages if m['role'] == 'user']) == 1 and not any(m['role'] == 'tool' for m in messages):
        files = ('trace', 'trace') if 'trace' in str(messages[-1]) else ('spec', 'app')
        if files[0] == 'spec':
            paths = ['/workspace/' + name for name in ('app', 'spec', *(f'r{i}' for i in range(1, 8)))]
            assert all(path in str(messages) for path in paths)
            assert 'driver=legacy@' not in str(messages)
        message = dict(role='assistant', content=None, tool_calls=[
            dict(id=f'call_{i}', type='function', function=dict(name='workspace_read_file',
                 arguments=json.dumps({'path': '/workspace/' + name}))) for i, name in enumerate(files)])
    elif messages[-1]['role'] == 'tool':
        if [m['tool_call_id'] for m in messages[-2:]] != ['call_0', 'call_1']:
            raise AssertionError('missing ordered replies')
    choice = dict(index=0, message=message, finish_reason='tool_calls' if 'tool_calls' in message else 'stop')
    usage = dict(prompt_tokens=2301, prompt_cache_hit_tokens=64, prompt_cache_miss_tokens=2237,
                 completion_tokens=50, total_tokens=2351)
    return json.dumps(dict(id='r', object='chat.completion', created=1, model='deepseek-v4-flash', choices=[choice],
                           usage=usage)).encode()


if __name__ == '__main__':
    with tempfile.TemporaryDirectory() as tmp:
        rows = flash['run'](Path(tmp) / 'mock', simulate, {'mode': 'simulation'})
        assert all(r['status'] == 'task_failed' and r['steps'][0]['op'] == 'file+file' for r in rows)
        assert len({r['steps'][0]['post'] for r in rows[1:]}) == 1
        progress = [json.loads(line) for line in (Path(tmp) / 'mock/progress.jsonl').read_text().splitlines()]
        assert [e['trial'] for e in progress if e['phase'] == 'REPORTED'] == list(range(1, 7))
        assert sum(e['phase'] == 'ADOPTED' for e in progress) == sum(len(r['steps']) for r in rows)
        print('mock only:', [(r['trial'], r['arm'], len(r['steps']), r['input'], r['hits']) for r in rows])
