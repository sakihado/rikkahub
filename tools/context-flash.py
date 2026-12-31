"""One serial C071D0 batch. Only an owner dispatch can create the HTTPS exchange."""
import http.client
import json
import os
import re
import secrets
import socket
import subprocess
import sys
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
MODEL = 'deepseek-flash'
RETURNED = (MODEL, 'deepseek-v4-flash', 'deepseek-v4.1-flash', 'deepseek-v4.1-flash-1214')
TOOLS = ['workspace_read_file', 'workspace_write_file', 'conversation_history', 'session_state']
PLAN = [('T3_OPEN', 'F')] + [('T2_NEAR', a) for a in ('OFF', 'F', 'EDGE', 'EDGE', 'F')]
LIMIT = 96
SIZE = 262144


def require(ok, reason='invalid'):
    if not ok:
        raise ValueError(reason)


def authorize(env):
    sha = env['GITHUB_SHA']
    require(env['GITHUB_EVENT_NAME'] == 'workflow_dispatch' and env['GITHUB_RUN_ATTEMPT'] == '1'
            and env['GITHUB_REPOSITORY'] == 'sakihado/rikkahub' and env['GITHUB_ACTOR'] == 'sakihado'
            and env['GITHUB_REF'] == 'refs/heads/main' and re.fullmatch('[0-9a-f]{40}', sha)
            and env['APPROVED'] == sha and env['BATCH'] == 'C071D0-96' and env['GITHUB_RUN_ID'].isdigit())


def post(key, wire, timeout):
    # One request on a fresh TLS connection. Never forward application headers or follow a Location.
    connection = http.client.HTTPSConnection('api.deepseek.com', timeout=timeout)
    try:
        connection.request('POST', '/chat/completions', wire,
                           {'Authorization': 'Bearer ' + key, 'Content-Type': 'application/json'})
        response = connection.getresponse()
        require(response.status == 200, 'http')
        raw = response.read(SIZE + 1)
        require(len(raw) <= SIZE and key.encode() not in raw)
        return raw
    finally:
        connection.close()


def check_request(wire):
    body = json.loads(wire)
    require(body['model'] == MODEL and body['max_tokens'] == 1024 and body['temperature'] == 0
            and body['stream'] is False and body['thinking'] == {'type': 'disabled'} and body['messages']
            and all(tool['type'] == 'function' for tool in body['tools'])
            and [tool['function']['name'] for tool in body['tools']] == TOOLS
            and set(body) <= {'model', 'messages', 'tools', 'temperature', 'max_tokens', 'stream', 'thinking', 'top_p'}
            and b'fixture-key-never-export' not in wire, 'request')


def serve(client, nonce, directory, send):
    # One authenticated stream; the JVM waits for adoption before it can send the next body.
    deadline = time.monotonic() + 1200
    client.settimeout(100)
    with client.makefile('rb') as stream, (directory / 'attempts.jsonl').open('x') as log:
        def record(**fields):
            print(json.dumps(fields), file=log, flush=True)
            os.fsync(log.fileno())

        require(stream.read(64) == nonce.encode())
        for number in range(1, LIMIT + 2):
            header = stream.read(4)
            require(len(header) == 4, 'interrupted')
            size = int.from_bytes(header, 'big')
            if not size:
                return
            require(number <= LIMIT and size <= SIZE, 'limit')
            wire = stream.read(size)
            require(len(wire) == size)
            check_request(wire)
            require(time.monotonic() < deadline, 'limit')
            record(attempt=number, bytes=size)
            remaining = deadline - time.monotonic()
            require(remaining > 0, 'limit')
            raw = send(wire, min(90, remaining))
            result = json.loads(raw)
            # Keep the provider bill even if the answer is truncated or adoption subsequently fails.
            usage = result.get('usage') or {}

            def count(field):
                v = usage.get(field)
                return v if type(v) is int and 0 <= v <= 2**31 - 1 else None

            prompt, output = count('prompt_tokens'), count('completion_tokens')
            hit, miss, total = count('prompt_cache_hit_tokens'), count('prompt_cache_miss_tokens'), count('total_tokens')
            model = result.get('model')
            record(received=number, prompt=prompt, output=output, hit=hit, miss=miss, total=total,
                   model=model if model in RETURNED else 'unexpected')
            require(None not in (prompt, output, hit, miss, total), 'usage')
            require(0 < prompt <= 1_000_000 and 0 < output <= 1024 and prompt == hit + miss
                    and total == prompt + output, 'usage')
            require(model in RETURNED and len(result['choices']) == 1
                    and result['choices'][0]['finish_reason'] in ('stop', 'tool_calls'), 'response')
            client.sendall(len(raw).to_bytes(4, 'big') + raw)


def verify(directory):
    rows = [json.loads(line) for line in (directory / 'report.jsonl').read_text().splitlines()]
    require([(r['task'], r['arm']) for r in rows] == PLAN)
    require(all(r['trial'] == i and r['model'] == MODEL and r['steps'] and r['status'] in ('pass', 'task_failed')
                for i, r in enumerate(rows, 1)))
    steps = [s for r in rows for s in r['steps']]
    events = [json.loads(line) for line in (directory / 'attempts.jsonl').read_text().splitlines()]
    require(len(events) == len(steps) * 2 <= LIMIT * 2)
    receipts = (directory / 'receipts').read_text().splitlines()
    require(len(receipts) == len(events))
    for i, step in enumerate(steps):
        a, b = events[2*i:2*i+2]
        require(receipts[2*i:2*i+2] == [f'reserve {i+1} 1000000 1024',
                                        f"settle {i+1} {step['input']} {step['output']}"])
        require(a == {'attempt': i+1, 'bytes': step['bytes']} and b['received'] == i+1
                and (b['prompt'], b['output'], b['hit']) == (step['input'], step['output'], step['hit']))
    return rows


def run(directory, send, metadata):
    directory.mkdir(parents=True, exist_ok=False, mode=0o700)
    status = directory / 'status.json'

    def mark(code):
        status.write_text(json.dumps(dict(metadata, status=code, model=MODEL, version='C071D0-96')))

    mark('interrupted')
    nonce = secrets.token_hex(32)
    with socket.create_server(('127.0.0.1', 0)) as server:
        server.settimeout(180)
        env = dict(os.environ, C071D_PORT=str(server.getsockname()[1]), C071D_NONCE=nonce, C071D_DIR=str(directory))
        env.pop('CONTEXT_DEEPSEEK_API_KEY', None)
        command = ['./tools/fast-check.sh', 'app', '--tests', '*context.eval.FlashBatch.fixed', '--rerun', '--no-build-cache']
        proc = subprocess.Popen(command, cwd=ROOT, env=env, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        try:
            client, _ = server.accept()
            with client:
                serve(client, nonce, directory, send)
            require(proc.wait(timeout=90) == 0, 'worker')
            rows = verify(directory)
            mark('complete')
            return rows
        except Exception as exc:
            # Never log a response, payload, exception text or a Gradle test report.
            codes = ('request', 'response', 'usage', 'worker', 'limit', 'http', 'interrupted')
            mark(str(exc) if type(exc) is ValueError and str(exc) in codes else 'unsettled_or_environment')
            raise
        finally:
            if proc.poll() is None:
                proc.terminate()


def main():
    key = os.environ.pop('CONTEXT_DEEPSEEK_API_KEY', '').strip()
    authorize(os.environ)
    sha = os.environ['GITHUB_SHA']
    require(key and subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=ROOT, text=True).strip() == sha)
    run(ROOT / 'build/context-flash', lambda body, timeout: post(key, body, timeout),
        dict(sha=sha, run=os.environ['GITHUB_RUN_ID']))


if __name__ == '__main__':
    try:
        main()
    except Exception:
        sys.exit('D0 stopped. Inspect sanitized status and receipts only; do not rerun.')
