package com.shortvideo.downloader

import com.shortvideo.downloader.download.buildDownloadClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The media client's transport settings, pinned rather than trusted.
 *
 * These flags decide whether a connection that the peer already closed is
 * recoverable, which is invisible at the call site. The resolve-side client has
 * the same assertion next to [com.shortvideo.downloader.core.buildOkHttpClient]:
 * the two are separate clients and *both* had the same defect, so one test each
 * is what keeps them from drifting apart again.
 */
class DownloadClientTest {

    @Test
    fun `the media client retries stale pooled connections`() {
        val client = buildDownloadClient()

        assertTrue(
            "retryOnConnectionFailure(false) made a stale keep-alive socket cost a full " +
                "30 s readTimeout, reported to the user as '网络不可达 / timeout'. " +
                "Measured: one douyin post's mp4 completed while its mp3 failed this way, " +
                "because both downloads share this client's connection pool.",
            client.retryOnConnectionFailure,
        )
    }

    @Test
    fun `redirects stay manual so each hop can be counted`() {
        val client = buildDownloadClient()

        // DownloadEngine follows redirects by hand to enforce MAX_REDIRECTS = 5 and
        // to see the gateway's 302 carrying the real CDN location. Letting OkHttp
        // follow them silently would both hide the hop count and skip the
        // "expired signature" signal that arrives as a redirect target.
        assertFalse("OkHttp must not follow redirects behind the engine's back", client.followRedirects)
        assertFalse("same for SSL redirects", client.followSslRedirects)
    }

    @Test
    fun `a large file is bounded by read timeout, never by a total call timeout`() {
        val client = buildDownloadClient()

        assertEquals(
            "a 0 callTimeout is what lets a big file take as long as it needs; " +
                "readTimeout still catches a socket that stops producing bytes",
            0,
            client.callTimeoutMillis,
        )
        assertEquals("the value the device actually waited out", 30_000, client.readTimeoutMillis)
    }
}
