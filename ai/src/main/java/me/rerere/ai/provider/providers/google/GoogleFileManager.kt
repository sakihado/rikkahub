package me.rerere.ai.provider.providers.google

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.provider.GenerationBinding
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.effectiveHeaders
import me.rerere.ai.ui.GoogleFileDataMetadata
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.toMetadata
import me.rerere.ai.util.KeyRoulette
import me.rerere.ai.util.configureReferHeaders
import me.rerere.ai.util.json
import me.rerere.ai.util.logRequestBody
import me.rerere.ai.util.mediaRevision
import me.rerere.ai.util.mergeCustomHeaders
import me.rerere.ai.util.requestBodyLimitBytes
import me.rerere.common.http.await
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSink
import okio.source
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.net.URI
import java.security.MessageDigest
import java.time.Instant
import java.util.concurrent.TimeUnit

private const val TAG = "GoogleFileManager"

internal suspend fun checkGoogleBinding() {
    currentCoroutineContext()[GenerationBinding]?.check?.invoke()
}

// Only upload failures may fall back to inline. Preserve the caller's actual binding error.
private class UploadBindingFailure(val failure: Exception) : RuntimeException(failure)

// Gemini 要求单次请求体 ≤ 20MB，Base64 会膨胀约 33%，这里留出余量
private const val MAX_INLINE_BYTES = 15L * 1024 * 1024

/**
 * Gemini Files API (`POST /upload/v1beta/files`) 上传与生命周期管理。
 *
 * 将本地的视频、音频及原生支持的文档（如 PDF）通过 Resumable 协议流式上传至 Google File API，
 * 避免大文件 Base64 引发 OOM 或超过 20MB inlineData 限制，并支持多轮对话复用 `file_uri`。
 */
internal class GoogleFileManager(
    private val client: OkHttpClient,
    private val keyRoulette: KeyRoulette,
) {
    data class UploadedFile(
        val name: String,
        val uri: String,
        val mimeType: String,
        val uploadedAtMs: Long,
        val expiresAtMs: Long?,
    )

    // File API 的文件有效期为 48 小时，这里缓存 47 小时以安全复用
    private val cacheTtlMs = 47L * 60 * 60 * 1000
    private fun UploadedFile.valid(now: Long) = now - uploadedAtMs in 0 until cacheTtlMs &&
        (expiresAtMs == null || expiresAtMs - now > 60_000)

    private val cache = ConcurrentHashMap<String, UploadedFile>()
    private val mutexes = ConcurrentHashMap<String, Mutex>()

    private val uploadClient by lazy {
        client.newBuilder()
            .writeTimeout(15, TimeUnit.MINUTES)
            .readTimeout(5, TimeUnit.MINUTES)
            .callTimeout(20, TimeUnit.MINUTES)
            .build()
    }

    companion object {
        fun guessMediaMimeType(file: File, fallback: String): String {
            return when (file.extension.lowercase()) {
                "mp4", "m4v" -> "video/mp4"
                "mov" -> "video/quicktime"
                "webm" -> "video/webm"
                "mkv" -> "video/x-matroska"
                "avi" -> "video/x-msvideo"
                "flv" -> "video/x-flv"
                "mpg", "mpeg" -> "video/mpeg"
                "3gp" -> "video/3gpp"
                "wmv" -> "video/x-ms-wmv"
                "mp3" -> "audio/mp3"
                "wav" -> "audio/wav"
                "aac" -> "audio/aac"
                "ogg", "oga" -> "audio/ogg"
                "flac" -> "audio/flac"
                "m4a" -> "audio/mp4"
                "opus" -> "audio/opus"
                "pdf" -> "application/pdf"
                else -> fallback
            }
        }

        private fun mergeMetadata(existing: JsonObject?, extra: JsonObject): JsonObject {
            return if (existing == null) extra else JsonObject(existing + extra)
        }
    }

    /** Bind once for upload, processing and generation. A configured pool may span
     * several projects, even under one URL. Never project against this single-key copy. */
    fun forDispatch(provider: ProviderSetting.Google): ProviderSetting.Google = if (provider.vertexAI) provider else
        provider.copy(apiKey = keyRoulette.next(provider.apiKey, provider.id.toString()))

    /** Both Google APIs resolve files before encoding. Check the exact body we will post, not
     * individual files: a failed upload can turn several cheap references into inline data. */
    suspend fun prepareRequestBody(
        provider: ProviderSetting.Google,
        messages: List<UIMessage>,
        params: TextGenerationParams,
        streamLogTag: String? = null,
        buildBody: (List<UIMessage>) -> JsonObject,
    ): RequestBody {
        val resolved = resolveFileParts(provider, params.customHeaders, messages)
        val encoded = json.encodeToString(buildBody(resolved))
        val body = encoded.toRequestBody("application/json".toMediaType())
        val limit = params.model.requestBodyLimitBytes
        val bytes = body.contentLength()
        require(bytes <= limit) {
            "Request body ($bytes bytes) exceeds the request budget ($limit bytes) after file resolution. " +
                "Reduce attachments or tool outputs."
        }
        if (streamLogTag != null) logRequestBody(streamLogTag, "streamText") { encoded }
        return body
    }

    /**
     * 在构建 Gemini 请求前，将消息中的本地 Video / Audio / Document(PDF) 预上传到 Gemini File API，
     * 并将返回的 `fileUri` 和 `mimeType` 附加到部件的 metadata 中。
     */
    private suspend fun resolveFileParts(
        providerSetting: ProviderSetting.Google,
        customHeaders: List<CustomHeader>,
        messages: List<UIMessage>,
    ): List<UIMessage> {
        if (providerSetting.vertexAI) return messages
        // 两个开关都关：保持旧行为，不做任何预处理
        if (!providerSetting.useNativeFileUpload && !providerSetting.useInlineFileUpload) return messages
        return messages.map { message ->
            if (message.parts.none { it is UIMessagePart.Video || it is UIMessagePart.Audio || it is UIMessagePart.Document }) message
            else message.copy(parts = message.parts.map { resolvePart(providerSetting, customHeaders, it) })
        }
    }

    private suspend fun resolvePart(
        providerSetting: ProviderSetting.Google,
        customHeaders: List<CustomHeader>,
        part: UIMessagePart,
    ): UIMessagePart {
        return when (part) {
            is UIMessagePart.Video -> {
                val fileMeta = resolveFileMetadata(providerSetting, customHeaders, part.url, "video/mp4", null)
                part.copy(metadata = mergeMetadata(part.metadata, fileMeta))
            }

            is UIMessagePart.Audio -> {
                val fileMeta = resolveFileMetadata(providerSetting, customHeaders, part.url, "audio/mp3", null)
                part.copy(metadata = mergeMetadata(part.metadata, fileMeta))
            }

            is UIMessagePart.Document -> {
                val isPdf = part.mime.equals("application/pdf", ignoreCase = true) ||
                    part.fileName.endsWith(".pdf", ignoreCase = true)
                if (!isPdf) return part
                val fileMeta = resolveFileMetadata(
                    providerSetting, customHeaders, part.url, "application/pdf", part.fileName
                )
                part.copy(metadata = mergeMetadata(part.metadata, fileMeta))
            }

            else -> part
        }
    }

    /**
     * 按提供商配置决定单个附件的传输方式，返回需要合并进 part.metadata 的内容。
     *
     * - 原生上传成功 → [GoogleFileDataMetadata.fileUri]（fileData 引用）
     * - 走 inline → [GoogleFileDataMetadata.inlineData]（Base64 直接塞进请求）
     */
    private suspend fun resolveFileMetadata(
        providerSetting: ProviderSetting.Google,
        customHeaders: List<CustomHeader>,
        url: String,
        mimeType: String,
        displayName: String?,
    ): JsonObject {
        if (url.startsWith("data:")) return GoogleFileDataMetadata(
            inlineData = true, mimeType = url.substringAfter("data:").substringBefore(';').ifBlank { mimeType },
        ).toMetadata()
        require(url.startsWith("file:")) { "Missing local attachment; restore or reattach the original before sending." }

        if (providerSetting.useNativeFileUpload) {
            try {
                val uploaded = getOrUploadFile(
                    providerSetting = providerSetting,
                    customHeaders = customHeaders,
                    localUrl = url,
                    mimeType = mimeType,
                    displayName = displayName,
                )
                return GoogleFileDataMetadata(
                    fileUri = uploaded.uri,
                    mimeType = uploaded.mimeType,
                ).toMetadata()
            } catch (e: UploadBindingFailure) {
                throw e.failure
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 原生开关也需要 inline 兜底（第三方反代往往没有 /upload 接口）
                if (!providerSetting.useInlineFileUpload) throw e
                checkGoogleBinding()
                try {
                    Log.w(TAG, "Native upload failed, falling back to inlineData")
                } catch (_: RuntimeException) {
                    // Android logging is best-effort; a missing logger must not disable inline fallback.
                }
            }
        }

        val resolvedMime = prepareInline(url, mimeType)
        return GoogleFileDataMetadata(inlineData = true, mimeType = resolvedMime).toMetadata()
    }

    /** 校验 inline 体积上限（Gemini 要求整个请求 ≤ 20MB，Base64 还要膨胀 33%），并返回真实 MIME */
    private fun prepareInline(url: String, mimeType: String): String {
        val file = File(URI(url))
        if (!file.exists() || !file.isFile) {
            throw IllegalArgumentException("File does not exist: $url")
        }
        if (file.length() > MAX_INLINE_BYTES) {
            throw IOException(
                "文件过大 (${file.length() / 1024 / 1024}MB)，inline 上传上限约 " +
                    "${MAX_INLINE_BYTES / 1024 / 1024}MB，请改用「原生文件上传」或压缩文件"
            )
        }
        return guessMediaMimeType(file, mimeType)
    }

    private suspend fun getOrUploadFile(
        providerSetting: ProviderSetting.Google,
        customHeaders: List<CustomHeader>,
        localUrl: String,
        mimeType: String,
        displayName: String? = null,
    ): UploadedFile = withContext(Dispatchers.IO) {
        val file = File(URI(localUrl))
        if (!file.exists() || !file.isFile) {
            throw IllegalArgumentException("File does not exist: $localUrl")
        }

        val resolvedMime = guessMediaMimeType(file, mimeType)

        val owner = listOf(providerSetting.id.toString(), providerSetting.baseUrl, providerSetting.apiKey,
            json.encodeToString(providerSetting.effectiveHeaders(customHeaders)))
        val scope = MessageDigest.getInstance("SHA-256").digest(json.encodeToString(owner).toByteArray()).toHexString()
        val revision = file.mediaRevision() ?: return@withContext uploadFileInternal(
            providerSetting, customHeaders, file, resolvedMime, displayName ?: file.name,
        )
        val cacheKey = "$scope|$resolvedMime|${file.absolutePath}|$revision"
        val now = System.currentTimeMillis()
        cache[cacheKey]?.let { cached ->
            if (cached.valid(now)) {
                return@withContext cached
            } else {
                cache.remove(cacheKey, cached)
            }
        }

        val mutex = mutexes.getOrPut(cacheKey) { Mutex() }
        mutex.withLock {
            cache[cacheKey]?.let { cached ->
                if (cached.valid(System.currentTimeMillis())) {
                    return@withLock cached
                }
            }
            val uploaded = uploadFileInternal(
                providerSetting = providerSetting,
                customHeaders = customHeaders,
                file = file,
                mimeType = resolvedMime,
                displayName = displayName ?: file.name,
            )
            require(file.mediaRevision() == revision) { "Attachment changed during upload; retry with the original." }
            cache[cacheKey] = uploaded
            uploaded
        }
    }

    private suspend fun dispatchUpload(request: Request): Response {
        try {
            checkGoogleBinding()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw UploadBindingFailure(e)
        }
        return uploadClient.newCall(request).await()
    }

    private suspend fun uploadFileInternal(
        providerSetting: ProviderSetting.Google,
        customHeaders: List<CustomHeader>,
        file: File,
        mimeType: String,
        displayName: String,
    ): UploadedFile {
        val fileSize = file.length()
        val apiKey = providerSetting.apiKey
        val started = System.currentTimeMillis()

        // 解析 upload 端点：如 https://generativelanguage.googleapis.com/v1beta -> https://generativelanguage.googleapis.com/upload/v1beta/files
        val baseHttpUrl = providerSetting.baseUrl.trimEnd('/').toHttpUrl()
        val basePath = baseHttpUrl.encodedPath.trimEnd('/')
        val uploadPath = if (basePath.startsWith("/upload/")) {
            "$basePath/files"
        } else {
            "/upload$basePath/files"
        }
        val initUrl = baseHttpUrl.newBuilder()
            .encodedPath(uploadPath)
            .build()

        val metadataBody = buildJsonObject {
            put("file", buildJsonObject {
                put("display_name", displayName)
            })
        }

        val initRequest = Request.Builder()
            .url(initUrl)
            .headers(providerSetting.mergeCustomHeaders(customHeaders))
            .addHeader("x-goog-api-key", apiKey)
            .addHeader("X-Goog-Upload-Protocol", "resumable")
            .addHeader("X-Goog-Upload-Command", "start")
            .addHeader("X-Goog-Upload-Header-Content-Length", fileSize.toString())
            .addHeader("X-Goog-Upload-Header-Content-Type", mimeType)
            .post(json.encodeToString(metadataBody).toRequestBody("application/json".toMediaType()))
            .configureReferHeaders(providerSetting.baseUrl, providerSetting.effectiveClientCompat)
            .build()

        val uploadUrl = dispatchUpload(initRequest).use { response ->
            if (!response.isSuccessful) {
                val errBody = response.body?.string().orEmpty()
                throw IOException("Failed to initiate Gemini file upload (${response.code}): $errBody")
            }
            response.header("X-Goog-Upload-URL")
                ?: response.header("x-goog-upload-url")
                ?: throw IOException("Missing X-Goog-Upload-URL header in Gemini upload response")
        }

        val streamRequestBody = object : RequestBody() {
            override fun contentType(): MediaType? = mimeType.toMediaTypeOrNull()
            override fun contentLength(): Long = fileSize
            override fun writeTo(sink: BufferedSink) {
                file.inputStream().use { input ->
                    sink.writeAll(input.source())
                }
            }
        }

        val uploadRequest = Request.Builder()
            .url(uploadUrl)
            .headers(providerSetting.mergeCustomHeaders(customHeaders))
            .addHeader("Content-Length", fileSize.toString())
            .addHeader("X-Goog-Upload-Offset", "0")
            .addHeader("X-Goog-Upload-Command", "upload, finalize")
            .post(streamRequestBody)
            .configureReferHeaders(providerSetting.baseUrl, providerSetting.effectiveClientCompat)
            .build()

        var fileName: String
        var fileUri: String
        var state: String
        var expiry: Long? = null
        fun checkExpiry(file: JsonObject) {
            val raw = file["expirationTime"]?.jsonPrimitive?.contentOrNull ?: return
            expiry = Instant.parse(raw).toEpochMilli()
        }

        dispatchUpload(uploadRequest).use { response ->
            val bodyStr = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw IOException("Failed to upload file to Gemini (${response.code}): $bodyStr")
            }
            val rootObj = json.parseToJsonElement(bodyStr).jsonObject
            val fileObj = rootObj["file"]?.jsonObject ?: rootObj
            fileName = fileObj["name"]?.jsonPrimitive?.contentOrNull
                ?: throw IOException("Missing file.name in upload response: $bodyStr")
            fileUri = fileObj["uri"]?.jsonPrimitive?.contentOrNull
                ?: throw IOException("Missing file.uri in upload response: $bodyStr")
            checkExpiry(fileObj)
            state = fileObj["state"]?.jsonPrimitive?.contentOrNull ?: "ACTIVE"
        }


        // 视频等大文件上传后处于 PROCESSING 状态，需轮询至 ACTIVE 才能在对话中使用
        var pollAttempts = 0
        while (state == "PROCESSING" && pollAttempts < 180) {
            delay(2000)
            pollAttempts++
            val checkUrl = "${providerSetting.baseUrl.trimEnd('/')}/${fileName.trimStart('/')}".toHttpUrl()
            val checkRequest = Request.Builder()
                .url(checkUrl)
                .headers(providerSetting.mergeCustomHeaders(customHeaders))
                .addHeader("x-goog-api-key", apiKey)
                .get()
                .configureReferHeaders(providerSetting.baseUrl, providerSetting.effectiveClientCompat)
                .build()

            dispatchUpload(checkRequest).use { response ->
                val bodyStr = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    throw IOException("Failed to poll Gemini file status (${response.code}): $bodyStr")
                }
                val rootObj = json.parseToJsonElement(bodyStr).jsonObject
                val fileObj = rootObj["file"]?.jsonObject ?: rootObj
                checkExpiry(fileObj)
                state = fileObj["state"]?.jsonPrimitive?.contentOrNull ?: "FAILED"
                fileObj["uri"]?.jsonPrimitive?.contentOrNull?.let { fileUri = it }
                if (state == "FAILED") {
                    val errMsg = fileObj["error"]?.jsonObject?.get("message")?.jsonPrimitive?.contentOrNull
                        ?: "Google File API failed to process file $displayName"
                    throw IOException(errMsg)
                }
            }
        }

        if (state != "ACTIVE") {
            throw IOException("Timed out waiting for Gemini file $displayName to become ACTIVE (last state: $state)")
        }

        return UploadedFile(
            name = fileName,
            uri = fileUri,
            mimeType = mimeType,
            uploadedAtMs = started,
            expiresAtMs = expiry,
        ).also { require(it.valid(System.currentTimeMillis())) { "Uploaded file has expired; reattach the original." } }
    }
}
