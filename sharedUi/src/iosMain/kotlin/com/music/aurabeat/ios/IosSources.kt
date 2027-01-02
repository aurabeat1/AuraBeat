package com.music.aurabeat.ios

import com.music.aurabeat.data.sources.JioSaavnSource
import com.music.aurabeat.data.sources.MusicSource
import com.music.aurabeat.data.sources.SourceConfig
import com.music.aurabeat.data.sources.SourceKind
import com.music.aurabeat.data.sources.SourceRegistry
import com.music.aurabeat.data.sources.SourcesHost
import platform.Foundation.NSBundle

/**
 * iOS's answers for the shared source machinery. The source list lives in the Keychain (an addon's
 * address can carry its owner's token in the path, which is why Android keeps it encrypted too).
 * Addons, JioSaavn and YouTube exist here; modules need a JS sandbox this build doesn't carry.
 */
internal object IosSourcesHost : SourcesHost {
    override val appVersion: String
        get() = NSBundle.mainBundle.objectForInfoDictionaryKey("CFBundleShortVersionString") as? String ?: "1.0"

    override val nightlyUrl: String
        get() = (NSBundle.mainBundle.objectForInfoDictionaryKey("NIGHTLY_URL") as? String)
            ?.trim()?.trimEnd('/')
            ?.takeIf { it.isNotBlank() && it != "\$(NIGHTLY_URL)" }
            ?: ""

    override val nightlyToken: String
        get() = (NSBundle.mainBundle.objectForInfoDictionaryKey("NIGHTLY_TOKEN") as? String)
            ?.trim()
            ?.takeIf { it.isNotBlank() && it != "\$(NIGHTLY_TOKEN)" }
            ?: ""

    override val nightlyUserAgent: String
        get() = (NSBundle.mainBundle.objectForInfoDictionaryKey("NIGHTLY_UA") as? String)
            ?.trim()
            ?.takeIf { it.isNotBlank() && it != "\$(NIGHTLY_UA)" }
            ?: ""

    // CONFIH Hi-Res addon preconfigured for iOS
    override val defaultAddons: List<SourceConfig>
        get() = listOf(SourceRegistry.confihDefaultConfig())

    // Tidal's lossless stream is a DASH manifest; LosslessStore.manifestFile (wired in
    // MainViewController) rewrites it into an HLS playlist of the same segments before it ever
    // reaches here, which is what makes it playable at all — see DashToHls.
    override fun supports(kind: SourceKind) =
        kind == SourceKind.ADDON || kind == SourceKind.YOUTUBE || kind == SourceKind.JIOSAAVN || kind.isLossless

    override fun build(config: SourceConfig): MusicSource? = if (config.kind == SourceKind.JIOSAAVN) JioSaavnSource(config) else null

    // AVPlayer natively decodes E-AC-3 JOC over HLS; MainViewController rewrites Tidal DASH MPDs
    // into local .m3u8 playlists via DashToHls (with transport = null), so Atmos plays when available.
    override val playsDolbyAtmos: Boolean get() = true

    override fun acceptTransport(url: String, transport: String) = false

    // What AVPlayer plays out of a plain file or HLS playlist: FLAC, ALAC, E-AC-3/Atmos, plus lossy.
    // Ogg/Opus/Vorbis/WebM are not among them. Unknown (null) is tried rather than refused.
    override fun canDecode(codec: String?) = codec == null || codec in PLAYABLE

    override var storedSources: String?
        get() = Keychain.get(KEY)
        set(value) = Keychain.set(KEY, value)

    override var jioSaavnOptInDone = true

    override var defaultAddonsSeeded: Boolean
        get() = Keychain.get(SEED_KEY) != null
        set(value) = if (value) Keychain.set(SEED_KEY, "1") else Keychain.remove(SEED_KEY)

    private const val KEY = "sources"
    private const val SEED_KEY = "sources_seeded"
    private val PLAYABLE = setOf(
        "flac", "alac", "wav", "aiff", "mp3", "aac", "he-aac", "m4a", "mp4",
        "eac3-joc", "ec3-joc", "dolby-atmos", "ac4", "eac3", "ec-3", "ac3",
    )
}

