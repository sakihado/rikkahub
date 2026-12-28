import json
import os
from pathlib import Path
import runpy
import subprocess
import tempfile
import unittest
from unittest.mock import patch

check = runpy.run_path(str(Path(__file__).parents[1] / 'e2e/check-report.py'))['check']


class SmokeReportTest(unittest.TestCase):
    def setUp(self):
        work = tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        self.root = Path(work.name)
        (self.root / 'result.txt').write_text('sha=abc\nphase=reopen\nstatus=0\n')
        (self.root / 'steps.txt').write_text(
            'passed chat\npassed restart\npassed disconnect\npassed gateway\npassed reopen\n'
        )
        self.requests = self.root / 'requests.jsonl'
        history = ['user:First101', 'assistant:ReplyFirst101', 'user:Hold202', 'assistant:Partial202',
                   'user:Edited303', 'assistant:ReplyEdited303', 'user:Last404']
        history += ['assistant:ReplyLast404', 'user:Drop505', 'assistant:Broken505', 'user:Gateway502']
        phases = ['chat'] * 4 + ['disconnect', 'gateway']
        self.requests.write_text(''.join(
            json.dumps({'phase': phase, 'valid': True, 'history': history[:2 * n + 1]}) + '\n'
            for n, phase in enumerate(phases)
        ))
        for phase in ('paused', 'chat', 'restart', 'disconnect', 'gateway', 'reopen'):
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

    def test_matching_users_are_not_enough(self):
        original = self.requests.read_text().splitlines()
        for defect in ('missing', 'swapped', 'role'):
            last = json.loads(original[-1])
            history = last['history']
            if defect == 'missing':
                history.pop(1)
            elif defect == 'swapped':
                history[1], history[3] = history[3], history[1]
            else:
                history[3] = 'user:Partial202'
            self.requests.write_text('\n'.join(original[:-1] + [json.dumps(last)]))
            with self.assertRaises(ValueError):
                check(self.root, 'abc')

    def test_unexpected_card_fails_but_stopped_draft_is_normal(self):
        xml = self.root / 'chat.xml'
        xml.write_text('<hierarchy><node text="Incomplete output"/></hierarchy>')
        check(self.root, 'abc')
        xml.write_text('<hierarchy><node text="Unknown source · Tool unavailable"/>'
                       '<node content-desc="Dismiss error"/></hierarchy>')
        with self.assertRaisesRegex(ValueError, 'Unexpected error card'):
            check(self.root, 'abc')

    def test_faults_cannot_retry_or_lose_preceding_history(self):
        lines = self.requests.read_text().splitlines()
        shortened = json.loads(lines[-1])
        shortened['history'] = shortened['history'][-1:]
        for bad in (lines[:-1] + [lines[-2], lines[-1]], lines[:-1] + [json.dumps(shortened)],
                    lines[:-1], lines + [json.dumps(shortened)]):
            self.requests.write_text('\n'.join(bad))
            with self.assertRaisesRegex(ValueError, 'Unexpected request history'):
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


room = runpy.run_path(str(Path(__file__).parents[1] / 'e2e/check-room.py'))


class RoomReportTest(unittest.TestCase):
    def setUp(self):
        work = tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        self.root = Path(work.name)
        (self.root / 'sha.txt').write_text('abc\n')
        self.xml = self.root / 'TEST-device.xml'
        self.cases = [f'<testcase classname="{suite}" name="{test}"/>'
                      for suite, names in room['SUITES'].items() for test in names]

    def test_device_runs_classes_separately_and_keeps_both_same_named_reports(self):
        out = self.root / 'room'
        results = self.root / 'connected'
        results.mkdir()
        xml = results / 'TEST-timeline(AVD) - 15.xml'

        def gradle(command):
            suite = command[-1].split('=', 1)[1]
            self.assertIn(suite, room['SUITES'])
            self.assertFalse(xml.exists())
            cases = ''.join(case for case in self.cases if suite in case)
            xml.write_text('<testsuite>' + cases + '</testsuite>')
            return subprocess.CompletedProcess(command, 0)

        with patch('subprocess.run', side_effect=gradle) as run:
            room['run_device'](out, 'abc', results)
        self.assertEqual(run.call_count, 2)
        self.assertEqual(sorted(room['check'](out, 'abc').values()), [1, 9])

    def test_successful_gradle_without_device_xml_is_not_a_pass(self):
        with patch('subprocess.run', return_value=subprocess.CompletedProcess([], 0)):
            with self.assertRaisesRegex(RuntimeError, 'missing device XML'):
                room['run_device'](self.root / 'room', 'abc', self.root / 'connected')

    def test_requires_both_suites_on_the_requested_commit(self):
        self.xml.write_text('<testsuite>' + ''.join(self.cases) + '</testsuite>')
        room['check'](self.root, 'abc')
        with self.assertRaises(ValueError):
            room['check'](self.root, 'different')

    def test_rejects_incomplete_skipped_failed_or_duplicate(self):
        for bad in ('', self.cases[0] * 2, *(self.cases[0].replace('/>', f'><{tag}/></testcase>')
                                              for tag in ('skipped', 'error', 'failure'))):
            self.xml.write_text('<testsuite>' + bad + ''.join(self.cases[1:]) + '</testsuite>')
            with self.assertRaises(ValueError):
                room['check'](self.root, 'abc')
