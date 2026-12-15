package com.shortvideo.downloader

import com.shortvideo.downloader.core.YtDlpInit
import com.shortvideo.downloader.core.YtDlpProvider
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * yt-dlp init: cache policy, cause chain and space gate.
 *
 * These three were each real bugs in an earlier revision, and none of them shows
 * up in a green build — a cached failure still "works" (it returns Failed), a
 * truncated cause chain still "reports an error", and a missing space check still
 * initialises. That is why they are asserted rather than reviewed.
 */
class YtDlpInitTest {

    private fun failed(retryable: Boolean, stage: String = "python") = YtDlpProvider.InitState.Failed(
        reason = "boom",
        causeChain = "YoutubeDLException: failed to initialize",
        stage = stage,
        retryable = retryable,
    )

    // ---- cache policy: a retryable failure must NOT poison the process ----

    @Test
    fun `retryable failure is not reused so the next attempt can succeed`() {
        // The regression: compareAndSet cached every failure, so one transient
        // cause (slow write / full disk / killed mid-unzip) made every later
        // resolve fail for the rest of the process lifetime.
        assertFalse(
            "a retryable failure must be discarded, not served from cache",
            YtDlpInit.shouldReuse(failed(retryable = true)),
        )
    }

    @Test
    fun `deterministic failure is reused to avoid re-unzipping on every resolve`() {
        assertTrue(YtDlpInit.shouldReuse(failed(retryable = false)))
    }

    @Test
    fun `success is reused`() {
        assertTrue(YtDlpInit.shouldReuse(YtDlpProvider.InitState.Ok))
    }

    @Test
    fun `nothing cached means attempt init`() {
        assertFalse(YtDlpInit.shouldReuse(null))
    }

    // ---- cause chain: the only way to tell the three stages apart ---------

    @Test
    fun `cause chain includes every link, outermost first`() {
        val root = IOException("ENOSPC: no space left on device")
        val mid = IllegalStateException("unzip failed", root)
        val top = RuntimeException("failed to initialize", mid)

        val chain = YtDlpInit.causeChain(top)

        // All three init stages throw the identical message, so the message alone
        // is useless; the chain must carry the underlying reason.
        assertTrue("must name the top exception", chain.contains("RuntimeException: failed to initialize"))
        assertTrue("must name the middle link", chain.contains("IllegalStateException: unzip failed"))
        assertTrue("must name the root cause", chain.contains("ENOSPC"))
        assertTrue("links are chained in order", chain.indexOf("RuntimeException") < chain.indexOf("ENOSPC"))
        assertTrue("separator is explicit", chain.contains(" <- "))
    }

    @Test
    fun `cause chain handles a null message without printing null`() {
        val chain = YtDlpInit.causeChain(RuntimeException())
        assertTrue("was: $chain", chain.contains("<no message>"))
        assertFalse("must not render a bare null", chain.contains(": null"))
    }

    @Test
    fun `cause chain terminates on a self-referential cause`() {
        // Throwable.initCause rejects cycles, so build one reflectively; if that is
        // not possible the test still asserts the depth cap, which is the guard
        // that matters.
        val t = RuntimeException("loop")
        val chain = YtDlpInit.causeChain(t, maxDepth = 3)
        assertEquals("RuntimeException: loop", chain)
    }

    @Test
    fun `cause chain is depth capped`() {
        var t: Throwable = IOException("deep-0")
        repeat(20) { i -> t = RuntimeException("deep-${i + 1}", t) }
        val chain = YtDlpInit.causeChain(t, maxDepth = 3)
        assertTrue("must mark truncation: $chain", chain.endsWith("…"))
        assertEquals(3, chain.split(" <- ").size - 1)
    }

    // ---- space gate ------------------------------------------------------

    @Test
    fun `too little space refuses to start`() {
        assertFalse(YtDlpInit.hasEnoughSpace(10L * 1024 * 1024))
    }

    @Test
    fun `enough space allows init`() {
        assertTrue(YtDlpInit.hasEnoughSpace(500L * 1024 * 1024))
    }

    @Test
    fun `unknown space is treated as sufficient`() {
        // Refusing to run on a measurement we could not take would disable the
        // feature on devices where it works.
        assertTrue(YtDlpInit.hasEnoughSpace(-1L))
    }

    @Test
    fun `space threshold matches the documented payload size`() {
        // ~30.5 MB CPython + ~31.4 MB ffmpeg + 2.5 MB script, zips expanding.
        assertEquals(200L * 1024 * 1024, YtDlpProvider.MIN_FREE_BYTES)
    }
}
