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
- Iterate with targeted checks. Before pushing a completed code batch run `./tools/fast-check.sh pre-push`
  once without test filters (`--with-web` for web-ui; add `:workspace:test` / `:speech:test` when touched).
  Docs only: review diff, no Gradle. Check actual results. Run long tasks in the background; serialize
  Gradle with `--no-daemon`, preserve caches and memory limits. No routine clean, forced reruns,
  repository-wide Spotless or local Release/AAB/R8.
- Unless asked otherwise, commit and push verified batches to `origin main`. Ordinary pushes run tests
  only. For user-facing delivery, device acceptance or a requested APK, mark the **tip commit** `[apk]`
  (Release) or `[both]` (Release + Debug). Tests must pass before packaging. No empty trigger commits.
- Confirm the matching SHA, run mode and URL. No download watcher for docs or verify. For APK runs,
  start `python3 /workspace/watch_ci_download.py <run_id>` in the background; on success immediately
  export `RELEASE_APK` via `workspace_export_file` to `Download/RikkaHub`. Report failures, not inferred
  passes. See `tools/FAST_CHECK.md` for manual runs and filters.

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
