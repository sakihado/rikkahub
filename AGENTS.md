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

## Development and delivery

- Work directly on `main` in `sakihado/rikkahub`. Temporary branches are for experiments, disruptive
  work or parallel tasks; no routine PR or `develop`. Check local state; never overwrite others' work,
  force-push or change signing, permissions or data compatibility without approval.
- Read relevant code and instructions as needed. Use `tools/FAST_CHECK.md` for command details,
  `../LOCAL_BUILD.md` for device constraints and the current phase sheet for architecture work.
  Keep reports brief; ask about consequential decisions rather than routine implementation.
- Iterate with targeted checks. Run `./tools/fast-check.sh pre-push` once per completed code batch,
  not per push. Include divergent merges (even clean ones), conflict resolutions and manual code edits.
  Use no test filters; add `--with-web` for web-ui and `:workspace:test` / `:speech:test` when touched.
- Skip local builds/tests for CI-only dispatch, docs-only changes (review diff), repeat pushes of a
  verified tree, or promotion of an existing branch when the target is its ancestor and the result
  exactly matches the source tree. See `tools/FAST_CHECK.md` for evidence and exceptions. CI gates stay intact.
- Check actual results. Run long tasks in the background; serialize
  Gradle with `--no-daemon`, preserve caches and memory limits. No routine clean, forced reruns,
  repository-wide Spotless or local Release/AAB/R8.
- Unless asked otherwise, commit and push verified batches to `origin main`. Ordinary pushes run tests
  only. For user-facing delivery, device acceptance or a requested APK, mark the **tip commit** `[apk]`
  (Release) or `[both]` (Release + Debug). Tests must pass before packaging. No empty trigger commits.
- Confirm the matching SHA, run mode and URL. No download watcher for docs or verify. For APK runs,
  start `python3 /workspace/watch_ci_download.py <run_id>` in the background; on success immediately
  export `RELEASE_APK` via `workspace_export_file` to `Download/RikkaHub`. Report failures, not inferred
  passes. See `tools/FAST_CHECK.md` for manual runs and filters.

### Fork boundaries

- Keep this fork independent of upstream update checks. For merges, review `FORK-MERGE-POLICY` anchors
  and preserve local draft handoff, checkpoint durability, media encoding limits, provider compatibility
  and host-shell approvals. Do not restore parallel upstream implementations.
- Follow the current phase in `docs/architecture-refactoring-plan.md` and its linked phase sheet.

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

- **Message transformation**: Consult `app/src/main/java/me/rerere/rikkahub/data/ai/transformers/`
  and the active call sites for the current pipeline. Keep display-only changes out of persisted messages.

## Internationalization

- String resources are usually located in `app/src/main/res/values/strings.xml` (English) and
  `app/src/main/res/values-zh/strings.xml` (Simplified Chinese); feature modules such as `search`
  may also maintain their own `values*/strings.xml`
- Use `stringResource(R.string.key_name)` in Compose
- Page-specific strings should use page prefix (e.g., `setting_page_`)
- If the user does not explicitly request localization, prioritize implementing functionality without considering
  localization. (e.g `Text("Hello world")`)
- Add, translate or clean up strings with the `tools/i18n` CLI (Bun); see the `i18n-localization` skill.
