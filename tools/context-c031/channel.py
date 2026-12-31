"""Trusted steps on one fresh, owner-dispatched runner. Do not log private workspace data."""
import json
import os
import re
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from blind import PUBLIC, ROOT, VERSION, clean, collect, isolated, require, sha256, snapshot
from grade import google_stub

SAFE = ROOT / 'build/c031-safe'


def authorize(env):
    for key, value in dict(GITHUB_REPOSITORY='sakihado/rikkahub', GITHUB_REF='refs/heads/test/context-eval',
                           GITHUB_ACTOR='sakihado', GITHUB_RUN_ATTEMPT='1', GITHUB_EVENT_NAME='workflow_dispatch').items():
        require(env[key] == value)
    require(re.fullmatch('[1-9][0-9]*', env['GITHUB_RUN_ID']))
    require(re.fullmatch('[0-9a-f]{40}', env['APPROVED']) and env['APPROVED'] == env['GITHUB_SHA'])
    require(env['C031_LANE'] == 'check' and env['BATCH'] == 'C031-check')
    return dict(sha=env['APPROVED'], run=env['GITHUB_RUN_ID'], version=VERSION, lane=env['C031_LANE'])


def main(action):
    env = os.environ
    identity = authorize(env)
    clean(identity['sha'])
    root = Path(env['RUNNER_TEMP'])
    mock = root / 'c031-mock'
    if action == 'prepare':
        SAFE.mkdir(parents=True, exist_ok=False)
        (SAFE / 'identity.json').write_text(json.dumps(identity))
        google_stub(ROOT)
        raw = snapshot(mock)
        require(sha256(raw) == PUBLIC)
        (mock / 'snapshot.json').write_bytes(raw)
        return
    require(json.loads((SAFE / 'identity.json').read_text()) == identity)
    rows = collect(mock)
    require(len({r['changeDigest'] for r in rows}) == 1 and all(r['changedFiles'] == 1 for r in rows))
    if action == 'validate':
        print('validated four offline submissions')
        return
    require(action == 'controls')
    image = (root / 'c031-image.id').read_text().strip()
    report = dict(identity, rows=rows)
    isolated(mock, image, report, indices=(-1, 0, 1))
    grades = [json.loads(row) for row in (mock / 'grading.jsonl').read_text().splitlines()]
    require([g['hidden'] for g in grades] == [[0, 0, 0], [2, 2, 4], [0, 0, 0]])
    require(all(g['original'] == 32 and g['compile'] for g in grades))
    (SAFE / 'controls.json').write_text(json.dumps(grades))
    print('isolated historical controls and mock submission verified')


if __name__ == '__main__':
    main(sys.argv[1])
