package me.rerere.ai.provider.providers.google

import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.test.runTest
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.GoogleFileDataMetadata
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.toMetadata
import me.rerere.ai.util.requestBodyLimitBytes
import okhttp3.OkHttpClient
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class GoogleRequestBudgetTest {
    @Test
    fun `post-resolution budget covers the entire inline body but keeps cheap native references`() = runTest {
        // Stop at the HTTP boundary: no real network or Android response logging.
        val captured = "request captured"
        val posted = mutableListOf<String>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            posted += Buffer().also { request.body!!.writeTo(it) }.readUtf8()
            throw IOException(captured)
        }.build()
        val provider = GoogleProvider(client)
        val params = TextGenerationParams(Model("gemini-4-pro", requestSizeLimitMb = 1))
        // Use the two outcomes of resolveFileMetadata without Android file IO. Each inline
        // part fits alone; together they exceed the 95% budget but not the nominal 1 MiB.
        val data = "A".repeat(510_000)
        val inline = UIMessagePart.Audio("data:audio/wav;base64,$data",
            metadata = GoogleFileDataMetadata(inlineData = true, mimeType = "audio/wav").toMetadata())
        val native = inline.copy(metadata = GoogleFileDataMetadata(fileUri = "https://example.com/files/1").toMetadata())
        fun messages(second: UIMessagePart.Audio) = listOf(UIMessage.user("").copy(parts = listOf(inline, second)))

        for (interactions in listOf(false, true)) {
            val route = ProviderSetting.Google(useInteractionsApi = interactions,
                useNativeFileUpload = true, useInlineFileUpload = true)
            for (stream in listOf(false, true)) {
                val error = runCatching {
                    if (stream) provider.streamText(route, messages(inline), params).collect()
                    else provider.generateText(route, messages(inline), params)
                }.exceptionOrNull()
                assertTrue(error is IllegalArgumentException &&
                    error.message.orEmpty().contains(params.model.requestBodyLimitBytes.toString()))
                assertTrue(posted.isEmpty())
            }
            val result = runCatching { provider.generateText(route, messages(native), params) }
            assertEquals(captured, result.exceptionOrNull()?.message)
            val body = posted.single()
            assertTrue(data in body && "https://example.com/files/1" in body)
            assertTrue(body.toByteArray().size < params.model.requestBodyLimitBytes)
            posted.clear()
        }
    }
}
