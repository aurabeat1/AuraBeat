package com.music.aurabeat.data.sources.lossless

import com.music.aurabeat.data.Http
import com.music.aurabeat.data.TrackLog
import com.music.aurabeat.platform.md5Hex
import okhttp3.Request
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.EOFException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Local loopback HTTP proxy that decrypts Deezer's patterned Blowfish-CBC streams on the fly
 * (every 3rd 2048-byte block, starting at block 0). Supports HTTP `Range` requests with
 * 2048-byte block alignment so ExoPlayer and FFmpeg can stream and seek without downloading the
 * entire file first.
 */
object DeezerStreamProxy {
    private const val TAG = "aurabeat"
    private const val CHUNK_SIZE = 2048
    private const val BLOWFISH_SECRET = "g4el58wc0zvf9na1"
    private val BLOWFISH_IV = byteArrayOf(0, 1, 2, 3, 4, 5, 6, 7)
    private const val MAX_ENTRIES = 64

    private data class Entry(
        val upstreamUrl: String,
        val keyBytes: ByteArray,
        val userAgent: String,
        val createdAt: Long = System.currentTimeMillis(),
    )

    private val entries = ConcurrentHashMap<String, Entry>()
    private val executor = Executors.newCachedThreadPool { r ->
        Thread(r, "aurabeat-deezer-proxy").apply { isDaemon = true }
    }

    @Volatile
    private var serverPort: Int = -1
    private val startLock = Any()

    /** Registers [upstreamUrl] for [trackId] and returns a local loopback URL for the player. */
    fun proxyUrl(upstreamUrl: String, trackId: String, userAgent: String): String {
        val port = ensureStarted()
        if (entries.size >= MAX_ENTRIES) {
            entries.entries.minByOrNull { it.value.createdAt }?.key?.let(entries::remove)
        }
        val token = UUID.randomUUID().toString().replace("-", "")
        entries[token] = Entry(upstreamUrl, blowfishKey(trackId), userAgent)
        return "http://127.0.0.1:$port/stream/$token"
    }

    internal fun blowfishKey(trackId: String): ByteArray {
        val md5 = md5Hex(trackId.trim())
        return ByteArray(16) { i ->
            (md5[i].code xor md5[i + 16].code xor BLOWFISH_SECRET[i].code).toByte()
        }
    }

    /** Decrypts a single 2048-byte Deezer block in place when `blockIndex % 3 == 0`. */
    internal fun decryptBlock(keyBytes: ByteArray, block: ByteArray, length: Int, blockIndex: Long) {
        if (length != CHUNK_SIZE || blockIndex % 3L != 0L) return
        val cipher = Cipher.getInstance("Blowfish/CBC/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "Blowfish"), IvParameterSpec(BLOWFISH_IV))
        val plain = cipher.doFinal(block, 0, CHUNK_SIZE)
        System.arraycopy(plain, 0, block, 0, CHUNK_SIZE)
    }

    private fun ensureStarted(): Int {
        serverPort.takeIf { it > 0 }?.let { return it }
        synchronized(startLock) {
            serverPort.takeIf { it > 0 }?.let { return it }
            val socket = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
            val port = socket.localPort
            serverPort = port
            val acceptThread = Thread({
                while (!socket.isClosed) {
                    runCatching {
                        val client = socket.accept()
                        executor.execute { handleClient(client) }
                    }
                }
            }, "aurabeat-deezer-accept")
            acceptThread.isDaemon = true
            acceptThread.start()
            return port
        }
    }

    private fun handleClient(socket: Socket) {
        socket.use { client ->
            val input = BufferedInputStream(client.getInputStream())
            val output = BufferedOutputStream(client.getOutputStream())
            val requestLine = readLine(input) ?: return
            val parts = requestLine.split(' ')
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val path = parts[1].substringBefore('?')

            var rangeHeader: String? = null
            while (true) {
                val line = readLine(input) ?: break
                if (line.isEmpty()) break
                if (line.startsWith("range:", ignoreCase = true)) {
                    rangeHeader = line.substringAfter(':').trim()
                }
            }

            if (method != "GET" && method != "HEAD") {
                writeError(output, 405, "Method Not Allowed")
                return
            }

            val token = path.removePrefix("/stream/").trim('/')
            val entry = entries[token]
            if (entry == null) {
                writeError(output, 404, "Not Found")
                return
            }

            val (reqStart, reqEnd) = parseRange(rangeHeader)
            val alignedStart = (reqStart / CHUNK_SIZE) * CHUNK_SIZE
            val upstreamRange = when {
                reqStart == 0L && reqEnd == null -> null
                reqEnd != null -> {
                    val alignedEnd = ((reqEnd / CHUNK_SIZE) + 1L) * CHUNK_SIZE - 1L
                    "bytes=$alignedStart-$alignedEnd"
                }
                else -> "bytes=$alignedStart-"
            }

            val upstreamReq = Request.Builder()
                .url(entry.upstreamUrl)
                .header("User-Agent", entry.userAgent)
                .header("Accept-Encoding", "identity")
                .apply { if (upstreamRange != null) header("Range", upstreamRange) }
                .let { if (method == "HEAD" && upstreamRange == null) it.head() else it.get() }
                .build()

            try {
                Http.client.newCall(upstreamReq).execute().use { resp ->
                    if (!resp.isSuccessful && resp.code != 206) {
                        writeError(output, resp.code, resp.message.ifBlank { "Upstream Error" })
                        return
                    }
                    // If the upstream ignored Range and replied 200 OK, decryption must begin at block 0.
                    val effectiveAlignedStart = if (resp.code == 206) alignedStart else 0L
                    val rawContentType = resp.header("Content-Type").orEmpty().lowercase()
                    val contentType = when {
                        rawContentType.startsWith("audio/") -> rawContentType
                        ".mp3" in entry.upstreamUrl.lowercase() -> "audio/mpeg"
                        else -> "audio/flac"
                    }
                    val totalSize = parseTotalLength(resp.header("Content-Range"))
                        ?: resp.header("Content-Length")?.toLongOrNull()?.let { effectiveAlignedStart + it }
                    val skipPrefix = (reqStart - effectiveAlignedStart).toInt().coerceAtLeast(0)

                    val headers = StringBuilder()
                    if (rangeHeader != null && totalSize != null && totalSize > 0L) {
                        val effectiveEnd = (reqEnd ?: (totalSize - 1L)).coerceAtMost(totalSize - 1L)
                        val contentLength = (effectiveEnd - reqStart + 1L).coerceAtLeast(0L)
                        headers.append("HTTP/1.1 206 Partial Content\r\n")
                        headers.append("Content-Range: bytes $reqStart-$effectiveEnd/$totalSize\r\n")
                        headers.append("Content-Length: $contentLength\r\n")
                    } else {
                        headers.append("HTTP/1.1 200 OK\r\n")
                        if (totalSize != null && reqStart == 0L) {
                            headers.append("Content-Length: $totalSize\r\n")
                        }
                    }
                    headers.append("Content-Type: $contentType\r\n")
                    headers.append("Accept-Ranges: bytes\r\n")
                    headers.append("Connection: close\r\n\r\n")
                    output.write(headers.toString().toByteArray(Charsets.US_ASCII))

                    if (method == "HEAD") {
                        output.flush()
                        return
                    }

                    val bodyStream = resp.body.byteStream()
                    val buffer = ByteArray(CHUNK_SIZE)
                    var blockIndex = effectiveAlignedStart / CHUNK_SIZE
                    var remainingToSkip = skipPrefix
                    var remainingToWrite = reqEnd?.let { (it - reqStart + 1L).coerceAtLeast(0L) }

                    while (remainingToWrite == null || remainingToWrite > 0L) {
                        val read = readFullChunk(bodyStream, buffer)
                        if (read <= 0) break
                        decryptBlock(entry.keyBytes, buffer, read, blockIndex)
                        blockIndex++

                        val offset = remainingToSkip.coerceAtMost(read)
                        remainingToSkip -= offset
                        var avail = read - offset
                        if (remainingToWrite != null && avail > remainingToWrite) {
                            avail = remainingToWrite.toInt()
                        }
                        if (avail > 0) {
                            output.write(buffer, offset, avail)
                            if (remainingToWrite != null) remainingToWrite -= avail
                        }
                    }
                    output.flush()
                }
            } catch (e: Exception) {
                TrackLog.d(TAG, "DeezerStreamProxy connection closed: ${e.message}")
            }
        }
    }

    private fun readFullChunk(stream: InputStream, buffer: ByteArray): Int {
        var offset = 0
        while (offset < buffer.size) {
            val n = stream.read(buffer, offset, buffer.size - offset)
            if (n < 0) break
            offset += n
        }
        return offset
    }

    private fun readLine(input: InputStream): String? {
        val sb = StringBuilder()
        var b = input.read()
        if (b < 0) return null
        while (b >= 0) {
            if (b == '\n'.code) break
            if (b != '\r'.code) sb.append(b.toChar())
            b = input.read()
        }
        return sb.toString()
    }

    private fun parseRange(header: String?): Pair<Long, Long?> {
        if (header.isNullOrBlank()) return 0L to null
        val match = Regex("""bytes=(\d+)-(\d*)""", RegexOption.IGNORE_CASE).find(header) ?: return 0L to null
        val start = match.groupValues[1].toLongOrNull() ?: 0L
        val end = match.groupValues[2].toLongOrNull()
        return start to end
    }

    private fun parseTotalLength(contentRange: String?): Long? {
        if (contentRange.isNullOrBlank()) return null
        return contentRange.substringAfter('/', "").trim().toLongOrNull()
    }

    private fun writeError(output: BufferedOutputStream, code: Int, message: String) {
        val body = message.toByteArray(Charsets.UTF_8)
        val header = "HTTP/1.1 $code $message\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
        runCatching {
            output.write(header.toByteArray(Charsets.US_ASCII))
            output.write(body)
            output.flush()
        }
    }
}
