package me.rerere.rikkahub.ui.components.ui

import me.rerere.ai.util.HttpException
import me.rerere.rikkahub.R
import me.rerere.rikkahub.service.failureFacts
import me.rerere.rikkahub.data.ai.context.ContextStateException
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException

class ChatErrorOriginTest {
    @Test
    fun `same input limit message can be local remote or unverified`() {
        val detail = "prompt is too long"
        for (code in listOf("INPUT_WINDOW_EXCEEDED", "REQUEST_BODY_TOO_LARGE")) {
            assertEquals(R.string.error_origin_blocked, ContextStateException(code, detail).failureFacts().origin.label())
        }
        assertEquals(R.string.error_origin_server, HttpException(detail).failureFacts().origin.label())
        assertEquals(R.string.error_origin_unknown, IllegalStateException(detail).failureFacts().origin.label())
    }

    @Test
    fun `a gateway error retains both status and the conflicting provider code`() {
        val facts = IllegalStateException("local wrapper", HttpException("prompt is too long", "input_too_long", 502)).failureFacts()
        assertEquals(502, facts.httpStatus)
        assertEquals("input_too_long", facts.serviceCode)
        assertEquals(R.string.error_origin_server, facts.origin.label())
    }

    @Test
    fun `preserves causes without treating every IO failure as network`() {
        val local = IllegalStateException("could not build request", OutOfMemoryError())
        assertEquals(R.string.error_origin_client, local.failureFacts().origin.label())
        assertEquals(R.string.error_origin_network, SocketTimeoutException().failureFacts().origin.label())
        assertEquals(R.string.error_origin_unknown, IOException("read failed").failureFacts().origin.label())
    }
}
