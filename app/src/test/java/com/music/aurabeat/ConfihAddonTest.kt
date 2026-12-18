package com.music.aurabeat

import com.music.aurabeat.data.settings.AppSettings
import com.music.aurabeat.data.sources.AddonSource
import com.music.aurabeat.data.sources.AndroidSourcesBehaviour
import com.music.aurabeat.data.sources.DeviceCodecs
import com.music.aurabeat.data.sources.SourceConfig
import com.music.aurabeat.data.sources.SourceHealth
import com.music.aurabeat.data.sources.SourceKind
import com.music.aurabeat.data.sources.SourceRegistry
import com.music.aurabeat.data.sources.SourcesHost
import com.music.aurabeat.data.sources.StreamRequest
import com.music.aurabeat.data.sources.addon.AddonAuth
import com.music.aurabeat.data.sources.addon.AddonClient
import com.music.aurabeat.playback.StreamContainer
import kotlinx.coroutines.runBlocking
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ConfihAddonTest {

    private lateinit var server: MockWebServer
    private val seen = mutableListOf<RecordedRequest>()
    private val beforeConfigs = SourceRegistry.configs.value
    private val beforeHost = SourceRegistry.host

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        DeviceCodecs.forced = true
        AppSettings.dolbyAtmos.value = true
    }

    @After
    fun tearDown() {
        server.shutdown()
        DeviceCodecs.forced = null
        AppSettings.dolbyAtmos.value = true
        SourceRegistry.configs.value = beforeConfigs
        SourceRegistry.host = beforeHost
        AddonAuth.testHeaders = null
    }

    @Test
    fun `Android host preconfigures Confih Hi-Res once without duplicates and preserves editability`() {
        val androidHost = object : AndroidSourcesBehaviour() {
            override var storedSources: String? = null
            override var jioSaavnOptInDone = false
            override var defaultAddonsSeeded = false
        }
        SourceRegistry.init(androidHost)

        val confih = SourceRegistry.configs.value.firstOrNull { it.id == SourceRegistry.CONFIH_ID }
        assertNotNull(confih)
        assertEquals("AuraBeat Dolby Addon", confih!!.label)
        assertEquals("https://aurabeat-server.vercel.app/u/rz-q1epzo", confih.baseUrl)
        assertEquals(SourceKind.ADDON, confih.kind)
        assertTrue(confih.enabled)
        assertTrue(confih.isReorderable)
        assertTrue(androidHost.defaultAddonsSeeded)

        // Duplicate checks catch root, trailing slash, and manifest.json spellings.
        assertEquals(confih.id, SourceRegistry.duplicateOf("https://aurabeat-server.vercel.app/u/rz-q1epzo")?.id)
        assertEquals(confih.id, SourceRegistry.duplicateOf("https://aurabeat-server.vercel.app/u/rz-q1epzo/manifest.json")?.id)

        // Re-initializing does not duplicate the default addon.
        SourceRegistry.init(androidHost)
        assertEquals(
            1,
            SourceRegistry.configs.value.count { it.baseUrl == "https://aurabeat-server.vercel.app/u/rz-q1epzo" },
        )

        // Legacy BitChord-gated Confih URL migrates cleanly when alreadySeeded is true.
        val legacyStored = listOf(confih.copy(baseUrl = "https://bitchord.confih.tech", bitchordAuth = true))
        val migrated = SourceRegistry.seedDefaultAddons(
            configs = legacyStored,
            defaults = listOf(SourceRegistry.confihDefaultConfig()),
            alreadySeeded = true,
        )
        assertEquals(1, migrated.size)
        assertEquals("https://aurabeat-server.vercel.app/u/rz-q1epzo", migrated[0].baseUrl)
        assertEquals(null, migrated[0].bitchordAuth)
    }

    @Test
    fun `manual Confih URL already stored prevents duplicate default seeding`() {
        val existingManual = SourceConfig(
            id = "user-confih",
            kind = SourceKind.ADDON,
            label = "Qobuz",
            baseUrl = "https://aurabeat-server.vercel.app/u/rz-q1epzo/manifest.json",
            enabled = true,
        )
        val seeded = SourceRegistry.seedDefaultAddons(
            configs = listOf(existingManual),
            defaults = listOf(SourceRegistry.confihDefaultConfig()),
            alreadySeeded = false,
        )
        assertEquals(1, seeded.size)
        assertEquals("user-confih", seeded[0].id)
    }

    @Test
    fun `non-Android default SourcesHost leaves defaultAddons empty`() {
        val plainHost = object : SourcesHost {
            override var storedSources: String? = null
            override var jioSaavnOptInDone = false
        }
        assertTrue(plainHost.defaultAddons.isEmpty())
    }

    @Test
    fun `Confih manifest loads and Lossless tier selects max quality over lossless`() = runBlocking {
        installTestHost()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                synchronized(seen) { seen += request }
                return when (request.requestUrl?.encodedPath) {
                    "/manifest.json" -> json(CONFIH_MANIFEST)
                    "/search" -> json("""{"tracks":[{"id":"tidal:1","title":"Song","artist":"Artist","duration":200,"audioQuality":"HI_RES_LOSSLESS","format":"dash"}]}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val source = AddonSource(confihTestConfig())
        val health = source.health()
        assertTrue("expected Ok, got $health", health is SourceHealth.Ok)
        assertEquals("Confih Hi-Res v2.6.1", (health as SourceHealth.Ok).detail)

        val songs = source.search("song", limit = 5, request = StreamRequest.Lossless)
        assertEquals(1, songs.size)
        assertTrue(songs[0].sourceHiRes)

        val searchReq = synchronized(seen) { seen.last { it.requestUrl?.encodedPath == "/search" } }
        assertEquals("max", searchReq.requestUrl?.queryParameter("quality"))
    }

    @Test
    fun `bitchordAuth 401 surfaces server error message accurately when unauthorized`() = runBlocking {
        installTestHost()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                synchronized(seen) { seen += request }
                return when (request.requestUrl?.encodedPath) {
                    "/manifest.json" -> json(CONFIH_MANIFEST)
                    "/search" -> MockResponse()
                        .setResponseCode(401)
                        .setHeader("Content-Type", "application/json")
                        .setHeader("WWW-Authenticate", "BitChord realm=\"bitchord-addons\", error=\"missing\"")
                        .setBody("""{"error":"bitchord_auth","code":"missing","message":"This addon only works in the official BitChord app"}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val health = AddonSource(confihTestConfig()).health()
        assertTrue("expected Rejected, got $health", health is SourceHealth.Rejected)
        assertEquals("This addon only works in the official BitChord app", (health as SourceHealth.Rejected).reason)

        // Editing the preconfigured Confih addon preserves its custom AuraBeat Dolby Addon label.
        val existing = confihTestConfig()
        val identified = SourceRegistry.identify(existing.baseUrl, existing = existing).getOrThrow()
        assertEquals("AuraBeat Dolby Addon", identified.label)
    }

    @Test
    fun `authorized auth headers retry once on 401 and enable search, DASH, Hi-Res FLAC, and AC4 Atmos`() = runBlocking {
        var authCalls = 0
        installTestHost { _, bitchordAuth, forceRefresh ->
            if (!bitchordAuth) return@installTestHost emptyMap()
            authCalls++
            val token = if (forceRefresh) "fresh-jwt" else "stale-jwt"
            mapOf("X-BitChord-Token" to token, "X-BitChord-Proof" to "v1.1700000000000.sig")
        }

        var searchAttempts = 0
        val dashUrl = server.url("/dash/abc123def4567890.mpd").toString()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                synchronized(seen) { seen += request }
                val path = request.requestUrl?.encodedPath
                return when (path) {
                    "/manifest.json" -> json(CONFIH_MANIFEST)
                    "/search" -> {
                        searchAttempts++
                        if (request.getHeader("X-BitChord-Token") != "fresh-jwt") {
                            MockResponse()
                                .setResponseCode(401)
                                .setHeader("WWW-Authenticate", "BitChord realm=\"bitchord-addons\", error=\"expired\"")
                                .setBody("""{"error":"bitchord_auth","code":"expired","message":"Token expired"}""")
                        } else {
                            json("""{"tracks":[{"id":"tidal:42","title":"Atmos Track","artist":"Artist","duration":240,"audioQuality":"LOW","audioModes":["DOLBY_ATMOS"]}]}""")
                        }
                    }
                    "/stream/tidal:42" -> json(
                        """
                        {"url":"$dashUrl","format":"dash","quality":"Dolby Atmos (AC-4 · 48 kHz)",
                         "codec":"ac4","container":"m4a","manifest":"dash","encrypted":false,
                         "sampleRate":48000,"bitDepth":16,"bitrate":448000,"isAtmos":true,
                         "audioMode":"DOLBY_ATMOS","expiresAt":"2099-01-01T00:00:00Z"}
                        """.trimIndent(),
                    )
                    "/stream/qobuz:99" -> json(
                        """
                        {"url":"https://cdn.example.com/hires.flac","format":"flac","quality":"Hi-Res · 24-bit / 192 kHz",
                         "codec":"flac","container":"flac","manifest":"none","encrypted":false,
                         "sampleRate":192000,"bitDepth":24,"expiresAt":"2099-01-01T00:00:00Z"}
                        """.trimIndent(),
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val source = AddonSource(confihTestConfig())
        val health = source.health()
        assertTrue("expected Ok from checkAuth, got $health", health is SourceHealth.Ok)
        assertEquals(0, searchAttempts)

        val songs = source.search("track", limit = 5, request = StreamRequest.Lossless)
        assertEquals(1, songs.size)
        assertTrue("expected auth refresh retry", authCalls >= 2)
        assertEquals(2, searchAttempts)

        val atmosStream = source.stream("tidal:42", StreamRequest.Lossless)!!
        assertEquals(dashUrl, atmosStream.url)
        assertEquals("application/dash+xml", StreamContainer.manifestMimeOf(dashUrl))
        assertEquals("ac4", atmosStream.format.codec)
        assertTrue(atmosStream.format.isDolbyAtmos)
        assertFalse(atmosStream.format.isLossless == true)

        val hiresStream = source.stream("qobuz:99", StreamRequest.Lossless)!!
        assertEquals("flac", hiresStream.format.codec)
        assertEquals(24, hiresStream.format.bitDepth)
        assertEquals(192000, hiresStream.format.sampleRateHz)
        assertEquals(true, hiresStream.format.isLossless)
    }

    @Test
    fun `expired cached stream URL re-resolves automatically`() = runBlocking {
        installTestHost()
        var streamCalls = 0
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.requestUrl?.encodedPath) {
                    "/manifest.json" -> json("""{"id":"app.bitchord.confih","name":"Confih Hi-Res","version":"2.6.1","resources":["search","stream"],"bitchordAuth":false}""")
                    "/stream/qobuz:1" -> {
                        streamCalls++
                        if (streamCalls == 1) {
                            json("""{"url":"https://cdn.example.com/expired.flac","codec":"flac","expiresAt":"2020-01-01T00:00:00Z"}""")
                        } else {
                            json("""{"url":"https://cdn.example.com/fresh.flac","codec":"flac","expiresAt":"2099-01-01T00:00:00Z"}""")
                        }
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val source = AddonSource(confihTestConfig())
        assertEquals("https://cdn.example.com/expired.flac", source.stream("qobuz:1", StreamRequest.Lossless)?.url)
        assertEquals("https://cdn.example.com/fresh.flac", source.stream("qobuz:1", StreamRequest.Lossless)?.url)
        assertEquals(2, streamCalls)
    }

    @Test
    fun `AddonAuth proof format, host normalization, DER conversion, and Android host header wiring`() = runBlocking {
        assertEquals("bitchord.confih.tech", AddonAuth.normalizeHost(" [BitChord.CONFIH.Tech.] "))
        assertEquals(
            "bitchord-addon-proof/v1\nbitchord.confih.tech\n1700000000000\nabc123",
            AddonAuth.proofMessage("bitchord.confih.tech", 1700000000000L, "abc123"),
        )

        val keyPair = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }.generateKeyPair()
        val payload = "bitchord-addon-proof/v1\nbitchord.confih.tech\n1700000000000\nabc123".toByteArray()
        val der = Signature.getInstance("SHA256withECDSA").run {
            initSign(keyPair.private)
            update(payload)
            sign()
        }
        val raw = AddonAuth.derToRaw(der)
        assertEquals(64, raw.size)

        val seenHosts = mutableListOf<String>()
        AddonAuth.testHeaders = { host, rejected ->
            seenHosts += host
            assertEquals(null, rejected)
            mapOf(
                "X-BitChord-Token" to "test.jwt.token",
                "X-BitChord-Proof" to "v1.1700000000000.proof",
            )
        }
        val androidHost = object : AndroidSourcesBehaviour() {
            override var storedSources: String? = null
            override var jioSaavnOptInDone = false
        }
        assertTrue(androidHost.addonAuthHeaders("https://bitchord.confih.tech", bitchordAuth = false).isEmpty())
        val headers = androidHost.addonAuthHeaders("https://bitchord.confih.tech", bitchordAuth = true)
        assertEquals(listOf("bitchord.confih.tech"), seenHosts)
        assertEquals("test.jwt.token", headers["X-BitChord-Token"])
        assertEquals("v1.1700000000000.proof", headers["X-BitChord-Proof"])

        assertEquals("ABC123XYZ", AddonAuth.normalizeTesterCode(" abc-123 xyz "))
        AddonAuth.refuseForTest("This key was not created by the official BitChord app")
        assertEquals("This key was not created by the official BitChord app", androidHost.addonStandingRefusal())
        AddonAuth.refuseForTest(null)
        assertEquals(null, androidHost.addonStandingRefusal())
    }

    private fun installTestHost(
        authProvider: suspend (String, Boolean, Boolean) -> Map<String, String> = { _, _, _ -> emptyMap() },
    ) {
        SourceRegistry.host = object : AndroidSourcesBehaviour() {
            override var storedSources: String? = null
            override var jioSaavnOptInDone = false
            override suspend fun addonAuthHeaders(
                url: String,
                bitchordAuth: Boolean,
                forceRefresh: Boolean,
                rejectedToken: String?,
            ): Map<String, String> = authProvider(url, bitchordAuth, forceRefresh)
        }
    }

    private fun confihTestConfig() = SourceConfig(
        id = SourceRegistry.CONFIH_ID,
        kind = SourceKind.ADDON,
        label = SourceRegistry.CONFIH_LABEL,
        baseUrl = server.url("/").toString().trimEnd('/'),
        enabled = true,
    )

    private fun json(body: String) = MockResponse()
        .setHeader("Content-Type", "application/json")
        .setBody(body)

    private companion object {
        val CONFIH_MANIFEST = """
            {
              "id":"app.bitchord.confih",
              "name":"Confih Hi-Res",
              "version":"2.6.1",
              "resources":["search","stream"],
              "allowDownloads":1,
              "checkValidLossless":1,
              "bitchordAuth":true,
              "settings":[
                {
                  "key":"quality",
                  "type":"select",
                  "label":"Audio quality",
                  "default":"max",
                  "options":[
                    {"value":"max","label":"Hi-Res & Dolby Atmos (24-bit / 192 kHz FLAC)"},
                    {"value":"lossless","label":"CD Lossless (16-bit / 44.1 kHz FLAC)"},
                    {"value":"high","label":"High Fidelity (320 kbps AAC / MP3)"},
                    {"value":"low","label":"Data Saver (96–128 kbps)"}
                  ]
                }
              ]
            }
        """.trimIndent()
    }
}
