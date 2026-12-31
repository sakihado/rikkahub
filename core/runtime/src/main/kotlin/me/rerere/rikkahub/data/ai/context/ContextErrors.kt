package me.rerere.rikkahub.data.ai.context

interface DiagnosticErrorCode {
    val errorCode: String
}

class ContextStateException(
    override val errorCode: String,
    message: String,
) : IllegalStateException(message), DiagnosticErrorCode {
    val budgetExceeded get() = errorCode == "INPUT_WINDOW_EXCEEDED" || errorCode == "REQUEST_BODY_TOO_LARGE" || errorCode == "HANDOFF_OUTPUT_LIMIT"
}

class ContextArgumentException(
    override val errorCode: String,
    message: String,
) : IllegalArgumentException(message), DiagnosticErrorCode
