import json
import os
from pathlib import Path
import runpy
import subprocess
import tempfile
import unittest

check = runpy.run_path(str(Path(__file__).parents[1] / 'e2e/check-report.py'))['check']


class SmokeReportTest(unittest.TestCase):
    def setUp(self):
        work = tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        self.root = Path(work.name)
        (self.root / 'result.txt').write_text('sha=abc\nphase=restart\nstatus=0\n')
        (self.root / 'steps.txt').write_text('passed chat\npassed restart\n')
        self.requests = self.root / 'requests.jsonl'
        self.requests.write_text(''.join(json.dumps({'valid': True, 'users': users}) + '\n' for users in [
            ['First101'],
            ['First101', 'Hold202'],
            ['First101', 'Hold202', 'Edited303'],
            ['First101', 'Hold202', 'Edited303', 'Last404'],
        ]))
        for phase in ('paused', 'chat', 'restart'):
            (self.root / f'{phase}.xml').write_text('<hierarchy><node/></hierarchy>')
            (self.root / f'{phase}.png').write_bytes(b'\x89PNG\r\n\x1a\n')

    def test_exact_run(self):
        check(self.root, 'abc')
        with self.assertRaises(ValueError):
            check(self.root, 'other')

    def test_duplicate_or_stale_draft_is_not_a_pass(self):
        body = self.requests.read_text()
        for bad in (body + body.splitlines()[-1], body.replace('Edited303', 'Draft303')):
            self.requests.write_text(bad)
            with self.assertRaises(ValueError):
                check(self.root, 'abc')

    def test_missing_restart(self):
        (self.root / 'steps.txt').write_text('passed chat\n')
        with self.assertRaises(ValueError):
            check(self.root, 'abc')

    def test_missing_evidence(self):
        (self.root / 'paused.xml').unlink()
        with self.assertRaises(FileNotFoundError):
            check(self.root, 'abc')


class SmokeInstallTest(unittest.TestCase):
    def run_install(self, target):
        work = tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        root = Path(work.name)
        gradle = root / 'gradlew'
        gradle.write_text('#!/bin/sh\necho "$@" > tasks\n')
        gradle.chmod(0o755)
        adb = root / 'adb'
        adb.write_text('''#!/bin/sh
case "$*" in
  'shell getprop ro.kernel.qemu') echo 1;;
  'shell pm path '*) echo package:/data/app/base.apk;;
  'shell pm list instrumentation'*)
    echo "instrumentation:me.rerere.rikkahub.debug.test/androidx.test.runner.AndroidJUnitRunner (target=$TARGET)";;
  'shell pm grant '*) touch configured; exit 17;;
esac
''')
        adb.chmod(0o755)
        script = Path(__file__).resolve().parents[1] / 'e2e/run-smoke.sh'
        result = subprocess.run(['bash', str(script)], cwd=root, capture_output=True, env={
            **os.environ, 'PATH': f"{root}:/usr/bin:/bin", 'GITHUB_SHA': 'abc', 'GITHUB_ACTIONS': 'true',
            'ANDROID_SERIAL': 'emulator-5554', 'TARGET': target,
        })
        self.assertEqual((root / 'tasks').read_text().split()[:2],
                         [':app:installGithubDebug', ':app:installGithubDebugAndroidTest'])
        return root, result.returncode

    def test_install_verifies_runner_before_configuration(self):
        root, status = self.run_install('me.rerere.rikkahub.debug')
        self.assertEqual(status, 17)
        self.assertTrue((root / 'configured').exists())

    def test_wrong_target_stops_before_configuration(self):
        root, status = self.run_install('me.rerere.rikkahub')
        self.assertNotEqual(status, 0)
        self.assertFalse((root / 'configured').exists())
