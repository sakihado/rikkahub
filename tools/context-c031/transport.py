"""Single-use exit for already encoded production requests. Never print HTTP data or worker logs."""
import http.client
import json
import os
import secrets
import socket
import subprocess
import time
from decimal import Decimal

from blind import PLAN, PUBLIC, ROOT, check_row, expected_arm, require, sha256, submission

TOOLS = ['workspace_read_file', 'workspace_write_file', 'workspace_edit_file', 'workspace_list_files',
         'workspace_search', 'conversation_history', 'session_state']
INDICES = {'probe': [0], 'flash': [1, 2], 'astra': [3, 4]}
FLASH = ('deepseek-flash', 'deepseek-v4-flash', 'deepseek-v4.1-flash', 'deepseek-v4.1-flash-1214')


def guard(lane, wire):
    require(lane in INDICES and 0 < len(wire) <= 8 * 1024 * 1024 and b'fixture-key-never-export' not in wire)
    body = json.loads(wire)
    common = {'model', 'stream', 'tools'}
    require(body['stream'] is False and all(t['type'] == 'function' for t in body['tools']))
    if lane == 'flash':
        require(body.keys() <= common | {'messages', 'thinking', 'temperature', 'top_p', 'max_tokens'})
        require(body['model'] == PLAN[0][0] and body['thinking'] == {'type': 'disabled'} and body['messages'])
        require(body['temperature'] == 0 and body['max_tokens'] == 32768)
        require([t['function']['name'] for t in body['tools']] == TOOLS)
    else:
        require(body.keys() <= common | {'input', 'instructions', 'reasoning', 'store', 'max_output_tokens',
                                         'include', 'prompt_cache_key'})
        require(body['model'] == PLAN[2][0] and body['store'] is False and body['reasoning']['effort'] == 'xhigh')
        require(body['max_output_tokens'] == 32768 and body['input'] and [t['name'] for t in body['tools']] == TOOLS)
        if lane == 'probe':
            require(len(wire) < 65536 and b'Do not call tools. Reply with just OK.' in wire)
            require(all(item.get('role') in ('system', 'developer', 'user') for item in body['input']))


def post(lane, key, wire, timeout):
    require(lane in INDICES)
    host, path = ('api.deepseek.com', '/chat/completions') if lane == 'flash' else ('aihub.dog', '/v1/responses')
    require(key and key.encode() not in wire)
    conn = http.client.HTTPSConnection(host, timeout=timeout)
    try:
        conn.request('POST', path, wire, {'Authorization': 'Bearer ' + key, 'Content-Type': 'application/json'})
        res = conn.getresponse()
        if res.status != 200:
            return res.status, b''
        raw = res.read(4 * 1024 * 1024 + 1)
        require(len(raw) <= 4 * 1024 * 1024 and key.encode() not in raw)
        return res.status, raw
    finally:
        conn.close()


def bill(lane, reply):
    def count(name, fields):
        value = fields.get(name) if isinstance(fields, dict) else None
        return value if type(value) is int and 0 <= value < 2**31 else None
    usage = reply.get('usage') or {}
    model = reply.get('model')
    if lane == 'flash':
        inp, out = 'prompt_tokens', 'completion_tokens'
        hit = count('prompt_cache_hit_tokens', usage)
        miss = count('prompt_cache_miss_tokens', usage)
        accepted = model in FLASH
        complete = len(reply.get('choices') or []) == 1 and reply['choices'][0].get('finish_reason') in ('stop', 'tool_calls')
    else:
        inp, out = 'input_tokens', 'output_tokens'
        hit = count('cached_tokens', usage.get('input_tokens_details'))
        miss = None
        accepted = model == PLAN[2][0]
        complete = reply.get('status') == 'completed' and not reply.get('error')
    prompt, output, total = count(inp, usage), count(out, usage), count('total_tokens', usage)
    reasoning = count('reasoning_tokens', usage.get(out + '_details'))
    # Never infer a currency from a URL, amount, token price or cache count.
    price, currency = usage.get('cost'), usage.get('currency')
    charge = None
    if currency in ('USD', 'CNY') and type(price) in (int, float) and 0 <= price < 1_000_000:
        charge = dict(amount=str(price), currency=currency)
    return dict(model=model if accepted else 'unexpected', charge=charge, input=prompt, output=output, hit=hit, miss=miss,
                reasoning=reasoning, total=total, completed=bool(complete))


def serve(client, nonce, lane, log, send):
    def record(**row):
        print(json.dumps(row), file=log, flush=True)
        os.fsync(log.fileno())

    allowed = INDICES[lane]
    current = None
    returned = None
    client.settimeout(240)
    with client.makefile('rb') as stream:
        require(stream.read(64) == nonce.encode())
        while True:
            tag = stream.read(1)
            require(tag)
            index = tag[0]
            if index == 255:
                require(current == allowed[-1])
                return
            if index != current:
                require(index in allowed and index == (allowed[0] if current is None else current + 1))
                current, n = index, 0
                print(f'worker {index} ready', flush=True)
                deadline = time.monotonic() + (600 if lane == 'probe' else 7200)
            n += 1
            require(n <= (1 if lane == 'probe' else 160))
            header = stream.read(4)
            size = int.from_bytes(header, 'big')
            require(len(header) == 4 and 0 < size <= 8 * 1024 * 1024)
            wire = stream.read(size)
            require(len(wire) == size)
            guard(lane, wire)
            start = time.monotonic()
            require(start < deadline)
            record(trial=index, attempt=n, bytes=size, timestamp=int(time.time()))
            status, raw = send(wire, min(600, deadline - start))
            elapsed = int(1000 * (time.monotonic() - start))
            if status != 200:
                record(trial=index, http=status, ms=elapsed)
                raise ValueError('http')
            receipt = bill(lane, json.loads(raw))
            record(trial=index, received=n, ms=elapsed, **receipt)
            if returned is None:
                returned = receipt['model']
            require(returned != 'unexpected' and returned == receipt['model'] and receipt['completed'])
            # Further protocol validation and usage reconciliation happen in the official consumer and TrialExit.
            require(receipt['input'] and receipt['output'] and receipt['total'] == receipt['input'] + receipt['output'])
            require(0 <= receipt['hit'] <= receipt['input'] and 0 < receipt['output'] <= 32768)
            if lane == 'flash':
                require(receipt['hit'] + receipt['miss'] == receipt['input'])
            else:
                require(0 <= receipt['reasoning'] <= receipt['output'])
            client.sendall(len(raw).to_bytes(4, 'big') + raw)


def stopped_row(folder, index, events, *, timing=False):
    reason = (folder / 'model-stop').read_text()
    require(reason in {'REPEAT_PERIOD_1', 'REPEAT_PERIOD_2', 'REPEAT_PERIOD_3', 'DUPLICATE_CALLS',
                       'GROUP_SIZE', 'TOOL_ARGUMENTS', 'CALL_IDS', 'STEP_LIMIT'})
    last = json.loads((folder / 'progress.jsonl').read_text().splitlines()[-1])
    pending = reason != 'STEP_LIMIT'
    count = last['attempts']
    require(last['phase'] == 'TURN_FAILED' and last['trial'] == index and last['pending'] is pending)
    require(last['failedCheck'] == (reason if pending else None) and last['adopted'] == count - int(pending))
    require(1 <= count <= 160 and (pending or count == 160) and len(events) == 2 * count)
    receipts, usage = [], []
    for n in range(1, count + 1):
        a, b = events[(n - 1) * 2:n * 2]
        require(a['trial'] == b['trial'] == index and a['attempt'] == b['received'] == n and b['completed'])
        require(b['model'] == events[1]['model'] and b['input'] + b['output'] == b['total'])
        receipts.append(f'reserve {n} 1000000 32768')
        if n <= last['adopted']:
            receipts.append(f"settle {n} {b['input']} {b['output']}")
        usage.append(b)
    require((folder / 'receipts').read_text().splitlines() == receipts)
    return dict(trial=index, model=PLAN[index-1][0], arm=expected_arm(index, timing), status='model_stopped', reason=reason,
                attempts=count, adopted=last['adopted'], pending=pending, turn=last['turn'], attribution='incomplete',
                input=sum(b['input'] for b in usage), output=sum(b['output'] for b in usage), hits=sum(b['hit'] for b in usage),
                reasoning=sum(b['reasoning'] for b in usage) if all(b['reasoning'] is not None for b in usage) else None)


def verify_timing(folder, index, count):
    prepared = [e for e in map(json.loads, (folder / 'progress.jsonl').read_text().splitlines())
                if e['phase'] == 'PREPARED']
    require(len(prepared) >= count)
    selected = False
    held = []
    for n, e in enumerate(prepared[:count], 1):
        require(e['trial'] == index and e['plannedAttempt'] == n and e['actual'] in ('F', 'C06'))
        if e['firstCutHeld']:
            require(index == 4 and not selected and e['actual'] == 'F' and e['qualified'])
            require(64000 < e['before'] < 96000 and e['selectedCount'] == 0)
            held.append(n)
        if e['selectedCount']:
            if index == 4 and not selected and e['actual'] == 'F':
                require(e['before'] >= 96000)
            selected = True
    return held


def reconcile(private, safe, lane, *, partial=False, timing=False):
    log = (safe / 'attempts.jsonl').read_text().splitlines()
    events = [json.loads(line) for line in log]
    if lane == 'probe':
        require(len(events) == 2 and events[-1]['received'] == 1)
        b = events[-1]
        require((private / 'receipts').read_text().splitlines() == [
            'reserve 1 1000000 32768', f"settle 1 {b['input']} {b['output']}"])
        return []
    raw = (private / 'snapshot.json').read_bytes()
    require(sha256(raw) == PUBLIC)
    public = json.loads(raw)
    rows = []
    j = 0
    for index in INDICES[lane]:
        folder = private / f'trial{index}'
        if (folder / 'model-stop').is_file():
            require(not (folder / 'report.json').exists())
            end = next((k for k in range(j, len(events)) if events[k]['trial'] != index), len(events))
            row = stopped_row(folder, index, events[j:end], timing=timing)
            if timing:
                row['heldSteps'] = verify_timing(folder, index, row['attempts'])
            rows.append(row)
            j = end
            continue
        if partial and not (folder / 'report.json').is_file():
            break
        row = check_row(folder, index, timing=timing, unpaired=bool(rows and rows[0]['status'] == 'model_stopped'))
        if timing:
            row['heldSteps'] = verify_timing(folder, index, row['modelSteps'])
            require(row['heldSteps'] == [n for n, step in enumerate(row['steps'], 1) if step['firstCutHeld']])
        charges = []
        for n, step in enumerate(row['steps'], 1):
            a, b = events[j:j + 2]
            j += 2
            require(a['trial'] == b['trial'] == index and a['attempt'] == b['received'] == n)
            require(b['model'] == row['returnedModel'] and a['bytes'] == step['bytes'])
            require(all(b[k] == step[k] for k in ('input', 'output', 'hit', 'reasoning')))
            if b['charge'] is not None:
                charges.append(b['charge'])
        if len(charges) == row['modelSteps'] and len({c['currency'] for c in charges}) == 1:
            row['actualCost'] = dict(source='reported_usage', currency=charges[0]['currency'],
                                     amount=str(sum(Decimal(c['amount']) for c in charges)))
        path = folder / 'changes.json'
        row['changeDigest'] = sha256(path.read_bytes())
        row['changedFiles'] = len(submission(path, public, row['changeDigest']))
        rows.append(row)
    if partial:
        pending = INDICES[lane][len(rows):]
        require(all(e['trial'] in pending for e in events[j:]))
    else:
        require(j == len(events))
    return rows


def run(private, safe, lane, send, *, timing=False):
    require(not timing or lane == 'astra')
    safe.mkdir(mode=0o700)
    nonce = secrets.token_hex(32)
    with socket.create_server(('127.0.0.1', 0)) as server, (safe / 'attempts.jsonl').open('x') as log:
        server.settimeout(480)
        env = {k: os.environ[k] for k in ('HOME', 'PATH', 'JAVA_HOME', 'ANDROID_HOME', 'GRADLE_USER_HOME',
                                         'LANG', 'TMPDIR') if k in os.environ}
        env.update(C031_WORKER=lane, C031_NONCE=nonce, C031_PORT=str(server.getsockname()[1]), C031_DIR=str(private))
        if timing:
            env['C031_TIMING'] = '1'
        command = ['./gradlew', '--no-daemon', '--offline', '--no-configuration-cache', '--console=plain',
                   ':app:testGithubDebugUnitTest', '--rerun', '-x', ':web:buildWebUi', '--tests', '*context.eval.BlindChannel.supervised']
        proc = subprocess.Popen(command, cwd=ROOT, env=env, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        try:
            client, _ = server.accept()
            with client:
                serve(client, nonce, lane, log, send)
            require(proc.wait(timeout=180) == 0)
            rows = reconcile(private, safe, lane, timing=timing)
            (safe / 'report.json').write_text(json.dumps(rows))
            return rows
        finally:
            if proc.poll() is None:
                proc.terminate()
            for i in INDICES[lane]:
                folder = private if i == 0 else private / f'trial{i}'
                for file in ('receipts', 'progress.jsonl', 'stop'):
                    if (folder / file).is_file():
                        (safe / f'{i}-{file}').write_bytes((folder / file).read_bytes())
