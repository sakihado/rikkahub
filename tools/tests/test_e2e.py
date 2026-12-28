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
