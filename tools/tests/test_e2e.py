import json
import os
from pathlib import Path
import runpy
import shutil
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

    def test_originals_cannot_downgrade_or_mix_queue_and_supplement(self):
        with self.assertRaises(ValueError):
            check(self.root, 'abc', 'originals')
        (self.root / 'result.txt').write_text('sha=abc\nphase=verify\nstatus=0\n')
        steps = self.root / 'steps.txt'
        for phase in ('supplement', 'verify'):
            steps.write_text(steps.read_text() + f'originals a:b:c:d\npassed {phase}\n')
            for ext in ('xml', 'png'):
                shutil.copy(self.root / f'chat.{ext}', self.root / f'{phase}.{ext}')
        history = json.loads(self.requests.read_text().splitlines()[-1])['history']
        for more in (['user:Check606'], ['assistant:Reading606', 'tool:clock606', 'user:Limit616'],
                     ['assistant:Answer606', 'user:Queue707']):
            history.extend(more)
            self.requests.write_text(self.requests.read_text() + json.dumps(
                dict(phase='supplement', history=history, valid=True)) + '\n')
        # 9-request historical format passes only as originals_9, never as current originals!
        check(self.root, 'abc', 'originals_9')
        with self.assertRaises(ValueError):
            check(self.root, 'abc', 'originals')
        steps.write_text(steps.read_text() + 'followup verified\n')
        history.extend(['assistant:Done707', 'user:Follow808'])
        self.requests.write_text(self.requests.read_text() + json.dumps(
            dict(phase='verify', history=history, valid=True)) + '\n')
        check(self.root, 'abc', 'originals')
        body = self.requests.read_text()
        self.requests.write_text(body.replace('Limit616', 'Queue707', 1))
        with self.assertRaises(ValueError):
            check(self.root, 'abc', 'originals')
        # Auto-replay / duplicate verify request must also fail!
        self.requests.write_text(body + body.splitlines()[-1] + '\n')
        with self.assertRaises(ValueError):
            check(self.root, 'abc', 'originals')
        self.requests.write_text(body)
        steps.write_text(steps.read_text().replace('a:b:c:d', 'a:b:c:e', 1))
        with self.assertRaises(ValueError):
            check(self.root, 'abc', 'originals')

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

    def test_collect_binds_legacy_smoke_to_tested_commit_not_report_shape(self):
        # Simulate a shallow checkout collecting a run from an earlier revision.
        tmp = tempfile.TemporaryDirectory(prefix='collect smoke ')
        self.addCleanup(tmp.cleanup)
        repo = Path(tmp.name)
        tools = Path(__file__).resolve().parents[1]
        (repo / 'tools/e2e').mkdir(parents=True)
        for name in ('e2e.sh', 'e2e/check-report.py'):
            shutil.copy2(tools / name, repo / 'tools' / name)
        subprocess.run(['git', 'init', '-q'], cwd=repo, check=True)
        subprocess.run(['git', 'add', 'tools'], cwd=repo, check=True)
        subprocess.run(['git', '-c', 'user.name=Fixture', '-c', 'user.email=test@example.invalid',
                        'commit', '-qm', 'current checker'], cwd=repo, check=True)
        head = subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=repo, text=True).strip()
        gh = repo / 'gh'
        gh.write_text('''#!/bin/sh
case "$1 $2" in
    "api repos/sakihado/rikkahub/actions/runs/42") echo "$RUN" ;;
    "api repos/sakihado/rikkahub/contents/tools/e2e/check-report.py?ref=$TARGET") echo "$BLOB" ;;
    'run download') for out do :; done; cp -R "$REPORT/." "$out/" ;;
    *) exit 99 ;;
esac
''')
        gh.chmod(0o755)

        def collect(sha, blob, title='RikkaHub / main / smoke-abcd'):
            meta = dict(head_sha=sha, head_branch='main', event='workflow_dispatch', status='completed',
                        conclusion='success', path='.github/workflows/build-fileapi-debug.yml',
                        display_title=title)
            env = dict(os.environ, PATH=f'{repo}:{os.environ["PATH"]}', REPORT=str(self.root),
                       RUN=json.dumps(meta), TARGET=sha, BLOB=blob)
            return subprocess.run(['bash', 'tools/e2e.sh', 'collect', '42', sha], cwd=repo, env=env,
                                  text=True, capture_output=True, timeout=15)

        old = '1' * 40
        history_blob = '4d3fffc160d5b96d61b16384f31b20b64837df48'
        rows = [json.loads(row) for row in self.requests.read_text().splitlines()[:4]]
        (self.root / 'steps.txt').write_text('passed chat\npassed restart\n')
        (self.root / 'result.txt').write_text(f'sha={old}\nphase=restart\nstatus=0\n')
        self.requests.write_text(''.join(json.dumps(dict(history=r['history'], valid=True)) + '\n' for r in rows))
        result = collect(old, history_blob)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn('legacy smoke (history)', result.stdout)
        labeled = collect(old, history_blob, 'RikkaHub / main / E2E / smoke-abcd')
        self.assertEqual(labeled.returncode, 0, labeled.stderr)
        for wrong in ('RikkaHub / other / E2E / smoke-abcd', 'RikkaHub / main / verify / smoke-abcd'):
            self.assertNotEqual(collect(old, history_blob, wrong).returncode, 0)
        self.assertIn('Unsupported smoke report version', collect(old, '2' * 40).stderr)
        self.assertNotEqual(collect('3' * 40, history_blob).returncode, 0)  # wrong artifact SHA
        (self.root / 'result.txt').write_text(f'sha={head}\nphase=restart\nstatus=0\n')
        self.assertNotEqual(collect(head, history_blob).returncode, 0)  # no downgrade of current run

    def test_first_smoke_contract_still_checks_all_four_user_requests(self):
        (self.root / 'result.txt').write_text('sha=abc\nphase=restart\nstatus=0\n')
        (self.root / 'steps.txt').write_text('passed chat\npassed restart\n')
        users = ['First101', 'Hold202', 'Edited303', 'Last404']
        self.requests.write_text(''.join(json.dumps(dict(users=users[:n], valid=True)) + '\n' for n in range(1, 5)))
        check(self.root, 'abc', 'users')
        with self.assertRaises(ValueError):
            check(self.root, 'abc', 'history')
        self.requests.write_text(self.requests.read_text().replace('Edited303', 'Draft303'))
        with self.assertRaises(ValueError):
            check(self.root, 'abc', 'users')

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

    def test_device_runs_classes_separately_and_keeps_all_same_named_reports(self):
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
        self.assertEqual(run.call_count, len(room['SUITES']))
        self.assertEqual(sorted(room['check'](out, 'abc').values()), sorted(map(len, room['SUITES'].values())))

    def test_successful_gradle_without_device_xml_is_not_a_pass(self):
        with patch('subprocess.run', return_value=subprocess.CompletedProcess([], 0)):
            with self.assertRaisesRegex(RuntimeError, 'missing device XML'):
                room['run_device'](self.root / 'room', 'abc', self.root / 'connected')

    def test_requires_all_suites_on_the_requested_commit(self):
        self.xml.write_text('<testsuite>' + ''.join(self.cases) + '</testsuite>')
        room['check'](self.root, 'abc')
        with self.assertRaises(ValueError):
            room['check'](self.root, 'different')

    def test_only_reports_before_storage_may_lack_backup_guard_and_corruption_checks(self):
        script = str(Path(__file__).parents[1] / 'e2e/check-room.py')
        command = ['python3', '-I', script, str(self.root), 'abc']
        for method in ('snapshotProtectsAttachmentsUntilTheLastCopy', 'corruptLiveCopyIsNeverRecreated'):
            remaining = ''.join(case for case in self.cases if method not in case)
            self.xml.write_text('<testsuite>' + remaining + '</testsuite>')
            failure = subprocess.run(command, capture_output=True, text=True)
            self.assertNotEqual(0, failure.returncode)
            self.assertIn(method, failure.stderr)
            subprocess.run([*command, 'before-storage'], capture_output=True, check=True)

    def test_upgrade_requires_both_context_and_reanswer_regressions(self):
        for method in ('staleContextCoordinatesDoNotBlockUpgradeOrReviveHiddenMaterial',
                       'regeneratedImportPreservesEditsSupplementsAndApprovalAcrossForkAndRestore'):
            remaining = ''.join(case for case in self.cases if method not in case)
            self.xml.write_text('<testsuite>' + remaining + '</testsuite>')
            with self.assertRaisesRegex(ValueError, method):
                room['check'](self.root, 'abc')

    def test_rejects_incomplete_skipped_failed_or_duplicate(self):
        for bad in ('', self.cases[0] * 2, *(self.cases[0].replace('/>', f'><{tag}/></testcase>')
                                              for tag in ('skipped', 'error', 'failure'))):
            self.xml.write_text('<testsuite>' + bad + ''.join(self.cases[1:]) + '</testsuite>')
            with self.assertRaises(ValueError):
                room['check'](self.root, 'abc')
