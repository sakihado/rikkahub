"""Offline C03.1 batch only. No network transport, secrets, workflow or live mode."""
import argparse
import hashlib
import json
import os
import re
import subprocess
import tempfile
import uuid
from pathlib import Path

from grade import TESTS, install
from historical import BASE, FIX, ROOT, calibrate, export, snapshot

VERSION = 'C071D-C031-1'
HARNESS = '523cae4cd27d1b78a38c6b1c9c7a288c153cf053'
PUBLIC = 'e4f24b4f167734af3b3ac70402c979a9cdb1666f17832eb677db8e321a974c68'
OUT = ROOT / 'build/context-c031'
PLAN = [(m, a) for m in ('deepseek-flash', 'gpt-6.3-astra') for a in ('F', 'EDGE')]


def require(ok):
    if not ok:
        raise ValueError('missing, invalid or mismatched C03.1 evidence')


def sha256(data):
    return hashlib.sha256(data).hexdigest()


def clean(sha):
    def git(*args):
        return subprocess.check_output(['git', *args], cwd=ROOT, text=True).strip()
    require(git('branch', '--show-current') == 'test/context-eval' and git('rev-parse', 'HEAD') == sha)
    require(not git('status', '--porcelain') and not git('diff', '--name-only', HARNESS, sha, '--',
                                                          'app/src/main', 'ai', 'core', 'workspace'))


def submission(path, public, digest=None):
    require(path.is_file() and not path.is_symlink() and path.stat().st_size <= 32 * 1024 * 1024)
    raw = path.read_bytes()
    if digest is not None:
        require(sha256(raw) == digest)
    data = json.loads(raw)
    require(isinstance(data, dict) and data.keys() <= set(public['writable']))
    for text in data.values():
        require(isinstance(text, str) and len(text.encode()) <= 524288 and '\0' not in text)
    return data


def assemble(folder, data, public):
    # Always start fresh. No tar, patch paths or test selectors are taken from a model.
    src = folder / 'source'
    export(src, BASE)
    export(folder / 'reference', FIX, TESTS)
    cases = install(src, folder / 'reference')
    for key, text in data.items():
        require(key in public['writable'])
        dest = src / key.removeprefix('/workspace/')
        require(dest.is_file() and dest.resolve().is_relative_to(src.resolve()) and
                dest.read_bytes() == public['files'][key].encode())
        dest.write_bytes(text.encode())
    (folder / 'cases.json').write_text(json.dumps(cases))
    return cases


def expected_arm(index, timing):
    require(not timing or index in (3, 4))
    return 'F96_FIRST' if timing and index == 4 else PLAN[index - 1][1]


def check_row(folder, index, *, unpaired=False, timing=False):
    row = json.loads((folder / 'report.json').read_bytes())
    require(row['model'] == PLAN[index - 1][0] and row['arm'] == expected_arm(index, timing))
    require(row['trial'] == index and row['task'] == 'C031')
    require(row['snapshot'] == PUBLIC and row['status'] == 'submitted' and row['againstTrial'] == (index if unpaired else index - (index - 1) % 2))
    require((row['attribution'] == 'missing_control') == unpaired)
    require(row['target'] == 64000 and row['keep'] == 0 and row['targetPercent'] == 75 and row['outputCap'] == 32768)
    require((row['protocol'], row['effort']) == (('chat_completions', 'off') if index <= 2 else ('responses', 'xhigh')))
    steps = row['steps']
    require(3 <= len(steps) == row['modelSteps'] <= 160)
    require([s['turn'] for s in steps if not s['calls']] == [1, 2, 3] and not steps[-1]['calls'])
    require(row['calls'] == sum(s['calls'] for s in steps))
    receipts = []
    for n, s in enumerate(steps, 1):
        require(s['calls'] == len(s['results']) == (0 if s['op'] == 'answer' else len(s['op'].split('+'))))
        require(s['input'] > 0 and 0 <= s['hit'] <= s['input'] <= 1_000_000 and 0 < s['output'] <= 32768)
        require((s['reasoning'] is None and index <= 2) or
                (type(s['reasoning']) is int and 0 <= s['reasoning'] <= s['output']))
        receipts.extend([f'reserve {n} 1000000 32768', f"settle {n} {s['input']} {s['output']}"])
    require((folder / 'receipts').read_text().splitlines() == receipts)
    for total, field in [('input', 'input'), ('output', 'output'), ('hits', 'hit'), ('reads', 'recalled'),
                         ('marked', 'marked'), ('notes', 'notes'), ('fileRechecks', 'repeatPath')]:
        require(row[total] == sum(s[field] for s in steps))
    require(row['misses'] == row['input'] - row['hits'])
    reasoning = [s['reasoning'] for s in steps]
    require(row['reasoning'] == (None if None in reasoning else sum(reasoning)))
    require(row['toolFailures'] == sum(result != 'SUCCESS' for s in steps for result in s['results']))
    return row


def collect(folder):
    raw = (folder / 'snapshot.json').read_bytes()
    require(sha256(raw) == PUBLIC)
    public = json.loads(raw)
    rows = []
    for i in range(1, 5):
        trial = folder / f'trial{i}'
        row = check_row(trial, i)
        if i % 2 == 0:
            require(rows[-1]['returnedModel'] == row['returnedModel'])
        row['changeDigest'] = sha256((trial / 'changes.json').read_bytes())
        changes = submission(trial / 'changes.json', public, row['changeDigest'])
        row['changedFiles'] = len(changes)
        rows.append(row)
    return rows


def mock(folder, sha):
    raw = snapshot(folder)
    require(sha256(raw) == PUBLIC)
    (folder / 'snapshot.json').write_bytes(raw)
    env = {k: os.environ[k] for k in ('HOME', 'PATH', 'JAVA_HOME', 'ANDROID_HOME', 'LANG', 'GRADLE_USER_HOME', 'TMPDIR')
           if k in os.environ}
    env['C031_MOCK'] = str(folder)
    subprocess.run(['./tools/fast-check.sh', ':app:testGithubDebugUnitTest', '--offline', '--rerun',
                    '-x', ':web:buildWebUi', '--tests', '*context.eval.BlindBatch.mock',
                    '--tests', '*context.eval.BlindBoundaryTest', '--tests', '*context.eval.GroupingTest'],
                   cwd=ROOT, env=env, check=True)
    rows = collect(folder)
    clean(sha)
    report = dict(version=VERSION, mode='mock', sha=sha, harness=HARNESS, base=BASE, reference=FIX,
                  run=folder.name, rows=rows)
    (folder / 'mock.json').write_text(json.dumps(report))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('command', choices=['controls', 'mock', 'collect', 'isolated'])
    parser.add_argument('sha')
    parser.add_argument('--run')
    parser.add_argument('--image', help='Local, disposable, credential-free offline grader image ID')
    args = parser.parse_args()
    require(re.fullmatch('[a-f0-9]{40}', args.sha))
    if args.command in ('controls', 'mock'):
        require(args.run is None and args.image is None)
        clean(args.sha)
        folder = OUT / uuid.uuid4().hex
        folder.mkdir(mode=0o700, parents=True)
        print(args.command, VERSION, folder.name, args.sha, flush=True)
        if args.command == 'controls':
            calibrate(folder)
            (folder / 'version').write_text(f'{VERSION} {folder.name} {args.sha}')
        else:
            mock(folder, args.sha)
        clean(args.sha)
        return
    require(re.fullmatch('[a-f0-9]{32}', args.run or ''))
    folder = OUT / args.run
    report = json.loads((folder / 'mock.json').read_bytes())
    rows = collect(folder)
    require(report == dict(version=VERSION, mode='mock', sha=args.sha, harness=HARNESS, base=BASE,
                           reference=FIX, run=args.run, rows=rows))
    if args.command == 'isolated':
        clean(args.sha)
        isolated(folder, args.image, report)
    if (folder / 'grading.jsonl').exists():
        records = [json.loads(line) for line in (folder / 'grading.jsonl').read_text().splitlines()]
        require([item['trial'] for item in records] == list(range(-1, 5)))
        for i, item in enumerate(records, -1):
            require(item['binding'] == binding(report, i) and item['image'] == records[0]['image'])
            print('grade', i, item['compile'], item.get('original'), item.get('hidden'))
    for row in rows:
        print('mock', *(row[k] for k in ('model', 'arm', 'status', 'input', 'output', 'reasoning', 'hits',
                                         'calls', 'modelSteps', 'reads', 'fileRechecks', 'notes', 'marked',
                                         'choice', 'wire', 'action', 'attribution')))


def command(image):
    require(re.fullmatch(r'sha256:[0-9a-f]{64}', image or ''))
    # Never contact a registry, remote Docker context, or bind the checkout, SDK or home directory.
    return ['/usr/bin/docker', '--host=unix:///var/run/docker.sock', 'run', '-i', '--rm', '--pull=never',
            '--log-driver=none', '--network=none', '--user=10001:10001', '--read-only', '--cap-drop=ALL', '--security-opt=no-new-privileges',
            '--pids-limit=512', '--memory=10g', '--memory-swap=10g', '--cpus=4', '--workdir=/work',
            '--tmpfs=/work:rw,exec,nosuid,nodev,size=6g,uid=10001,gid=10001',
            '--tmpfs=/tmp:rw,exec,nosuid,nodev,size=1g', '--entrypoint=/usr/bin/python3', image, '-I', '-c',
            'import os,sys,tarfile,shutil; '
            'tarfile.open(mode="r|",fileobj=sys.stdin.buffer).extractall("input",filter="data"); '
            'shutil.copytree("/opt/offline", "home/.gradle"); '
            'os.execve(sys.executable,[sys.executable,"-I","input/grade.py"],'
            '{"HOME":"/work/home","PATH":"/usr/bin:/bin","LANG":"C.UTF-8","JAVA_HOME":os.environ["JAVA_HOME"],'
            '"ANDROID_HOME":os.environ["ANDROID_HOME"],"GRADLE_USER_HOME":"/work/home/.gradle"})']


def checked_result(raw, cases):
    require(len(raw) <= 1024)
    result = json.loads(raw)
    if result == dict(compile=False, status='compile_failed'):
        return result
    if result == dict(compile=None, status='environment'):
        raise ValueError('isolated build environment unavailable; no grade')
    failed = result['failed']
    require(isinstance(failed, list) and all(type(i) is int and 0 <= i < len(cases) for i in failed))
    require(sorted(set(failed)) == failed)
    expected = [sum(group == g and n not in failed for n, group in enumerate(cases.values())) for g in range(4)]
    require(result == dict(compile=True, original=expected[0], hidden=expected[1:], failed=failed))
    return result


def binding(report, trial):
    if trial > 0:
        row, = [r for r in report['rows'] if r['trial'] == trial]
        digest = row['changeDigest']
    else:
        digest = BASE if trial < 0 else FIX
    return dict(run=report['run'], sha=report['sha'], input=digest)


def isolated(folder, image, report, indices=range(-1, 5)):
    import tarfile
    args = command(image)
    with tempfile.TemporaryDirectory() as tmp:
        # Recreate the inventory from pinned objects. Never trust the trial to define its write scope.
        raw = snapshot(Path(tmp))
        require(sha256(raw) == PUBLIC)
        public = json.loads(raw)
        fixed = Path(tmp) / 'fixed'
        export(fixed, FIX, *[p.removeprefix('/workspace/') for p in public['writable']])
        corrected = {p: (fixed / p.removeprefix('/workspace/')).read_bytes().decode() for p in public['writable']}
    dest = folder / 'grading.jsonl'
    with dest.open('x') as out:
        for i in indices:
            print(f'isolated worker {i}', flush=True)
            link = binding(report, i)
            changes = {} if i < 0 else corrected if i == 0 else submission(
                folder / f'trial{i}/changes.json', public, link['input'])
            with tempfile.TemporaryDirectory() as tmp, tempfile.TemporaryFile() as archive:
                root = Path(tmp)
                cases = assemble(root, changes, public)
                with tarfile.open(fileobj=archive, mode='w') as tar:
                    tar.add(root / 'source', 'source')
                    tar.add(root / 'cases.json', 'cases.json')
                    tar.add(Path(__file__).with_name('grade.py'), 'grade.py')
                archive.seek(0)
                proc = subprocess.run(args, stdin=archive, stdout=subprocess.PIPE,
                                      stderr=None if i <= 0 else subprocess.DEVNULL,
                                      timeout=1800, check=True, env={'PATH': '/usr/bin:/bin', 'HOME': tmp})
                result = checked_result(proc.stdout, cases)
                if i <= 0:
                    require(result['original'] == 32 and result['hidden'] == ([0, 0, 0] if i < 0 else [2, 2, 4]))
                print(json.dumps(dict(trial=i, binding=link, image=image, **result)), file=out, flush=True)


if __name__ == '__main__':
    main()
