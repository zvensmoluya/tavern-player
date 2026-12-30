package io.github.zvensmoluya.modelgateway

import kotlinx.serialization.json.JsonObject
import java.time.Duration

sealed class GatewayException(
    message: String,
    cause: Throwable? = null,
    open val diagnostic: String = message,
) : RuntimeException(message, cause) {
    /** Classify only failures reported by the service. A token limit by itself can also mean output or quota. */
    val isContextLimit: Boolean
        get() = when (this) {
            is HttpFailure -> status !in listOf(401, 402, 403, 429) && indicatesContextLimit(diagnostic)
            is Protocol -> indicatesContextLimit(diagnostic)
            else -> false
        }

    class Configuration(message: String) : GatewayException(message)

    class Security(message: String) : GatewayException(message)

    class Authentication(message: String) : GatewayException(message)

    class Network(cause: Throwable) : GatewayException(
        message = "Network request failed",
        cause = cause,
        diagnostic = cause::class.simpleName ?: "network error",
    )

    open class HttpFailure(
        open val status: Int,
        open val requestId: String?,
        open val retryAfter: Duration?,
        override val diagnostic: String,
    ) : GatewayException(
        message = "HTTP $status",
        diagnostic = diagnostic,
    )

    class RateLimited(
        status: Int,
        requestId: String?,
        retryAfter: Duration?,
        diagnostic: String,
    ) : HttpFailure(status, requestId, retryAfter, diagnostic)

    class AuthenticationFailure(
        status: Int,
        requestId: String?,
        retryAfter: Duration?,
        diagnostic: String,
    ) : HttpFailure(status, requestId, retryAfter, diagnostic)

    class Protocol(message: String, cause: Throwable? = null) : GatewayException(message, cause)

    class ResponseTooLarge(val limitBytes: Long) : GatewayException(
        message = "Response exceeded the $limitBytes byte safety limit",
    )

    companion object {
        fun isContextLimitReason(reason: String?): Boolean = reason != null && contextCode.matches(reason)
    }
}

private val contextCode = Regex(
    """\b(?:(?:model_|max_)?context_(?:length|window|limit)_exceeded|(?:prompt|input)_too_long|input_token_limit_exceeded)\b""",
    RegexOption.IGNORE_CASE,
)

private val contextMessage = Regex(
    """\b(?:prompt|input)(?: length)? (?:is )?too long\b""" +
        """|\bmaximum context length is [\d,]+ tokens\b|\bcontext (?:length|window|limit) exceeded\b""" +
        """|\bexceed(?:s|ed)? (?:the |this model's )?(?:maximum |model's )?context (?:window|length|limit)\b""" +
        // The HTTP diagnostic sanitizer may redact the word following "token".
        """|\binput token\b.{0,48}exceeds the maximum number of tokens allowed\b""" +
        """|上下文(?:长度|窗口)?(?:已)?(?:超过|超出|过长)|(?:超过|超出)(?:了)?(?:模型)?上下文(?:窗口|长度|限制|上限)""",
    RegexOption.IGNORE_CASE,
)

private fun indicatesContextLimit(value: String): Boolean =
    contextCode.containsMatchIn(value) || contextMessage.containsMatchIn(value)

/** Some compatible streams send only an error object or a context error code, without an event type. */
internal fun JsonObject.eventTypeOrError(): String? =
    if (obj("error") != null || GatewayException.isContextLimitReason(string("code"))) "error" else string("type")

/** Some streams provide a specific error code and only a generic message. Keep both on the failure path. */
internal fun JsonObject.providerErrorMessage(): String? {
    val error = obj("error") ?: this
    val message = error.string("message") ?: string("error")
    val code = listOfNotNull(error.string("code"), error.string("type"), error.string("status"))
        .firstOrNull(contextCode::matches)
    return when {
        code == null -> message ?: error.string("code")
        message.isNullOrBlank() -> code
        else -> "$code: $message"
    }
}
