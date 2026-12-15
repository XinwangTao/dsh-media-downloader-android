package com.shortvideo.downloader

import com.shortvideo.downloader.download.buildDownloadClient
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * What `retryOnConnectionFailure` does and does not cover, measured rather than
 * assumed.
 *
 * It is called a *connection* failure for a reason. OkHttp retries when the
 * connection itself dies before it can be used — a pooled socket the peer already
 * closed, a route that fails to connect. It does **not** retry once the request
 * has been written and the peer simply never answers: that ends in
 * `SocketTimeoutException` after `readTimeout`, and no flag changes it.
 *
 * This matters because the device symptom was `elapsed_ms = 30022` with
 * `hint = SocketTimeoutException` — a read timeout, not an instant EOF. So the
 * flag alone cannot be the fix for that symptom; something above it has to ask
 * again. For the resolve path that is `P1RetryPolicy`; for the download path
 * `DownloadEngine` still had nothing, which is exactly how one post's mp3 failed
 * while its mp4 completed.
 *
 * Both tests below exist to keep that distinction from being flattened into "we
 * set the flag, so we are safe".
 */
class DownloadClientBehaviourTest {

    private lateinit var server: ServerSocket
    private val accepted = AtomicInteger(0)

    @Before
    fun setUp() {
        server = ServerSocket(0)
    }

    @After
    fun tearDown() {
        server.close()
    }

    /**
     * Accepts [connections] connections and answers each one, [behaviour] deciding
     * what the client sees on the way there.
     */
    private fun serve(behaviour: (socket: Socket, index: Int) -> Unit) {
        Thread {
            try {
                while (!server.isClosed) {
                    val socket = server.accept()
                    val index = accepted.incrementAndGet()
                    Thread {
                        socket.use { behaviour(it, index) }
                    }.also { it.isDaemon = true }.start()
                }
            } catch (_: Exception) {
                // Server socket closed by tearDown: expected.
            }
        }.also { it.isDaemon = true }.start()
    }

    private fun consumeRequest(socket: Socket) {
        val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
        while (true) {
            val line = reader.readLine() ?: break
            if (line.isEmpty()) break
        }
    }

    private fun respondOk(socket: Socket) {
        val body = "ok"
        val out: OutputStream = socket.getOutputStream()
        out.write(
            (
                "HTTP/1.1 200 OK\r\n" +
                    "Content-Length: ${body.length}\r\n" +
                    "Connection: keep-alive\r\n\r\n$body"
                ).toByteArray(),
        )
        out.flush()
    }

    private fun clientWith(readTimeoutSeconds: Long): OkHttpClient =
        buildDownloadClient().newBuilder()
            .readTimeout(readTimeoutSeconds, TimeUnit.SECONDS)
            .build()

    // ---- 1. what the flag actually buys ------------------------------------

    @Test
    fun `a peer that closes before its response is NOT retried by the flag alone`() {
        // Request lands, then the socket is closed with no response: the classic
        // stale keep-alive. OkHttp surfaces this as an IOException; it does not
        // silently ask again, because a request may have had side effects.
        serve { socket, _ ->
            consumeRequest(socket)
            socket.close()
        }

        val request = Request.Builder().url("http://127.0.0.1:${server.localPort}/media").build()

        val thrown = runCatching {
            clientWith(2).newCall(request).execute().use { it.code }
        }.exceptionOrNull()

        assertTrue(
            "expected a transport failure, got ${thrown ?: "a response"}",
            thrown != null,
        )
        assertEquals(
            "exactly one attempt: the flag does not turn this into a retry loop",
            1,
            accepted.get(),
        )
    }

    @Test
    fun `a peer that accepts but never answers ends in a read timeout`() {
        // This is the device's shape: the connection is fine, the bytes never come,
        // and the only thing that ends it is readTimeout.
        serve { socket, _ ->
            consumeRequest(socket)
            Thread.sleep(5_000)
        }

        val request = Request.Builder().url("http://127.0.0.1:${server.localPort}/media").build()

        val started = System.currentTimeMillis()
        val thrown = runCatching {
            clientWith(1).newCall(request).execute().use { it.code }
        }.exceptionOrNull()
        val elapsed = System.currentTimeMillis() - started

        assertTrue("expected a timeout, got ${thrown ?: "a response"}", thrown != null)
        assertTrue(
            "must be a timeout, not an early EOF: ${thrown?.javaClass?.simpleName}",
            thrown is java.net.SocketTimeoutException,
        )
        assertTrue("it must actually have waited (${elapsed}ms)", elapsed >= 900)
        assertEquals("and still be a single attempt", 1, accepted.get())
    }

    // ---- 2. so the retry has to live above the client ----------------------

    @Test
    fun `an application-level retry with a fresh call does recover`() {
        // What a caller must do about the two cases above: retry the *call*, not the
        // connection. Proving it here keeps the fix from being "trust the flag".
        serve { socket, index ->
            consumeRequest(socket)
            if (index == 1) socket.close() else respondOk(socket)
        }

        val request = Request.Builder().url("http://127.0.0.1:${server.localPort}/media").build()
        val client = clientWith(2)

        var code = -1
        var body = ""
        repeat(2) { attempt ->
            val failure = runCatching {
                client.newCall(request).execute().use { r ->
                    code = r.code
                    body = r.body?.string() ?: ""
                }
            }.exceptionOrNull()
            if (failure == null && code == 200) return@repeat
            assertTrue("attempt ${attempt + 1} failed: $failure", failure != null)
        }

        assertEquals("the second, fresh call must succeed", 200, code)
        assertEquals("with its body intact", "ok", body)
    }
}
