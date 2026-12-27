package me.rerere.ai.provider.providers.google

import java.io.IOException
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.provider.GenerationBinding
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.GoogleFileDataMetadata
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.metadataAs
import me.rerere.ai.util.KeyRoulette
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GoogleUploadBindingTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun `each file dispatch and generation checks the original binding without downgrading revocation to inline`() = runTest {
        val pdf = temp.newFile("sample.pdf").apply { writeText("fixture") }
        val part = UIMessagePart.Document(pdf.toURI().toString(), pdf.name, "application/pdf")
        val messages = listOf(UIMessage.user("send").copy(parts = listOf(part)))
        val params = TextGenerationParams(Model("gemini"))
        val sequence = listOf("start", "upload, finalize", "model")
        for (interactions in listOf(false, true)) for (stream in listOf(false, true)) {
            for (allowed in 0..sequence.size) {
                val route = ProviderSetting.Google(baseUrl = "https://fixture.invalid/v1beta", apiKey = "test",
                    useInteractionsApi = interactions, useNativeFileUpload = true, useInlineFileUpload = true)
                val bound = route.copy()
                route.enabled = allowed > 0
                val sent = mutableListOf<String>()
                var denied = 0
                val binding = GenerationBinding {
                    if (!route.enabled) {
                        denied++
                        error("authorization changed")
                    }
                }
                val client = OkHttpClient.Builder().addInterceptor { chain ->
                    val request = chain.request()
                    sent += request.header("X-Goog-Upload-Command") ?: "model"
                    if (sent.size == allowed && allowed < sequence.size) route.enabled = false
                    val response = Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    when (sent.last()) {
                        "start" -> response.header("X-Goog-Upload-URL", "https://fixture.invalid/session")
                            .body("".toResponseBody()).build()
                        "upload, finalize" -> response.body(
                            """{"file":{"name":"files/pdf","uri":"https://fixture.invalid/files/pdf","state":"ACTIVE"}}""".toResponseBody(),
                        ).build()
                        else -> {
                            val body = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
                            check("fixture.invalid/files/pdf" in body)
                            check(request.url.encodedPath.endsWith("/interactions") == interactions)
                            throw IOException("captured")
                        }
                    }
                }.build()
                val provider = GoogleProvider(client)
                val failure = runCatching {
                    withContext(binding) {
                        if (stream) provider.streamText(bound, messages, params).collect()
                        else provider.generateText(bound, messages, params)
                    }
                }.exceptionOrNull()
                val authorized = allowed == sequence.size
                assertEquals("interactions=$interactions stream=$stream allowed=$allowed", sequence.take(allowed), sent)
                assertEquals(if (authorized) "captured" else "authorization changed", failure?.message)
                assertEquals(if (authorized) 0 else 1, denied)
            }
        }
        assertTrue(part.metadata.isNullOrEmpty())
    }

    @Test fun `a real upload failure still selects inline before the whole body limit is applied`() = runTest {
        val file = temp.newFile("local.pdf").apply { writeText("fixture") }
        val part = UIMessagePart.Document(file.toURI().toString(), file.name, "application/pdf")
        var starts = 0
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            check(chain.request().header("X-Goog-Upload-Command") == "start")
            starts++
            throw IOException("unsupported")
        }.build()
        val manager = GoogleFileManager(client, KeyRoulette.default())
        val route = ProviderSetting.Google(useNativeFileUpload = true, useInlineFileUpload = true)
        val params = TextGenerationParams(Model("gemini", requestSizeLimitMb = 1))
        val messages = listOf(UIMessage.user("").copy(parts = listOf(part, part)))
        // Stub only the Android base64 encoder. Both resolved parts must participate in the same budget.
        suspend fun encode(size: Int) = manager.prepareRequestBody(route, messages, params) { resolved ->
            buildJsonObject {
                resolved.single().parts.forEachIndexed { i, item ->
                    assertTrue(item.metadataAs<GoogleFileDataMetadata>()?.inlineData == true)
                    put("data$i", "a".repeat(size))
                }
            }
        }
        assertTrue(encode(100).contentLength() > 200)
        val error = runCatching { encode(600_000) }.exceptionOrNull()
        assertTrue(error is IllegalArgumentException && "request budget" in error.message.orEmpty())
        assertEquals(4, starts)
    }
}
