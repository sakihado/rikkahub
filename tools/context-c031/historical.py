"""Export from fixed Git objects. No checkout, symlinks, Git metadata or local files."""
import json
import os
import subprocess
import tarfile
from pathlib import Path

from grade import HIDDEN, TESTS, install, run

ROOT = Path(__file__).resolve().parents[2]
BASE = '10aae40469115cdbb676663fa2214bf0709bc7ff'
FIX = '36547a7b468be823f0a96341d977a7e150a1347d'


def export(where, revision, *paths):
    if revision not in (BASE, FIX):
        raise ValueError('not a historical control')
    where.mkdir(parents=True, exist_ok=False)
    with subprocess.Popen(['git', 'archive', revision, '--', *paths], cwd=ROOT, stdout=subprocess.PIPE,
                          env={'PATH': os.environ['PATH'], 'GIT_NO_LAZY_FETCH': '1'}) as git:
        with tarfile.open(fileobj=git.stdout, mode='r|') as tar:
            for entry in tar:
                if entry.isfile():
                    tar.extract(entry, where, filter='data')
        if git.wait():
            raise ValueError('missing baseline')


def calibrate(directory):
    # Host path only for the two trusted historical commits, never for a model submission.
    reference = directory / 'reference'
    export(reference, FIX, TESTS)
    results = []
    for sha in (BASE, FIX):
        src = directory / sha[:8]
        export(src, sha)
        if sha == FIX:
            for cls in HIDDEN:
                rel = TESTS / (cls + '.kt')
                (src / rel).write_bytes((directory / BASE[:8] / rel).read_bytes())
        cases = install(src, reference)
        result = run(src, cases, directory / (sha[:8] + '.log'))
        print(sha, result, flush=True)
        results.append(result)
        if not result.get('compile'):
            break
    if len(results) != 2 or any(r['original'] != 32 for r in results) or [
            r['hidden'] for r in results] != [[0, 0, 0], [2, 2, 4]]:
        raise ValueError('inconclusive controls')
    (directory / 'controls.json').write_text(json.dumps({BASE: results[0], FIX: results[1]}))

# Three existing source directories only. No docs, CI, accounts, Git files, build scripts or generated files.
APP = 'app/src/main/java/me/rerere/rikkahub/data/ai/'
ENGINE = 'ai/engine/src/main/kotlin/me/rerere/ai/'
RUNTIME = 'core/runtime/src/main/kotlin/me/rerere/rikkahub/data/ai/'
WRITABLE = (APP + 'context/', ENGINE + 'util/', RUNTIME + 'context/')
READABLE = (*WRITABLE, str(TESTS) + '/', APP + 'history/', APP + 'AppRequestMeter.kt', APP + 'PromptCompiler.kt',
            APP + 'ChatRequestFactory.kt', ENGINE + 'provider/ThoughtReplayContext.kt',
            'app/src/main/java/me/rerere/rikkahub/data/model/MessageHistoryTrim.kt',
            'app/src/main/java/me/rerere/rikkahub/service/SessionContext.kt',
            'core/model/src/main/kotlin/me/rerere/ai/ui/', 'core/model/src/main/kotlin/me/rerere/rikkahub/data/model/',
            'ai/src/main/java/me/rerere/ai/provider/providers/claude/ClaudeProvider.kt',
            'ai/src/main/java/me/rerere/ai/provider/providers/openai/ResponseAPI.kt')


def snapshot(directory):
    src = directory / 'public'
    export(src, BASE, *READABLE)
    files = {}
    for file in sorted(src.rglob('*.kt')):
        name = file.relative_to(src).as_posix()
        if not name.startswith(READABLE) or file.stat().st_size > 524288:
            raise ValueError('unexpected snapshot file')
        files['/workspace/' + name] = file.read_bytes().decode()
    writable = [name for name in files if name.removeprefix('/workspace/').startswith(WRITABLE)]
    return json.dumps(dict(files=files, writable=writable), ensure_ascii=False, separators=(',', ':')).encode()
