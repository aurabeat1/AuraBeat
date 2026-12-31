package com.music.aurabeat.data.providers.authentication

import com.music.aurabeat.data.providers.core.ProviderAuthState
import com.music.aurabeat.data.providers.core.ProviderCredentials
import com.music.aurabeat.data.providers.core.SecretRedactor
import com.music.aurabeat.data.sources.lossless.LosslessStore
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlin.time.Clock

/**
 * Provider-isolated credential & session store.
 *
 * Delegates persistence to AuraBeat's existing encrypted [LosslessStore] hooks
 * (or an injected in-memory backend for tests). Never logs raw credentials and
 * never shares one provider's token with another.
 */
class ProviderAuthStore(
    private val readBacking: (String) -> String? = { key -> LosslessStore.read(key) },
    private val writeBacking: (String, String?) -> Unit = { key, value -> LosslessStore.write(key, value) },
) {
    private val lock = SynchronizedObject()
    private val memoryStates = LinkedHashMap<String, ProviderAuthState>()

    fun saveSecret(providerId: String, name: String, value: String?) {
        val key = storageKey(providerId, name)
        synchronized(lock) {
            writeBacking(key, value?.takeIf { it.isNotBlank() })
        }
    }

    fun readSecret(providerId: String, name: String): String? {
        val key = storageKey(providerId, name)
        return synchronized(lock) {
            readBacking(key)?.takeIf { it.isNotBlank() }
        }
    }

    fun clearProvider(providerId: String, secretNames: List<String> = DEFAULT_SECRET_NAMES) {
        synchronized(lock) {
            secretNames.forEach { name -> writeBacking(storageKey(providerId, name), null) }
            memoryStates.remove(providerId)
        }
    }

    fun setState(providerId: String, state: ProviderAuthState) {
        synchronized(lock) {
            memoryStates[providerId] = state.copy(message = SecretRedactor.redact(state.message))
        }
    }

    fun getState(providerId: String): ProviderAuthState? = synchronized(lock) {
        memoryStates[providerId]
    }

    fun isTokenExpired(expiresAtEpochMs: Long?, skewMs: Long = 30_000L): Boolean {
        if (expiresAtEpochMs == null) return false
        return Clock.System.now().toEpochMilliseconds() + skewMs >= expiresAtEpochMs
    }

    fun applyCredentials(providerId: String, credentials: ProviderCredentials): ProviderAuthState {
        return when (credentials) {
            ProviderCredentials.None -> {
                clearProvider(providerId)
                ProviderAuthState(isAuthenticated = false, method = "none", message = "Cleared")
            }
            is ProviderCredentials.ApiKey -> {
                saveSecret(providerId, "api_key", credentials.key)
                ProviderAuthState(isAuthenticated = credentials.key.isNotBlank(), method = "api_key")
            }
            is ProviderCredentials.BearerToken -> {
                saveSecret(providerId, "bearer_token", credentials.token)
                val expired = isTokenExpired(credentials.expiresAtEpochMs)
                ProviderAuthState(
                    isAuthenticated = credentials.token.isNotBlank() && !expired,
                    method = "bearer",
                    expiresAtEpochMs = credentials.expiresAtEpochMs,
                    requiresUserAction = expired,
                    message = if (expired) "Token expired" else "Token stored",
                )
            }
            is ProviderCredentials.UsernamePassword -> {
                saveSecret(providerId, "username", credentials.username)
                saveSecret(providerId, "password", credentials.password)
                ProviderAuthState(
                    isAuthenticated = false,
                    method = "password",
                    requiresUserAction = false,
                    message = "Credentials stored pending login",
                )
            }
            is ProviderCredentials.SessionGrant -> {
                saveSecret(providerId, "session_grant", credentials.grant)
                ProviderAuthState(
                    isAuthenticated = false,
                    method = "session_grant",
                    message = "Grant stored pending exchange",
                )
            }
        }.also { setState(providerId, it) }
    }

    private fun storageKey(providerId: String, name: String): String =
        "provider_auth_${providerId.lowercase()}_${name.lowercase()}"

    private companion object {
        val DEFAULT_SECRET_NAMES = listOf(
            "api_key",
            "bearer_token",
            "access_token",
            "refresh_token",
            "username",
            "password",
            "session_grant",
            "client_id",
        )
    }
}
