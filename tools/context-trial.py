#!/usr/bin/env python3
"""C07.1C only: launch one offline batch; collect never executes Gradle."""
import hashlib
import json
import os
import re
import subprocess
import sys
import uuid
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
OUT = ROOT / 'build' / 'context-trials'
VERSION = 'C071C-1'


def require(condition):
    if not condition:
        raise SystemExit('Invalid, incomplete or mismatched mock batch')


def checksum(directory):
    h = hashlib.sha256()
    for name in ('version', 'receipts', 'report.jsonl'):
        h.update((directory / name).read_bytes())
    return h.hexdigest()


def main(action, run, sha):
    require(re.fullmatch('[0-9a-f]{32}', run) and re.fullmatch('[0-9a-f]{40}', sha))
    directory = OUT / run
    if action == 'mock':
        def git(*args):
            return subprocess.check_output(['git', *args], cwd=ROOT, text=True).strip()
        require(git('rev-parse', 'HEAD') == sha and not git('status', '--porcelain'))
        directory.mkdir(mode=0o700, parents=True, exist_ok=False)
        print('mock', run, sha, flush=True)
        subprocess.run(['./tools/fast-check.sh', 'app', '--tests', '*StrategyTrialTest.matrix', '--rerun'],
                       cwd=ROOT, env=dict(os.environ, C071C_RUN=run, C071C_SHA=sha), check=True)
        require(git('rev-parse', 'HEAD') == sha and not git('status', '--porcelain'))
        (directory / 'verified').write_text(checksum(directory))
    else:
        require(action == 'collect')
    require((directory / 'version').is_file() and (directory / 'receipts').is_file())
    require((directory / 'version').read_text() == f'{VERSION} {run} {sha}')
    pending = used = output = attempts = 0
    settled = []
    for line in (directory / 'receipts').read_text().splitlines():
        op, number, size, emitted = line.split()
        if op == 'reserve':
            attempts += 1
            require(not pending and int(emitted) == 1024 and int(size) > 4096)
            pending = int(size)
        else:
            require(op == 'settle' and 0 < int(size) <= pending and 0 < int(emitted) <= 1024)
            settled.append((int(size), int(emitted)))
            used += int(size)
            output += int(emitted)
            pending = 0
        require(int(number) == attempts and attempts <= 600 and used + pending <= 8000000)
    print('attempts', attempts, 'settled', used, output, 'pending', pending, 1024 if pending else 0)
    verified = directory / 'verified'
    if not verified.is_file():
        stop = directory / 'stop'
        reason = stop.read_text() if stop.is_file() else 'unsettled' if pending else 'interrupted_or_environment'
        require(reason in {'limit', 'task_failed', 'unsettled', 'interrupted_or_environment'})
        raise SystemExit('Incomplete mock batch: ' + reason)
    require(not pending and verified.read_text() == checksum(directory))
    results = [json.loads(row) for row in (directory / 'report.jsonl').read_text().splitlines()]
    require([(s['input'], s['output']) for r in results for s in r['steps']] == settled)
    require(results and all(r['status'] == 'pass' and r['model'] == 'deepseek-flash' for r in results))
    require(sum(r['input'] for r in results) == used
            and sum(r['output'] for r in results) == output and len({(r['task'], r['arm']) for r in results}) == len(results))
    print(VERSION, run, sha)
    for r in results:
        print(*(r[k] for k in ['task', 'arm', 'status', 'input', 'output', 'hits', 'qualified', 'fallback',
                                'choice', 'wire', 'action', 'attribution']), len(r['steps']))


if __name__ == '__main__':
    if len(sys.argv) == 3 and sys.argv[1] == 'mock':
        main('mock', uuid.uuid4().hex, sys.argv[2])
    elif len(sys.argv) == 4 and sys.argv[1] == 'collect':
        main(*sys.argv[1:])
    else:
        raise SystemExit('mock FULL_SHA | collect RUN_ID FULL_SHA')
