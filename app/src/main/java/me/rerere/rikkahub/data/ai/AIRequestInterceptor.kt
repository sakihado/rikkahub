package me.rerere.rikkahub.data.ai

import me.rerere.rikkahub.service.ChatDiagnostics
import me.rerere.rikkahub.service.extractRequestConversationId
import me.rerere.rikkahub.service.sanitizeOutboundHttpRequest
import okhttp3.Interceptor
import okhttp3.Response

class AIRequestInterceptor(
    private val diagnostics: ChatDiagnostics? = null,
) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val registry = diagnostics
        if (registry != null) {
            val conversationId = extractRequestConversationId(request)
            if (conversationId != null && registry.isTracked(conversationId)) {
                try {
                    registry.recordOutboundHttp(conversationId, sanitizeOutboundHttpRequest(request))
                } catch (_: Exception) {
                }
            }
        }
        return chain.proceed(request)
    }
}
