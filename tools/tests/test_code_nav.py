"""Navigation contracts. The portable path needs only Git and Python."""
from importlib.util import module_from_spec, spec_from_file_location
from pathlib import Path
import subprocess
import sys
import unittest
from unittest.mock import patch

SCRIPT = Path(__file__).resolve().parents[1] / 'code-nav.py'
spec = spec_from_file_location('code_nav', SCRIPT)
nav = module_from_spec(spec)
# Import the CLI without leaving untracked tools/__pycache__ in the checkout.
with patch.object(sys, 'dont_write_bytecode', True):
    spec.loader.exec_module(nav)


class NavigationTest(unittest.TestCase):
    def cli(self, *args, code=0):
        # Run from outside the project root, as agents often do.
        result = subprocess.run([sys.executable, str(SCRIPT), *args], cwd=SCRIPT.parent,
                                text=True, capture_output=True)
        self.assertEqual(result.returncode, code, result.stderr)
        return result.stdout

    def test_map_resolves_in_this_tree_without_ast_grep(self):
        files = nav.inventory()
        routes = list(nav.routes())
        self.assertTrue(routes)
        self.assertEqual(len({r.title for r in routes}), len(routes))
        for route in routes:
            self.assertTrue(route.entries and route.words and route.tests, route.title)
            for stem, name in route.entries:
                with self.subTest(feature=route.title, entry=name):
                    self.assertEqual(len(files[stem]), 1, stem)
                    path = files[stem][0]
                    pattern = nav.declaration(name)
                    self.assertTrue(any(pattern.search(line) for line in
                                        (nav.ROOT / path).read_text(encoding='utf-8').splitlines()), path)
            for test in route.tests:
                self.assertEqual(len(files[test]), 1, test)
                self.assertRegex(files[test][0], r'/src/(androidTest|test)/')
                self.assertTrue((nav.ROOT / files[test][0]).is_file(), test)

    def test_blank_text_and_visual_splits_are_different_routes(self):
        blank = self.cli('locate', '工具之间有空气泡')
        self.assertIn('groupMessageParts', blank)
        self.assertIn('ChatMessageCotTest.kt', blank)
        bubble = self.cli('locate', '助手气泡 正文分段 Markdown 代码块')
        self.assertIn('ChatMessageBubble', bubble)
        self.assertIn('exportItemTopSpacing', bubble)
        self.assertNotIn('groupMessageParts', bubble)

    def test_backend_lookup_includes_cross_module_tests(self):
        output = self.cli('locate', '工具审批')
        self.assertIn('ApprovalGate.kt:', output)
        self.assertIn('approvalTarget', output)
        self.assertIn('AgentLoopTest.kt', output)

    def test_kotlin_extension_not_a_backtick_test_name(self):
        with patch('shutil.which', return_value=None):
            rows = nav.symbols('groupMessageParts', False, 12)
        self.assertEqual(len(rows), 1, rows)
        self.assertRegex(rows[0], r'声明\? .*/MessagePartBlock.kt:\d+  groupMessageParts$')

    def test_ranges_are_one_based_and_include_members(self):
        data = ('{"path":"A.kt","items":[{"name":"Outer",'
                '"range":{"start":{"line":0},"end":{"line":8,"column":0}},'
                '"members":[{"name":"inner",'
                '"range":{"start":{"line":2},"end":{"line":6,"column":1}}}]}]}')
        with patch('shutil.which', return_value='ast-grep'), patch.object(nav, 'run', return_value=data):
            spans = nav.outline(['A.kt'])
        self.assertEqual(spans['A.kt', 'Outer'], [(1, 8)])
        self.assertEqual(spans['A.kt', 'inner'], [(3, 7)])

    def test_impact_reports_locations_without_dumping_code(self):
        output = self.cli('impact', 'TimelineProjection')
        self.assertIn('ChatTimeline.kt:', output)
        self.assertIn('ConversationExport.kt:', output)
        self.assertIn('TimelineProjectionTest.kt', output)
        self.assertNotIn('TimelineProjection.project(', output)
        limited = self.cli('impact', 'TimelineProjection', '--limit', '1').splitlines()
        self.assertEqual(len(limited), 2)
        self.assertIn('截断', limited[-1])

    def test_unknown_and_invalid_input(self):
        self.cli('locate', '并不存在的功能xyz', code=1)
        self.cli('symbol', 'Test()', code=2)
        self.cli('impact', 'Test', '--limit', '0', code=2)
