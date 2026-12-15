package com.shortvideo.downloader

import com.shortvideo.downloader.core.ChainRetryPolicy
import com.shortvideo.downloader.core.ErrorCode
import com.shortvideo.downloader.core.dbl
import com.shortvideo.downloader.core.str
import com.shortvideo.downloader.core.FormPoster
import com.shortvideo.downloader.core.PostResult
import com.shortvideo.downloader.core.ResolveOutcome
import com.shortvideo.downloader.core.Resolver
import com.shortvideo.downloader.core.ResponseText
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Input extraction: the first step of the pipeline, and the one most likely to
 * be wrong because the "link" users supply is usually not a link.
 *
 * These tests are offline by construction: the resolver is given a poster that
 * fails the test if it is ever called, so "0 requests" is asserted, not assumed.
 */
class ResponseTextTest {

    private object NoNetwork : FormPoster {
        override suspend fun postForm(host: String, endpoint: String, q: String, timeoutMs: Int): PostResult {
            throw AssertionError("pre-flight must not issue requests, but POST $host$endpoint was attempted")
        }
    }

    private val douyinUrl = "https://v.douyin.com/wbFtQ58c5NI/"

    /** Verbatim shape of a Douyin share blob (the thing users actually paste). */
    private val shareBlob =
        "5.89 复制打开抖音，看看【The wang的作品】大肥鱼AI助力，一张图就能画PCB✨ " +
            "$douyinUrl :6pm 05/26 Q@K.Ji kcN:/"

    // ---- 1. plain URL: passes through unchanged ----------------------------

    @Test
    fun `plain url is returned unchanged`() {
        assertEquals(douyinUrl, ResponseText.firstUrl(douyinUrl))
        assertTrue(ResponseText.isHttpUrl(douyinUrl))
        // Identity matters: source_url is the user's link, not a normalised one.
        assertEquals(
            "https://x.com/0xKapri/status/2128999229636891005",
            ResponseText.firstUrl("https://x.com/0xKapri/status/2128999229636891005"),
        )
    }

    // ---- 2. share blob: the URL is extracted, cleanly ----------------------

    @Test
    fun `share blob yields the link with no trailing noise`() {
        val url = ResponseText.firstUrl(shareBlob)
        assertEquals(douyinUrl, url)
        // The " :6pm" tail must not survive, and no stray whitespace either.
        assertTrue(!url!!.contains(" "))
        assertTrue(!url.contains("6pm"))
        assertEquals(url, url.trim())
        assertTrue(ResponseText.isHttpUrl(url))
    }

    @Test
    fun `url followed by chinese punctuation is trimmed`() {
        assertEquals(douyinUrl, ResponseText.firstUrl("看这个 $douyinUrl。"))
        assertEquals(douyinUrl, ResponseText.firstUrl("$douyinUrl）"))
        assertEquals(douyinUrl, ResponseText.firstUrl("${douyinUrl}，"))
    }

    @Test
    fun `url characters that are part of the url are not trimmed`() {
        // A trailing slash is part of the path on purpose; trimming it would
        // change the resource the CDN sees.
        assertEquals(douyinUrl, ResponseText.firstUrl("看这个 $douyinUrl"))
        assertEquals(
            "https://x.com/u/status/2129?ref=abc&tag=1",
            ResponseText.firstUrl("https://x.com/u/status/2129?ref=abc&tag=1"),
        )
    }

    // ---- 3. no link at all: null, and zero requests -----------------------

    @Test
    fun `text without a link yields nothing`() {
        assertNull(ResponseText.firstUrl("这不是一个链接"))
        assertNull(ResponseText.firstUrl(""))
        assertNull(ResponseText.firstUrl(null))
        // "https://" with no host is not a link either.
        assertNull(ResponseText.firstUrl("https://"))
        assertTrue(!ResponseText.isHttpUrl("https://"))
        assertTrue(!ResponseText.looksLikeLink("帮我下载一下那个视频"))
    }

    @Test
    fun `empty or linkless input is rejected before any request`() {
        val resolver = Resolver(measurements = null, http = NoNetwork, snapshotSink = null)
        for (input in listOf("", "   ", "这不是一个链接", "5.89 复制打开抖音，看看【作品】")) {
            val outcome = runBlocking { resolver.resolveLive(input) }
            val err = (outcome as? ResolveOutcome.Err)?.error
                ?: throw AssertionError("expected INVALID_URL for [$input]")
            assertEquals("code for [$input]", ErrorCode.INVALID_URL, err.code)
            assertTrue("retryable must be false for [$input]", !err.retryable)
            assertEquals("failure_stage for [$input]", "resolve", err.failureStage)
            // The envelope must say a request was NOT spent, and keep the raw
            // input so the user can see what was rejected.
            assertEquals(0.0, err.details?.dbl("requests"))
            assertTrue(err.details?.str("input") == input)
        }
    }

    @Test
    fun `share blob reaches the network layer as a link (not as a blob)`() {
        // The poster records what it was asked to search for, then rejects the
        // request with a transport error: the point here is the *q* value.
        var seen: String? = null
        val recording = object : FormPoster {
            override suspend fun postForm(host: String, endpoint: String, q: String, timeoutMs: Int): PostResult {
                seen = q
                throw java.io.IOException("offline in unit test")
            }
        }
        // Chain retry waits a real second by default; neutralised here because
        // this test is about *what* is sent, not about §3.3's retry timing.
        val resolver = Resolver(
            measurements = null,
            http = recording,
            snapshotSink = null,
            chainRetry = ChainRetryPolicy(backoffMs = 0),
        )
        runBlocking { resolver.resolveLive(shareBlob) }
        assertEquals(
            "the resolver must query the extracted link, never the raw share text",
            douyinUrl,
            seen,
        )
    }

    // ---- Java-vs-JS separator traps (measured, not assumed) ----------------

    @Test
    fun `ideographic space ends the url - Java backslash-s does not cover it`() {
        // Java's \s is ASCII-only, so this case only passes because the separator
        // class names U+3000 explicitly.
        val url = ResponseText.firstUrl("https://v.douyin.com/abc\u3000后面的话")
        assertEquals("https://v.douyin.com/abc", url)
        assertTrue(!url!!.contains('\u3000'))
    }

    @Test
    fun `nbsp ends the url`() {
        val url = ResponseText.firstUrl("https://v.douyin.com/abc\u00a0tail")
        assertEquals("https://v.douyin.com/abc", url)
        assertTrue(!url!!.contains('\u00a0'))
    }

    @Test
    fun `zero width space ends the url`() {
        val url = ResponseText.firstUrl("https://v.douyin.com/abc\u200btail")
        assertEquals("https://v.douyin.com/abc", url)
    }

    @Test
    fun `url glued to cjk text is cut at the first cjk character`() {
        val url = ResponseText.firstUrl("看这个https://v.douyin.com/abc好继续")
        assertEquals("https://v.douyin.com/abc", url)
    }

    @Test
    fun `html space entities are normalised before matching`() {
        // Escaped share text ships `&nbsp;` where a space should be.
        assertEquals("https://v.douyin.com/abc", ResponseText.firstUrl("https://v.douyin.com/abc&nbsp;tail"))
        assertEquals("https://v.douyin.com/abc", ResponseText.firstUrl("https://v.douyin.com/abc&#160;tail"))
    }

    @Test
    fun `a trailing dot is trimmed because share copy ends sentences`() {
        // Matches the Node plugin's TRAILING_PUNCTUATION: keeping the dot turns
        // the request into a 404, and no platform URL ends with a bare dot.
        assertEquals("https://example.com/file.mp4", ResponseText.firstUrl("https://example.com/file.mp4."))
        assertEquals("https://v.douyin.com/abc", ResponseText.firstUrl("https://v.douyin.com/abc。"))
    }

    @Test
    fun `extraction kind distinguishes direct from embedded`() {
        assertEquals(ResponseText.Extraction.DIRECT, ResponseText.extract(douyinUrl).extraction)
        assertEquals(ResponseText.Extraction.EMBEDDED, ResponseText.extract(shareBlob).extraction)
        assertEquals(ResponseText.Extraction.NONE, ResponseText.extract("没有链接").extraction)
        // The raw text is always preserved for display/audit.
        assertEquals(shareBlob, ResponseText.extract(shareBlob).raw)
    }
    // ---- URL-context entity decoding (one layer, no guessing) --------------
    //
    // The last two cases are the anti-regression pair: if anyone "simplifies"
    // this by reusing Text.decodeEntities (recursive, wide named table), both go
    // red — because that would make `&amp;amp;` decode twice and start rewriting
    // `&copy;` into `©` inside a URL.

    @Test
    fun `ampersand entities decode to a real ampersand`() {
        assertEquals("https://x.com/a?b=1&c=2", ResponseText.firstUrl("https://x.com/a?b=1&amp;c=2"))
        assertEquals("https://x.com/a?b=1&c=2", ResponseText.firstUrl("https://x.com/a?b=1&#38;c=2"))
        assertEquals("https://x.com/a?b=1&c=2", ResponseText.firstUrl("https://x.com/a?b=1&#x26;c=2"))
        // Uppercase X in the hex form is legal and must work too.
        assertEquals("https://x.com/a?b=1&c=2", ResponseText.firstUrl("https://x.com/a?b=1&#X26;c=2"))
    }

    @Test
    fun `ampersand entity inside share text still ends at the right place`() {
        assertEquals("https://x.com/a?b=1&c=2", ResponseText.firstUrl("https://x.com/a?b=1&amp;c=2 看看"))
    }

    @Test
    fun `only one decoding layer - double escaped ampersand stays escaped`() {
        // One layer is the contract: `&amp;amp;` becomes the literal `&amp;`.
        // No equivalence class is invented for how deep escaping "really" goes.
        assertEquals("https://x.com/a?b=1&amp;c=2", ResponseText.firstUrl("https://x.com/a?b=1&amp;amp;c=2"))
        assertEquals(
            "https://x.com/a?b=1&amp;amp;c=2",
            ResponseText.firstUrl("https://x.com/a?b=1&amp;amp;amp;c=2"),
        )
    }

    @Test
    fun `named entities beyond amp and nbsp are left alone`() {
        // Guessing `&copy;` -> © would be rewriting the user's link. The `;` is
        // dropped as trailing punctuation (the plugin's TRAILING_PUNCTUATION
        // includes `;` too), which is why the assertion is "not decoded", not
        // "verbatim with semicolon".
        val url = ResponseText.firstUrl("https://x.com/a?n=&copy;")
        assertTrue("must not decode &copy; into a copyright sign: $url", !url!!.contains("©"))
        assertTrue(url.contains("&copy"))
        // An entity that is not at the end keeps its semicolon untouched.
        assertEquals("https://x.com/a?n=&trade;x", ResponseText.firstUrl("https://x.com/a?n=&trade;x"))
    }
    // ---- ASCII whitelist: everything non-ASCII terminates the URL -----------
    //
    // These are the cases a blacklist of "known bad characters" would miss. The
    // consequence of missing one is not cosmetic: the user's sentence would be
    // concatenated onto the path and sent to a third-party resolver.

    @Test
    fun `emoji terminates the url`() {
        assertEquals("https://v.douyin.com/abc", ResponseText.firstUrl("https://v.douyin.com/abc\uD83D\uDE00tail"))
    }

    @Test
    fun `cyrillic terminates the url`() {
        // U+0430 (Cyrillic a) looks like ASCII 'a' but is not: a blacklist that
        // only enumerated CJK ranges would swallow it.
        assertEquals("https://v.douyin.com/abc", ResponseText.firstUrl("https://v.douyin.com/abc\u0430tail"))
    }

    @Test
    fun `fullwidth punctuation terminates the url`() {
        assertEquals("https://v.douyin.com/abc", ResponseText.firstUrl("https://v.douyin.com/abc\uff1atail"))
    }

    @Test
    fun `ascii wrappers terminate the url`() {
        assertEquals("https://v.douyin.com/abc", ResponseText.firstUrl("https://v.douyin.com/abc`tail"))
        assertEquals("https://v.douyin.com/abc", ResponseText.firstUrl("https://v.douyin.com/abc\\tail"))
        assertEquals("https://v.douyin.com/abc", ResponseText.firstUrl("\"https://v.douyin.com/abc\""))
        assertEquals("https://v.douyin.com/abc", ResponseText.firstUrl("<https://v.douyin.com/abc>"))
    }

    @Test
    fun `characters that really belong in urls are preserved`() {
        // The whitelist must not be too narrow: these are ordinary URL bytes.
        val url = "https://x.com/a-b_c.d~e|f?g=1&h=2/i%20j#k=l+m:n"
        assertEquals(url, ResponseText.firstUrl(url))
        assertTrue(ResponseText.isHttpUrl(url))
        // And they survive inside a share blob.
        assertEquals(url, ResponseText.firstUrl("看看 $url 谢谢"))
    }
    // ---- platform detection must not regress ------------------------------

    @Test
    fun `platform detection works on the extracted link`() {
        assertEquals(com.shortvideo.downloader.core.Platform.DOUYIN, com.shortvideo.downloader.core.Contract.detectPlatform(douyinUrl))
        assertEquals(
            com.shortvideo.downloader.core.Platform.DOUYIN,
            com.shortvideo.downloader.core.Contract.detectPlatform(ResponseText.firstUrl(shareBlob)),
        )
        assertEquals(
            com.shortvideo.downloader.core.Platform.X,
            com.shortvideo.downloader.core.Contract.detectPlatform("https://x.com/0xKapri/status/2128999229636891005"),
        )
    }
}
