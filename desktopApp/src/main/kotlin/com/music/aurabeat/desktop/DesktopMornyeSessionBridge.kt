package com.music.aurabeat.desktop

import com.music.aurabeat.data.TrackLog
import com.music.aurabeat.data.sources.lossless.ZarzSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import org.json.JSONObject

/**
 * Desktop bridge that exposes [ZarzSession]'s signed request flow and grant exchange to Mornye JS extensions.
 *
 * Mornye extensions call:
 * - `session.signedFetch(method, path, body, headers)`
 * - `session.completeGrant(grant)`
 */
class DesktopMornyeSessionBridge(
    initialAppVersion: String,
    private val userAgentProvider: () -> String = { "Mornye/5.6.0 (AuraBeat Desktop/${DesktopPersistence().appVersion()})" },
) {
    private val json = Json { ignoreUnknownKeys = true }

    var appVersion: String = initialAppVersion
        private set

    private var session: ZarzSession? = null

    /** Initializes (or switches) the underlying [ZarzSession] for [newAppVersion]. */
    fun init(newAppVersion: String) {
        if (session?.appVersion == newAppVersion) return
        appVersion = newAppVersion
        session = ZarzSession(newAppVersion, userAgentProvider)
        TrackLog.d(TAG, "Initialized ZarzSession for $newAppVersion")
    }

    /**
     * Performs a signed request against the Zarz broker and returns a JSON response envelope:
     * `{ "status": 200, "ok": true, "body": "<raw json string>", "data": <parsed json> }`.
     */
    suspend fun signedFetch(
        method: String,
        path: String,
        body: String?,
        headers: Map<String, String> = emptyMap(),
    ): String = withContext(Dispatchers.IO) {
        val active = session ?: throw IllegalStateException("MornyeSessionBridge not initialized")
        val normalizedMethod = method.uppercase()
        val responseObj: JsonObject = if (normalizedMethod == "GET") {
            active.get(path)
        } else {
            val jsonBody = if (!body.isNullOrBlank()) {
                runCatching { json.decodeFromString<JsonObject>(body) }.getOrElse { buildJsonObject {} }
            } else {
                buildJsonObject {}
            }
            active.post(path, jsonBody, headers)
        }
        val rawBody = responseObj.toString()
        JSONObject().apply {
            put("status", 200)
            put("ok", true)
            put("body", rawBody)
            put("data", JSONObject(rawBody))
        }.toString()
    }

    /** Exchanges the captcha grant for a verified session. */
    suspend fun completeGrant(grant: String): Unit = withContext(Dispatchers.IO) {
        val active = session ?: throw IllegalStateException("MornyeSessionBridge not initialized")
        active.completeGrant(grant)
    }

    /** Whether a verified session is currently held. */
    val verified: Boolean
        get() = session?.verified?.value == true

    /**
     * The verification URL to show in the system browser.
     * Uses aurabeat://auth/mornye as callback for desktop OAuth flow.
     */
    suspend fun verificationUrl(): String =
        session?.verificationUrl("aurabeat://auth/mornye").orEmpty()

    /** Clears the current session (used when user disables the source). */
    fun forget() {
        session?.forget()
        session = null
    }

    companion object {
        private const val TAG = "aurabeat"
    }
}