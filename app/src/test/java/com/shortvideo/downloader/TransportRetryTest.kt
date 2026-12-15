package com.shortvideo.downloader

import com.shortvideo.downloader.download.DownloadEngine.BrokenRedirectException
import com.shortvideo.downloader.download.DownloadEngine
import com.shortvideo.downloader.download.withTransportRetry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException

/**
 * The download path's retry rule, pinned without a socket or a device.
 *
 * `retryOnConnectionFailure` cannot carry this rule: it covers a connection that
 * dies before use, not a peer that accepts the connection and never answers. The
 * device hit the second shape (`SocketTimeoutException` after 30 s) on a 471 KB
 * file that never started, which is why one post's mp3 failed while its mp4
 * completed. See `DownloadClientBehaviourTest` for the socket-level proof.
 */
class TransportRetryTest {

    private val noSleep = mutableListOf<Long>()
    private val recorder: (Long) -> Unit = { noSleep.add(it) }

    @Test
    fun `a timeout is retried and the second attempt wins`() {
        var calls = 0

        val result = withTransportRetry(2, 1_100, recorder) { attempt ->
            calls++
            if (attempt == 1) throw SocketTimeoutException("read timed out") else "bytes"
        }

        assertEquals("the retry must produce the second attempt's result", "bytes", result)
        assertEquals("exactly two attempts: one retry, never a loop", 2, calls)
        assertEquals("and it waited the shared gap", listOf(1_100L), noSleep)
    }

    @Test
    fun `it gives up after the allowed attempts and rethrows the real failure`() {
        var calls = 0

        val failure = runCatching {
            withTransportRetry<Unit>(2, 0, recorder) {
                calls++
                throw SocketTimeoutException("read timed out")
            }
        }.exceptionOrNull()

        assertEquals("two attempts total, then stop", 2, calls)
        assertTrue(
            "the caller must see the original failure, not a generic one: $failure",
            failure is SocketTimeoutException,
        )
    }

    @Test
    fun `a single attempt means no retry at all`() {
        var calls = 0
        runCatching {
            withTransportRetry<Unit>(1, 1_100, recorder) {
                calls++
                throw IOException("boom")
            }
        }
        assertEquals(1, calls)
        assertTrue("no waiting when there is no retry", noSleep.isEmpty())
    }

    @Test
    fun `a non-retryable failure is surfaced immediately`() {
        // A 4xx from the gateway is an answer about the link, not a flaky moment:
        // retrying it would only make a dead signed URL take longer to report.
        var calls = 0
        val failure = runCatching {
            withTransportRetry<Unit>(2, 1_100, recorder, isRetryable = { it !is BrokenRedirectException }) {
                calls++
                throw BrokenRedirectException("redirect chain broken")
            }
        }.exceptionOrNull()

        assertEquals("no retry for a terminal answer", 1, calls)
        assertTrue("and no gap slept", noSleep.isEmpty())
        assertTrue(
            "the status must survive so it can map to URL_EXPIRED: $failure",
            failure is BrokenRedirectException,
        )
    }

    @Test
    fun `an interrupted wait becomes an IOException and keeps the interrupt flag`() {
        var calls = 0
        val failure = runCatching {
            withTransportRetry<Unit>(2, 1_100, sleep = { throw InterruptedException("app shutting down") }) {
                calls++
                throw SocketTimeoutException("read timed out")
            }
        }.exceptionOrNull()

        assertEquals(1, calls)
        assertTrue("must not swallow the interruption as a retryable failure: $failure", failure is IOException)
        assertTrue(
            "the thread's interrupt status must be restored so cancellation still works",
            Thread.currentThread().isInterrupted,
        )
        Thread.interrupted() // clear it: the test thread is reused
    }

    @Test
    fun `the shipped numbers are two attempts and the rate-limit gap`() {
        // Same 1100 ms as §7 and as the resolve path: one number for one floor.
        assertEquals("two attempts total: one retry", 2, DownloadEngine.OPEN_ATTEMPTS)
        assertEquals(
            "the retry gap must be the §7 floor itself, not a second number next to it",
            1_100L,
            DownloadEngine.OPEN_RETRY_GAP_MS,
        )
    }

    @Test
    fun `the download path actually routes through the retry helper`() {
        // Pinning the helper alone was not enough: with OPEN_ATTEMPTS forced to 1
        // the suite still passed, because nothing checked that DownloadEngine *uses*
        // it. Reading the source is the same technique LifecycleWiringTest uses for
        // MainActivity — the wiring is the thing under test, not the arithmetic.
        val source = modulePath(
            findRepoRoot(),
            "app/src/main/java/com/shortvideo/downloader/download/DownloadEngine.kt",
        )
        assertTrue("DownloadEngine.kt not found at ${source.path}", source.isFile)
        val text = source.readText()

        assertTrue(
            "openWithRedirects must go through withTransportRetry, otherwise the " +
                "retry rule lives only in a helper nobody calls",
            text.contains("withTransportRetry("),
        )
        assertTrue(
            "and it must pass the shared constants rather than literals of its own",
            text.contains("attempts = OPEN_ATTEMPTS") && text.contains("gapMs = OPEN_RETRY_GAP_MS"),
        )
        assertTrue(
            "a broken redirect chain must be excluded, or a dead link is retried for nothing",
            text.contains("isRetryable = { e -> e !is BrokenRedirectException }"),
        )
    }

    /** Same marker as InputFixtureTest: the contract plus the corpus. */
    private fun findRepoRoot(): java.io.File {
        var dir: java.io.File? = java.io.File(System.getProperty("user.dir")).absoluteFile
        while (dir != null) {
            if (java.io.File(dir, "contracts/CONTRACT.md").exists() &&
                java.io.File(dir, "fixtures/input").isDirectory
            ) {
                return dir
            }
            dir = dir.parentFile
        }
        throw AssertionError("cannot locate repo root from ${System.getProperty("user.dir")}")
    }
}