package com.music.aurabeat.data.providers.cache

import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlin.time.Clock

/**
 * Provider-scoped LRU metadata cache with TTL expiry and hit/miss metrics.
 *
 * Explicitly prohibits storing protected stream URLs or authentication tokens:
 * callers may only cache metadata, artwork URLs, search results, and provider
 * capabilities.
 */
class ProviderCache(
    private val maxEntries: Int = 500,
    private val clockMs: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) {
    private data class Entry<T>(
        val value: T,
        val expiresAtMs: Long,
        val namespace: String,
    )

    private val lock = SynchronizedObject()
    private val store = LinkedHashMap<String, Entry<Any>>()
    private val hits = atomic(0L)
    private val misses = atomic(0L)
    private val rejections = atomic(0L)

    @Suppress("UNCHECKED_CAST")
    fun <T : Any> get(providerId: String, category: String, rawKey: String): T? {
        if (!isAllowedCategory(category)) {
            rejections.incrementAndGet()
            return null
        }
        val key = buildKey(providerId, category, rawKey)
        val now = clockMs()
        val found = synchronized(lock) {
            val entry = store[key] ?: return@synchronized null
            if (now >= entry.expiresAtMs) {
                store.remove(key)
                return@synchronized null
            }
            // Refresh LRU order.
            store.remove(key)
            store[key] = entry
            entry.value as? T
        }
        if (found != null) hits.incrementAndGet() else misses.incrementAndGet()
        return found
    }

    fun <T : Any> put(
        providerId: String,
        category: String,
        rawKey: String,
        value: T,
        ttlMs: Long = DEFAULT_METADATA_TTL_MS,
    ): Boolean {
        if (!isAllowedCategory(category) || ttlMs <= 0L) {
            rejections.incrementAndGet()
            return false
        }
        val key = buildKey(providerId, category, rawKey)
        val entry = Entry<Any>(
            value = value,
            expiresAtMs = clockMs() + ttlMs,
            namespace = providerId.lowercase(),
        )
        synchronized(lock) {
            store.remove(key)
            store[key] = entry
            while (store.size > maxEntries) {
                val oldest = store.keys.firstOrNull() ?: break
                store.remove(oldest)
            }
        }
        return true
    }

    fun invalidateProvider(providerId: String) {
        val ns = providerId.lowercase()
        synchronized(lock) {
            val toRemove = store.entries.filter { it.value.namespace == ns }.map { it.key }
            toRemove.forEach { store.remove(it) }
        }
    }

    fun invalidate(providerId: String, category: String, rawKey: String) {
        val key = buildKey(providerId, category, rawKey)
        synchronized(lock) { store.remove(key) }
    }

    fun clear() {
        synchronized(lock) { store.clear() }
    }

    fun size(): Int = synchronized(lock) { store.size }

    fun stats(): CacheStats {
        val h = hits.value
        val m = misses.value
        val total = h + m
        return CacheStats(
            entries = size(),
            hits = h,
            misses = m,
            rejectedWrites = rejections.value,
            hitRate = if (total == 0L) 0.0 else h.toDouble() / total.toDouble(),
        )
    }

    data class CacheStats(
        val entries: Int,
        val hits: Long,
        val misses: Long,
        val rejectedWrites: Long,
        val hitRate: Double,
    )

    private fun buildKey(providerId: String, category: String, rawKey: String): String =
        "${providerId.lowercase()}|${category.lowercase()}|${rawKey.trim().lowercase()}"

    private fun isAllowedCategory(category: String): Boolean =
        category.lowercase() !in FORBIDDEN_CATEGORIES

    companion object {
        const val CATEGORY_TRACK = "track"
        const val CATEGORY_ALBUM = "album"
        const val CATEGORY_ARTIST = "artist"
        const val CATEGORY_PLAYLIST = "playlist"
        const val CATEGORY_SEARCH = "search"
        const val CATEGORY_ARTWORK = "artwork"
        const val CATEGORY_CAPABILITY = "capability"

        const val DEFAULT_METADATA_TTL_MS = 5 * 60_000L
        const val SEARCH_TTL_MS = 2 * 60_000L
        const val CAPABILITY_TTL_MS = 10 * 60_000L

        private val FORBIDDEN_CATEGORIES = setOf(
            "stream",
            "stream_url",
            "signed_url",
            "token",
            "auth",
            "credential",
            "credentials",
            "secret",
            "session",
            "password",
        )
    }
}
