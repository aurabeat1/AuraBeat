package com.music.aurabeat.data.sources

/**
 * Health status of an extension source.
 */
sealed class SourceHealth {
    data class Ok(val message: String = "") : SourceHealth()
    data class Rejected(val reason: String) : SourceHealth()
    data class Unreachable(val reason: String) : SourceHealth()
}