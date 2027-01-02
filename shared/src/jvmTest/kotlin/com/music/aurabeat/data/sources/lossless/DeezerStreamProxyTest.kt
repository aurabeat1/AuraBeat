package com.music.aurabeat.data.sources.lossless

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

class DeezerStreamProxyTest {

    @Test
    fun `proxy decrypts every third 2048-byte block including ranged seeks`() {
        val trackId = "3135556"
        val keyBytes = DeezerStreamProxy.blowfishKey(trackId)
        val iv = byteArrayOf(0, 1, 2, 3, 4, 5, 6, 7)

        // 4 full 2048-byte blocks + 300-byte partial trailing block (blocks 0 and 3 encrypted).
        val plaintext = ByteArray(2048 * 4 + 300) { i -> ((i * 31 + 7) and 0xFF).toByte() }
        val ciphertext = plaintext.copyOf()
        for (blockIdx in listOf(0, 3)) {
            val cipher = Cipher.getInstance("Blowfish/CBC/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "Blowfish"), IvParameterSpec(iv))
            val enc = cipher.doFinal(plaintext, blockIdx * 2048, 2048)
            System.arraycopy(enc, 0, ciphertext, blockIdx * 2048, 2048)
        }

        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = request.getHeader("Range")
                if (range == null) {
                    return MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "audio/flac")
                        .setHeader("Content-Length", ciphertext.size)
                        .setBody(Buffer().write(ciphertext))
                }
                val match = Regex("""bytes=(\d+)-(\d*)""").find(range)!!
                val start = match.groupValues[1].toInt()
                val end = (match.groupValues[2].toIntOrNull() ?: (ciphertext.size - 1))
                    .coerceAtMost(ciphertext.size - 1)
                val slice = ciphertext.copyOfRange(start, end + 1)
                return MockResponse()
                    .setResponseCode(206)
                    .setHeader("Content-Type", "audio/flac")
                    .setHeader("Content-Range", "bytes $start-$end/${ciphertext.size}")
                    .setHeader("Content-Length", slice.size)
                    .setBody(Buffer().write(slice))
            }
        }
        server.start()
        try {
            val upstream = server.url("/media/test.flac").toString()
            val proxy = DeezerStreamProxy.proxyUrl(upstream, trackId, "TestAgent/1.0")
            val client = OkHttpClient()

            // Full fetch
            client.newCall(Request.Builder().url(proxy).build()).execute().use { resp ->
                assertEquals(200, resp.code)
                assertContentEquals(plaintext, resp.body.bytes())
            }

            // Unaligned mid-stream range spanning block 2 (plain) -> block 3 (encrypted) -> block 4 (partial)
            val start = 2048 * 2 + 123
            val end = 2048 * 4 + 150
            client.newCall(
                Request.Builder().url(proxy).header("Range", "bytes=$start-$end").build(),
            ).execute().use { resp ->
                assertEquals(206, resp.code)
                assertContentEquals(plaintext.copyOfRange(start, end + 1), resp.body.bytes())
            }
        } finally {
            server.shutdown()
        }
    }
}
