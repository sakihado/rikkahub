package me.rerere.rikkahub.service

import java.io.FileNotFoundException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException
import kotlin.uuid.Uuid
import me.rerere.ai.util.HttpException
import me.rerere.rikkahub.data.ai.context.ContextArgumentException
import me.rerere.rikkahub.data.ai.context.ContextStateException

enum class FailureOrigin { SERVER, NETWORK, BLOCKED, CLIENT, UNKNOWN }

/** Observed evidence only. An HTTP response says nothing about previous steps or replay safety. */
data class FailureFacts(
    val origin: FailureOrigin,
    val httpStatus: Int? = null,
    val serviceCode: String? = null,
    val localCode: String? = null,
)

internal fun Throwable.failureFacts(): FailureFacts {
    for (failure in generateSequence(this) { it.cause }.take(8)) {
        when (failure) {
            is HttpException -> return FailureFacts(FailureOrigin.SERVER, failure.rawHttpStatus, failure.code)
            is ContextStateException -> return FailureFacts(
                if (failure.budgetExceeded || failure.errorCode == "STALE_INPUT_MEDIA") FailureOrigin.BLOCKED
                else FailureOrigin.CLIENT, localCode = failure.errorCode,
            )
            is ContextArgumentException -> return FailureFacts(FailureOrigin.BLOCKED, localCode = failure.errorCode)
            is OutOfMemoryError, is FileNotFoundException -> return FailureFacts(FailureOrigin.CLIENT)
            is UnknownHostException, is SocketTimeoutException, is SocketException, is SSLException ->
                return FailureFacts(FailureOrigin.NETWORK)
        }
    }
    return FailureFacts(FailureOrigin.UNKNOWN)
}

/** An operation can fail before a model turn exists (for instance, the first durable write). */
sealed interface ExecutionFailure {
    data object Operation : ExecutionFailure
}

/** Attached only at terminal failure, never to an intermediate retry or a local warning.
 * A candidate id associates the card with a reply; it cannot authorize continuing it. */
data class TurnFailure internal constructor(
    val turnId: String,
    val stage: String,
    val candidate: Uuid?,
    val generationSaved: Boolean,
) : ExecutionFailure
