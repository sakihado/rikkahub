package me.rerere.rikkahub.data.ai.context

import java.nio.file.Files
import kotlin.uuid.Uuid
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.service.ContextJournal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ContextJournalTest {
    private fun link(id: Uuid) = ResearchLink(id, Uuid.random(), Uuid.random(), Uuid.random(), Uuid.random())

    @Test fun `slow writes never suspend a turn and cleared targets stay gone across old callbacks`() = runTest {
        val root = Files.createTempDirectory("context-delete").toFile()
        try {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val journal = ContextJournal(backgroundScope, dispatcher) { root }
            val a = link(Uuid.random())
            val b = link(Uuid.random())
            assertNull(journal.open(a))
            journal.setEnabled(true)
            val first = checkNotNull(journal.open(a))
            val second = checkNotNull(journal.open(b))
            withContext(dispatcher) {
                second.result(ResearchStage.READY)
                repeat(600) { first.result(ResearchStage.BLOCKED) }
                // The writer cannot run until the producer yields. Dropping is preferable to back pressure.
                assertTrue(root.listFiles()!!.isEmpty())
                assertTrue(journal.read(a.conversationId, null, null, 1) { true }.lossesThisProcess > 0)
                assertTrue(journal.clear(a.conversationId))
                first.result(ResearchStage.COMMITTED)
            }
            testScheduler.runCurrent()
            assertTrue(journal.read(a.conversationId, null, null, 1) { true }.rows.isEmpty())
            assertEquals(1, journal.read(b.conversationId, null, null, 1) { true }.rows.size)
            withContext(dispatcher) {
                second.result(ResearchStage.READY)
                assertTrue(journal.clear())
                second.result(ResearchStage.COMMITTED)
            }
            testScheduler.runCurrent()
            assertTrue(root.listFiles()!!.isEmpty())
            val fresh = checkNotNull(journal.open(b))
            fresh.result(ResearchStage.READY)
            journal.setEnabled(false)
            fresh.result(ResearchStage.BLOCKED)
            testScheduler.runCurrent()
            assertEquals(1, journal.read(b.conversationId, null, null, 5) { true }.rows.size)
            assertTrue(journal.clear(b.conversationId))
            assertTrue(root.listFiles()!!.isEmpty())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun `global rotation stable reverse cursors and incomplete files are target scoped`() = runTest {
        val root = Files.createTempDirectory("context-roll").toFile()
        try {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val journal = ContextJournal(backgroundScope, dispatcher, capacity = 6500, segmentSize = 1500) { root }
            val a = link(Uuid.random())
            val b = link(Uuid.random())
            journal.setEnabled(true)
            val other = checkNotNull(journal.open(b))
            val one = checkNotNull(journal.open(a))
            repeat(24) { other.result(ResearchStage.READY) }
            repeat(5) { index -> one.record { ResearchEvent.Review(index, 0, false) } }
            testScheduler.runCurrent()
            assertTrue(root.listFiles()!!.sumOf { it.length() } in 1..6500L)
            assertTrue(journal.read(b.conversationId, null, null, 2) { true }.lossesThisProcess > 0)
            val head = journal.read(a.conversationId, null, null, 2) { true }
            one.record { ResearchEvent.Review(5, 0, false) }
            testScheduler.runCurrent()
            val older = journal.read(a.conversationId, a.stepId, checkNotNull(head.next), 10) { true }
            assertEquals((4 downTo 0).toList(), (head.rows + older.rows).map { (it.event as ResearchEvent.Review).local })
            assertTrue(journal.read(a.conversationId, b.stepId, null, 10) { true }.rows.isEmpty())
            root.listFiles()!!.first { it.name.startsWith(a.conversationId.toString()) }.appendText("{\"time\":")
            val reopened = ContextJournal(backgroundScope, dispatcher) { root }
            assertFalse(reopened.enabled.value)
            val page = reopened.read(a.conversationId, null, null, 10) { true }
            assertTrue(page.incomplete)
            assertEquals(6, page.rows.size)
        } finally {
            root.deleteRecursively()
        }
    }
}
