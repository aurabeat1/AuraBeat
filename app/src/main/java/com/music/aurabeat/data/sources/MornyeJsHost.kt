package com.music.aurabeat.data.sources

import android.content.Context
import android.util.Base64
import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.binding.AsyncFunctionBinding
import com.dokar.quickjs.binding.FunctionBinding
import com.dokar.quickjs.binding.define
import com.music.aurabeat.data.TrackLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Sandboxed QuickJS host for Mornye / SpotiFLAC `.sflx` extensions.
 *
 * Exposes the host globals used by Mornye-Extension-main sources:
 * `registerExtension`, `console`, `http`, `log`, `storage`, `settings`,
 * `utils`, `session`, and `file`.
 */
class MornyeJsHost(
    private val context: Context,
    private val extensionId: String,
    private val manifest: JSONObject,
    private val jsCode: String,
    private val userSettings: Map<String, String>,
    private val sessionBridge: MornyeSessionBridge,
) {
    private val storagePrefix = "mornye_${extensionId}_"
    private val storagePrefs by lazy {
        context.getSharedPreferences("mornye_storage", Context.MODE_PRIVATE)
    }
    private val callMutex = Mutex()
    private var qjs: QuickJs? = null
    private var initialized = false

    private val cookieStore = ConcurrentHashMap<String, List<Cookie>>()
    private val httpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .cookieJar(object : CookieJar {
                override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
                    cookieStore[url.host] = cookies
                }

                override fun loadForRequest(url: HttpUrl): List<Cookie> =
                    cookieStore[url.host].orEmpty()
            })
            .build()
    }

    /** Creates the QuickJS VM, binds host shims, and evaluates the extension script. */
    suspend fun init(): Unit = callMutex.withLock {
        if (initialized) return@withLock
        withContext(Dispatchers.Default) {
            val engine = QuickJs.create(Dispatchers.Default)
            engine.maxStackSize = 512 * 1024L
            try {
                bindNativeBridge(engine)
                engine.evaluate<Unit>(buildHostShims(buildSettingsJson()))
                engine.evaluate<Unit>(jsCode)
                val registered = engine.evaluate<String>("__mornye_ext ? Object.keys(__mornye_ext).join(',') : ''")
                if (registered.isBlank()) {
                    throw IllegalStateException("Extension $extensionId did not call registerExtension()")
                }
                // Call initialize(settings) if the extension provides it.
                engine.evaluate<Unit>(
                    """
                    if (__mornye_ext && typeof __mornye_ext.initialize === 'function') {
                        try {
                            __mornye_ext.initialize({ settings: settings });
                        } catch (e) {
                            log.warn('initialize() failed:', e && e.message ? e.message : String(e));
                        }
                    }
                    """.trimIndent(),
                )
                qjs = engine
                initialized = true
                TrackLog.d(TAG, "Loaded Mornye extension $extensionId exports=[$registered]")
            } catch (e: Throwable) {
                engine.close()
                throw e
            }
        }
    }

    /** Calls the extension's `searchTracks(query, limit)`. */
    suspend fun searchTracks(query: String, limit: Int): JSONObject {
        init()
        val raw = callExtensionFn("searchTracks", listOf(JSONObject.quote(query), limit.toString()))
        return runCatching { JSONObject(raw) }.getOrElse {
            TrackLog.w(TAG, "$extensionId searchTracks returned non-JSON: ${raw.take(200)}")
            JSONObject()
        }
    }

    /** Calls the extension's `getStreamUrl(trackId, quality)`. */
    suspend fun getStreamUrl(trackId: String, quality: String): JSONObject {
        init()
        val raw = callExtensionFn(
            "getStreamUrl",
            listOf(JSONObject.quote(trackId), JSONObject.quote(quality)),
        )
        return runCatching { JSONObject(raw) }.getOrElse {
            JSONObject().apply {
                put("success", false)
                put("error_message", raw.take(300))
            }
        }
    }

    /** Closes the QuickJS VM and releases resources. */
    fun close() {
        qjs?.close()
        qjs = null
        initialized = false
    }

    private suspend fun callExtensionFn(name: String, jsArgs: List<String>): String = callMutex.withLock {
        val engine = qjs ?: throw IllegalStateException("MornyeJsHost not initialized for $extensionId")
        withContext(Dispatchers.Default) {
            val argsList = jsArgs.joinToString(", ")
            engine.evaluate<Unit>(
                """
                var __mornye_result = undefined;
                (async function() {
                    try {
                        var fn = __mornye_ext && __mornye_ext[${JSONObject.quote(name)}];
                        if (typeof fn !== 'function') {
                            __mornye_result = JSON.stringify({ success: false, error_message: '${name} not found' });
                            return;
                        }
                        var r = await fn($argsList);
                        __mornye_result = typeof r === 'string' ? r : JSON.stringify(r === undefined ? null : r);
                    } catch (e) {
                        __mornye_result = JSON.stringify({
                            success: false,
                            error_message: e && e.message ? e.message : String(e)
                        });
                    }
                })();
                """.trimIndent(),
            )
            engine.evaluate<String>("__mornye_result || 'null'")
        }
    }

    private fun buildSettingsJson(): String {
        val obj = JSONObject()
        val defaults = manifest.optJSONArray("settings")
        if (defaults != null) {
            for (i in 0 until defaults.length()) {
                val entry = defaults.optJSONObject(i) ?: continue
                val key = entry.optString("key", "").takeIf { it.isNotBlank() } ?: continue
                val defaultVal = entry.opt("default")
                obj.put(key, userSettings[key] ?: defaultVal ?: "")
            }
        }
        for ((k, v) in userSettings) {
            if (!obj.has(k)) obj.put(k, v)
        }
        return obj.toString()
    }

    private fun bindNativeBridge(engine: QuickJs) {
        engine.define("__mornye_native") {
            function("log", object : FunctionBinding<Unit> {
                override fun invoke(args: Array<Any?>) {
                    val level = args.getOrNull(0)?.toString().orEmpty()
                    val msg = args.getOrNull(1)?.toString().orEmpty()
                    when (level) {
                        "error" -> TrackLog.e(TAG, "[$extensionId] $msg")
                        "warn" -> TrackLog.w(TAG, "[$extensionId] $msg")
                        "info" -> TrackLog.i(TAG, "[$extensionId] $msg")
                        else -> TrackLog.d(TAG, "[$extensionId] $msg")
                    }
                }
            })
            function("httpRequest", object : FunctionBinding<String> {
                override fun invoke(args: Array<Any?>): String {
                    val method = args.getOrNull(0)?.toString() ?: "GET"
                    val url = args.getOrNull(1)?.toString()
                        ?: throw IllegalArgumentException("http requires a URL")
                    val headersJson = args.getOrNull(2)?.toString() ?: "{}"
                    val body = args.getOrNull(3)?.toString()
                    return executeHttpSync(method, url, headersJson, body)
                }
            })
            function("clearCookies", object : FunctionBinding<Unit> {
                override fun invoke(args: Array<Any?>) {
                    val host = args.getOrNull(0)?.toString().orEmpty()
                    if (host.isBlank()) cookieStore.clear() else cookieStore.remove(host)
                }
            })
            function("storageGet", object : FunctionBinding<String> {
                override fun invoke(args: Array<Any?>): String {
                    val key = args.getOrNull(0)?.toString().orEmpty()
                    return storagePrefs.getString("$storagePrefix$key", "") ?: ""
                }
            })
            function("storageSet", object : FunctionBinding<Unit> {
                override fun invoke(args: Array<Any?>) {
                    val key = args.getOrNull(0)?.toString().orEmpty()
                    val value = args.getOrNull(1)?.toString().orEmpty()
                    storagePrefs.edit().putString("$storagePrefix$key", value).apply()
                }
            })
            function("storageRemove", object : FunctionBinding<Unit> {
                override fun invoke(args: Array<Any?>) {
                    val key = args.getOrNull(0)?.toString().orEmpty()
                    storagePrefs.edit().remove("$storagePrefix$key").apply()
                }
            })
            function("digest", object : FunctionBinding<String> {
                override fun invoke(args: Array<Any?>): String {
                    val algo = args.getOrNull(0)?.toString() ?: "SHA-256"
                    val input = args.getOrNull(1)?.toString().orEmpty()
                    return MessageDigest.getInstance(algo)
                        .digest(input.toByteArray(Charsets.UTF_8))
                        .joinToString("") { "%02x".format(it) }
                }
            })
            function("hmacSha1", object : FunctionBinding<String> {
                override fun invoke(args: Array<Any?>): String {
                    val key = args.getOrNull(0)?.toString().orEmpty()
                    val data = args.getOrNull(1)?.toString().orEmpty()
                    val mac = Mac.getInstance("HmacSHA1")
                    mac.init(SecretKeySpec(key.toByteArray(Charsets.UTF_8), "HmacSHA1"))
                    return mac.doFinal(data.toByteArray(Charsets.UTF_8))
                        .joinToString("") { "%02x".format(it) }
                }
            })
            function("base64Decode", object : FunctionBinding<String> {
                override fun invoke(args: Array<Any?>): String {
                    val input = args.getOrNull(0)?.toString().orEmpty()
                    return String(Base64.decode(input, Base64.DEFAULT), Charsets.UTF_8)
                }
            })
            function("urlEncode", object : FunctionBinding<String> {
                override fun invoke(args: Array<Any?>): String =
                    URLEncoder.encode(args.getOrNull(0)?.toString().orEmpty(), "UTF-8")
            })
            function("urlDecode", object : FunctionBinding<String> {
                override fun invoke(args: Array<Any?>): String =
                    URLDecoder.decode(args.getOrNull(0)?.toString().orEmpty(), "UTF-8")
            })
            asyncFunction("sleep", object : AsyncFunctionBinding<Unit> {
                override suspend fun invoke(args: Array<Any?>) {
                    val ms = args.getOrNull(0)?.toString()?.toLongOrNull() ?: 0L
                    if (ms > 0) delay(ms)
                }
            })
            asyncFunction("signedFetch", object : AsyncFunctionBinding<String> {
                override suspend fun invoke(args: Array<Any?>): String {
                    val method = args.getOrNull(0)?.toString() ?: "GET"
                    val path = args.getOrNull(1)?.toString()
                        ?: throw IllegalArgumentException("signedFetch requires path")
                    val body = args.getOrNull(2)?.toString()
                    val headersJson = args.getOrNull(3)?.toString() ?: "{}"
                    val headers = parseHeadersMap(headersJson)
                    return sessionBridge.signedFetch(method, path, body, headers)
                }
            })
            asyncFunction("completeGrant", object : AsyncFunctionBinding<String> {
                override suspend fun invoke(args: Array<Any?>): String {
                    val grant = args.getOrNull(0)?.toString()
                        ?: throw IllegalArgumentException("completeGrant requires grant")
                    sessionBridge.completeGrant(grant)
                    return JSONObject().put("success", true).toString()
                }
            })
            function("fileExists", object : FunctionBinding<Boolean> {
                override fun invoke(args: Array<Any?>): Boolean =
                    File(args.getOrNull(0)?.toString().orEmpty()).exists()
            })
            function("fileSize", object : FunctionBinding<Long> {
                override fun invoke(args: Array<Any?>): Long =
                    File(args.getOrNull(0)?.toString().orEmpty()).length()
            })
            function("fileDelete", object : FunctionBinding<Boolean> {
                override fun invoke(args: Array<Any?>): Boolean =
                    File(args.getOrNull(0)?.toString().orEmpty()).delete()
            })
            function("transformPatternedBlocks", object : FunctionBinding<String> {
                override fun invoke(args: Array<Any?>): String {
                    val inputPath = args.getOrNull(0)?.toString().orEmpty()
                    val outputPath = args.getOrNull(1)?.toString().orEmpty()
                    val key = args.getOrNull(2)?.toString().orEmpty()
                    return decryptPatternedBlocks(inputPath, outputPath, key)
                }
            })
        }
    }

    private fun executeHttpSync(
        method: String,
        url: String,
        headersJson: String,
        body: String?,
    ): String {
        val builder = Request.Builder().url(url)
        var hasUserAgent = false
        parseHeadersMap(headersJson).forEach { (k, v) ->
            builder.header(k, v)
            if (k.equals("user-agent", ignoreCase = true)) hasUserAgent = true
        }
        if (!hasUserAgent) {
            builder.header("User-Agent", DEFAULT_USER_AGENT)
        }
        when (method.uppercase(Locale.ROOT)) {
            "POST" -> builder.post((body ?: "").toRequestBody("application/json; charset=utf-8".toMediaType()))
            "PUT" -> builder.put((body ?: "").toRequestBody("application/json; charset=utf-8".toMediaType()))
            "DELETE" -> builder.delete()
            "HEAD" -> builder.head()
            else -> builder.get()
        }
        return runCatching {
            httpClient.newCall(builder.build()).execute().use { response ->
                val respBody = response.body.string()
                val respHeaders = JSONObject()
                response.headers.names().forEach { name ->
                    respHeaders.put(name.lowercase(Locale.ROOT), response.headers.values(name).joinToString(", "))
                }
                JSONObject().apply {
                    put("status", response.code)
                    put("statusCode", response.code)
                    put("ok", response.isSuccessful)
                    put("body", respBody)
                    put("headers", respHeaders)
                }.toString()
            }
        }.getOrElse { e ->
            JSONObject().apply {
                put("status", 0)
                put("statusCode", 0)
                put("ok", false)
                put("body", "")
                put("error", e.message ?: e.javaClass.simpleName)
            }.toString()
        }
    }

    private fun parseHeadersMap(headersJson: String): Map<String, String> = runCatching {
        val obj = JSONObject(headersJson)
        buildMap {
            val keys = obj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                put(key, obj.optString(key, ""))
            }
        }
    }.getOrDefault(emptyMap())

    private fun decryptPatternedBlocks(inputPath: String, outputPath: String, key: String): String {
        val inputFile = File(inputPath)
        val outputFile = File(outputPath)
        outputFile.parentFile?.mkdirs()

        val keyBytes = key.toByteArray(Charsets.UTF_8)
        require(keyBytes.size == 16) { "Blowfish key must be 16 bytes, got ${keyBytes.size}" }

        val cipher = Cipher.getInstance("Blowfish/ECB/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "Blowfish"))

        val blockSize = 2048
        inputFile.inputStream().use { input ->
            FileOutputStream(outputFile).use { output ->
                val buffer = ByteArray(blockSize)
                var index = 0
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    val chunk = if (read < blockSize) buffer.copyOf(read) else buffer
                    if (index % 2 == 0 && chunk.size % 8 == 0) {
                        output.write(cipher.doFinal(chunk))
                    } else {
                        output.write(chunk)
                    }
                    index++
                }
            }
        }
        return JSONObject().put("success", true).put("path", outputPath).toString()
    }

    private fun buildHostShims(settingsJson: String): String = """
        var __mornye_ext = null;
        function registerExtension(obj) {
            __mornye_ext = obj;
        }

        var settings = $settingsJson;

        var console = {
            log: function() { __mornye_native.log('debug', Array.prototype.join.call(arguments, ' ')); },
            debug: function() { __mornye_native.log('debug', Array.prototype.join.call(arguments, ' ')); },
            info: function() { __mornye_native.log('info', Array.prototype.join.call(arguments, ' ')); },
            warn: function() { __mornye_native.log('warn', Array.prototype.join.call(arguments, ' ')); },
            error: function() { __mornye_native.log('error', Array.prototype.join.call(arguments, ' ')); }
        };

        var log = {
            debug: function() { __mornye_native.log('debug', Array.prototype.join.call(arguments, ' ')); },
            info: function() { __mornye_native.log('info', Array.prototype.join.call(arguments, ' ')); },
            warn: function() { __mornye_native.log('warn', Array.prototype.join.call(arguments, ' ')); },
            error: function() { __mornye_native.log('error', Array.prototype.join.call(arguments, ' ')); }
        };

        var http = {
            get: function(url, headers) {
                return JSON.parse(__mornye_native.httpRequest('GET', String(url), JSON.stringify(headers || {}), null));
            },
            post: function(url, body, headers) {
                var bodyStr = body === undefined || body === null ? '' : (typeof body === 'string' ? body : JSON.stringify(body));
                return JSON.parse(__mornye_native.httpRequest('POST', String(url), JSON.stringify(headers || {}), bodyStr));
            },
            request: function(opts) {
                if (typeof opts === 'string') {
                    return JSON.parse(__mornye_native.httpRequest('GET', opts, '{}', null));
                }
                var method = (opts && opts.method) || 'GET';
                var url = (opts && opts.url) || '';
                var headers = (opts && opts.headers) || {};
                var body = opts && opts.body !== undefined && opts.body !== null
                    ? (typeof opts.body === 'string' ? opts.body : JSON.stringify(opts.body))
                    : null;
                return JSON.parse(__mornye_native.httpRequest(method, String(url), JSON.stringify(headers), body));
            },
            clearCookies: function(host) {
                __mornye_native.clearCookies(host ? String(host) : '');
            }
        };

        var storage = {
            get: function(k) { var v = __mornye_native.storageGet(String(k)); return v === '' ? null : v; },
            set: function(k, v) { __mornye_native.storageSet(String(k), String(v === undefined || v === null ? '' : v)); },
            remove: function(k) { __mornye_native.storageRemove(String(k)); }
        };

        var utils = {
            sha256: function(s) { return __mornye_native.digest('SHA-256', String(s)); },
            md5: function(s) { return __mornye_native.digest('MD5', String(s)); },
            hmacSHA1: function(k, d) { return __mornye_native.hmacSha1(String(k), String(d)); },
            base64Decode: function(s) { return __mornye_native.base64Decode(String(s)); },
            randomUserAgent: function() { return ${JSONObject.quote(DEFAULT_USER_AGENT)}; },
            appUserAgent: function() { return 'Mornye/5.6.0'; },
            appVersion: function() { return '5.6.0'; },
            sleep: function(ms) { return __mornye_native.sleep(Number(ms) || 0); },
            isDownloadCancelled: function() { return false; },
            isRequestCancelled: function() { return false; },
            getResolutionRemainingMs: function() { return 300000; },
            urlEncode: function(s) { return __mornye_native.urlEncode(String(s)); },
            urlDecode: function(s) { return __mornye_native.urlDecode(String(s)); }
        };

        var session = {
            signedFetch: async function(method, path, body, headers) {
                var bodyStr = body === undefined || body === null ? null : (typeof body === 'string' ? body : JSON.stringify(body));
                return JSON.parse(await __mornye_native.signedFetch(String(method), String(path), bodyStr, JSON.stringify(headers || {})));
            },
            completeGrant: async function(grant) {
                return JSON.parse(await __mornye_native.completeGrant(String(grant || '')));
            }
        };

        var file = {
            exists: function(p) { return __mornye_native.fileExists(String(p)); },
            getSize: function(p) { return __mornye_native.fileSize(String(p)); },
            delete: function(p) { return __mornye_native.fileDelete(String(p)); },
            transformPatternedBlocks: function(src, dst, key) {
                return JSON.parse(__mornye_native.transformPatternedBlocks(String(src), String(dst), String(key)));
            }
        };
    """.trimIndent()

    companion object {
        private const val TAG = "aurabeat"
        private const val DEFAULT_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36"
    }
}
