"""Only trusted steps on an owner-dispatched runner. Never log HTTP, workspace data or exceptions with secrets."""
import json
import os
import re
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import transport
from blind import BASE, FIX, HARNESS, PUBLIC, ROOT, VERSION, clean, collect, isolated, require, sha256, snapshot
from grade import google_stub

SAFE = ROOT / 'build/c031-safe'
DIAGNOSTIC = 'C071D-C031-2'
ASTRA_ONLY = 'C071D-C031-3'
TIMING = 'C071D-C031-4'


def authorize(env):
    for key, value in dict(GITHUB_REPOSITORY='sakihado/rikkahub', GITHUB_REF='refs/heads/test/context-eval',
                           GITHUB_ACTOR='sakihado', GITHUB_RUN_ATTEMPT='1', GITHUB_EVENT_NAME='workflow_dispatch').items():
        require(env[key] == value)
    require(re.fullmatch('[1-9][0-9]*', env['GITHUB_RUN_ID']))
    require(re.fullmatch('[0-9a-f]{40}', env['APPROVED']) and env['APPROVED'] == env['GITHUB_SHA'])
    lane = env['C031_LANE']
    batch = env['BATCH']
    allowed = {'C031-check': ('check',), VERSION: ('flash', 'astra'),
               DIAGNOSTIC: ('flash',), ASTRA_ONLY: ('astra',), TIMING: ('astra',)}
    require(lane in allowed.get(batch, ()))
    return dict(sha=env['APPROVED'], run=env['GITHUB_RUN_ID'], version=batch if lane != 'check' else VERSION, lane=lane,
                harness=HARNESS, base=BASE, reference=FIX, snapshot=PUBLIC)


def calibrated(grades, identity, image):
    require([g['trial'] for g in grades] == [-1, 0, 1])
    require([g['hidden'] for g in grades] == [[0, 0, 0], [2, 2, 4], [0, 0, 0]])
    require(all(g['original'] == 32 and g['compile'] and g['image'] == image and
                g['binding']['sha'] == identity['sha'] and g['binding']['run'] == identity['run'] for g in grades))


def main(action):
    # Strip the only step credential before spawning *any* child, even git. The JVM gets an allowlist.
    key = os.environ.pop('C031_KEY', '').strip()
    env = os.environ
    identity = authorize(env)
    lane = identity['lane']
    timing = identity['version'] == TIMING
    paid = action in transport.INDICES
    require(bool(key) == paid)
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
    if action == 'validate':
        rows = collect(mock)
        require(len({r['changeDigest'] for r in rows}) == 1 and all(r['changedFiles'] == 1 for r in rows))
        print('validated four offline submissions')
        return
    image = (root / 'c031-image.id').read_text().strip()
    controls = SAFE / 'controls.json'
    if action == 'controls':
        isolated(mock, image, dict(identity, rows=collect(mock)), indices=(-1, 0, 1))
        grades = [json.loads(row) for row in (mock / 'grading.jsonl').read_text().splitlines()]
        calibrated(grades, identity, image)
        controls.write_text(json.dumps(grades))
        print('isolated historical controls and mock submission verified')
        return
    calibrated(json.loads(controls.read_text()), identity, image)
    require(lane != 'check')
    if paid:
        require(action == lane or action == 'probe' and lane == 'flash' and identity['version'] == VERSION)
        if action == 'flash' and identity['version'] == VERSION:
            require((SAFE / 'probe/report.json').read_text() == '[]')
        private = root / ('c031-' + action)
        private.mkdir(mode=0o700)
        if action != 'probe':
            raw = (mock / 'snapshot.json').read_bytes()
            require(sha256(raw) == PUBLIC)
            (private / 'snapshot.json').write_bytes(raw)
        transport.run(private, SAFE / action, action, lambda wire, timeout: transport.post(action, key, wire, timeout),
                      timing=timing)
        return
    require(action == 'grade')
    private = root / ('c031-' + lane)
    safe = SAFE / lane
    # If a later request failed, grade only a verified complete prefix. Never resume the worker.
    complete = safe / 'report.json'
    rows = transport.reconcile(private, safe, lane, partial=not complete.exists(), timing=timing)
    if complete.exists():
        require(rows == json.loads(complete.read_text()))
    else:
        (safe / 'partial.json').write_text(json.dumps(rows))
    submitted = [r['trial'] for r in rows if r['status'] == 'submitted']
    if not submitted:
        return
    try:
        isolated(private, image, dict(identity, rows=rows), indices=submitted)
    finally:
        grades = private / 'grading.jsonl'
        if grades.is_file():
            (safe / 'grading.jsonl').write_bytes(grades.read_bytes())


if __name__ == '__main__':
    if sys.argv[1] in transport.INDICES:
        try:
            main(sys.argv[1])
        except Exception:
            sys.exit('Stopped. Check sanitized attempts, receipts and progress. Never retry a paid action.')
    else:
        main(sys.argv[1])
