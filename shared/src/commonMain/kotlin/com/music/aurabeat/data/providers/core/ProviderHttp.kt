package com.music.aurabeat.data.providers.core

import com.music.aurabeat.data.TrackLog
import com.music.aurabeat.platform.HttpRequest
import com.music.aurabeat.platform.HttpResponse
import com.music.aurabeat.platform.NetHttp
import com.music.aurabeat.platform.ioDispatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import kotlin.random.Random

/** Transport abstraction so unit tests can mock HTTP cleanly without touching the network. */
fun interface ProviderHttpTransport {
    suspend fun execute(request: HttpRequest): HttpResponse
}

/** Default transport delegating directly to AuraBeat's platform [NetHttp]. */
object NetHttpProviderTransport : ProviderHttpTransport {
    override suspend fun execute(request: HttpRequest): HttpResponse = withContext(ioDispatcher) {
        NetHttp.execute(request)
    }
}

/**
 * Hardened HTTP helper for provider adapters.
 *
 * - Bounded retries with exponential backoff + jitter for transient failures
 *   (429, 500/502/503/504, timeouts, temporary socket failures).
 * - Never retries permanent auth/authorization failures (401, 403, 404, 428).
 * - Parses `Retry-After` headers when present.
 * - Redacts secrets from all logged URLs and errors.
 * - Integrates with [ProviderRequestTracker] for cooperative cancellation.
 */
class ProviderHttpClient(
    private val transport: ProviderHttpTransport = NetHttpProviderTransport,
    private val requestTracker: ProviderRequestTracker = ProviderRequestTracker(),
    private val defaultTimeoutMs: Long = 15_000L,
    private val defaultMaxRetries: Int = 2,
    private val baseBackoffMs: Long = 250L,
) {
    suspend fun request(
        providerId: String,
        url: String,
        method: String = "GET",
        headers: Map<String, String> = emptyMap(),
        body: ByteArray? = null,
        contentType: String? = null,
        timeoutMs: Long = defaultTimeoutMs,
        maxRetries: Int = defaultMaxRetries,
        requestId: String? = null,
    ): ProviderResult<HttpResponse> {
        if (!isSafeHttpUrl(url)) {
            return ProviderResult.Failure(
                ProviderError.InvalidResponse(providerId, "Invalid or unsupported URL: ${SecretRedactor.sanitizeUrl(url)}"),
            )
        }

        val job = currentCoroutineContext().job
        requestTracker.track(requestId, job)

        val safeRetries = maxRetries.coerceIn(0, 4)
        var attempt = 0
        while (true) {
            try {
                val response = transport.execute(
                    HttpRequest(
                        url = url,
                        method = method,
                        headers = headers,
                        body = body,
                        contentType = contentType,
                        callTimeoutMs = timeoutMs,
                        connectTimeoutMs = timeoutMs.coerceAtMost(10_000L),
                    ),
                )
                if (response.isSuccessful) {
                    return ProviderResult.Success(response)
                }

                val retryAfterMs = parseRetryAfterMs(response)
                val error = ProviderError.fromHttpStatus(
                    providerId = providerId,
                    status = response.code,
                    detail = "HTTP ${response.code} for ${SecretRedactor.sanitizeUrl(url)}",
                    retryAfterMs = retryAfterMs,
                )

                val shouldRetry = error.retryable && attempt < safeRetries
                if (!shouldRetry) {
                    return ProviderResult.Failure(error)
                }

                val waitMs = computeBackoffMs(attempt, retryAfterMs)
                TrackLog.d(TAG, "[$providerId] retrying after HTTP ${response.code} in ${waitMs}ms (attempt ${attempt + 1}/$safeRetries)")
                delay(waitMs)
                attempt++
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                val error = ProviderError.fromThrowable(providerId, t)
                val shouldRetry = error.retryable && attempt < safeRetries
                if (!shouldRetry) {
                    return ProviderResult.Failure(error)
                }
                val waitMs = computeBackoffMs(attempt, null)
                TrackLog.d(TAG, "[$providerId] retrying after ${error.message} in ${waitMs}ms (attempt ${attempt + 1}/$safeRetries)")
                delay(waitMs)
                attempt++
            }
        }
    }

    suspend fun getText(
        providerId: String,
        url: String,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Long = defaultTimeoutMs,
        maxRetries: Int = defaultMaxRetries,
        requestId: String? = null,
    ): ProviderResult<String> =
        request(
            providerId = providerId,
            url = url,
            method = "GET",
            headers = headers,
            timeoutMs = timeoutMs,
            maxRetries = maxRetries,
            requestId = requestId,
        ).map { it.text() }

    suspend fun postJson(
        providerId: String,
        url: String,
        jsonBody: String,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Long = defaultTimeoutMs,
        maxRetries: Int = defaultMaxRetries,
        requestId: String? = null,
    ): ProviderResult<String> =
        request(
            providerId = providerId,
            url = url,
            method = "POST",
            headers = headers,
            body = jsonBody.encodeToByteArray(),
            contentType = "application/json",
            timeoutMs = timeoutMs,
            maxRetries = maxRetries,
            requestId = requestId,
        ).map { it.text() }

    fun cancelRequest(requestId: String): Boolean = requestTracker.cancel(requestId)
    fun cancelAllRequests() = requestTracker.cancelAll()

    private fun computeBackoffMs(attempt: Int, retryAfterMs: Long?): Long {
        if (retryAfterMs != null && retryAfterMs in 1L..MAX_RETRY_DELAY_MS) {
            return retryAfterMs
        }
        val exp = baseBackoffMs shl attempt.coerceAtMost(4)
        val jitter = Random.nextLong(0L, (baseBackoffMs / 2L).coerceAtLeast(1L))
        return (exp + jitter).coerceAtMost(MAX_RETRY_DELAY_MS)
    }

    private fun parseRetryAfterMs(response: HttpResponse): Long? {
        val raw = response.header("Retry-After") ?: return null
        return raw.trim().toLongOrNull()?.takeIf { it > 0L }?.times(1000L)
    }

    companion object {
        private const val TAG = "aurabeat-providers"
        private const val MAX_RETRY_DELAY_MS = 8_000L

        fun isSafeHttpUrl(url: String): Boolean {
            val trimmed = url.trim()
            if (trimmed.isEmpty()) return false
            val lower = trimmed.lowercase()
            return lower.startsWith("https://") || lower.startsWith("http://")
        }
    }
}
