package me.rerere.ai.provider.providers.google

import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.test.runTest
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.GoogleFileDataMetadata
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.toMetadata
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.util.AndroidRequestFiles
import me.rerere.ai.util.measurementPayload
import me.rerere.ai.util.replayTarget
import me.rerere.ai.util.requestBodyLimitBytes
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException

class GoogleRequestBudgetTest {
    @Test
    fun `resolve from originals only and share live file handles within the actual resource owner`() = runTest {
        val posted = mutableListOf<String>()
        val uploaded = mutableListOf<Pair<String?, String?>>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val owner = request.header("x-goog-api-key") to request.header("tenant")
            val response = Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
            when (request.header("X-Goog-Upload-Command")) {
                "start" -> {
                    uploaded += owner
                    response.header("X-Goog-Upload-URL", "https://example.com/upload/session").body("".toResponseBody()).build()
                }
                "upload, finalize" -> {
                    val id = uploaded.size
                    response.body("""{"file":{"name":"files/$id","uri":"https://example.com/files/$id","state":"ACTIVE"}}""".toResponseBody()).build()
                }
                else -> {
                    val body = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
                    posted += body
                    val id = Regex("example.com/files/(\\d+)").find(body)!!.groupValues[1].toInt()
                    check(uploaded[id - 1] == owner)
                    throw IOException("captured")
                }
            }
        }.build()
        val provider = GoogleProvider(client)
        val file = File.createTempFile("test", ".pdf").apply { writeText("fixture") }
        try {
            val part = UIMessagePart.Document(file.toURI().toString(), "book.pdf", "application/pdf",
                GoogleFileDataMetadata(fileUri = "https://foreign.invalid/files/old").toMetadata())
            val messages = listOf(UIMessage.user("").copy(parts = listOf(part)))
            val route = ProviderSetting.Google(apiKey = "key-a", baseUrl = "https://example.com/v1beta")
            suspend fun send(setting: ProviderSetting.Google, tenant: String = "one") {
                val params = TextGenerationParams(Model("gemini"), customHeaders = listOf(CustomHeader("tenant", tenant)))
                val count = uploaded.size
                StepRequest(messages, params).measurementPayload(setting.replayTarget(params)).bodyBytes(AndroidRequestFiles, true)
                assertEquals(count, uploaded.size)
                val error = runCatching { provider.generateText(setting, messages, params) }.exceptionOrNull()
                assertEquals("captured", error?.message)
                assertTrue("foreign.invalid" !in posted.last())
            }
            send(route)
            send(route.copy(useInteractionsApi = true))
            send(route.copy(apiKey = "key-b"))
            send(route, "two")
            send(route)
            assertEquals(listOf("key-a" to "one", "key-b" to "one", "key-a" to "two"), uploaded)
            assertTrue("files/1" in posted.last())
            assertTrue("foreign.invalid" in part.metadata.toString())
            file.delete()
            assertTrue(runCatching { provider.generateText(route, messages, TextGenerationParams(Model("gemini"))) }
                .exceptionOrNull()?.message.orEmpty().contains("does not exist"))
            assertEquals(5, posted.size)
        } finally {
            file.delete()
        }
    }

    @Test
    fun `post-resolution budget covers all inline parts even with an unowned old handle`() = runTest {
        val client = OkHttpClient.Builder().addInterceptor { error("oversized request posted") }.build()
        val provider = GoogleProvider(client)
        val params = TextGenerationParams(Model("gemini-4-pro", requestSizeLimitMb = 1))
        val inline = UIMessagePart.Audio("data:audio/wav;base64,${"A".repeat(510_000)}")
        val old = inline.copy(metadata = GoogleFileDataMetadata(fileUri = "https://example.com/files/1").toMetadata())
        val messages = listOf(UIMessage.user("").copy(parts = listOf(inline, old)))
        for (interactions in listOf(false, true)) {
            val route = ProviderSetting.Google(useInteractionsApi = interactions, useInlineFileUpload = true)
            for (stream in listOf(false, true)) {
                val error = runCatching {
                    if (stream) provider.streamText(route, messages, params).collect()
                    else provider.generateText(route, messages, params)
                }.exceptionOrNull()
                assertTrue(error is IllegalArgumentException &&
                    error.message.orEmpty().contains(params.model.requestBodyLimitBytes.toString()))
            }
        }
    }
}
