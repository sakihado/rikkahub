package me.rerere.rikkahub.ui.pages.chat

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.chrisbanes.haze.rememberHazeState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.serialization.json.Json
import me.rerere.ai.ui.AssistantStopReason
import me.rerere.ai.ui.DelegationStamp
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.subagent.DelegateTask
import me.rerere.rikkahub.data.ai.subagent.Evidence
import me.rerere.rikkahub.data.ai.subagent.RunActivity
import me.rerere.rikkahub.data.ai.subagent.RunPhase
import me.rerere.rikkahub.data.ai.subagent.SourceLine
import me.rerere.rikkahub.data.ai.subagent.SourceSelection
import me.rerere.rikkahub.data.ai.subagent.SubagentResult
import me.rerere.rikkahub.data.ai.subagent.subagentTask
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.service.ConversationDisplay
import me.rerere.rikkahub.ui.components.message.ChatUiInteractionState
import me.rerere.rikkahub.ui.components.message.CollapsibleTranslationText
import me.rerere.rikkahub.ui.components.message.SubagentControls
import me.rerere.rikkahub.ui.components.richtext.LocalMarkdownDocumentCache
import me.rerere.rikkahub.ui.components.richtext.MarkdownDocumentCache
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.context.LocalTTSState
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.context.Navigator
import me.rerere.rikkahub.ui.hooks.rememberCustomTtsState
import me.rerere.rikkahub.ui.theme.RikkahubTheme
import me.rerere.ui.toast.rememberToasterState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.time.TimeSource
import kotlin.uuid.Uuid

/** Real Android layout, not a reconstructed LazyColumn. No repository writes or provider requests. */
@RunWith(AndroidJUnit4::class)
class TimelineComposeTest {
    @get:Rule val compose = createComposeRule()
    private val settings = Settings()
    private val selection = ChatSelectionState()
    private lateinit var list: LazyListState

    @Composable
    private fun Host(content: @Composable () -> Unit) {
        CompositionLocalProvider(
            LocalSettings provides settings,
            LocalNavController provides remember { Navigator(mutableListOf()) },
            LocalToaster provides rememberToasterState(),
            LocalTTSState provides rememberCustomTtsState(),
        ) {
            RikkahubTheme { Box(Modifier.size(340.dp, 400.dp)) { content() } }
        }
    }

    private fun mount(
        conversation: Conversation,
        target: Uuid,
        controls: SubagentControls? = null,
        approve: ((String, Boolean, String) -> Unit)? = null,
    ) {
        val current = mutableStateOf(conversation)
        val initialized = mutableStateOf(false)
        compose.setContent {
            Host {
                list = rememberLazyListState()
                ChatList(
                    innerPadding = PaddingValues(0.dp),
                    display = ConversationDisplay(current.value, null),
                    initialized = initialized.value,
                    onInitialized = { initialized.value = true },
                    onUpdateMessage = { selected, _ ->
                        current.value = current.value.copy(messageNodes = current.value.messageNodes.map {
                            if (it.id == selected.id) selected else it
                        })
                    },
                    initialNodeId = target,
                    state = list,
                    previewListState = rememberLazyListState(),
                    selectionState = selection,
                    scrollAnchor = remember { ChatScrollAnchorState() },
                    loading = false,
                    previewMode = false,
                    onPreviewModeChange = {},
                    settings = settings,
                    hazeState = rememberHazeState(),
                    onToolAnswer = { _, _ -> error("No submission expected") },
                    subagentControls = controls,
                    onToolApproval = approve,
                )
            }
        }
        compose.waitUntil(30_000) { ::list.isInitialized && list.layoutInfo.totalItemsCount > 1 }
        compose.waitForIdle()
    }

    private fun label(res: Int) = InstrumentationRegistry.getInstrumentation().targetContext.getString(res)

    private fun delegate(run: Uuid? = null) = UIMessagePart.Tool(
        "task-id", "delegate_task", Json.encodeToString(DelegateTask("explore", "Inspect file", "/workspace/src")),
        approvalState = if (run == null) ToolApprovalState.Pending else ToolApprovalState.Approved,
        delegation = DelegationStamp("scope", if (run == null) 0 else 1, run, "Test model", "e".repeat(64)),
    )

    @Test
    fun delegatedApprovalUsesOriginalCallAndShowsScope() {
        val node = MessageNode.of(UIMessage.assistant("").copy(parts = listOf(delegate())))
        val decisions = mutableListOf<Pair<String, Boolean>>()
        mount(Conversation.ofId(Uuid.random(), messages = listOf(node)), node.id) { id, allowed, _ ->
            decisions += id to allowed
        }
        compose.onNodeWithText("Inspect file").assertExists()
        compose.onNodeWithText("/workspace/src", substring = true).assertExists()
        compose.onNodeWithText("Test model", substring = true).assertExists()
        compose.onNodeWithContentDescription(label(R.string.chat_subagent_stop)).assertDoesNotExist()
        compose.runOnIdle { assertTrue(decisions.isEmpty()) }
        compose.onNodeWithContentDescription(label(R.string.chat_message_tool_approve)).performClick()
        compose.runOnIdle { assertEquals(listOf("task-id" to true), decisions) }
    }

    @Test
    fun delegatedStopTargetsOnlyTheRunningNonTailPart() {
        val run = Uuid.random()
        val reply = UIMessage.assistant("").copy(
            parts = listOf(delegate(run).copy(outcomeUnknown = true), UIMessagePart.Text("still here")),
            stopReason = AssistantStopReason.RUNNING, committedPartCount = 2,
        )
        val node = MessageNode.of(reply)
        val activity = RunActivity(reply.id, run, "Test model", TimeSource.Monotonic.markNow(), RunPhase.MODEL, steps = 1)
        val updates = MutableStateFlow(reply.subagentTask(0, activity))
        val stopped = mutableListOf<Pair<Uuid, Uuid>>()
        val controls = SubagentControls(
            observe = { parent, index -> check(parent == reply.id && index == 0); updates },
            stop = { parent, selected ->
                stopped += parent to selected
                updates.value = reply.subagentTask(0, activity.copy(phase = RunPhase.STOPPING))
                true
            },
            preview = { error("no automatic preview") },
        )
        mount(Conversation.ofId(Uuid.random(), messages = listOf(node)), node.id, controls)
        val stop = label(R.string.chat_subagent_stop)
        compose.runOnIdle { assertTrue(stopped.isEmpty()) }
        compose.onNodeWithContentDescription(stop).performClick()
        compose.onNodeWithContentDescription(stop).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.chat_subagent_stopping), substring = true).assertExists()
        compose.runOnIdle { assertEquals(listOf(reply.id to run), stopped) }
    }

    @Test
    fun delegatedReceiptOpensDetailsAndReadsSourceOnlyOnUserAction() {
        val run = Uuid.random()
        val parent = Uuid.random()
        val result = SubagentResult(
            run, parent, "explore", "child", "completed", "Found entry", null,
            listOf(Evidence("/workspace/src/File.kt", 7)), 2, 1, null, 2300,
        )
        val call = delegate(run).copy(output = listOf(UIMessagePart.Text(Json.encodeToString(result))))
        val node = MessageNode.of(UIMessage.assistant("").copy(id = parent, parts = listOf(call)))
        val reads = mutableListOf<SourceSelection>()
        val controls = SubagentControls(
            observe = { _, _ -> flowOf(null) }, stop = { _, _ -> error("no stop in history") },
            preview = { reads += it; listOf(SourceLine(7, "sample content", true)) },
        )
        mount(Conversation.ofId(Uuid.random(), messages = listOf(node)), node.id, controls)
        compose.onNodeWithText("Found entry").assertExists()
        compose.onNodeWithText(label(R.string.chat_subagent_completed), substring = true).performClick()
        compose.onNodeWithText("/workspace/src/File.kt:7").assertExists()
        compose.runOnIdle { assertTrue(reads.isEmpty()) }
        compose.onNodeWithText(label(R.string.chat_subagent_preview)).performScrollTo().performClick()
        compose.onNodeWithText("sample content", substring = true).assertExists()
        compose.runOnIdle { assertEquals(listOf(SourceSelection(parent, 0, run, 0)), reads) }
    }

    // 8 tables x (header + 5 rows) x 4 columns = 192 cells. The role is never rewritten.
    private fun fixture(): String {
        val body = List(8) { i ->
            val rows = List(5) { j -> "| $i | $j | 42 | ok |" }.joinToString("\n")
            "${"timeline $i ".repeat(124)}\n\n| id | row | n | tag |\n|---|---|---|---|\n$rows"
        }.joinToString("\n\n") + "\n\n```kt\nval x = 1\n```\n\nend"
        return body.padEnd(12601, 'z').also { check(it.length == 12601) }
    }

    @Test
    fun assistantTablesHaveDistinctMeasuredLazyKeysAndLogicalSelection() {
        val body = fixture()
        val user = MessageNode.of(UIMessage.user(body))
        val answer = MessageNode.of(UIMessage.assistant(body))
        val tail = MessageNode.of(UIMessage.user("tail"))
        mount(Conversation.ofId(Uuid.random(), messages = listOf(user, answer, tail)), answer.id)
        compose.runOnIdle {
            // One USER + 20 assistant items + one tail + bottom sentinel.
            assertEquals(23, list.layoutInfo.totalItemsCount)
            val height = list.layoutInfo.viewportSize.height
            with(TimelineCacheWindow) {
                val density = Density(1f)
                assertTrue(density.calculateAheadWindow(height) > 0)
                assertTrue(density.calculateBehindWindow(height) > 0)
            }
            assertEquals(1, list.firstVisibleItemIndex)
            selection.startAll()
        }
        compose.waitUntil(5000) { selection.selectedItems.size == 3 }
        compose.runOnIdle { assertEquals(listOf(user.id, answer.id, tail.id), selection.selectedItems.toList()) }
        val seen = mutableSetOf<Any>()
        for (i in 0..7) {
            val index = 3 + 2 * i
            compose.runOnIdle { list.requestScrollToItem(index) }
            compose.waitForIdle()
            compose.runOnIdle {
                val info = list.layoutInfo.visibleItemsInfo
                val item = info.single { it.index == index }
                assertEquals(TimelineContentType.TABLE, item.contentType)
                assertTrue(item.size > 0)
                assertTrue(info.count { it.contentType == TimelineContentType.TABLE } < 8)
                seen.add(item.key)
            }
        }
        assertEquals(8, seen.size)
        compose.runOnIdle { list.requestScrollToItem(8) }
        compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex))
            .performTouchInput { click(center) }
        compose.runOnIdle {
            assertEquals(listOf(user.id, tail.id), selection.selectedItems.toList())
            list.requestScrollToItem(0)
        }
        compose.waitForIdle()
        compose.runOnIdle {
            assertEquals(0, list.firstVisibleItemIndex)
            assertEquals(TimelineContentType.MARKDOWN, list.layoutInfo.visibleItemsInfo.first().contentType)
        }
    }

    @Test
    fun shortReverseScrollRetainsTheMeasuredTableToolbar() {
        // Smaller than one behind-window. A jump via requestScrollToItem would reset prefetch.
        val text = "before\n\n| a | b |\n|---|---|\n| 1 | 2 |\n\n" + "long tail ".repeat(220)
        val node = MessageNode.of(UIMessage.assistant(text))
        mount(Conversation.ofId(Uuid.random(), messages = listOf(node)), node.id)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        fun toolbarId() = compose.onNodeWithContentDescription(context.getString(R.string.download))
            .fetchSemanticsNode().id
        val original = toolbarId()
        val initial = compose.runOnIdle { list.layoutInfo }
        val table = initial.visibleItemsInfo.single { it.contentType == TimelineContentType.TABLE }
        val originalOffset = table.offset
        val spacing = initial.mainAxisItemSpacing
        val viewport = initial.viewportEndOffset - initial.viewportStartOffset
        // The lazy layout includes trailing spacing in the visibility calculation. Travel a
        // short distance past that boundary, not a fixed number of physical pixels.
        val overshoot = viewport / 10
        val distance = (originalOffset + table.size + spacing - initial.viewportStartOffset + overshoot).toFloat()
        assertTrue(table.size + spacing + overshoot < viewport * 0.75f)
        fun move(delta: Float): Float {
            var consumed = 0f
            repeat(8) {
                val step = compose.runOnIdle { list.dispatchRawDelta(delta / 8f) }
                assertTrue("step=$step requested=${delta / 8f}", step * delta > 0f)
                consumed += step
                compose.waitForIdle()
            }
            assertEquals(delta, consumed, 1f)
            return consumed
        }
        val consumed = move(distance)
        compose.runOnIdle {
            val layout = list.layoutInfo
            val visible = layout.visibleItemsInfo
            val details = "consumed=$consumed spacing=$spacing start=${layout.viewportStartOffset} " +
                visible.joinToString { "${it.index}:${it.offset}+${it.size}" }
            assertTrue(details, visible.none { it.contentType == TimelineContentType.TABLE })
            val tail = visible.single { it.index == table.index + 1 }
            val gap = layout.viewportStartOffset - tail.offset
            assertTrue(details, gap in 1..(viewport / 2))
        }
        move(-consumed)
        compose.runOnIdle {
            val returned = list.layoutInfo.visibleItemsInfo.single { it.key == table.key }
            assertEquals(originalOffset, returned.offset)
        }
        assertEquals("reverse scroll recreated the toolbar", original, toolbarId())
    }

    @Test
    fun branchButtonWaitsForTheNewFirstItemInsteadOfKeepingTheOldFooterPosition() {
        val long = UIMessage.assistant(fixture())
        val short = UIMessage.assistant("selected")
        val node = MessageNode(messages = listOf(long, short))
        val next = MessageNode.of(UIMessage.assistant(fixture()))
        mount(Conversation.ofId(Uuid.random(), messages = listOf(node, next)), node.id)
        compose.runOnIdle { list.requestScrollToItem(19) }
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        compose.onNodeWithContentDescription(context.getString(R.string.chat_message_next_branch)).performClick()
        compose.waitUntil(15000) { list.layoutInfo.totalItemsCount == 22 && list.firstVisibleItemIndex == 0 }
        compose.runOnIdle {
            assertEquals("${node.id}/${short.id}/markdown:0:0", list.layoutInfo.visibleItemsInfo.first().key)
        }
    }

    @Test
    fun pendingEditorRecoversAfterLeavingTheCacheWindow() {
        val input = """{"questions":[{"id":"q","question":"draft?"}]}"""
        val question = UIMessagePart.Tool("", "ask_user", input, approvalState = ToolApprovalState.Pending)
        val reply = UIMessage.assistant("").copy(parts = listOf(question, UIMessagePart.Text(fixture())))
        val node = MessageNode.of(reply)
        mount(Conversation.ofId(Uuid.random(), messages = listOf(node)), node.id)
        compose.onNode(hasSetTextAction()).performTextInput("unfinished")
        compose.runOnIdle { list.requestScrollToItem(15) }
        compose.waitForIdle()
        compose.runOnIdle { assertTrue(list.firstVisibleItemIndex >= 12) }
        compose.runOnIdle { list.requestScrollToItem(1) }
        compose.waitForIdle()
        compose.onNode(hasSetTextAction()).assertTextContains("unfinished")
    }

    @Test
    fun cumulativeTranslationNeverEvictsHistory() {
        val cache = MarkdownDocumentCache(32)
        val original = cache.get("history")
        val content = mutableStateOf("t")
        compose.setContent {
            Host {
                CompositionLocalProvider(LocalMarkdownDocumentCache provides cache) {
                    CollapsibleTranslationText(remember { ChatUiInteractionState.Message() }, content.value) {}
                }
            }
        }
        repeat(20) { compose.runOnIdle { content.value += "a" } }
        compose.runOnIdle {
            assertEquals(1, cache.size)
            assertEquals(7, cache.retainedCharacterWeight)
            assertSame(original, cache.get("history"))
        }
    }

    @Test
    fun assistantBubbleSlicesTouchWithoutExternalGapsWhenParagraphSplitIsOff() {
        val bubbleSettings = settings.copy(
            displaySetting = settings.displaySetting.copy(
                showAssistantBubble = true,
                splitAssistantBubbleByParagraph = false,
            ),
        )
        val node = MessageNode.of(UIMessage.assistant("intro\n\n```kt\nval n = 1\n```\n\noutro"))
        val conversation = Conversation.ofId(Uuid.random(), messages = listOf(node))
        compose.setContent {
            CompositionLocalProvider(
                LocalSettings provides bubbleSettings,
                LocalNavController provides remember { Navigator(mutableListOf()) },
                LocalToaster provides rememberToasterState(),
                LocalTTSState provides rememberCustomTtsState(),
            ) {
                RikkahubTheme {
                    Box(Modifier.size(340.dp, 400.dp)) {
                        list = rememberLazyListState()
                        ChatList(
                            innerPadding = PaddingValues(0.dp),
                            display = ConversationDisplay(conversation, null),
                            initialized = true,
                            state = list,
                            previewListState = rememberLazyListState(),
                            selectionState = selection,
                            scrollAnchor = remember { ChatScrollAnchorState() },
                            loading = false,
                            previewMode = false,
                            onPreviewModeChange = {},
                            settings = bubbleSettings,
                            hazeState = rememberHazeState(),
                        )
                    }
                }
            }
        }
        compose.waitUntil(30_000) { ::list.isInitialized && list.layoutInfo.totalItemsCount > 3 }
        compose.waitForIdle()
        compose.runOnIdle {
            val slices = list.layoutInfo.visibleItemsInfo.filter {
                it.contentType == TimelineContentType.MARKDOWN || it.contentType == TimelineContentType.CODE
            }
            assertEquals(3, slices.size)
            assertEquals(slices[0].offset + slices[0].size, slices[1].offset)
            assertEquals(slices[1].offset + slices[1].size, slices[2].offset)
        }
    }
}
