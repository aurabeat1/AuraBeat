package com.music.aurabeat.data.providers

import com.music.aurabeat.data.model.SearchFilter
import com.music.aurabeat.data.model.SearchResult
import com.music.aurabeat.data.model.Song
import com.music.aurabeat.data.providers.adapters.AmazonMusicProviderAdapter
import com.music.aurabeat.data.providers.adapters.AppleMusicProviderAdapter
import com.music.aurabeat.data.providers.adapters.BeatportProviderAdapter
import com.music.aurabeat.data.providers.adapters.BugsMusicProviderAdapter
import com.music.aurabeat.data.providers.adapters.DeezerProviderAdapter
import com.music.aurabeat.data.providers.adapters.GenieMusicProviderAdapter
import com.music.aurabeat.data.providers.adapters.JellyfinProviderAdapter
import com.music.aurabeat.data.providers.adapters.JioSaavnProviderAdapter
import com.music.aurabeat.data.providers.adapters.MelonMusicProviderAdapter
import com.music.aurabeat.data.providers.adapters.QobuzProviderAdapter
import com.music.aurabeat.data.providers.adapters.SoundCloudProviderAdapter
import com.music.aurabeat.data.providers.adapters.SpotifyWebProviderAdapter
import com.music.aurabeat.data.providers.adapters.TidalProviderAdapter
import com.music.aurabeat.data.providers.adapters.YouTubeMusicProviderAdapter
import com.music.aurabeat.data.providers.authentication.ProviderAuthStore
import com.music.aurabeat.data.providers.cache.ProviderCache
import com.music.aurabeat.data.providers.core.AudioQualityTier
import com.music.aurabeat.data.providers.core.ProviderConfig
import com.music.aurabeat.data.providers.core.ProviderCredentials
import com.music.aurabeat.data.providers.core.ProviderError
import com.music.aurabeat.data.providers.core.ProviderHttpClient
import com.music.aurabeat.data.providers.core.ProviderHttpTransport
import com.music.aurabeat.data.providers.core.ProviderManager
import com.music.aurabeat.data.providers.core.ProviderTestStatus
import com.music.aurabeat.data.providers.core.ProviderTrack
import com.music.aurabeat.data.providers.core.SecretRedactor
import com.music.aurabeat.data.providers.matching.UnifiedTrackMatcher
import com.music.aurabeat.data.providers.streaming.AudioFormatInspector
import com.music.aurabeat.data.sources.StreamRequest
import com.music.aurabeat.platform.HttpResponse
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ProviderUnitAndMockTest {

    private fun okResponse(url: String, body: String, code: Int = 200, headers: Map<String, List<String>> = emptyMap()) =
        HttpResponse(code = code, headers = headers, body = body.encodeToByteArray(), finalUrl = url)

    @Test
    fun allFifteenProvidersRegisterInitializeAndDisposeCleanly() = runBlocking {
        val manager = UnifiedProviderSystem.createDefaultManager()
        val all = manager.getAllProviders()
        assertEquals(15, all.size, "Expected 14 Mornye providers + Local Library")
        val ids = all.map { it.id }.toSet()
        assertTrue(
            ids.containsAll(
                listOf(
                    "amazon", "apple-music", "beatport", "bugs-music", "deezer",
                    "genie-music", "jellyfin", "jiosaavn", "melon-music", "qobuz",
                    "soundcloud", "spotify-web", "tidal", "youtube", "local",
                ),
            ),
        )
        val initResults = manager.initializeAllProviders()
        assertEquals(15, initResults.size)
        assertTrue(initResults.values.all { it.isSuccess })
        manager.disposeAllProviders()
    }

    @Test
    fun secretRedactorMasksTokensKeysPasswordsAndHeaders() {
        val rawUrl = "https://example.com/audio?api_key=SECRET123&token=ABC.DEF&track_authorization=XYZ&ok=1"
        val sanitized = SecretRedactor.sanitizeUrl(rawUrl)
        assertFalse("SECRET123" in sanitized)
        assertFalse("ABC.DEF" in sanitized)
        assertFalse("XYZ" in sanitized)
        assertTrue("ok=1" in sanitized)

        val headers = SecretRedactor.redactHeaders(
            mapOf("Authorization" to "Bearer topsecret", "X-Emby-Token" to "emby123", "Accept" to "application/json"),
        )
        assertEquals("[REDACTED]", headers["Authorization"])
        assertEquals("[REDACTED]", headers["X-Emby-Token"])
        assertEquals("application/json", headers["Accept"])

        val authHeader = """MediaBrowser Client="AuraBeat", Token="supersecret""""
        assertFalse("supersecret" in SecretRedactor.redact(authHeader))
    }

    @Test
    fun httpClientRetriesTransientErrorsAndNeverRetriesAuthFailures() = runBlocking {
        var calls = 0
        val retryClient = ProviderHttpClient(
            transport = ProviderHttpTransport { req ->
                calls++
                if (calls < 3) okResponse(req.url, "busy", code = 503) else okResponse(req.url, """{"ok":true}""", code = 200)
            },
            defaultMaxRetries = 2,
            baseBackoffMs = 5L,
        )
        val res = retryClient.getText("test", "https://example.com/data")
        assertTrue(res.isSuccess)
        assertEquals(3, calls)

        var authCalls = 0
        val authClient = ProviderHttpClient(
            transport = ProviderHttpTransport { req ->
                authCalls++
                okResponse(req.url, "unauthorized", code = 401)
            },
            defaultMaxRetries = 3,
            baseBackoffMs = 5L,
        )
        val authRes = authClient.getText("test", "https://example.com/private")
        assertTrue(authRes.isFailure)
        assertIs<ProviderError.Unauthorized>(authRes.errorOrNull())
        assertEquals(1, authCalls, "401 must never be retried")
    }

    @Test
    fun cacheEnforcesTtlLruAndRejectsSecretsAndStreamUrls() {
        var now = 1_000L
        val cache = ProviderCache(maxEntries = 2, clockMs = { now })

        // Forbidden categories must never be cached.
        assertFalse(cache.put("tidal", "stream_url", "123", "https://signed.example/flac"))
        assertFalse(cache.put("spotify-web", "token", "acc", "secret"))
        assertNull(cache.get<String>("tidal", "stream_url", "123"))

        // Allowed metadata works with TTL & LRU.
        assertTrue(cache.put("deezer", ProviderCache.CATEGORY_TRACK, "t1", "track1", ttlMs = 100L))
        assertTrue(cache.put("deezer", ProviderCache.CATEGORY_TRACK, "t2", "track2", ttlMs = 100L))
        assertEquals("track1", cache.get<String>("deezer", ProviderCache.CATEGORY_TRACK, "t1"))
        // Adding t3 evicts least-recently-used t2.
        assertTrue(cache.put("deezer", ProviderCache.CATEGORY_TRACK, "t3", "track3", ttlMs = 100L))
        assertNull(cache.get<String>("deezer", ProviderCache.CATEGORY_TRACK, "t2"))
        assertEquals("track1", cache.get<String>("deezer", ProviderCache.CATEGORY_TRACK, "t1"))

        now = 1_200L
        assertNull(cache.get<String>("deezer", ProviderCache.CATEGORY_TRACK, "t1"), "Expired entry must return null")
        assertTrue(cache.stats().hitRate > 0.0)
        assertEquals(3L, cache.stats().rejectedWrites)
    }

    @Test
    fun audioFormatInspectorPreventsQualityInflation() {
        assertEquals(AudioQualityTier.HIGH, AudioFormatInspector.classifyTier("aac", bitrateKbps = 320))
        assertEquals(AudioQualityTier.STANDARD, AudioFormatInspector.classifyTier("mp3", bitrateKbps = 128))
        assertEquals(AudioQualityTier.LOSSLESS, AudioFormatInspector.classifyTier("flac", sampleRateHz = 44100, bitDepth = 16))
        assertEquals(AudioQualityTier.HI_RES_LOSSLESS, AudioFormatInspector.classifyTier("flac", sampleRateHz = 96000, bitDepth = 24))
        assertEquals(AudioQualityTier.DOLBY_ATMOS, AudioFormatInspector.classifyTier("eac3-joc"))
        assertEquals(AudioQualityTier.STANDARD, AudioFormatInspector.classifyTier("eac3", channelCount = 2))
        assertEquals(AudioQualityTier.PREVIEW, AudioFormatInspector.classifyTier("flac", sampleRateHz = 192000, bitDepth = 24, isPreview = true))
        assertEquals(AudioQualityTier.HIGH, AudioFormatInspector.classifyTier("opus", bitrateKbps = 320))
    }

    @Test
    fun unifiedTrackMatcherBlocksWrongVersionsAndAcceptsExactIsrc() {
        val studio = ProviderTrack(
            internalId = "a:1",
            providerId = "a",
            providerTrackId = "1",
            title = "Midnight Rain",
            artists = listOf("Taylor Swift"),
            album = "Midnights",
            durationMs = 174_000L,
            isrc = "USUG12204894",
            explicit = false,
        )
        val sameIsrc = studio.copy(internalId = "b:9", providerId = "b", providerTrackId = "9", title = "Midnight Rain (Remaster)")
        val remix = studio.copy(internalId = "b:2", providerId = "b", providerTrackId = "2", title = "Midnight Rain (Remix)", isrc = null)
        val live = studio.copy(internalId = "b:3", providerId = "b", providerTrackId = "3", title = "Midnight Rain (Live)", isrc = null)
        val instrumental = studio.copy(internalId = "b:4", providerId = "b", providerTrackId = "4", title = "Midnight Rain (Instrumental)", isrc = null)
        val explicitMismatch = studio.copy(internalId = "b:5", providerId = "b", providerTrackId = "5", isrc = "USUG12204894", explicit = true)
        val differentArtist = studio.copy(internalId = "b:6", providerId = "b", providerTrackId = "6", artists = listOf("Cover Band"), isrc = null, durationMs = 200_000L)

        val isrcMatch = UnifiedTrackMatcher.match(sameIsrc, UnifiedTrackMatcher.toTarget(studio), studio.isrc)
        assertNotNull(isrcMatch)
        assertTrue(isrcMatch.matchedByIsrc)

        assertFalse(UnifiedTrackMatcher.isSameRecording(studio, remix))
        assertFalse(UnifiedTrackMatcher.isSameRecording(studio, live))
        assertFalse(UnifiedTrackMatcher.isSameRecording(studio, instrumental))
        assertFalse(UnifiedTrackMatcher.isSameRecording(studio, explicitMismatch))
        assertFalse(UnifiedTrackMatcher.isSameRecording(studio, differentArtist))
    }

    @Test
    fun soundCloudFiltersSnipsAndResolvesProgressiveStream() = runBlocking {
        val cid = "0123456789abcdef0123456789abcdef"
        val http = ProviderHttpClient(
            transport = ProviderHttpTransport { req ->
                when {
                    req.url == "https://soundcloud.com/" -> okResponse(req.url, """<script>var x={client_id:"$cid"};</script>""")
                    "search/tracks" in req.url -> okResponse(
                        req.url,
                        """{"collection":[
                            {"id":"111","title":"Full Track","user":{"username":"Artist A"},"duration":180000,"streamable":true,"access":"playable","policy":"ALLOW"},
                            {"id":"222","title":"Snipped Track","user":{"username":"Artist B"},"duration":180000,"streamable":true,"access":"preview","policy":"SNIP"}
                        ]}""",
                    )
                    "/tracks/111" in req.url -> okResponse(
                        req.url,
                        """{"id":"111","title":"Full Track","user":{"username":"Artist A"},"duration":180000,"streamable":true,"access":"playable","policy":"ALLOW","track_authorization":"auth123",
                        "media":{"transcodings":[
                            {"url":"https://api-v2.soundcloud.com/media/1/preview","preset":"mp3_1_0_preview","snipped":true,"format":{"protocol":"progressive","mime_type":"audio/mpeg"}},
                            {"url":"https://api-v2.soundcloud.com/media/1/prog","preset":"aac_160k","snipped":false,"quality":"hq","format":{"protocol":"progressive","mime_type":"audio/mp4"}}
                        ]}}""",
                    )
                    "/media/1/prog" in req.url -> okResponse(req.url, """{"url":"https://cf-media.sndcdn.com/full.m4a"}""")
                    else -> okResponse(req.url, "{}", code = 404)
                }
            },
            defaultMaxRetries = 0,
        )
        val sc = SoundCloudProviderAdapter(http = http, authStore = ProviderAuthStore({ null }, { _, _ -> }))
        sc.initialize()
        val tracks = sc.searchTracks("full track").getOrNull()!!
        assertEquals(1, tracks.size)
        assertEquals("111", tracks.first().providerTrackId)

        val stream = sc.getStream("111").getOrNull()!!
        assertEquals("https://cf-media.sndcdn.com/full.m4a", stream.streamUrl)
        assertEquals("aac", stream.codec)
        assertFalse(stream.isPreview)
    }

    @Test
    fun jellyfinAuthenticatesSearchesAndResolvesOriginalAndTranscodedStreams() = runBlocking {
        val http = ProviderHttpClient(
            transport = ProviderHttpTransport { req ->
                when {
                    req.url.endsWith("/Users/AuthenticateByName") ->
                        okResponse(req.url, """{"AccessToken":"jf-token","User":{"Id":"user-1","Name":"alice"}}""")
                    req.url.contains("/System/Info/Public") ->
                        okResponse(req.url, """{"ServerName":"HomeJF","Version":"10.9.11"}""")
                    req.url.contains("SearchTerm=") && req.url.contains("IncludeItemTypes=Audio") ->
                        okResponse(
                            req.url,
                            """{"Items":[{"Id":"trk-1","Name":"Flac Song","Artists":["Alice"],"Album":"Home Album","RunTimeTicks":2400000000,"MediaSources":[{"Path":"/music/song.flac","Container":"flac","Bitrate":1100000}]}]}""",
                        )
                    req.url.contains("Ids=trk-1") ->
                        okResponse(
                            req.url,
                            """{"Items":[{"Id":"trk-1","Name":"Flac Song","Artists":["Alice"],"RunTimeTicks":2400000000,"MediaSources":[{"Path":"/music/song.flac","Container":"flac","Bitrate":1100000}]}]}""",
                        )
                    else -> okResponse(req.url, "{}", code = 404)
                }
            },
            defaultMaxRetries = 0,
        )
        val jf = JellyfinProviderAdapter(http = http, authStore = ProviderAuthStore({ null }, { _, _ -> }))
        jf.initialize(
            ProviderConfig(
                providerId = "jellyfin",
                baseUrl = "https://jf.local:8096",
                credentials = ProviderCredentials.UsernamePassword("alice", "pw123"),
            ),
        )
        assertTrue(jf.isAuthenticated())
        assertTrue(jf.testConnection().ok)
        val found = jf.searchTracks("Flac").getOrNull()!!
        assertEquals(1, found.size)
        assertEquals(AudioQualityTier.LOSSLESS, found.first().qualityTier)

        val original = jf.getStream("trk-1", AudioQualityTier.LOSSLESS).getOrNull()!!
        assertTrue("static=true" in original.streamUrl)
        assertEquals("flac", original.codec)
        assertNotNull(original.requiredHeaders["X-Emby-Token"])

        val transcoded = jf.getStream("trk-1", AudioQualityTier.STANDARD).getOrNull()!!
        assertTrue("audioCodec=mp3" in transcoded.streamUrl)
        assertEquals("mp3", transcoded.codec)
    }

    @Test
    fun deezerMarksPreviewsAndRefusesDrmBypassForFullTracks() = runBlocking {
        val http = ProviderHttpClient(
            transport = ProviderHttpTransport { req ->
                when {
                    "search/track" in req.url -> okResponse(
                        req.url,
                        """{"data":[{"id":123,"title":"Hello","duration":200,"isrc":"GB1234567890","artist":{"name":"Adele"},"album":{"id":45,"title":"25","cover_xl":"https://cdn/cover.jpg"}}]}""",
                    )
                    "/track/123" in req.url -> okResponse(
                        req.url,
                        """{"id":123,"title":"Hello","duration":200,"preview":"https://cdns-preview.dzcdn.net/hello.mp3"}""",
                    )
                    else -> okResponse(req.url, "{}", code = 404)
                }
            },
            defaultMaxRetries = 0,
        )
        val dz = DeezerProviderAdapter(http)
        val tracks = dz.searchTracks("Hello").getOrNull()!!
        assertEquals("GB1234567890", tracks.first().isrc)
        assertTrue(tracks.first().isPreviewOnly)

        val fullErr = dz.getStream("123", AudioQualityTier.LOSSLESS).errorOrNull()
        assertIs<ProviderError.DrmProtected>(fullErr)

        val preview = dz.getStream("123", AudioQualityTier.PREVIEW).getOrNull()!!
        assertTrue(preview.isPreview)
        assertEquals(AudioQualityTier.PREVIEW, preview.qualityTier)
    }

    @Test
    fun appleSpotifyKoreanAndBrokerProvidersReportTruthfulCapabilities() = runBlocking {
        // Apple Music preview separation
        val appleHttp = ProviderHttpClient(
            transport = ProviderHttpTransport { req ->
                when {
                    "itunes.apple.com/search" in req.url -> okResponse(
                        req.url,
                        """{"results":[{"trackId":999,"trackName":"Track","artistName":"Artist","collectionName":"Album","trackTimeMillis":180000,"artworkUrl100":"https://is1.mzstatic.com/100x100bb.jpg"}]}""",
                    )
                    "itunes.apple.com/lookup" in req.url -> okResponse(
                        req.url,
                        """{"results":[{"trackId":999,"previewUrl":"https://audio-ssl.itunes.apple.com/preview.m4a"}]}""",
                    )
                    else -> okResponse(req.url, "{}", code = 404)
                }
            },
            defaultMaxRetries = 0,
        )
        val apple = AppleMusicProviderAdapter(appleHttp)
        assertIs<ProviderError.VerificationRequired>(apple.getStream("999", AudioQualityTier.LOSSLESS).errorOrNull())
        val applePreview = apple.getStream("999", AudioQualityTier.PREVIEW).getOrNull()!!
        assertTrue(applePreview.isPreview)

        // Spotify Web metadata-only & auth gate
        val spotify = SpotifyWebProviderAdapter()
        assertEquals(ProviderTestStatus.AUTH_REQUIRED, spotify.testConnection().status)
        assertIs<ProviderError.NotSupported>(spotify.getStream("abc").errorOrNull())

        // Korean HTML parsers
        val bugsHtml = """<table class="trackList"><tbody><tr trackid="555"><td><p class="title"><a href="/track/555">Dynamite</a></p></td><td><p class="artist"><a href="/artist/1">BTS</a></p></td><td><a class="album">BE</a></td><td><a class="thumbnail"><img src="https://image.bugsm.co.kr/album/images/50/1.jpg"></a></td></tr></tbody></table>"""
        val bugsTracks = BugsMusicProviderAdapter.parseSearchHtml(bugsHtml, 10)
        assertEquals(1, bugsTracks.size)
        assertEquals("Dynamite", bugsTracks.first().title)
        assertTrue(bugsTracks.first().artworkUrl!!.contains("/1000/"))
        assertIs<ProviderError.NotSupported>(BugsMusicProviderAdapter().getStream("555").errorOrNull())

        val melonHtml = """<table><tbody><tr><td><input name="input_check" value="777"/></td><td><div class="ellipsis rank01"><a href="javascript:goSongDetail('777')">Butter</a></div></td><td><div id="artistName"><a href="#">BTS</a></div></td></tr></tbody></table>"""
        val melonTracks = MelonMusicProviderAdapter.parseSearchHtml(melonHtml, 10)
        assertEquals(1, melonTracks.size)
        assertEquals("Butter", melonTracks.first().title)
        assertIs<ProviderError.NotSupported>(MelonMusicProviderAdapter().getStream("777").errorOrNull())

        val genieHtml = """<table class="list-wrap"><tbody><tr class="list" songid="888"><td><a class="title">Spring Day</a></td><td><a class="artist">BTS</a></td><td><a class="albumtitle">YNWA</a></td><td><a class="cover"><img src="//image.genie.co.kr/cover.jpg"></a></td></tr></tbody></table>"""
        val genieTracks = GenieMusicProviderAdapter.parseSearchHtml(genieHtml, 10)
        assertEquals(1, genieTracks.size)
        assertEquals("Spring Day", genieTracks.first().title)
        assertEquals("https://image.genie.co.kr/cover.jpg", genieTracks.first().artworkUrl)
        assertIs<ProviderError.NotSupported>(GenieMusicProviderAdapter().getStream("888").errorOrNull())

        // Broker-backed providers report AUTH_REQUIRED when unverified
        assertEquals(ProviderTestStatus.AUTH_REQUIRED, AmazonMusicProviderAdapter().testConnection().status)
        assertEquals(ProviderTestStatus.AUTH_REQUIRED, BeatportProviderAdapter().testConnection().status)
        assertEquals(ProviderTestStatus.AUTH_REQUIRED, TidalProviderAdapter().testConnection().status)
        assertEquals(ProviderTestStatus.AUTH_REQUIRED, QobuzProviderAdapter().testConnection().status)
        assertEquals("12345", BeatportProviderAdapter.cleanId("beatport:12345"))
        assertNull(BeatportProviderAdapter.cleanId("invalid-id"))
    }

    @Test
    fun youTubeAndJioSaavnAdaptersBridgeToMusicSource() = runBlocking {
        val yt = YouTubeMusicProviderAdapter(
            searchFn = { _, f ->
                if (f == SearchFilter.SONGS) {
                    Result.success(
                        listOf(
                            SearchResult.Track(
                                Song(
                                    videoId = "yt1",
                                    title = "Song One",
                                    artist = "Artist One",
                                    thumbnailUrl = null,
                                    durationText = "3:10",
                                    fromAutoplay = false,
                                ),
                            ),
                        ),
                    )
                } else {
                    Result.success(emptyList())
                }
            },
            resolveStreamFn = { "https://rr1.googlevideo.com/audio.webm" },
        )
        val ytBridge = UnifiedMusicSourceBridge(yt)
        assertEquals(1, ytBridge.search("song one").size)
        assertEquals("opus", ytBridge.stream("yt1", StreamRequest.Best)?.format?.codec)

        val jio = JioSaavnProviderAdapter()
        assertTrue(jio.getAvailableQualities().any { it.id == "AAC_320" })
    }
}
