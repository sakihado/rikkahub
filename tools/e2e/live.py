"""One opt-in Flash request. Only this runner process receives the API key."""

import http.client
from http.server import BaseHTTPRequestHandler, HTTPServer
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import threading

APP = 'me.rerere.rikkahub.debug'
MODEL = 'deepseek-flash'
QUESTION = 'What is 314 plus 271? Reply with just the three digits.'
LIMIT = 64


def payload(request):
    # Validate the app's actual user input. Never forward local headers, system context or tools.
    messages = request['messages']
    if (request.get('model') != MODEL or request.get('stream') is not True
            or any(m['role'] != 'system' for m in messages[:-1]) or messages[-1]['role'] != 'user'):
        raise ValueError('unexpected request')
    text = messages[-1]['content']
    if text not in (QUESTION, [{'type': 'text', 'text': QUESTION}]):
        raise ValueError('unexpected input')
    return {'model': MODEL, 'messages': [{'role': 'user', 'content': text}], 'stream': True,
            'max_tokens': LIMIT, 'thinking': {'type': 'disabled'}, 'stream_options': {'include_usage': True}}


class Relay(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_POST(self):
        state = self.server.state
        state['received'] += 1
        if self.path != '/v1/chat/completions' or state['received'] != 1:
            self.send_error(400)
            return
        try:
            size = int(self.headers.get('Content-Length', '0'))
            if not 0 < size <= 262144:
                raise ValueError('bad size')
            body = json.dumps(payload(json.loads(self.rfile.read(size))))
        except (ValueError, TypeError, KeyError, IndexError):
            self.send_error(400)
            return
        # HTTPServer is single-threaded. One attempt even on a timeout, 3xx or upstream error.
        upstream = http.client.HTTPSConnection('api.deepseek.com', timeout=45)
        try:
            state['attempts'] += 1
            upstream.request('POST', '/chat/completions', body, {
                'Content-Type': 'application/json', 'Authorization': 'Bearer ' + self.server.key,
            })
            response = upstream.getresponse()
            state['http'] = response.status
            if response.status != 200 or response.headers.get_content_type() != 'text/event-stream':
                self.send_error(502)
                return
            self.send_response(200)
            self.send_header('Content-Type', 'text/event-stream')
            self.end_headers()
            for line in response:
                self.wfile.write(line)
                if not line.startswith(b'data:'):
                    continue
                data = line[5:].strip()
                if data == b'[DONE]':
                    self.wfile.write(b'\n')
                    state['done'] = True
                    break
                event = json.loads(data)
                if event.get('usage'):
                    usage = event['usage']
                    state['tokens'] = [int(usage['prompt_tokens']), int(usage['completion_tokens'])]
                for choice in event.get('choices', []):
                    if choice.get('finish_reason') == 'stop':
                        state['stop'] = True
        except Exception as error:
            state['error'] = type(error).__name__
        finally:
            upstream.close()


def passed(state):
    tokens = state.get('tokens', [])
    return (state.get('http') == 200 and state.get('received') == state.get('attempts') == 1
            and state.get('done') and state.get('stop') and state.get('ui') and 'error' not in state
            and len(tokens) == 2 and tokens[0] > 0 and 0 < tokens[1] <= LIMIT and state.get('stored') == tokens)


def exercise(server):
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    try:
        result = subprocess.run(['adb', 'shell', 'am', 'instrument', '-w', '-r', '-e', 'smokePhase', 'live',
                                 '-e', 'class', 'me.rerere.rikkahub.e2e.ChatSmokeTest',
                                 APP + '.test/androidx.test.runner.AndroidJUnitRunner'],
                                capture_output=True, timeout=180)
        steps = subprocess.check_output(['adb', 'exec-out', 'run-as', APP, 'cat', 'files/smoke/steps.txt'],
                                        timeout=10, stderr=subprocess.DEVNULL).splitlines()
        server.state['ui'] = (result.returncode == 0 and b'OK (1 test)' in result.stdout.splitlines()
                              and b'passed live' in steps)
        for line in steps:
            if match := re.fullmatch(rb'usage (\d+) (\d+)', line):
                server.state['stored'] = [int(x) for x in match.groups()]
    finally:
        server.shutdown()
        thread.join()


def main():
    key = os.environ.pop('E2E_DEEPSEEK_API_KEY', '').strip()
    if not key or os.environ.get('GITHUB_RUN_ATTEMPT') != '1' or os.environ.get('GITHUB_EVENT_NAME') != 'workflow_dispatch':
        raise SystemExit('Missing key or not an initial manual dispatch')
    state = {'sha': os.environ['GITHUB_SHA'], 'model': MODEL, 'received': 0, 'attempts': 0}
    try:
        with HTTPServer(('127.0.0.1', 18765), Relay) as server:
            server.key = key
            server.state = state
            exercise(server)
    except Exception as error:
        state['error'] = type(error).__name__
    report = json.dumps(state)
    print(report)
    Path('build/live/result.json').write_text(report + '\n')
    if not passed(state):
        raise SystemExit('Live check failed; no retry')


if __name__ == '__main__':
    if len(sys.argv) == 4 and sys.argv[1] == 'check':
        data = json.loads(Path(sys.argv[2]).read_text())
        if data.get('sha') != sys.argv[3] or data.get('model') != MODEL or not passed(data):
            raise SystemExit('Wrong commit or incomplete live result')
        print('PASS: one live Flash response, UI, stored reply and usage')
    elif len(sys.argv) == 1:
        main()
    else:
        raise SystemExit('Unexpected arguments')
