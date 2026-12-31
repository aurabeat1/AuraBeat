package com.music.aurabeat.data.providers.core

import kotlinx.serialization.Serializable

/**
 * Structured error taxonomy shared by all providers, the streaming resolver,
 * and diagnostics. Safe for logging: secret redaction is applied automatically
 * when constructing messages.
 */
@Serializable
sealed class ProviderError {
    abstract val providerId: String
    abstract val message: String
    abstract val retryable: Boolean
    abstract val httpStatus: Int?

    @Serializable
    data class Unauthorized(
        override val providerId: String,
        override val message: String,
        override val httpStatus: Int? = 401,
    ) : ProviderError() {
        override val retryable: Boolean = false
    }

    @Serializable
    data class VerificationRequired(
        override val providerId: String,
        override val message: String,
        val verificationUrl: String = "",
        override val httpStatus: Int? = 428,
    ) : ProviderError() {
        override val retryable: Boolean = false
    }

    @Serializable
    data class Forbidden(
        override val providerId: String,
        override val message: String,
        override val httpStatus: Int? = 403,
    ) : ProviderError() {
        override val retryable: Boolean = false
    }

    @Serializable
    data class NotFound(
        override val providerId: String,
        override val message: String,
        override val httpStatus: Int? = 404,
    ) : ProviderError() {
        override val retryable: Boolean = false
    }

    @Serializable
    data class RateLimited(
        override val providerId: String,
        override val message: String,
        val retryAfterMs: Long? = null,
        override val httpStatus: Int? = 429,
    ) : ProviderError() {
        override val retryable: Boolean = true
    }

    @Serializable
    data class Timeout(
        override val providerId: String,
        override val message: String,
        override val httpStatus: Int? = null,
    ) : ProviderError() {
        override val retryable: Boolean = true
    }

    @Serializable
    data class Network(
        override val providerId: String,
        override val message: String,
        val kind: String = "network",
        override val httpStatus: Int? = null,
    ) : ProviderError() {
        override val retryable: Boolean = true
    }

    @Serializable
    data class Server(
        override val providerId: String,
        override val message: String,
        override val httpStatus: Int? = 500,
    ) : ProviderError() {
        override val retryable: Boolean = httpStatus == 502 || httpStatus == 503 || httpStatus == 504
    }

    @Serializable
    data class InvalidResponse(
        override val providerId: String,
        override val message: String,
        override val httpStatus: Int? = null,
    ) : ProviderError() {
        override val retryable: Boolean = false
    }

    @Serializable
    data class UnsupportedFormat(
        override val providerId: String,
        override val message: String,
        val format: String? = null,
        override val httpStatus: Int? = null,
    ) : ProviderError() {
        override val retryable: Boolean = false
    }

    @Serializable
    data class ExpiredStream(
        override val providerId: String,
        override val message: String,
        override val httpStatus: Int? = 410,
    ) : ProviderError() {
        override val retryable: Boolean = false
    }

    @Serializable
    data class DrmProtected(
        override val providerId: String,
        override val message: String,
        override val httpStatus: Int? = null,
    ) : ProviderError() {
        override val retryable: Boolean = false
    }

    @Serializable
    data class NotSupported(
        override val providerId: String,
        override val message: String,
        override val httpStatus: Int? = null,
    ) : ProviderError() {
        override val retryable: Boolean = false
    }

    @Serializable
    data class Misconfigured(
        override val providerId: String,
        override val message: String,
        override val httpStatus: Int? = null,
    ) : ProviderError() {
        override val retryable: Boolean = false
    }

    @Serializable
    data class IdentityMismatch(
        override val providerId: String,
        override val message: String,
        override val httpStatus: Int? = null,
    ) : ProviderError() {
        override val retryable: Boolean = false
    }

    @Serializable
    data class Cancelled(
        override val providerId: String,
        override val message: String = "Request cancelled",
        override val httpStatus: Int? = null,
    ) : ProviderError() {
        override val retryable: Boolean = false
    }

    companion object {
        fun fromHttpStatus(
            providerId: String,
            status: Int,
            detail: String = "",
            retryAfterMs: Long? = null,
        ): ProviderError {
            val safeDetail = SecretRedactor.redact(detail).ifBlank { "HTTP $status" }
            return when (status) {
                401 -> Unauthorized(providerId, safeDetail, status)
                403 -> Forbidden(providerId, safeDetail, status)
                404 -> NotFound(providerId, safeDetail, status)
                408 -> Timeout(providerId, safeDetail, status)
                410 -> ExpiredStream(providerId, safeDetail, status)
                428 -> VerificationRequired(providerId, safeDetail, httpStatus = status)
                429 -> RateLimited(providerId, safeDetail, retryAfterMs, status)
                500, 502, 503, 504 -> Server(providerId, safeDetail, status)
                else -> InvalidResponse(providerId, safeDetail, status)
            }
        }

        fun fromThrowable(providerId: String, throwable: Throwable): ProviderError {
            val msg = SecretRedactor.redact(throwable.message ?: throwable::class.simpleName ?: "Unknown error")
            val lower = msg.lowercase()
            return when {
                throwable is ProviderException -> throwable.error
                throwable is kotlinx.coroutines.CancellationException -> Cancelled(providerId, msg)
                "timeout" in lower || "timed out" in lower -> Timeout(providerId, msg)
                "unknownhost" in lower || "dns" in lower || "unable to resolve host" in lower ->
                    Network(providerId, msg, kind = "dns")
                "ssl" in lower || "tls" in lower || "certificate" in lower || "handshake" in lower ->
                    Network(providerId, msg, kind = "tls")
                "verification" in lower -> VerificationRequired(providerId, msg)
                else -> Network(providerId, msg)
            }
        }
    }
}

/** Exception wrapper carrying a structured [ProviderError]. */
class ProviderException(val error: ProviderError, cause: Throwable? = null) :
    Exception("[${error.providerId}] ${error.message}", cause)

/** Result wrapper used across the unified provider API. */
sealed class ProviderResult<out T> {
    data class Success<T>(val value: T) : ProviderResult<T>()
    data class Failure(val error: ProviderError) : ProviderResult<Nothing>()

    val isSuccess: Boolean get() = this is Success
    val isFailure: Boolean get() = this is Failure

    fun getOrNull(): T? = (this as? Success)?.value
    fun errorOrNull(): ProviderError? = (this as? Failure)?.error

    inline fun <R> map(transform: (T) -> R): ProviderResult<R> = when (this) {
        is Success -> Success(transform(value))
        is Failure -> this
    }

    inline fun <R> fold(onSuccess: (T) -> R, onFailure: (ProviderError) -> R): R = when (this) {
        is Success -> onSuccess(value)
        is Failure -> onFailure(error)
    }
}

/**
 * Redacts credentials, tokens, cookies, API keys, and signed query parameters
 * from logs, error messages, and diagnostic reports.
 */
object SecretRedactor {
    private val SENSITIVE_HEADER_KEYS = setOf(
        "authorization",
        "cookie",
        "set-cookie",
        "x-api-key",
        "x-emby-token",
        "x-zarz-signature",
        "x-zarz-session",
        "x-zarz-ticket",
        "media-user-token",
        "x-auth-token",
        "proxy-authorization",
    )

    private val QUERY_SECRET_REGEX = Regex(
        """([?&])(api_key|token|access_token|refresh_token|client_secret|client_id|track_authorization|sig|signature|grant|jwt|password|pw|secret|key|auth)=([^&#\s]+)""",
        RegexOption.IGNORE_CASE,
    )

    private val BEARER_REGEX = Regex(
        """(Bearer\s+)[A-Za-z0-9._\-~+/]+=*""",
        RegexOption.IGNORE_CASE,
    )

    private val TOKEN_HEADER_REGEX = Regex(
        """(Token=")[^"]+(")""",
        RegexOption.IGNORE_CASE,
    )

    fun redact(text: String): String {
        if (text.isEmpty()) return text
        return text
            .replace(QUERY_SECRET_REGEX) { "${it.groupValues[1]}${it.groupValues[2]}=[REDACTED]" }
            .replace(BEARER_REGEX) { "${it.groupValues[1]}[REDACTED]" }
            .replace(TOKEN_HEADER_REGEX) { "${it.groupValues[1]}[REDACTED]${it.groupValues[2]}" }
    }

    fun redactHeaders(headers: Map<String, String>): Map<String, String> =
        headers.mapValues { (key, value) ->
            if (key.lowercase() in SENSITIVE_HEADER_KEYS) "[REDACTED]" else redact(value)
        }

    fun sanitizeUrl(url: String): String = redact(url)
}
