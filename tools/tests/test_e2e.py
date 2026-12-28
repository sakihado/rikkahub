import json
from pathlib import Path
import runpy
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


select_apks = runpy.run_path(str(Path(__file__).parents[1] / 'e2e/select-apks.py'))['select']


class SmokeApkTest(unittest.TestCase):
    def setUp(self):
        work = tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        self.root = Path(work.name)

    def listing(self, directory, package, outputs):
        folder = self.root / directory
        folder.mkdir(parents=True)
        elements = []
        for name, abi in outputs.items():
            (folder / name).touch()
            elements.append({'outputFile': name,
                             'filters': [{'filterType': 'ABI', 'value': abi}] if abi else []})
        (folder / 'output-metadata.json').write_text(json.dumps({'applicationId': package, 'elements': elements}))

    def test_arch_specific_and_universal_in_different_output_trees(self):
        split = {'arm.apk': 'arm64-v8a', 'device.apk': 'x86_64', 'all.apk': None}
        self.listing('github/debug', 'app.debug', split)
        self.listing('androidTest/github/debug', 'app.debug.test', split)
        self.listing('other', 'app.release', split)
        self.assertEqual(select_apks(self.root, 'app.debug', 'x86_64'), [
            self.root / 'github/debug/device.apk', self.root / 'androidTest/github/debug/device.apk',
        ])

    def test_no_arm_fallback_or_ambiguous_install(self):
        self.listing('app', 'app.debug', {'app.apk': None})
        self.listing('tests', 'app.debug.test', {'arm.apk': 'arm64-v8a'})
        with self.assertRaises(ValueError):
            select_apks(self.root, 'app.debug', 'x86_64')
        self.listing('universal', 'app.debug.test', {'test.apk': None})
        self.assertEqual(select_apks(self.root, 'app.debug', 'x86_64')[1].name, 'test.apk')
        self.listing('stale', 'app.debug.test', {'other.apk': None})
        with self.assertRaises(ValueError):
            select_apks(self.root, 'app.debug', 'x86_64')
