# Fast local verification

Use local checks to catch common compile, resource, serialization and logic regressions quickly. Let Actions build APKs and run environment-sensitive tests. There is no measured guarantee that this catches a fixed percentage of bugs or always finishes within a particular time.

## When to run local checks

Validate new code, not every Git operation. These rules do not change CI or the requirement that tests pass before packaging.

- **CI dispatch only:** confirm the ref and mode; no local build or tests.
- **Documentation only:** review the diff and run `git diff --check`; no Gradle. Packaged Markdown under `src/` is not documentation-only.
- **Repeat push:** reuse a recorded passing result if the Git tree, required check scope and build inputs match. A commit message change alone does not invalidate it. Record the tree ID, commands and results from a clean checkout; do not infer a pass from a commit ID or a dry run.
- **Promoting an existing branch:** skip local checks for a fast-forward or equivalent `--no-ff` merge with no new edits. Save the target and source tips before merging, then verify both ancestry and tree identity:

```bash
# Before merging, after syncing refs (replace SOURCE_REF with the branch name):
target=$(git rev-parse HEAD)
source_tip=$(git rev-parse --verify 'SOURCE_REF^{commit}')
# After merging, all three checks must succeed to skip local tests:
git merge-base --is-ancestor "$target" "$source_tip" &&
  test "$(git rev-parse 'HEAD^{tree}')" = "$(git rev-parse "${source_tip}^{tree}")" &&
  test -z "$(git status --porcelain)"
```

For new code, divergent merges (even without conflicts), conflict resolutions or manual code edits, run `pre-push` once before pushing, without custom test filters. Include `--with-web` for web-ui and ensure `:workspace:test` / `:speech:test` run for touched modules. If evidence for a skip is missing, run the applicable checks. Report skipped checks as skipped, not passed.

## Choose a scope

Run from the repository checkout:

```bash
# Daily AI/provider/message work: AI compile + all AI JVM tests, no App compile.
./tools/fast-check.sh ai

# Daily App/Compose work: App Kotlin/KSP compile + fast core App regression groups.
./tools/fast-check.sh app
# No arguments means the same app scope, not compile-only.
./tools/fast-check.sh

# XML, strings or Manifest changes: link resources and process required manifests.
# This does not assemble an APK.
./tools/fast-check.sh resources

# Frontend-only work: React Router type generation + TypeScript checking + conversation SSE tests.
# Does not invoke Gradle, auto-fix lint or reformat files.
./tools/fast-check.sh web

# Once per completed code batch (see exceptions above):
# AI (+ workspace on desktop/x86_64) tests + App compile + resource linking + core App tests in ONE Gradle invocation.
# Set FAST_CHECK_INCLUDE_WORKSPACE=0|1 to override auto-detection (arm64/PRoot skips workspace by default).
./tools/fast-check.sh pre-push

# Also changed web-ui? Run the Web checks first, then the same integration check.
./tools/fast-check.sh pre-push --with-web

# Inspect scope without claiming that any validation has run.
./tools/fast-check.sh pre-push --plan
```

Do not run the App integration pass after every tiny provider edit. Use `ai` during the inner loop, then `pre-push` once the change is ready. Public models/interfaces, dependencies and cross-module changes need the integration pass even if module tests succeed. Native, device-permission, packaging, minification and external-API behavior can require additional targeted checks.

The script intentionally does not guess the affected scope from Git paths. Such guessing can miss public API consumers, staged/new files or already-committed changes. The person/agent editing the code chooses the scope explicitly.

## Targeted tests and custom tasks

```bash
./tools/fast-check.sh ai --tests '*GoogleSignatureRecoveryTest'
./tools/fast-check.sh app --tests '*ConversationSignatureRecoveryTest'
# Quote both spaces and wildcards in a method-level selector.
./tools/fast-check.sh ai --tests '*single-reply recovery*'

# Existing explicit-task invocations remain supported.
# Unlike the old wrapper, this does NOT silently prepend App compilation.
./tools/fast-check.sh :ai:testDebugUnitTest --tests '*GoogleRequestMessageTest'
./tools/fast-check.sh -- :app:compileGithubDebugKotlin
```

For `app` / `pre-push`, an explicit `--tests` replaces the default App filters. In `pre-push` it applies to the App test task, not the preceding AI task. The default groups are listed in `tools/app-core-tests.txt`, shared with CI. Filtering execution does not avoid compiling the module's test sources.

Use explicit task mode for custom task lists; named scopes only accept additional Gradle options. All arguments are passed as arrays without shell re-splitting or glob expansion. Do not use local Release/AAB/R8 or full-repository Lint/formatting as routine fast checks.

## Process and reporting behavior

- One wrapper invocation per checkout at a time, guarded by `flock`. A second invocation fails clearly instead of stopping another build. The lock cannot prevent someone launching Gradle directly outside the wrapper.
- No unconditional `gradlew --stop`. Keep `--no-daemon`; the wrapper rejects `--daemon`. This is not a promise that interrupted PRoot processes can never remain. If a task is stuck, inspect/stop that specific task before manual cleanup.
- Existing Gradle build/configuration caches and workspace JVM/worker limits are retained. No automatic `clean`, `--rerun-tasks`, or memory increases.
- CPU affinity defaults to attempting `4-7` on ARM64, only if allowed. On other machines or a failed probe, no pinning is applied. `FAST_CHECK_CPUS=none` disables it; an explicit CPU list overrides the default. CPU numbering does not universally identify performance cores.
- Logs and a small `result.txt` are stored in the checkout's Git metadata, normally `.git/fast-check-logs/`. They are not added to source control.
- Command and log-write failures propagate nonzero status. An explicit Gradle `BUILD FAILED` marker also fails the check even if a host/transport anomaly reports exit 0. Inspect logs/JUnit reports rather than trusting an unrelated old report or a notification alone.
- `--plan` and Gradle `--dry-run` are identified as non-executing checks, not test passes. Successful cached/UP-TO-DATE tasks are legitimate incremental results; do not force reruns merely to generate output.
- No provider API calls, APK installation, rewriting of handwritten source, daemon cleanup or dependency installation are performed automatically. Normal build/type-generation outputs are still produced. Gradle/pnpm may need already-configured dependencies; use Gradle's `--offline` when appropriate.

Run longer checks via the workspace background command tool so the UI stays responsive. Avoid starting a second Gradle invocation while the first one is still active.

## Formatting and frontend lint

The wrapper checks staged and unstaged whitespace with `git diff --check`. This is not Kotlin formatting, static analysis or full lint. Both `spotlessCheck` and `spotlessApply` use the configured `origin/master` ratchet, so either can cover many historical branch changes. `spotlessApply` is not a cheap substitute limited to this edit. Format only explicitly selected changed files when needed.

`web-ui` has a `lint` script containing `--fix`; it is deliberately not called by quick verification. If a read-only frontend lint check is needed, run `pnpm --dir web-ui exec oxlint app` explicitly.

## What CI checks

The branch APK workflow runs the wrapper's Python regression tests, frontend typecheck and SSE tests, all AI and workspace JVM tests, the shared core App groups, and additional host/phone tests. APK building/upload depends on the test job passing. JUnit reports are retained even on failure. Ordinary pushes do not claim full Android Lint, emulator/UI coverage, every App test, or live provider API coverage.

Local PRoot process-tree/signal behavior differs from the CI host; the documented host-process cancellation test can fail locally. Keep those environment-sensitive tests out of the default local core group, but do not silently waive them in CI.

## Test the wrapper itself

```bash
python3 -m unittest discover -s tools/tests -p 'test_fast_check.py' -v
```

These tests use temporary Git checkouts and fake Gradle/pnpm commands. They do not compile the app, stop daemons, use API credentials or execute provider calls.

## CI and delivery

Push verified batches to `origin main` (`sakihado/rikkahub`, not `upstream`). A single workflow runs
per eligible push. The **last commit message** selects the mode, case-insensitive; `[both]` wins.

| Tip marker | Mode | After the same remote tests pass |
| --- | --- | --- |
| none | `verify` | Stop; no APK |
| `[apk]` | `release` | Unsigned ARM64 Release |
| `[both]` | `both` | Release and Debug |

Documentation paths in `.github/workflows/build-fileapi-debug.yml` are ignored only when the entire
push is excluded, even if marked. Packaged Markdown under `src/` still counts as code. Temporary branches
based on this workflow do not auto-run. Legacy branches retain their own definitions.

To build an already pushed commit at the branch tip, check for an existing run first, then if needed use
`gh workflow run build-fileapi-debug.yml -R sakihado/rikkahub --ref main -f mode=release`.
Manual mode overrides commit markers; `verify` is the default. No empty commits or duplicate requests.

Manual `mode=compose` runs the same checks, then runs `TimelineComposeTest` on a disposable API 35
emulator, not a developer phone. Verify the five named tests in `timeline-compose-reports`; compilation,
a missing XML report or a skipped test is not a runtime pass. This mode produces no delivery APK and
never substitutes for the two node A device checks. Do not start a download watcher for it.

Confirm the exact head SHA, mode and URL via
`gh run list -R sakihado/rikkahub -b main -w build-fileapi-debug.yml -c "$(git rev-parse HEAD)" --json databaseId,headSha,event,displayTitle,status,url`.
For APK runs only, start `python3 /workspace/watch_ci_download.py <run_id>` in the background
(`--sha "$(git rev-parse HEAD)"` also works for pushes). Export the reported `RELEASE_APK` on success.
Verify-only returns `NO_APK=verify` (exit 2), not a test verdict. For CI failures inspect the failed step.
