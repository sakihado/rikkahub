package me.rerere.rikkahub.service

import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class ChatDiagnosticsTest {
    @Test
    fun `only explicitly authorized targets are listed and readable`() {
        val root = File(System.getProperty("java.io.tmpdir"), "chat-diagnostics-${Uuid.random()}")
        val scope = CoroutineScope(Dispatchers.Unconfined)
        try {
            val diagnostics = ChatDiagnostics(scope) { root }
            val observer = Uuid.random()
            val target = Uuid.random()
            val other = Uuid.random()
            val token = diagnostics.authorize(
                observer,
                target,
                DebugTargetSnapshot(target, shortId = "", title = "A", model = "fake"),
            )

            assertEquals("d1", token)
            diagnostics.updateSnapshot(DebugTargetSnapshot(target, "", title = "A", model = "fake", phase = "running"))
            diagnostics.record(target, "running", "first_chunk", count = 1)

            val sessions = diagnostics.sessionsJson(observer)
            assertTrue(sessions.contains("d1"))
            assertFalse(sessions.contains(target.toString()))
            assertTrue(diagnostics.conversationJson(observer, "d1", null).contains("running"))
            assertTrue(diagnostics.conversationJson(observer, "d2", null).contains("unknown_target"))
            assertTrue(diagnostics.conversationJson(observer, other.toString(), null).contains("unknown_target"))
        } finally {
            scope.cancel()
            root.deleteRecursively()
        }
    }

    @Test
    fun `trace is bounded and reports an evicted prefix`() {
        val root = File(System.getProperty("java.io.tmpdir"), "chat-diagnostics-${Uuid.random()}")
        val scope = CoroutineScope(Dispatchers.Unconfined)
        try {
            val diagnostics = ChatDiagnostics(scope) { root }
            val observer = Uuid.random()
            val target = Uuid.random()
            diagnostics.authorize(observer, target, DebugTargetSnapshot(target, ""))
            repeat(300) { index -> diagnostics.record(target, "phase", "event-$index") }

            val trace = diagnostics.traceJson(observer, "d1", afterSeq = 0, limit = 256)
            assertTrue(trace.contains("\"truncated\":true"))
            assertTrue(trace.contains("event-299"))
            assertFalse(trace.contains("event-0"))
        } finally {
            scope.cancel()
            root.deleteRecursively()
        }
    }

    @Test
    fun `proposal can only be consumed once`() {
        val scope = CoroutineScope(Dispatchers.Unconfined)
        val diagnostics = ChatDiagnostics(scope) { File("unused") }
        val observer = Uuid.random()
        val target = Uuid.random()
        diagnostics.authorize(observer, target, DebugTargetSnapshot(target, "", version = 7))
        val proposal = diagnostics.ensureProposal(observer, "tool-race", "d1", "PING", "test", false)

        assertNotNull(diagnostics.consumeProposal(observer, "tool-race", false))
        assertNull(diagnostics.consumeProposal(observer, "tool-race", false))
        assertEquals(DebugRequestStatus.CONSUMED, diagnostics.request(proposal.requestId)?.status)
        scope.cancel()
    }

    @Test
    fun `a proposal can be consumed only once and revocation invalidates it`() {
        val root = File(System.getProperty("java.io.tmpdir"), "chat-diagnostics-${Uuid.random()}")
        val scope = CoroutineScope(Dispatchers.Unconfined)
        try {
            val diagnostics = ChatDiagnostics(scope) { root }
            val observer = Uuid.random()
            val target = Uuid.random()
            diagnostics.authorize(
                observer,
                target,
                DebugTargetSnapshot(target, "", title = "A", model = "fake", version = 7),
            )
            val proposal = diagnostics.ensureProposal(observer, "tool-1", "d1", "PONG", "first chunk", false)

            assertNotNull(proposal.targetId)
            assertEquals("PONG", proposal.text)
            assertNotNull(diagnostics.consumeProposal(observer, "tool-1", false))
            assertNull(diagnostics.consumeProposal(observer, "tool-1", false))
            assertEquals(
                DebugRequestStatus.CONSUMED,
                diagnostics.request(proposal.requestId)?.status,
            )

            diagnostics.revoke(observer, target)
            assertTrue(diagnostics.sessionsJson(observer).contains("\"targets\":[]"))
        } finally {
            scope.cancel()
            root.deleteRecursively()
        }
    }
}
