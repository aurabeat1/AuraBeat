package com.music.aurabeat.desktop

import com.music.aurabeat.data.model.Song
import com.music.aurabeat.data.sources.SourceHealth
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.graalvm.polyglot.Context
import org.graalvm.polyglot.HostAccess
import org.graalvm.polyglot.io.IOAccess
import org.graalvm.polyglot.proxy.ProxyExecutable
import java.io.File
import java.io.FileOutputStream
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.MessageDigest
import java.time.Duration
import java.util.Base64
import java.util.Locale
import java.util.zip.ZipFile
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Desktop counterpart of Android's `MornyeExtensionSource` — loads `.sflx` packages and runs
 * their JavaScript inside GraalVM's JS engine for online playback.
 */
internal object DesktopMornyeExtensionSource {
    private val json = Json { ignoreUnknownKeys = true }
    private val loadedExtensions = mutableMapOf<String, MornyeExtensionInstance>()
    private val lock = Mutex()

    private val dataDir: File
        get() = File(System.getProperty("user.home"), ".aurabeat/mornye_extensions").apply { mkdirs() }

    /** Loads a `.sflx` archive and returns its parsed `manifest.json` and `index.js`. */
    suspend fun loadSflx(sflxFile: File): Pair<JsonObject, String> = withContext(Dispatchers.IO) {
        var manifestJson: String? = null
        var jsCode: String? = null

        ZipFile(sflxFile).use { zip ->
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                when (entry.name.substringAfterLast('/')) {
                    "manifest.json" -> manifestJson = zip.getInputStream(entry).bufferedReader().use { it.readText() }
                    "index.js" -> jsCode = zip.getInputStream(entry).bufferedReader().use { it.readText() }
                }
            }
        }

        val manifestText = manifestJson?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("No manifest.json in ${sflxFile.name}")
        val scriptText = jsCode?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("No index.js in ${sflxFile.name}")

        json.parseToJsonElement(manifestText).jsonObject to scriptText
    }

    private suspend fun getInstance(config: DesktopSourceConfig): MornyeExtensionInstance = lock.withLock {
        loadedExtensions.getOrPut(config.id) {
            val sflxFile = resolveSflxFile(config)
                ?: throw IllegalStateException("No .sflx file found for ${config.displayName}")
            val (manifest, jsCode) = loadSflx(sflxFile)
            MornyeExtensionInstance(config, manifest, jsCode, File(dataDir, config.id))
        }
    }

    private fun resolveSflxFile(config: DesktopSourceConfig): File? {
        val configured = config.baseUrl.takeIf { it.isNotBlank() }?.let(::File)
        if (configured != null && configured.isFile && configured.extension.equals("sflx", ignoreCase = true)) {
            return configured
        }
        if (configured != null && configured.isDirectory) {
            return configured.listFiles { f -> f.isFile && f.extension.equals("sflx", ignoreCase = true) }
                ?.firstOrNull()
        }
        val localDir = File(dataDir, config.id)
        val direct = File(localDir, "${config.id}.sflx")
        if (direct.isFile) return direct
        return localDir.listFiles { f -> f.isFile && f.extension.equals("sflx", ignoreCase = true) }
            ?.firstOrNull()
    }

    /** Searches tracks using the extension. */
    suspend fun matches(config: DesktopSourceConfig, song: Song): List<Song> = withContext(Dispatchers.IO) {
        if (song.title.isBlank()) return@withContext emptyList()
        runCatching { getInstance(config).search(song.title, 25) }.getOrDefault(emptyList())
    }

    /** Resolves an online playback stream URL for the track. */
    suspend fun stream(config: DesktopSourceConfig, song: Song, quality: String?): Result<DesktopStream?> =
        withContext(Dispatchers.IO) {
            runCatching {
                val trackId = parseTrackId(song.videoId) ?: return@runCatching null
                getInstance(config).getStreamUrl(trackId, quality ?: "LOSSLESS")
            }
        }

    fun parseTrackId(videoId: String): String? {
        if (!videoId.startsWith("mornye:")) return null
        return videoId.substringAfter(':', "").substringAfter(':', "").takeIf { it.isNotBlank() }
    }

    fun trackId(configId: String, trackId: String): String = "mornye:$configId:$trackId"
}

private class MornyeExtensionInstance(
    private val config: DesktopSourceConfig,
    private val manifest: JsonObject,
    private val jsCode: String,
    private val extDir: File,
) : AutoCloseable {
    private val json = Json { ignoreUnknownKeys = true }
    private val client = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(20))
        .followRedirects(HttpClient.Redirect.NORMAL)
        .build()
    private val context: Context = Context.newBuilder("js")
        .allowHostAccess(HostAccess.ALL)
        .allowIO(IOAccess.NONE)
        .build()
    private val storage = mutableMapOf<String, String>()
    private var loaded = false

    init {
        extDir.mkdirs()
        setupBindings()
        context.eval("js", jsCode)
        val keys = context.eval("js", "__mornye_ext ? Object.keys(__mornye_ext).join(',') : ''").asString()
        if (keys.isBlank()) {
            context.close()
            throw IllegalStateException("Extension ${config.displayName} did not call registerExtension()")
        }
        context.eval(
            "js",
            """
            if (__mornye_ext && typeof __mornye_ext.initialize === 'function') {
                try { __mornye_ext.initialize({ settings: settings }); } catch (e) {}
            }
            """.trimIndent(),
        )
        loaded = true
    }

    private fun setupBindings() {
        val bindings = context.getBindings("js")
        bindings.putMember(
            "__mornye_http",
            ProxyExecutable { args ->
                val method = args.getOrNull(0)?.asString() ?: "GET"
                val url = args.getOrNull(1)?.asString().orEmpty()
                val headersJson = args.getOrNull(2)?.asString() ?: "{}"
                val body = args.getOrNull(3)?.takeUnless { it.isNull }?.asString()
                executeHttp(method, url, parseHeaders(headersJson), body)
            },
        )
        bindings.putMember(
            "__mornye_log",
            ProxyExecutable { args ->
                val level = args.getOrNull(0)?.asString() ?: "info"
                val msg = args.getOrNull(1)?.asString().orEmpty()
                if (level == "error" || level == "warn") {
                    System.err.println("[Mornye:${config.id}] $msg")
                } else {
                    println("[Mornye:${config.id}] $msg")
                }
                null
            },
        )
        bindings.putMember(
            "__mornye_storage_get",
            ProxyExecutable { args -> storage[args.getOrNull(0)?.asString().orEmpty()] ?: "" },
        )
        bindings.putMember(
            "__mornye_storage_set",
            ProxyExecutable { args ->
                storage[args.getOrNull(0)?.asString().orEmpty()] = args.getOrNull(1)?.asString().orEmpty()
                null
            },
        )
        bindings.putMember(
            "__mornye_storage_remove",
            ProxyExecutable { args ->
                storage.remove(args.getOrNull(0)?.asString().orEmpty())
                null
            },
        )
        bindings.putMember(
            "__mornye_digest",
            ProxyExecutable { args ->
                val algo = args.getOrNull(0)?.asString() ?: "SHA-256"
                val input = args.getOrNull(1)?.asString().orEmpty()
                MessageDigest.getInstance(algo).digest(input.toByteArray(Charsets.UTF_8))
                    .joinToString("") { "%02x".format(it) }
            },
        )
        bindings.putMember(
            "__mornye_hmac_sha1",
            ProxyExecutable { args ->
                val key = args.getOrNull(0)?.asString().orEmpty()
                val data = args.getOrNull(1)?.asString().orEmpty()
                val mac = Mac.getInstance("HmacSHA1")
                mac.init(SecretKeySpec(key.toByteArray(Charsets.UTF_8), "HmacSHA1"))
                mac.doFinal(data.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
            },
        )
        bindings.putMember(
            "__mornye_b64_decode",
            ProxyExecutable { args ->
                String(Base64.getDecoder().decode(args.getOrNull(0)?.asString().orEmpty()), Charsets.UTF_8)
            },
        )
        bindings.putMember(
            "__mornye_url_encode",
            ProxyExecutable { args -> URLEncoder.encode(args.getOrNull(0)?.asString().orEmpty(), "UTF-8") },
        )
        bindings.putMember(
            "__mornye_url_decode",
            ProxyExecutable { args -> URLDecoder.decode(args.getOrNull(0)?.asString().orEmpty(), "UTF-8") },
        )
        bindings.putMember(
            "__mornye_transform",
            ProxyExecutable { args ->
                decryptPatternedBlocks(
                    args.getOrNull(0)?.asString().orEmpty(),
                    args.getOrNull(1)?.asString().orEmpty(),
                    args.getOrNull(2)?.asString().orEmpty(),
                )
            },
        )

        val settingsJson = buildSettingsJson()
        context.eval(
            "js",
            """
            var __mornye_ext = null;
            function registerExtension(obj) { __mornye_ext = obj; }
            var settings = $settingsJson;
            var console = {
                log: function() { __mornye_log('debug', Array.prototype.join.call(arguments, ' ')); },
                debug: function() { __mornye_log('debug', Array.prototype.join.call(arguments, ' ')); },
                info: function() { __mornye_log('info', Array.prototype.join.call(arguments, ' ')); },
                warn: function() { __mornye_log('warn', Array.prototype.join.call(arguments, ' ')); },
                error: function() { __mornye_log('error', Array.prototype.join.call(arguments, ' ')); }
            };
            var log = {
                debug: function() { __mornye_log('debug', Array.prototype.join.call(arguments, ' ')); },
                info: function() { __mornye_log('info', Array.prototype.join.call(arguments, ' ')); },
                warn: function() { __mornye_log('warn', Array.prototype.join.call(arguments, ' ')); },
                error: function() { __mornye_log('error', Array.prototype.join.call(arguments, ' ')); }
            };
            var http = {
                get: function(url, headers) { return JSON.parse(__mornye_http('GET', String(url), JSON.stringify(headers || {}), null)); },
                post: function(url, body, headers) {
                    var b = body === undefined || body === null ? '' : (typeof body === 'string' ? body : JSON.stringify(body));
                    return JSON.parse(__mornye_http('POST', String(url), JSON.stringify(headers || {}), b));
                },
                request: function(opts) {
                    if (typeof opts === 'string') return JSON.parse(__mornye_http('GET', opts, '{}', null));
                    var b = opts && opts.body !== undefined && opts.body !== null
                        ? (typeof opts.body === 'string' ? opts.body : JSON.stringify(opts.body)) : null;
                    return JSON.parse(__mornye_http((opts && opts.method) || 'GET', String((opts && opts.url) || ''), JSON.stringify((opts && opts.headers) || {}), b));
                },
                clearCookies: function() {}
            };
            var storage = {
                get: function(k) { var v = __mornye_storage_get(String(k)); return v === '' ? null : v; },
                set: function(k, v) { __mornye_storage_set(String(k), String(v === undefined || v === null ? '' : v)); },
                remove: function(k) { __mornye_storage_remove(String(k)); }
            };
            var utils = {
                sha256: function(s) { return __mornye_digest('SHA-256', String(s)); },
                md5: function(s) { return __mornye_digest('MD5', String(s)); },
                hmacSHA1: function(k, d) { return __mornye_hmac_sha1(String(k), String(d)); },
                base64Decode: function(s) { return __mornye_b64_decode(String(s)); },
                randomUserAgent: function() { return 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36'; },
                appUserAgent: function() { return 'Mornye/5.6.0'; },
                appVersion: function() { return '5.6.0'; },
                sleep: function() {},
                isDownloadCancelled: function() { return false; },
                isRequestCancelled: function() { return false; },
                getResolutionRemainingMs: function() { return 300000; },
                urlEncode: function(s) { return __mornye_url_encode(String(s)); },
                urlDecode: function(s) { return __mornye_url_decode(String(s)); }
            };
            var session = {
                signedFetch: function() {
                    return { status: 501, ok: false, body: JSON.stringify({ error: 'signedSession requires Android/Desktop ZarzSession bridge' }) };
                },
                completeGrant: function() {
                    return { success: false, error: 'signedSession requires Android/Desktop ZarzSession bridge' };
                }
            };
            var file = {
                exists: function() { return false; },
                getSize: function() { return 0; },
                delete: function() { return false; },
                transformPatternedBlocks: function(s, d, k) { return JSON.parse(__mornye_transform(String(s), String(d), String(k))); }
            };
            """.trimIndent(),
        )
    }

    private fun buildSettingsJson(): String = buildJsonObject {
        val defaults = manifest["settings"] as? JsonArray
        defaults?.forEach { elem ->
            val obj = elem as? JsonObject ?: return@forEach
            val key = obj["key"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return@forEach
            val userValue = when (key) {
                "api_key" -> config.apiKey.takeIf { it.isNotBlank() }
                "userAgent" -> config.userAgent.takeIf { it.isNotBlank() }
                else -> null
            }
            if (userValue != null) {
                put(key, userValue)
            } else {
                obj["default"]?.let { put(key, it) } ?: put(key, "")
            }
        }
    }.toString()

    private fun parseHeaders(headersJson: String): Map<String, String> = runCatching {
        json.parseToJsonElement(headersJson).jsonObject.mapValues { it.value.jsonPrimitive.contentOrNull.orEmpty() }
    }.getOrDefault(emptyMap())

    private fun executeHttp(
        method: String,
        url: String,
        headers: Map<String, String>,
        body: String?,
    ): String = runCatching {
        val builder = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(30))
        if (headers.keys.none { it.equals("user-agent", ignoreCase = true) }) {
            builder.header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36")
        }
        headers.forEach { (k, v) -> runCatching { builder.header(k, v) } }
        val publisher = if (body == null) HttpRequest.BodyPublishers.noBody() else HttpRequest.BodyPublishers.ofString(body)
        when (method.uppercase(Locale.ROOT)) {
            "POST" -> builder.POST(publisher)
            "PUT" -> builder.PUT(publisher)
            "DELETE" -> builder.DELETE()
            "HEAD" -> builder.method("HEAD", HttpRequest.BodyPublishers.noBody())
            else -> builder.GET()
        }
        val response = client.send(builder.build(), HttpResponse.BodyHandlers.ofString())
        buildJsonObject {
            put("status", response.statusCode())
            put("statusCode", response.statusCode())
            put("ok", response.statusCode() in 200..299)
            put("body", response.body())
        }.toString()
    }.getOrElse { e ->
        buildJsonObject {
            put("status", 0)
            put("statusCode", 0)
            put("ok", false)
            put("body", "")
            put("error", e.message ?: e.javaClass.simpleName)
        }.toString()
    }

    private fun decryptPatternedBlocks(inputPath: String, outputPath: String, key: String): String {
        val keyBytes = key.toByteArray(Charsets.UTF_8)
        require(keyBytes.size == 16) { "Blowfish key must be 16 bytes" }
        val cipher = Cipher.getInstance("Blowfish/ECB/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "Blowfish"))
        val inputFile = File(inputPath)
        val outputFile = File(outputPath)
        outputFile.parentFile?.mkdirs()
        inputFile.inputStream().use { input ->
            FileOutputStream(outputFile).use { output ->
                val buffer = ByteArray(2048)
                var idx = 0
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    val chunk = if (read < 2048) buffer.copyOf(read) else buffer
                    if (idx % 2 == 0 && chunk.size % 8 == 0) output.write(cipher.doFinal(chunk)) else output.write(chunk)
                    idx++
                }
            }
        }
        return buildJsonObject { put("success", true); put("path", outputPath) }.toString()
    }

    fun search(query: String, limit: Int): List<Song> {
        if (!loaded) return emptyList()
        val encodedQuery = json.encodeToString(kotlinx.serialization.serializer<String>(), query)
        val raw = context.eval("js", "JSON.stringify(__mornye_ext.searchTracks($encodedQuery, $limit))").asString()
        val root = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return emptyList()
        val tracks = root["tracks"] as? JsonArray ?: return emptyList()
        return tracks.mapNotNull { elem ->
            val t = elem as? JsonObject ?: return@mapNotNull null
            val id = t.str("id").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val title = t.str("title").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val artist = t.str("artist").ifBlank { "Unknown Artist" }
            val album = t.str("album").ifBlank { null }
            val cover = t.str("albumCover").ifBlank { t.str("cover").ifBlank { t.str("coverUrl") } }.ifBlank { null }
            val durationSec = t["duration"]?.jsonPrimitive?.intOrNull?.takeIf { it > 0 }
            val explicit = t["explicit"]?.jsonPrimitive?.booleanOrNull ?: false
            val hiRes = t["isHiRes"]?.jsonPrimitive?.booleanOrNull ?: false
            val dolby = t["isDolbyAtmos"]?.jsonPrimitive?.booleanOrNull ?: false
            Song(
                videoId = DesktopMornyeExtensionSource.trackId(config.id, id),
                title = title,
                artist = artist,
                albumName = album,
                thumbnailUrl = cover,
                durationText = durationSec?.let { "${it / 60}:${(it % 60).toString().padStart(2, '0')}" },
                sourceHiRes = !dolby && hiRes,
                isExplicit = explicit,
            )
        }
    }

    fun getStreamUrl(trackId: String, quality: String): DesktopStream? {
        if (!loaded) return null
        val encodedId = json.encodeToString(kotlinx.serialization.serializer<String>(), trackId)
        val encodedQ = json.encodeToString(kotlinx.serialization.serializer<String>(), quality)
        val raw = context.eval("js", "JSON.stringify(__mornye_ext.getStreamUrl($encodedId, $encodedQ))").asString()
        val root = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return null
        if (root["success"]?.jsonPrimitive?.booleanOrNull != true) return null
        val streaming = root["streamingUrl"] as? JsonObject ?: return null
        val url = streaming.str("url").takeIf { it.isNotBlank() } ?: return null
        val contentType = streaming.str("contentType")
        val isHls = streaming["isHls"]?.jsonPrimitive?.booleanOrNull == true || url.contains(".m3u8", ignoreCase = true)
        val headers = (streaming["headers"] as? JsonObject)
            ?.mapValues { it.value.jsonPrimitive.contentOrNull.orEmpty() }
            .orEmpty()
        val codec = contentType.substringAfterLast('/').substringBefore(';').trim().lowercase(Locale.ROOT)
            .takeIf { it.isNotEmpty() }
            ?: if (isHls) "aac" else if (quality == "DOLBY_ATMOS") "eac3-joc" else if (quality == "LOSSLESS" || quality == "HI_RES") "flac" else "mp4"
        return DesktopStream(
            url = url,
            format = DesktopStreamFormat(
                codec = codec,
                kbps = if (quality == "LOSSLESS" || quality == "HI_RES") 1411 else if (quality == "HIGH") 320 else 128,
            ),
            headers = headers,
            sourceId = config.id,
            isDolbyAtmos = quality == "DOLBY_ATMOS",
            transport = if (isHls) "hls" else null,
        )
    }

    private fun JsonObject.str(key: String): String =
        this[key]?.let { runCatching { it.jsonPrimitive.contentOrNull }.getOrNull() }.orEmpty()

    suspend fun health(): SourceHealth = withContext(Dispatchers.IO) {
        try {
            if (!loaded) {
                SourceHealth.Unreachable("Extension not loaded")
            } else {
                // Check if extension requires authentication
                val requiresAuth = manifest["requiresAuth"]?.jsonPrimitive?.booleanOrNull == true
                val authConfig = manifest["auth"] as? JsonObject
                val authType = authConfig?["type"]?.jsonPrimitive?.contentOrNull

                if (requiresAuth && authType == "session") {
                    // For session-based auth (ZarzSession), we can't verify here without the bridge
                    // Return Ok but the actual auth check will happen when trying to use it
                    SourceHealth.Ok("Ready (requires browser verification)")
                } else if (requiresAuth) {
                    SourceHealth.Rejected("Requires authentication")
                } else {
                    SourceHealth.Ok("Ready")
                }
            }
        } catch (e: Exception) {
            SourceHealth.Unreachable(e.message ?: "Failed to load extension")
        }
    }

    override fun close() {
        context.close()
    }
}
