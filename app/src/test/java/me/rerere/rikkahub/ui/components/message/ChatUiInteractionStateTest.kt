package me.rerere.rikkahub.ui.components.message

import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.model.MessageNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.Instant

class ChatUiInteractionStateTest {
    @Test
    fun `offscreen drafts and toggles survive branch selection without sharing call ids`() {
        val page = ChatUiInteractionState()
        val a = UIMessage.assistant("one")
        val b = UIMessage.assistant("two")
        val node = MessageNode(messages = listOf(a, b))
        val first = page.message(a.id)
        first.group(0).expanded = true
        first.notice(2).expanded = true
        val tool = first.tool("shared")
        tool.answers["q"] = "draft"
        tool.multiAnswers["m"] = setOf("a", "b")
        tool.showResult = true
        tool.expanded = true
        page.retain(listOf(node.copy(selectIndex = 1)))
        assertTrue(page.message(b.id).tool("shared").answers.isEmpty())
        assertFalse(page.message(b.id).group(0).expanded)
        assertFalse(first.group(1).expanded)
        assertFalse(first.tool("other").showResult)
        page.retain(listOf(node))
        val returned = page.message(a.id)
        assertSame(tool, returned.tool("shared"))
        assertEquals("draft", returned.tool("shared").answers["q"])
        assertEquals(setOf("a", "b"), returned.tool("shared").multiAnswers["m"])
        assertTrue(returned.group(0).expanded && returned.notice(2).expanded)
        assertTrue(returned.tool("shared").showResult && returned.tool("shared").expanded == true)
        page.retain(listOf(MessageNode.of(b)))
        assertNotSame(first, page.message(a.id))
        assertTrue(page.message(a.id).tool("shared").answers.isEmpty())
        assertTrue(ChatUiInteractionState().message(a.id).tool("shared").answers.isEmpty())
    }

    @Test
    fun `auto close applies at completion but never on remount of finished reasoning`() {
        val message = ChatUiInteractionState.Message()
        val created = Instant.fromEpochMilliseconds(42)
        val thought = message.reasoning(1, created)
        thought.update(loading = true, preview = true, autoClose = true)
        assertEquals(ReasoningCardState.Preview, thought.mode)
        thought.update(loading = false, preview = true, autoClose = true)
        assertEquals(ReasoningCardState.Collapsed, thought.mode)
        thought.mode = ReasoningCardState.Expanded
        message.reasoning(1, created).update(loading = false, preview = true, autoClose = true)
        assertEquals(ReasoningCardState.Expanded, thought.mode)
        assertNotSame(thought, message.reasoning(2, created))
    }

    @Test
    fun `prefetch and clipped controls do not report exposure and disposal cancels the wait`() = runBlocking {
        val row = mutableStateOf(false)
        val controls = mutableStateOf(false)
        val shown = mutableListOf<String>()
        val exposure = DebugCardExposure({ row.value }) { shown.add(it) }
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            exposure.reportWhenVisible("ask") { controls.value }
        }
        val discarded = launch(start = CoroutineStart.UNDISPATCHED) {
            exposure.reportWhenVisible("discarded") { controls.value }
        }
        discarded.cancelAndJoin()
        Snapshot.withMutableSnapshot { controls.value = true }
        yield()
        assertTrue(shown.isEmpty())
        Snapshot.withMutableSnapshot { controls.value = false; row.value = true }
        yield()
        assertTrue(shown.isEmpty())
        Snapshot.withMutableSnapshot { controls.value = true }
        withTimeout(2000) { job.join() }
        assertEquals(listOf("ask"), shown)
    }
}
