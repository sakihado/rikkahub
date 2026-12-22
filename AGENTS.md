# Repository Guidelines

## Project Overview

RikkaHub is a native Android LLM chat client that supports switching between different AI providers
for conversations.
Built with Jetpack Compose, Kotlin, and follows Material 3 Expressive (MD3 Expressive) design language.

## Design Language

The UI follows Material 3 Expressive. New and reworked screens should match it rather than the older baseline
Material 3 look (cards with dividers, plain forms).

- The app theme is `MaterialExpressiveTheme` (app/src/main/java/me/rerere/rikkahub/ui/theme/Theme.kt); prefer the
  expressive variants of components, shapes (`MaterialShapes`), emphasized typography (e.g. `titleSmallEmphasized`)
  and motion from `androidx.compose.material3` over hand-rolled equivalents.
- Settings-style and form pages use segmented groups via `CardGroup` (
  app/src/main/java/me/rerere/rikkahub/ui/components/ui/CardGroup.kt) instead of a card with dividers.
- Favor larger corner radii, filled/tonal containers, and whole-row click targets.

## Build, Test, and Development Commands

```bash
./gradlew assembleGithubDebug    # 构建 GitHub 渠道的 Debug APK
./gradlew assembleGithubRelease  # 构建 GitHub Release / 每日构建用的 APK
./gradlew bundlePlayRelease      # 构建上架 Google Play 的 AAB
./gradlew test                   # 运行所有模块的 JVM 单元测试
./gradlew lint                   # 运行 Android Lint
./gradlew spotlessApply          # 用 ktlint 格式化相对 origin/master 改动过的 Kotlin 文件
./gradlew spotlessCheck          # 只检查格式不改文件
```

### Fast Local Verification (AI Agents)

Select a bounded scope instead of always compiling the App or recreating CI locally.
See `tools/FAST_CHECK.md` for argument semantics, reporting and limitations.

```bash
./tools/fast-check.sh ai          # AI/provider/message compile + all AI JVM tests
./tools/fast-check.sh app         # App Kotlin/KSP compile + core App tests (default)
./tools/fast-check.sh resources   # Resource linking / required Manifest processing; no APK
./tools/fast-check.sh web         # Frontend type generation + TypeScript check; no Gradle
./tools/fast-check.sh pre-push    # Once ready: AI + App compile/resources + core App tests
./tools/fast-check.sh pre-push --with-web  # Include frontend checks when web-ui changed
./tools/fast-check.sh app --tests '*ConversationSignatureRecoveryTest'
./tools/fast-check.sh pre-push --plan     # Inspect commands only; NOT verification
```

- Use module checks during the editing loop, then one integration check per completed batch.
  Public models/interfaces and cross-module changes require the integration pass.
- `app` / `pre-push` use `tools/app-core-tests.txt`, shared with CI. An explicit `--tests`
  replaces the default App filters. Quote spaces/wildcards. Legacy explicit `:task` calls
  remain supported but no longer prepend App compilation.
- One Gradle invocation per check, with `--no-daemon`; keep existing memory limits/caches.
  Do not use `clean`, `--rerun-tasks` or parallel wrapper invocations routinely. The wrapper
  uses a per-checkout lock and does not unconditionally stop other daemons. Interrupted PRoot
  tasks may still need targeted cleanup; this is not a guarantee of no orphan processes.
- The wrapper checks staged/unstaged whitespace and retains logs/result under Git metadata.
  Inspect the current command result/JUnit reports, not stale reports or notifications alone.
- Do not run full `spotlessCheck` **or `spotlessApply`** for routine fast verification: both
  use the `origin/master` ratchet and can touch/check historical branch changes. Format only
  explicitly selected edited files. `git diff --check` is not a full formatter/linter.
- Never run local Release/AAB/R8 as a routine check. Leave APK builds and host/device-sensitive
  tests to Actions. The current branch workflow does not claim full Android Lint, emulator
  coverage or live API verification. Follow `/workspace/LOCAL_BUILD.md` for device constraints.
- No fixed time or percentage-of-bugs guarantee. Test execution is often cheap; compilation,
  configuration and cache misses dominate. Run long checks in the background and report progress.

### End-to-End Ship & Release Delivery Pipeline (Default for Code Changes)

Unless the user explicitly asks to keep changes local or skip CI/release delivery, follow this
complete pipeline after finishing code edits on `main`:

1. **Local verification**: Run `./tools/fast-check.sh pre-push` (add `--with-web` if `web-ui`
   changed; also run `./tools/fast-check.sh :workspace:test` or `:speech:test` when those modules
   changed). Wait until all checks pass.
2. **Commit & push directly**: Review `git status`, commit the changes cleanly, and push directly
   to `origin main`. For docs-only changes excluded by the workflow, stop after push; do not
   wait for an APK. See `tools/FAST_CHECK.md` for manual modes and path filters.
3. **Confirm Actions run started**: Verify the new run on `sakihado/rikkahub` (not `upstream`)
   with `gh run list -R sakihado/rikkahub -b main -e push -w build-fileapi-debug.yml -L 3` (matching `HEAD` SHA)
   and report the Run ID and URL to the user.
4. **Watch in background & download**: Start a background shell task (`run_in_background=true`,
   never block in foreground or manually poll):
   ```bash
   python3 /workspace/watch_ci_download.py --sha "$(git rev-parse HEAD)"
   ```
   (or pass the confirmed `<run_id>` directly). The script waits for completion, downloads
   `rikkahub-apks` into `/workspace/ci-artifacts/<run_id>/`, and prints `RELEASE_APK=<path>`.
5. **Deliver unsigned Release APK**: When the background task completes with exit code `0`,
   immediately call `workspace_export_file` with `source_path` set to the `RELEASE_APK`
   (`app-github-arm64-v8a-release-unsigned.apk`, **no signing needed**) to export it to the
   user's phone `Download/RikkaHub` folder. If CI fails, inspect the failed job/step logs and
   report the cause concisely.

### Upstream Merge Policy (Fork vs. Upstream Decisions)

The independent `main` does not check for or offer upstream app updates. Keep this boundary
when importing changes. When merging `upstream/master` into `main`, several overlapping modules intentionally
use this fork's stronger architecture instead of upstream's parallel implementation. Conflict hotspots
carry inline `[FORK-MERGE-POLICY: <TAG>]` anchor comments (`git grep "FORK-MERGE-POLICY"` lists all sites):

1. **`[FORK-MERGE-POLICY: DRAFTS]` — Keep `service.ChatDraftManager`; drop upstream `ChatDraftStore`**
   - **Why**: `ChatDraftManager` (`service/ChatDraftManager.kt`) preserves unsent blank-chat drafts per
     assistant (`DraftKey.NewChat(assistantId)`) and prevents `clearAndNavigate` transition races via
     `ActiveOwner` handoff.
   - **How to resolve**: Keep `service.ChatDraftManager`, `service.ChatDraft`, and `ChatVMArgs`. Delete
     `data/files/ChatDraftStore.kt` & `data/model/ChatDraft.kt` if re-added, remove any `ChatDraftStore`
     wiring in `RikkaHubApp`, `RepositoryModule`, `AppModule`, `ViewModelModule`, `ChatService`, `ChatVM`,
     and `ChatInputState`, and forward new route parameters (such as `assistantId` for IM mode) via
     `ChatVMArgs` into `chatService.initializeConversation(...)`.
2. **`[FORK-MERGE-POLICY: CHECKPOINTS]` — Keep `AgentHooks.onCheckpoint`; drop upstream `saveTurnCheckpoint`**
   - **Why**: `AgentLoop` implements synchronous `onCheckpoint` (`durableHooks` -> `session.flush()` with
     `committedPartCount` and no `flowOn` buffer) powering `BreakpointCard` resume and mid-turn auto-trim.
   - **How to resolve**: In `ChatService.runTurn`, keep **only** the single `durableHooks` + `runAgent`
     collector loop (plus `autoTrimmedBytes` / `pendingAutoTrim`); discard upstream's 30s
     `TurnCheckpointInterval` / `saveTurnCheckpoint` / `endsWithExecutedTool` loop so `runAgent` is never
     invoked twice per turn.
3. **`[FORK-MERGE-POLICY: FILE-ENCODER]` — Keep `ImageEncodeCache` + `Document.encodeBase64` + `8000px` cap**
   - **Why**: Local `FileEncoder.kt` caches encoded JPEGs across turns (`ImageEncodeCache`), estimates
     request payload sizes (`estimateImageBase64Bytes`), and encodes inline documents
     (`UIMessagePart.Document.encodeBase64`), while sharing upstream's `MAX_IMAGE_DIMENSION = 8_000` and
     `MAX_IMAGE_PIXELS = 4_000_000L` for long-screenshot clarity within 8192px API limits.
4. **`[FORK-MERGE-POLICY: GOOGLE-COMPAT]` — Keep proxy-tolerant `GoogleProvider` + `logResponseContent`**
   - **Why**: Third-party Gemini reverse proxies often omit `supportedGenerationMethods` / `displayName`
     in `listModels`, and SSE errors frequently arrive as a top-level `JsonArray`.
   - **How to resolve**: Keep local fallback-to-`ModelType.CHAT` in `listModels` and `JsonObject`/`JsonArray`
     extraction + `enhanceGoogleErrorMessage` in `onFailure`, while using upstream's `logResponseContent(TAG)`
     helper instead of raw `Log.d`/`println`.
5. **`[FORK-MERGE-POLICY: HOST-SHELL]` — Keep Host Shell / PRoot wiring & `syncedConfig`**
   - **How to resolve**: Preserve `hostPrivilegeManager` and `shellApprovalStore` in `AppModule` and
     `ChatService` (including `shellApprovalStore?.clearConversation` on delete), and combine
     `syncedConfig` (`workspaceHostAccess` sync) with upstream's `.replaceLoneSurrogates()` and `preview`
     column in `ConversationRepository`.

**Post-merge sanity check before running `fast-check.sh`**:
- Zero conflict markers: `git diff --check` and `! git grep -n "^<<<<<<< "`
- Zero leaked upstream draft/checkpoint symbols in Kotlin code:
  `! git grep -n "ChatDraftStore\|saveTurnCheckpoint" -- "*.kt"`

App 有一个 `distribution` 维度的 product flavor：`github`（默认）和 `play`，共用同一个 applicationId。
渠道差异用 `BuildConfig.IS_PLAY_STORE` 判断。

## Module Structure

- **app**: Main application module with UI, ViewModels, and core logic
- **ai**: AI SDK abstraction layer for different providers (OpenAI, Google, Anthropic)
- **common**: Common utilities and extensions
- **document**: Document parsing module for handling PDF, DOCX, PPTX, and EPUB files
- **material3**: Material color utility extensions used by the app UI
- **ui**: Reusable Compose UI components that do not depend on app logic
- **search**: Search functionality SDK for multiple providers (Exa, Tavily, Zhipu, Bing, Brave, SearXNG, and others)
- **speech**: Speech module for TTS and ASR implementations
- **web**: Embedded web server module that provides Ktor server startup function and hosts static frontend build files (
  built from web-ui/ React project)
- **workspace**: Sandboxed per-workspace file system and shell execution environment exposed to the AI as tools.
- **terminal**: Terminal emulator core taken from termux-app's `terminal-emulator` (package `com.termux.terminal`, kept
  binary compatible with the `terminal-view` aar). `TerminalSession` runs over a `TerminalTransport`: local PRoot
  terminals use `LocalPtyTransport`, SSH workspaces use the app's `SshTerminalTransport`. Origin and local changes are
  listed in terminal/README.md.

## Concepts

- **Assistant**: An assistant configuration with system prompts, model parameters, and conversation isolation. Each
  assistant maintains its own settings including temperature, context size, custom headers, tools, memory options, regex
  transformations, and prompt injections (mode/lorebook). Assistants provide isolated chat environments with specific
  behaviors and capabilities. (app/src/main/java/me/rerere/rikkahub/data/model/Assistant.kt)

- **Conversation**: A persistent conversation thread between the user and an assistant. Each conversation maintains a
  list of MessageNodes in a tree structure to support message branching, along with metadata like title, creation time,
  update time, pin status, chat suggestions, optional conversation-level system prompt, and prompt injection bindings.
  Once a conversation is persisted it also holds a `ConversationConfig` snapshot (chat model, reasoning level, search,
  MCP servers, workspace, skills) taken from the assistant; from then on chat-page changes to those settings stay on
  the conversation, and code should read them through `Settings.getAssistantOf(conversation)` /
  `Settings.getChatModelOf(conversation)` instead of the assistant directly. Once loaded, the in-memory
  `ConversationSession` is the single source of truth: change a conversation through `ChatService` (which applies
  `session.update { latest -> ... }` and then `flush()`), never by saving a whole `Conversation` snapshot or one read
  back from the database; deleting also goes through `ChatService` so a running generation cannot re-insert it. (
  app/src/main/java/me/rerere/rikkahub/data/model/Conversation.kt,
  app/src/main/java/me/rerere/rikkahub/data/model/ConversationConfig.kt,
  app/src/main/java/me/rerere/rikkahub/service/ConversationSession.kt)

- **UIMessage**: A platform-agnostic message abstraction that encapsulates chat messages with different types of content
  parts (text, images, documents, reasoning, tool calls/results, etc.). Each message has a role (USER, ASSISTANT,
  SYSTEM, TOOL), creation timestamp, model ID, token usage information, and optional annotations. UIMessages support
  streaming updates through chunk merging. (ai/src/main/java/me/rerere/ai/ui/Message.kt)

- **MessageNode**: A container holding one or more UIMessages to implement message branching functionality. Each node
  maintains a list of alternative messages and tracks which message is currently selected (selectIndex). This enables
  users to regenerate responses and switch between different conversation branches, creating a tree-like conversation
  structure. (app/src/main/java/me/rerere/rikkahub/data/model/Conversation.kt)

- **Message Transformer**: A pipeline mechanism for transforming messages before sending to AI providers (
  InputMessageTransformer) or after receiving responses (OutputMessageTransformer). Transformers can modify message
  content, add metadata, apply templates, handle special tags, convert formats, and perform OCR. Common transformers
  include:
  - TemplateTransformer: Apply Pebble templates to user messages with variables like time/date
  - ThinkTagTransformer: Extract `<think>` tags and convert to reasoning parts
  - RegexOutputTransformer: Apply regex replacements to assistant responses
  - DocumentAsPromptTransformer: Convert document attachments to text prompts
  - Base64ImageToLocalFileTransformer: Convert base64 images to local file references
  - OcrTransformer: Perform OCR on images to extract text

  Output transformers support `visualTransform()` for UI display during streaming and `onGenerationFinish()` for final
  processing after generation completes.
  (app/src/main/java/me/rerere/rikkahub/data/ai/transformers/Transformer.kt)

## Internationalization

- String resources are usually located in `app/src/main/res/values*/strings.xml`; feature modules such as `search`
  may also maintain their own `values*/strings.xml`
- Use `stringResource(R.string.key_name)` in Compose
- Page-specific strings should use page prefix (e.g., `setting_page_`)
- If the user does not explicitly request localization, prioritize implementing functionality without considering
  localization. (e.g `Text("Hello world")`)
- Add, translate or clean up strings with the `tools/i18n` CLI (Bun); see the `i18n-localization` skill.
