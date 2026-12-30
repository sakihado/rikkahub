package me.rerere.rikkahub

import kotlin.uuid.Uuid
import me.rerere.ai.ui.OriginalSite
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.context.routineIndexes
import org.junit.Assert.*
import org.junit.Test

class RoutineIndexTest {
    private val answer = Uuid.random()
    private val question = Uuid.random()
    private val read = UIMessagePart.Tool("same", "workspace_search", """{"query":"evidence"}""",
        listOf(UIMessagePart.Text("""{"results":[],"skipped":0,"truncated":false}""")))
    private fun response(n: Int, vararg calls: UIMessagePart.Tool) = UIMessage.assistant("").copy(
        stepCount = n, committedPartCount = calls.size, parts = calls.map { it.copy(stepIndex = n) },
        originalSite = OriginalSite(answer, question, Uuid.random(), replayGroup = question.toString(),
            successfulCalls = calls.indices.toSet(), receipts = calls.indices.associateWith { Uuid.random().toString() }),
    )

    @Test fun `a search group binds the ordered originals and is not an authorization or a path alias`() {
        val first = response(1, read)
        val second = response(2, read)
        val rows = listOf(first, second)
        val index = rows.routineIndexes { _, _ -> true }.single()
        assertEquals(2, index.count)
        assertEquals(rows.map { it.id }, index.slices.map { it.messageId })
        val marker = index.marker(first)
        assertTrue(marker.getTools().isEmpty() && marker.executionSegments.isEmpty())
        assertFalse("evidence" in index.text || "same" in index.text)
        assertTrue(rows.routineIndexes { id, _ -> id == second.id }.isEmpty())
        assertTrue(rows.reversed().routineIndexes { _, _ -> true }.isEmpty())
        val site = checkNotNull(second.originalSite)
        for (changed in listOf(second.copy(stepCount = 3), second.copy(originalSite = site.copy(candidateId = Uuid.random())),
                second.copy(originalSite = site.copy(replayGroup = "later-input")),
                second.copy(originalSite = site.copy(successfulCalls = emptySet())))) {
            assertTrue(listOf(first, changed).routineIndexes { _, _ -> true }.isEmpty())
        }
        val revision = second.copy(originalSite = site.copy(receipts = mapOf(0 to Uuid.random().toString())))
        assertNotEquals(index.ref, listOf(first, revision).routineIndexes { _, _ -> true }.single().ref)
    }

    @Test fun `an error or side effect cannot be hidden among ordinary parallel searches`() {
        val batch = listOf(response(1, read, read))
        assertTrue(batch.routineIndexes { _, i -> i == 1 }.isEmpty())
        for (other in listOf(read.copy(toolName = "workspace_edit_file"), read.copy(toolName = "mcp__search"),
                read.copy(output = listOf(UIMessagePart.Text("""{"results":[],"truncated":false,"error":"denied"}"""))),
                read.copy(output = listOf(UIMessagePart.Text("unknown"))), read.copy(outcomeUnknown = true))) {
            assertTrue(listOf(response(1, read, other)).routineIndexes { _, _ -> true }.isEmpty())
        }
    }
}
