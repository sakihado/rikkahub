package me.rerere.rikkahub.ui.components.ui

import me.rerere.ai.util.HttpException
import me.rerere.rikkahub.R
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
            assertEquals(R.string.error_origin_blocked, ContextStateException(code, detail).chatErrorOrigin())
        }
        assertEquals(R.string.error_origin_server, HttpException(detail).chatErrorOrigin())
        assertEquals(R.string.error_origin_unknown, IllegalStateException(detail).chatErrorOrigin())
    }

    @Test
    fun `preserves causes without treating every IO failure as network`() {
        val local = IllegalStateException("could not build request", OutOfMemoryError())
        assertEquals(R.string.error_origin_client, local.chatErrorOrigin())
        assertEquals(R.string.error_origin_network, SocketTimeoutException().chatErrorOrigin())
        assertEquals(R.string.error_origin_unknown, IOException("read failed").chatErrorOrigin())
    }
}
