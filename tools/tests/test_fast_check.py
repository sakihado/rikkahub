"""Contract tests for quick verification; no actual Gradle, pnpm or API calls."""
import fcntl
from fnmatch import fnmatchcase
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]

MOCK_COMMAND = r'''#!/usr/bin/env python3
import json, os, sys
kind = os.path.basename(sys.argv[0])
with open(os.environ["CALLS_FILE"], "a") as f:
    f.write(json.dumps({"kind": kind, "args": sys.argv[1:], "cwd": os.getcwd()}) + "\n")
if kind == "gradlew":
    rc = int(os.environ.get("MOCK_GRADLE_RC", "0"))
    print("BUILD FAILED" if rc or os.environ.get("MOCK_FAILURE_MARKER") == "1" else "BUILD SUCCESSFUL")
else:
    rc = int(os.environ.get("MOCK_PNPM_RC", "0"))
    print("mock frontend check")
sys.exit(rc)
'''

MOCK_TASKSET = '''#!/usr/bin/env python3
import os, sys
args = sys.argv[3:]
if args == ["true"]:
    sys.exit(int(os.environ.get("MOCK_AFFINITY_INVALID", "0")))
os.execvpe(args[0], args, os.environ)
'''


class FastCheckTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(prefix="fast check " )
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        (self.root / "tools/tests").mkdir(parents=True)
        (self.root / "docs").mkdir()
        (self.root / "app/src/test").mkdir(parents=True)
        (self.root / "bin").mkdir()
        (self.root / "web-ui").mkdir()
        self.script = self.root / "tools/fast-check.sh"
        shutil.copy2(ROOT / "tools/fast-check.sh", self.script)
        # Use the real navigation contract on a tiny worktree, including uncommitted Kotlin edits.
        for name in ("pre-push.py", "app-smoke-tests.txt", "code-nav.py", "tests/test_code_nav.py"):
            shutil.copy2(ROOT / "tools" / name, self.root / "tools" / name)
        (self.root / "docs/code-navigation.md").write_text(
            "| 断点接手 | 继续 | ConversationEdits#commitExecution | EditsTest |\n"
        )
        (self.root / "ConversationEdits.kt").write_text("fun commitExecution() {}\n")
        (self.root / "app/src/test/EditsTest.kt").write_text("class EditsTest\n")
        for path, source in [(self.root / "gradlew", MOCK_COMMAND),
                             (self.root / "bin/pnpm", MOCK_COMMAND),
                             (self.root / "bin/taskset", MOCK_TASKSET)]:
            path.write_text(source)
            path.chmod(0o755)
        self.calls_file = self.root / ".git/calls.jsonl"
        self.env = dict(os.environ, PATH=str(self.root / "bin") + os.pathsep + os.environ["PATH"],
                        CALLS_FILE=str(self.calls_file), FAST_CHECK_CPUS="none",
                        FAST_CHECK_INCLUDE_WORKSPACE="auto", FAST_CHECK_BASE="origin/main")
        for key in ["MOCK_GRADLE_RC", "MOCK_PNPM_RC", "MOCK_FAILURE_MARKER", "MOCK_AFFINITY_INVALID"]:
            self.env.pop(key, None)
        self.git("init", "-q")
        (self.root / "tracked.txt").write_text("initial\n")
        self.commit_all()
        self.git("update-ref", "refs/remotes/origin/main", "HEAD")

    def commit_all(self):
        self.git("add", ".")
        self.git("-c", "user.name=Test Fixture", "-c", "user.email=fixture@example.invalid",
                 "commit", "-qm", "fixture")

    def git(self, *args):
        return subprocess.run(["git", *args], cwd=self.root, env=self.env,
                              text=True, capture_output=True, check=True)

    def run_check(self, *args, **env):
        return subprocess.run(["bash", str(self.script), *args], cwd=self.root,
                              env={**self.env, **env}, text=True, capture_output=True, timeout=15)

    def calls(self):
        return [json.loads(line) for line in self.calls_file.read_text().splitlines()] if self.calls_file.exists() else []

    def gradle_args(self):
        calls = [x for x in self.calls() if x["kind"] == "gradlew"]
        self.assertEqual(1, len(calls), self.calls())
        return calls[0]["args"]

    def assert_success(self, result):
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)

    def test_default_app_runs_smoke_without_ai_or_release(self):
        self.assert_success(self.run_check())
        args = self.gradle_args()
        self.assertIn(":app:compileGithubDebugKotlin", args)
        self.assertIn(":app:testGithubDebugUnitTest", args)
        self.assertIn("me.rerere.rikkahub.service.ArchitectureBoundaryTest", args)
        self.assertNotIn(":ai:testDebugUnitTest", args)
        self.assertNotIn("--stop", args)
        self.assertIn("--no-daemon", args)
        self.assertFalse(any("assemble" in x or "spotless" in x or "AndroidTest" in x for x in args))

    def test_default_app_and_pre_push_select_whole_session_suites(self):
        self.write("app/src/main/java/Edit.kt")
        for scope in ("app", "pre-push"):
            with self.subTest(scope=scope):
                self.assert_success(self.run_check(scope))
                args = self.calls()[-1]["args"]
                app = args[args.index(":app:testGithubDebugUnitTest") + 1:]
                filters = [app[i + 1] for i, arg in enumerate(app) if arg == "--tests"]
                for suite in ("ConversationSessionTest", "TurnEngineTest", "ConversationInboxTest"):
                    self.assertIn("me.rerere.rikkahub.service." + suite, filters)

    def test_runtime_session_suites_are_unfiltered_and_independent(self):
        self.write("core/runtime/src/test/kotlin/RuntimeServiceTest.kt")
        self.assert_success(self.run_check("pre-push"))
        args = self.gradle_args()
        self.assertIn(":core:runtime:test", args)
        self.assertNotIn("--tests", args)
        self.assertFalse(any(arg.startswith(":app:") for arg in args))
        tests = ROOT / "core/runtime/src/test/kotlin/me/rerere/rikkahub/service"
        for suite in ("ConversationSessionManagerTest", "PostTurnCoordinatorTest", "RuntimeServiceTest"):
            self.assertTrue((tests / (suite + ".kt")).is_file(), suite)
            for name in ("app-core-tests.txt", "app-smoke-tests.txt"):
                self.assertNotIn(suite, (ROOT / "tools" / name).read_text())

    def write(self, name, text="// test\n"):
        path = self.root / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text)

    def test_local_smoke_stays_small_and_ci_keeps_the_experiments(self):
        self.assert_success(self.run_check("app"))
        args = self.gradle_args()
        smoke = [args[i + 1] for i, arg in enumerate(args) if arg == "--tests"]
        self.assertLessEqual(len(smoke), 12, "Revisit smoke cost before expanding the local budget")
        self.assertEqual(len(smoke), len(set(smoke)))
        self.assert_success(self.run_check("context-eval"))
        args = self.calls()[-1]["args"]
        experiments = [args[i + 1] for i, arg in enumerate(args) if arg == "--tests"]
        self.assertEqual({"LocalStrategyMatrixTest", "LocalStrategyScreenTest", "LocalStrategySupplementTest",
                          "ProductionSelectionTest", "StrategyTrialTest"}, {x.split(".")[-1] for x in experiments})
        self.assertTrue(set(smoke).isdisjoint(experiments))
        ci = (ROOT / "tools/app-core-tests.txt").read_text().splitlines()
        for suite in smoke + experiments:
            self.assertTrue(any(fnmatchcase(suite, pattern) for pattern in ci), suite)
            self.assertTrue((ROOT / "app/src/test/java" / (suite.replace(".", "/") + ".kt")).is_file(), suite)

    def test_wildcard_does_not_silently_expand_local_smoke(self):
        self.write("tools/app-smoke-tests.txt", "me.rerere.rikkahub.data.ai.context.*Test\n")
        self.assertEqual(2, self.run_check("app").returncode)
        self.assertEqual([], self.calls())

    def test_clean_or_docs_only_does_not_run_builds_but_checks_committed_whitespace(self):
        self.assert_success(self.run_check("pre-push"))
        self.write("docs/design.md")
        self.assert_success(self.run_check("pre-push"))
        self.write("docs/design.md", "bad  \n")
        self.commit_all()
        self.assertNotEqual(0, self.run_check("pre-push").returncode)
        self.assertEqual([], self.calls())

    def test_missing_base_not_treated_as_no_changes(self):
        self.assertNotEqual(0, self.run_check("pre-push", FAST_CHECK_BASE="missing").returncode)
        self.assertEqual([], self.calls())

    def test_all_unpushed_commits_index_working_and_untracked_files_combined_once(self):
        self.write("web-ui/app/first.ts")
        self.commit_all()
        self.write("ai/engine/src/main/Engine.kt")
        self.commit_all()
        self.write("app/src/main/res/values/strings.xml")
        self.git("add", "app/src/main")
        (self.root / "app/src/test/EditsTest.kt").write_text("class EditsTest {}\n")
        self.write("workspace/src/main/a b.kt")
        self.assert_success(self.run_check("pre-push", FAST_CHECK_INCLUDE_WORKSPACE="0"))
        self.assertEqual(["pnpm", "gradlew"], [x["kind"] for x in self.calls()])
        self.assertEqual([":ai:engine:test", ":workspace:testDebugUnitTest", ":app:processGithubDebugResources",
                          ":app:compileGithubDebugUnitTestKotlin"], self.gradle_args()[:-2])

    def test_web_only_in_committed_range_and_explicit_baseline(self):
        self.write("web-ui/src/client.ts")
        self.commit_all()
        self.assert_success(self.run_check("pre-push"))
        self.assert_success(self.run_check("pre-push", FAST_CHECK_BASE="HEAD"))
        self.assertEqual(["pnpm"], [x["kind"] for x in self.calls()])

    def test_tools_only_runs_tool_tests_once_without_gradle(self):
        self.write("tools/tests/test_code_nav.py", "import unittest\nclass Tiny(unittest.TestCase):\n"
                   "    def test_runs(self): print('marker')\n")
        result = self.run_check("pre-push")
        self.assert_success(result)
        self.assertEqual(1, result.stdout.count("marker"))
        self.assertEqual([], self.calls())

    def test_production_app_includes_device_compile_but_not_unrelated_modules(self):
        self.write("app/src/main/java/New.kt")
        self.assert_success(self.run_check("pre-push"))
        args = self.gradle_args()
        self.assert_device_preflight(args)
        self.assertTrue(all(t.startswith(":app:") for t in args if t.startswith(":")))

    def test_acp_adapter_checks_the_android_consumers(self):
        self.write("acp/src/main/java/Agent.kt")
        self.assert_success(self.run_check("pre-push"))
        args = self.gradle_args()
        self.assertIn(":acp:testDebugUnitTest", args)
        self.assert_device_preflight(args)
        self.assertIn(":app:testGithubDebugUnitTest", args)

    def test_tool_implementation_is_not_script_tooling(self):
        self.write("capabilities/src/main/java/Device.kt")
        result = self.run_check("pre-push")
        self.assert_success(result)
        self.assertIn(":tools:testDebugUnitTest", self.gradle_args())
        self.assertIn(":app:testGithubDebugUnitTest", self.gradle_args())
        self.assertIn(":app:compileGithubDebugAndroidTestKotlin", self.gradle_args())

    def test_storage_schema_checks_migration_and_consumers(self):
        self.write("core/storage/schemas/db/43.json")
        self.assert_success(self.run_check("pre-push"))
        args = self.gradle_args()
        self.assertIn(":core:storage:testDebugUnitTest", args)
        self.assert_device_preflight(args)

    def test_resource_only_and_packaged_markdown_are_not_docs(self):
        self.write("app/src/github/AndroidManifest.xml")
        self.write("app/src/main/assets/skill/SKILL.md")
        self.assert_success(self.run_check("pre-push"))
        self.assertEqual([":app:processGithubDebugResources", ":app:mergeGithubDebugAssets"], self.gradle_args()[:-2])

    def test_fixture_and_mock_only_check_device_compile_and_assets(self):
        self.write("app/src/test/resources/history-v1/fixture.gz")
        self.write("app/src/mock/java/Fake.kt")
        self.assert_success(self.run_check("pre-push"))
        self.assertEqual([":app:compileGithubDebugAndroidTestKotlin", ":app:mergeGithubDebugAndroidTestAssets"],
                         self.gradle_args()[:-2])

    def test_move_from_source_to_docs_still_checks_old_module(self):
        self.write("ui/src/test/ui.kt")
        self.commit_all()
        self.git("mv", "ui/src/test/ui.kt", "docs/info.md")
        self.assert_success(self.run_check("pre-push", FAST_CHECK_BASE="HEAD"))
        self.assertEqual([":ui:testDebugUnitTest"], self.gradle_args()[:-2])

    def test_unknown_inputs_broaden_but_never_opt_in_to_matrices(self):
        self.write("gradle/libs.versions.toml")
        self.assert_success(self.run_check("pre-push"))
        args = self.gradle_args()
        self.assert_device_preflight(args)
        self.assertIn(":ai:testDebugUnitTest", args)
        self.assertFalse(any("Strategy" in arg for arg in args))

    def test_ai_scope_does_not_compile_app(self):
        self.assert_success(self.run_check("ai"))
        args = self.gradle_args()
        self.assertIn(":core:model:test", args)
        self.assertIn(":ai:engine:test", args)
        self.assertIn(":core:runtime:test", args)
        self.assertIn(":ai:testDebugUnitTest", args)
        self.assertFalse(any(x.startswith(":app:") for x in args))

    def test_resources_scope_links_resources_without_apk_or_unit_tests(self):
        self.assert_success(self.run_check("resources"))
        args = self.gradle_args()
        self.assertIn(":app:processGithubDebugResources", args)
        self.assertFalse(any("UnitTest" in x or "assemble" in x for x in args))

    def assert_device_preflight(self, args):
        app_test = args.index(":app:testGithubDebugUnitTest")
        for task in (":app:compileGithubDebugAndroidTestKotlin", ":app:mergeGithubDebugAndroidTestAssets"):
            self.assertLess(args.index(task), app_test)
        self.assertEqual("--tests", args[app_test + 1])
        self.assertFalse(any(x.startswith((":app:connected", ":app:install", ":app:assemble")) for x in args))

    def test_kotlin_rename_without_map_update_stops_pre_push_before_web_and_gradle(self):
        (self.root / "ConversationEdits.kt").write_text("fun startOriginalTurn() {}\n")
        result = self.run_check("pre-push", "--with-web")
        self.assertNotEqual(0, result.returncode)
        self.assertIn("commitExecution", result.stdout + result.stderr)
        self.assertEqual([], self.calls())
        report, = (self.root / ".git/fast-check-logs").glob("*/result.txt")
        self.assertIn("step=code-navigation", report.read_text())
        self.assert_success(self.run_check("app"))

    def test_pre_push_uses_one_gradle_invocation_with_correct_app_filter_position(self):
        self.assert_success(self.run_check("pre-push", "--wide", FAST_CHECK_INCLUDE_WORKSPACE="1"))
        args = self.gradle_args()
        for task in [":core:model:test", ":ai:engine:test", ":core:runtime:test", ":core:storage:testDebugUnitTest", ":ai:testDebugUnitTest", ":workspace:testDebugUnitTest", ":app:compileGithubDebugKotlin",
                     ":app:processGithubDebugResources", ":app:testGithubDebugUnitTest"]:
            self.assertIn(task, args)
        self.assert_device_preflight(args)

    def test_pre_push_skips_workspace_when_disabled_for_mobile(self):
        result = self.run_check("pre-push", "--wide", FAST_CHECK_INCLUDE_WORKSPACE="0")
        self.assert_success(result)
        self.assertIn("业务验收选择", result.stdout)
        args = self.gradle_args()
        for task in [":core:model:test", ":ai:engine:test", ":core:runtime:test", ":core:storage:testDebugUnitTest", ":ai:testDebugUnitTest", ":app:compileGithubDebugKotlin",
                     ":app:processGithubDebugResources", ":app:testGithubDebugUnitTest"]:
            self.assertIn(task, args)
        self.assertNotIn(":workspace:testDebugUnitTest", args)
        self.assert_device_preflight(args)

    def test_invalid_include_workspace_fails_before_gradle(self):
        result = self.run_check("pre-push", FAST_CHECK_INCLUDE_WORKSPACE="bogus")
        self.assertEqual(2, result.returncode)
        self.assertEqual([], self.calls())

    def test_filter_spaces_and_wildcards_are_preserved_and_replace_core_filters(self):
        (self.root / "matching filename").write_text("")
        pattern = "*single-reply recovery*"
        self.assert_success(self.run_check("app", "--tests", pattern))
        args = self.gradle_args()
        self.assertEqual(pattern, args[args.index("--tests") + 1])
        self.assertEqual(1, args.count("--tests"))
        self.assertNotIn("me.rerere.rikkahub.service.ArchitectureBoundaryTest", args)

    def test_equals_filter_replaces_default_filters(self):
        self.assert_success(self.run_check("pre-push", "--tests=*specific test*"))
        args = self.gradle_args()
        self.assertIn("--tests=*specific test*", args)
        self.assertNotIn("--tests", args)

    def test_test_value_is_not_consumed_as_wrapper_option(self):
        self.assert_success(self.run_check("ai", "--tests", "--plan"))
        args = self.gradle_args()
        self.assertEqual([":ai:testDebugUnitTest", "--tests", "--plan"], args[args.index("--tests") - 1:][:3])

    def test_legacy_explicit_task_does_not_add_app_compile(self):
        self.assert_success(self.run_check(":ai:testDebugUnitTest", "--tests", "*method with spaces*"))
        args = self.gradle_args()
        self.assertEqual(":ai:testDebugUnitTest", args[0])
        self.assertIn("*method with spaces*", args)
        self.assertFalse(any(x.startswith(":app:") for x in args))

    def test_explicit_separator_and_multiple_custom_tasks(self):
        self.assert_success(self.run_check("--", ":ai:testDebugUnitTest", ":app:compileGithubDebugKotlin"))
        self.assertEqual([":ai:testDebugUnitTest", ":app:compileGithubDebugKotlin"], self.gradle_args()[:2])

    def test_initial_separator_forwards_gradle_help_instead_of_consuming_it(self):
        self.assert_success(self.run_check("--", ":ai:testDebugUnitTest", "--help"))
        self.assertIn("--help", self.gradle_args())

    def test_empty_smoke_list_fails_closed_but_explicit_filter_is_allowed(self):
        (self.root / "tools/app-smoke-tests.txt").write_text("# no filters\n")
        self.assertEqual(2, self.run_check("app").returncode)
        self.assertEqual([], self.calls())
        self.assert_success(self.run_check("app", "--tests", "*SpecificTest"))
        self.assertIn("*SpecificTest", self.gradle_args())

    def test_web_only_runs_non_mutating_typecheck(self):
        self.assert_success(self.run_check("web"))
        self.assertEqual(["pnpm"], [x["kind"] for x in self.calls()])
        self.assertEqual(["--dir", "web-ui", "run", "typecheck"], self.calls()[0]["args"])

    def test_web_precedes_gradle_in_combined_mode(self):
        self.write("app/src/main/java/Edit.kt")
        self.assert_success(self.run_check("pre-push", "--with-web"))
        self.assertEqual(["pnpm", "gradlew"], [x["kind"] for x in self.calls()])

    def test_web_failure_stops_before_gradle(self):
        self.write("app/src/main/java/Edit.kt")
        result = self.run_check("pre-push", "--with-web", MOCK_PNPM_RC="7")
        self.assertEqual(7, result.returncode)
        self.assertEqual(["pnpm"], [x["kind"] for x in self.calls()])

    def test_gradle_failure_exit_is_not_masked_by_tee(self):
        result = self.run_check("ai", MOCK_GRADLE_RC="17")
        self.assertEqual(17, result.returncode)
        reports = list((self.root / ".git/fast-check-logs").glob("*/result.txt"))
        self.assertEqual(1, len(reports))
        self.assertIn("status=failed", reports[0].read_text())

    def test_log_write_failure_is_not_reported_as_success(self):
        real_tee = shutil.which("tee")
        fake_tee = self.root / "bin/tee"
        fake_tee.write_text(r'''#!/usr/bin/env python3
import os, sys
if sys.argv[1].endswith("whitespace.log"):
    os.execv(os.environ["REAL_TEE"], [os.environ["REAL_TEE"], *sys.argv[1:]])
sys.stdin.buffer.read()
sys.exit(23)
''')
        fake_tee.chmod(0o755)
        result = self.run_check("ai", REAL_TEE=real_tee)
        self.assertEqual(23, result.returncode)
        self.assertIn(":ai:testDebugUnitTest", self.gradle_args())

    def test_false_success_with_failure_marker_is_rejected(self):
        result = self.run_check("ai", MOCK_FAILURE_MARKER="1")
        self.assertNotEqual(0, result.returncode)
        self.assertIn("despite exit 0", result.stderr)

    def test_plan_does_not_run_checks(self):
        (self.root / "ConversationEdits.kt").unlink()
        result = self.run_check("pre-push", "--with-web", "--plan")
        self.assert_success(result)
        self.assertIn("test_code_nav", result.stdout)
        self.assertIn("PLAN ONLY", result.stdout)
        self.assertEqual([], self.calls())

    def test_gradle_dry_run_is_not_reported_as_test_pass(self):
        result = self.run_check("ai", "--dry-run")
        self.assert_success(result)
        self.assertIn("DRY RUN completed", result.stdout)
        self.assertNotIn("PASS:", result.stdout)

    def test_active_lock_prevents_another_build(self):
        with (self.root / ".git/fast-check.lock").open("w") as lock:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
            result = self.run_check("ai")
        self.assertEqual(75, result.returncode)
        self.assertEqual([], self.calls())

    def test_invalid_affinity_falls_back_without_failing_build(self):
        result = self.run_check("ai", FAST_CHECK_CPUS="4-7", MOCK_AFFINITY_INVALID="1")
        self.assert_success(result)
        self.assertIn("continuing without pinning", result.stderr)
        self.assertIn(":ai:testDebugUnitTest", self.gradle_args())

    def test_valid_affinity_preserves_gradle_arguments(self):
        self.assert_success(self.run_check("ai", "--tests", "*a b*", FAST_CHECK_CPUS="4-7"))
        self.assertIn("*a b*", self.gradle_args())

    def test_usage_errors_do_not_start_gradle(self):
        for args in [("unknown",), ("app", "--wide"), ("context-eval", "--tests", "*"),
                     ("ai", "--daemon"), ("app", "--tests"),
                     ("resources", "--tests", "x"), ("web", "--offline"),
                     ("app", ":ai:testDebugUnitTest"), ("--",)]:
            with self.subTest(args=args):
                self.assertEqual(2, self.run_check(*args).returncode)
        self.assertEqual([], self.calls())

    def test_staged_whitespace_failure_stops_before_build(self):
        (self.root / "tracked.txt").write_text("bad trailing whitespace  \n")
        self.git("add", "tracked.txt")
        self.assertNotEqual(0, self.run_check("ai").returncode)
        self.assertEqual([], self.calls())


if __name__ == "__main__":
    unittest.main()
