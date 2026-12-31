package com.music.aurabeat.data.providers.adapters

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

internal object AdapterJson {
    val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        explicitNulls = false
    }

    fun parseObject(raw: String): JsonObject? =
        runCatching { json.parseToJsonElement(raw) as? JsonObject }.getOrNull()

    fun parseElement(raw: String): JsonElement? =
        runCatching { json.parseToJsonElement(raw) }.getOrNull()

    fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

    fun JsonObject.int(key: String): Int? =
        (this[key] as? JsonPrimitive)?.let { it.intOrNull ?: it.contentOrNull?.toIntOrNull() }

    fun JsonObject.long(key: String): Long? =
        (this[key] as? JsonPrimitive)?.let { it.longOrNull ?: it.contentOrNull?.toLongOrNull() }

    fun JsonObject.double(key: String): Double? =
        (this[key] as? JsonPrimitive)?.let { it.doubleOrNull ?: it.contentOrNull?.toDoubleOrNull() }

    fun JsonObject.bool(key: String): Boolean? =
        (this[key] as? JsonPrimitive)?.let { it.booleanOrNull ?: it.contentOrNull?.toBooleanStrictOrNull() }

    fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject

    fun JsonObject.arr(key: String): JsonArray? = this[key] as? JsonArray

    fun parseIsoDurationMs(raw: String?): Long? {
        if (raw.isNullOrBlank()) return null
        val match = Regex("""PT(?:(\d+)H)?(?:(\d+)M)?(?:(\d+(?:\.\d+)?)S)?""", RegexOption.IGNORE_CASE)
            .find(raw.trim()) ?: return null
        val hours = match.groupValues[1].toLongOrNull() ?: 0L
        val mins = match.groupValues[2].toLongOrNull() ?: 0L
        val secs = match.groupValues[3].toDoubleOrNull() ?: 0.0
        val totalMs = ((hours * 3600L + mins * 60L) * 1000L) + (secs * 1000.0).toLong()
        return totalMs.takeIf { it > 0L }
    }

    fun parseClockDurationMs(raw: String?): Long? {
        if (raw.isNullOrBlank()) return null
        val parts = raw.trim().split(':').mapNotNull { it.trim().toLongOrNull() }
        if (parts.size !in 2..3) return null
        val secs = parts.fold(0L) { acc, v -> acc * 60L + v }
        return (secs * 1000L).takeIf { it > 0L }
    }
}
