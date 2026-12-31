"""C03.1 only. Run inside an isolated worker, never in the model process."""
import json
import os
import re
import signal
import subprocess
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

PACKAGE = 'me.rerere.rikkahub.data.ai.context'
TESTS = Path('app/src/test/java') / PACKAGE.replace('.', '/')
# One test in stage 2 is a strengthened existing test. Run BOTH versions.
HIDDEN = {
    'CompactReadsTest': ('one restored read', 'one read leaving'),
    'HistoryMaterialsTest': ('manual max after', 'summary rollback reveals'),
    'OriginalContextTest': ('empty responses do not', 'unsigned reasoning does not',
                            'a filtered mirror does not', 'a covered tool result cannot'),
}


def install(source, reference):
    cases = {}
    for cls, prefixes in HIDDEN.items():
        for hidden in (False, True):
            name = ('Probe' if hidden else '') + cls
            text = ((reference if hidden else source) / TESTS / (cls + '.kt')).read_text()
            if hidden:
                (source / TESTS / (name + '.kt')).write_text(text.replace('class ' + cls, 'class ' + name))
            methods = [a or b for a, b in re.findall(r'@Test\s+fun\s+(?:`([^`]+)`|(\w+))\(', text)]
            if hidden:
                methods = [m for m in methods if m.startswith(prefixes)]
                if len(methods) != len(prefixes):
                    raise ValueError('probe mismatch')
            for m in methods:
                cases[f'{PACKAGE}.{name}.{m}'] = (list(HIDDEN).index(cls) + 1) if hidden else 0
    if len(cases) != 40:
        raise ValueError('original test mismatch')
    return cases


def score(directory, cases, code):
    seen, failed = set(), []
    for xml in sorted(directory.glob('TEST-*.xml')):
        for test in ET.parse(xml).iter('testcase'):
            key = test.attrib['classname'] + '.' + test.attrib['name'].removesuffix('()')
            if key not in cases or key in seen or test.find('skipped') is not None:
                raise ValueError('unexpected, repeated or skipped test')
            seen.add(key)
            if test.find('error') is not None:
                raise ValueError('test execution error')
            failure = test.find('failure')
            if failure is not None:
                if failure.get('type') not in ('java.lang.AssertionError', 'org.junit.ComparisonFailure'):
                    raise ValueError('non-assertion failure requires review')
                failed.append(list(cases).index(key))
    if seen != cases.keys() or code != int(bool(failed)):
        raise ValueError('incomplete test run')
    counts = [sum(v == group and i not in failed for i, v in enumerate(cases.values())) for group in range(4)]
    return dict(compile=True, original=counts[0], hidden=counts[1:], failed=sorted(failed))


def google_stub(source):
    # Same inert fixture as the CI test job; never copy a developer's local configuration.
    (source / 'app/google-services.json').write_text('{"project_info":{"project_number":"123456789012","project_id":"rikkahub-fileapi-build"},"client":[{"client_info":{"mobilesdk_app_id":"1:123456789012:android:0123456789abcdef012345","android_client_info":{"package_name":"me.rerere.rikkahub.debug"}},"api_key":[{"current_key":"dummy"}]}]}')


def run(source, cases, log):
    google_stub(source)
    # Only fixed test selectors. Never consume test names or flags from a submission.
    cmd = ['./gradlew', '--offline', '--no-daemon', '--console=plain', '--no-configuration-cache',
           ':app:testGithubDebugUnitTest', '--rerun', '-x', ':web:buildWebUi']
    for cls in HIDDEN:
        cmd.extend(['--tests', f'{PACKAGE}.{cls}'])
    for key, group in cases.items():
        if group:
            cmd.extend(['--tests', key])
    env = {k: os.environ[k] for k in ('HOME', 'PATH', 'JAVA_HOME', 'ANDROID_HOME', 'ANDROID_SDK_ROOT',
                                    'LANG', 'GRADLE_USER_HOME', 'TMPDIR') if k in os.environ}
    with log.open('wb') as out:
        code = subprocess.run(cmd, cwd=source, env=env, stdout=out, stderr=subprocess.STDOUT, timeout=1500).returncode
    directory = source / 'app/build/test-results/testGithubDebugUnitTest'
    if code and not any(directory.glob('TEST-*.xml')):
        output = log.read_bytes()
        error = re.search(rb'> Task :\S*:compile\w*Kotlin FAILED', output) and re.search(rb'(?m)^e: (?:file:|/)', output)
        return dict(compile=False if error else None, status='compile_failed' if error else 'environment')
    return score(directory, cases, code)


if __name__ == '__main__':
    # This is not a submission runner on the host. Only the fixed isolated command creates /work/input.
    if Path.cwd() != Path('/work') or os.getuid() != 10001:
        sys.exit('isolated worker required')
    signal.alarm(1680)  # PID 1: even a stuck build cannot outlive this container.
    result = run(Path('input/source'), json.loads(Path('input/cases.json').read_bytes()), Path('build.log'))
    if result.get('compile') is not True:
        # Only trusted historical controls have a stderr sink on the runner.
        print(Path('build.log').read_text(errors='replace')[-3000:], file=sys.stderr)
    print(json.dumps(result))
