package me.rerere.ai.provider.providers

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.ClaudePromptCacheTtl
import me.rerere.ai.provider.GoogleVisualBookMode
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.VisualBookMinChars
import me.rerere.ai.provider.providers.claude.ClaudeProvider
import me.rerere.ai.provider.providers.google.GoogleProvider
import me.rerere.ai.provider.providers.openai.ChatCompletionsAPI
import me.rerere.ai.provider.providers.openai.ReasoningReplayFormat
import me.rerere.ai.provider.providers.openai.ResponseAPI
import me.rerere.ai.ui.GoogleFileDataMetadata
import me.rerere.ai.ui.GoogleVisualTextPdfMetadata
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.VisualBookImageMetadata
import me.rerere.ai.ui.toMetadata
import me.rerere.ai.util.KeyRoulette
import me.rerere.ai.util.json
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class VisualBookProviderEncodingTest {

    @Test
    fun `Google effectiveVisualBookMode preserves legacy compressLongTextAsVisualPdf boolean`() {
        val legacyJson = """{"type":"google","compressLongTextAsVisualPdf":true}"""
        val decoded = json.decodeFromString<ProviderSetting>(legacyJson) as ProviderSetting.Google
        assertEquals(GoogleVisualBookMode.VECTOR_PDF, decoded.effectiveVisualBookMode)

        val explicitBitmap = decoded.copy(visualBookMode = GoogleVisualBookMode.BITMAP_PDF)
        assertEquals(GoogleVisualBookMode.BITMAP_PDF, explicitBitmap.effectiveVisualBookMode)

        val explicitOff = decoded.copy(visualBookMode = GoogleVisualBookMode.OFF, compressLongTextAsVisualPdf = false)
        assertEquals(GoogleVisualBookMode.OFF, explicitOff.effectiveVisualBookMode)
        assertEquals(VisualBookMinChars.CHARS_200K, decoded.visualBookMinChars)

        val oai50kJson = """{"type":"openai","visualBookMode":"bitmap_pdf","visualBookMinChars":"50k"}"""
        val decodedOai = json.decodeFromString<ProviderSetting>(oai50kJson) as ProviderSetting.OpenAI
        assertEquals(VisualBookMinChars.CHARS_50K, decodedOai.visualBookMinChars)
        assertEquals(50_000, decodedOai.visualBookMinChars.minChars)
    }

    @Test
    fun `Google bitmap PDF omits Gemini 4 documentMetadata while preserving mediaResolution`() {
        val provider = GoogleProvider(OkHttpClient())
        val method = GoogleProvider::class.java.getDeclaredMethod(
            "googleMediaPart",
            GoogleFileDataMetadata::class.java,
            String::class.java,
            Boolean::class.javaPrimitiveType,
            GoogleVisualTextPdfMetadata::class.java,
            kotlin.jvm.functions.Function0::class.java,
        )
        method.isAccessible = true

        val part = method.invoke(
            provider,
            GoogleFileDataMetadata(inlineData = true, mimeType = "application/pdf"),
            "application/pdf",
            false,
            GoogleVisualTextPdfMetadata(
                pageImageOnly = false,
                visualBookPdf = true,
                mediaResolution = "MEDIA_RESOLUTION_LOW",
            ),
            { "JVBERi0xLjQK" },
        ) as JsonObject

        assertFalse(part.containsKey("documentMetadata"))
        assertEquals(
            "MEDIA_RESOLUTION_LOW",
            part["mediaResolution"]!!.jsonObject["level"]!!.jsonPrimitive.content,
        )
    }

    @Test
    fun `OpenAI ChatCompletions serializes visual book image detail, bitmap PDF file, and video_url while ignoring plain document`() {
        val api = ChatCompletionsAPI(OkHttpClient(), KeyRoulette.default())
        val method = ChatCompletionsAPI::class.java.getDeclaredMethod(
            "buildMessages",
            List::class.java,
            Boolean::class.javaPrimitiveType,
            ReasoningReplayFormat::class.java,
            List::class.java,
        )
        method.isAccessible = true

        val msg = UIMessage(
            role = MessageRole.USER,
            parts = listOf(
                UIMessagePart.Text("Read book"),
                UIMessagePart.Image(
                    url = "data:image/png;base64,iVBORw0KGgo=",
                    metadata = VisualBookImageMetadata(
                        visualBookPage = true,
                        openAiDetail = "high",
                    ).toMetadata(),
                ),
                UIMessagePart.Document(
                    url = "data:application/pdf;base64,JVBERi0xLjQK",
                    fileName = "book-part01.pdf",
                    mime = "application/pdf",
                    metadata = GoogleVisualTextPdfMetadata(visualBookPdf = true).toMetadata(),
                ),
                UIMessagePart.Document(
                    url = "data:text/plain;base64,YWJj",
                    fileName = "notes.txt",
                    mime = "text/plain",
                ),
                UIMessagePart.Video(
                    url = "data:video/mp4;base64,AAAAFGZ0eXA=",
                ),
            ),
        )

        val built = method.invoke(
            api,
            listOf(msg),
            true,
            ReasoningReplayFormat.REASONING_CONTENT,
            listOf(Modality.TEXT, Modality.IMAGE),
        ) as JsonArray

        val content = built.single().jsonObject["content"]!!.jsonArray
        assertEquals(4, content.size)
        assertEquals("text", content[0].jsonObject["type"]!!.jsonPrimitive.content)

        val imgObj = content[1].jsonObject
        assertEquals("image_url", imgObj["type"]!!.jsonPrimitive.content)
        assertEquals("high", imgObj["image_url"]!!.jsonObject["detail"]!!.jsonPrimitive.content)

        val fileObj = content[2].jsonObject
        assertEquals("file", fileObj["type"]!!.jsonPrimitive.content)
        assertEquals("book-part01.pdf", fileObj["file"]!!.jsonObject["filename"]!!.jsonPrimitive.content)
        assertEquals("data:application/pdf;base64,JVBERi0xLjQK", fileObj["file"]!!.jsonObject["file_data"]!!.jsonPrimitive.content)

        val vidObj = content[3].jsonObject
        assertEquals("video_url", vidObj["type"]!!.jsonPrimitive.content)
        assertEquals("data:video/mp4;base64,AAAAFGZ0eXA=", vidObj["video_url"]!!.jsonObject["url"]!!.jsonPrimitive.content)
    }

    @Test
    fun `OpenAI Responses API serializes original detail on input_image and input_file for visual book PDF`() {
        val api = ResponseAPI(OkHttpClient())
        val msg = UIMessage(
            role = MessageRole.USER,
            parts = listOf(
                UIMessagePart.Text("Read book"),
                UIMessagePart.Image(
                    url = "data:image/png;base64,iVBORw0KGgo=",
                    metadata = VisualBookImageMetadata(
                        visualBookPage = true,
                        openAiDetail = "original",
                    ).toMetadata(),
                ),
                UIMessagePart.Document(
                    url = "data:application/pdf;base64,JVBERi0xLjQK",
                    fileName = "book-part01.pdf",
                    mime = "application/pdf",
                    metadata = GoogleVisualTextPdfMetadata(visualBookPdf = true).toMetadata(),
                ),
                UIMessagePart.Document(
                    url = "data:text/plain;base64,YWJj",
                    fileName = "plain.txt",
                    mime = "text/plain",
                ),
            ),
        )

        val built = api.buildMessages(listOf(msg))
        val content = built.single().jsonObject["content"]!!.jsonArray
        assertEquals(3, content.size)
        assertEquals("input_text", content[0].jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals("input_image", content[1].jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals("original", content[1].jsonObject["detail"]!!.jsonPrimitive.content)
        assertEquals("input_file", content[2].jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals("book-part01.pdf", content[2].jsonObject["filename"]!!.jsonPrimitive.content)
    }

    @Test
    fun `ClaudeProvider serializes visual book PDF as document block and ignores regular extracted documents`() {
        val provider = ClaudeProvider(OkHttpClient())
        val method = ClaudeProvider::class.java.getDeclaredMethod(
            "buildMessages",
            List::class.java,
            Boolean::class.javaPrimitiveType,
            ClaudePromptCacheTtl::class.java,
        )
        method.isAccessible = true

        val msg = UIMessage(
            role = MessageRole.USER,
            parts = listOf(
                UIMessagePart.Text("Analyze novel"),
                UIMessagePart.Document(
                    url = "data:application/pdf;base64,JVBERi0xLjQK",
                    fileName = "book-part01.pdf",
                    mime = "application/pdf",
                    metadata = GoogleVisualTextPdfMetadata(visualBookPdf = true).toMetadata(),
                ),
                UIMessagePart.Document(
                    url = "data:text/plain;base64,YWJj",
                    fileName = "plain.txt",
                    mime = "text/plain",
                ),
            ),
        )

        val built = method.invoke(provider, listOf(msg), false, ClaudePromptCacheTtl.FIVE_MINUTES) as JsonArray
        val content = built.single().jsonObject["content"]!!.jsonArray
        assertEquals(2, content.size)
        assertEquals("text", content[0].jsonObject["type"]!!.jsonPrimitive.content)
        val docBlock = content[1].jsonObject
        assertEquals("document", docBlock["type"]!!.jsonPrimitive.content)
        val src = docBlock["source"]!!.jsonObject
        assertEquals("base64", src["type"]!!.jsonPrimitive.content)
        assertEquals("application/pdf", src["media_type"]!!.jsonPrimitive.content)
        assertEquals("JVBERi0xLjQK", src["data"]!!.jsonPrimitive.content)
        assertNull(docBlock["filename"])
    }
}
