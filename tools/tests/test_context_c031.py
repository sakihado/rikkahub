import json
from pathlib import Path
import sys
import subprocess
import tempfile
import unittest
import xml.etree.ElementTree as ET

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'context-c031'))
import blind
import grade


class C031Test(unittest.TestCase):
    def test_inventory(self):
        if subprocess.run(['git', 'cat-file', '-e', blind.BASE], cwd=blind.ROOT,
                          stderr=subprocess.DEVNULL, env={'PATH': '/usr/bin:/bin', 'GIT_NO_LAZY_FETCH': '1'}).returncode:
            self.skipTest('historical objects not present in this checkout')
        with tempfile.TemporaryDirectory() as tmp:
            raw = blind.snapshot(Path(tmp))
            self.assertEqual(blind.sha256(raw), blind.PUBLIC)
            inventory = json.loads(raw)
            self.assertEqual((105, 48), (len(inventory['files']), len(inventory['writable'])))
            self.assertTrue(all('/src/main/' in p and p in inventory['files'] for p in inventory['writable']))
            self.assertTrue(all(p.startswith('/workspace/') and p.endswith('.kt') and '/.' not in p
                                for p in inventory['files']))
            for token in ('manual max after restoring one parallel', 'one restored read rejoins',
                          'empty responses do not separate', 'transparentToReplay', 'C031_MOCK'):
                self.assertFalse(token.encode() in raw)

    def test_submission(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / 'changes.json'
            public = {'writable': ['/workspace/file.kt']}
            for bad in ('/workspace/../file.kt', 'file.kt', '/workspace/build.gradle.kts',
                        '/workspace/.git/config', '/workspace/test/Probe.kt', '/etc/hosts'):
                path.write_text(json.dumps({bad: 'x'}))
                with self.assertRaises(ValueError):
                    blind.submission(path, public)
            for value in ('\x00', 'a' * 524289, None, 2):
                path.write_text(json.dumps({'/workspace/file.kt': value}))
                with self.assertRaises(ValueError):
                    blind.submission(path, public)
            path.write_text('{}')
            self.assertEqual(blind.submission(path, public, blind.sha256(b'{}')), {})
            with self.assertRaises(ValueError):
                blind.submission(path, public, 'swapped')

    def test_isolated_only(self):
        with self.assertRaises(ValueError):
            blind.command('latest')
        cmd = blind.command('sha256:' + 'a' * 64)
        for option in ('--network=none', '--read-only', '--cap-drop=ALL', '--security-opt=no-new-privileges',
                       '--pull=never', '--user=10001:10001', '--memory=10g', '--pids-limit=512'):
            self.assertIn(option, cmd)
        self.assertFalse(any(s.startswith(('-v', '--mount', '--env', '--privileged')) for s in cmd))
        compile(cmd[-1], 'grader', 'exec')

    def test_score_requires_complete_originals_and_probes(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            cases = {'Original.case': 0, 'Probe.hidden': 1}
            suite = ET.Element('testsuite')
            ET.SubElement(suite, 'testcase', classname='Original', name='case')
            def evaluate(code=0):
                ET.ElementTree(suite).write(root / 'TEST-fixture.xml')
                return grade.score(root, cases, code)
            with self.assertRaises(ValueError):
                evaluate()
            probe = ET.SubElement(suite, 'testcase', classname='Probe', name='hidden')
            ok = evaluate()
            self.assertEqual(ok['hidden'], [1, 0, 0])
            self.assertEqual(blind.checked_result(json.dumps(ok), cases), ok)
            with self.assertRaises(ValueError):
                blind.checked_result(json.dumps(dict(ok, failed=[1])), cases)
            with self.assertRaisesRegex(ValueError, 'environment'):
                blind.checked_result(json.dumps(dict(compile=None, status='environment')), cases)
            skipped = ET.SubElement(probe, 'skipped')
            with self.assertRaises(ValueError):
                evaluate()
            probe.remove(skipped)
            failure = ET.SubElement(probe, 'failure', type='java.lang.OutOfMemoryError')
            with self.assertRaises(ValueError):
                evaluate(1)
            failure.set('type', 'org.junit.ComparisonFailure')
            with self.assertRaises(ValueError):
                evaluate()
            self.assertEqual(evaluate(1)['hidden'], [0, 0, 0])
            suite.append(probe)
            with self.assertRaises(ValueError):
                evaluate(1)
