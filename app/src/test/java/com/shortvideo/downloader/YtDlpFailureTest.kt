package com.shortvideo.downloader

import com.shortvideo.downloader.core.Contract
import com.shortvideo.downloader.core.ErrorCode
import com.shortvideo.downloader.core.Platform
import com.shortvideo.downloader.core.ProviderId
import com.shortvideo.downloader.core.YtDlpFailure
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The six error branches of the P2 provider, plus the chain ordering.
 *
 * Deliberately offline: no yt-dlp binary, no network, no device. The point is
 * that the *mapping* is pinned, so a real failure can be classified without
 * anyone having to reproduce it on a handset.
 */
class YtDlpFailureTest {

    private fun classifyExited(code: Int, stderr: String) =
        YtDlpFailure.classify(YtDlpFailure.Outcome.Exited(code, stderr))

    // ---- 1. unavailable -> skipped, NO code ------------------------------

    @Test
    fun `missing or uninitialised yt-dlp is skipped without a code`() {
        val c = YtDlpFailure.classify(YtDlpFailure.Outcome.Unavailable("libpython.so missing"))
        assertNull("skipped must not carry a code", c.code)
        assertTrue(c.skipped)
        assertTrue(c.message.contains("libpython.so missing"))
    }

    // ---- 2. timeout -> NETWORK_UNREACHABLE, retryable ---------------------

    @Test
    fun `timeout maps to network unreachable and is retryable`() {
        val c = YtDlpFailure.classify(YtDlpFailure.Outcome.TimedOut(30_000))
        assertEquals(ErrorCode.NETWORK_UNREACHABLE, c.code)
        // retryable is derived from the code; assert the contract value explicitly.
        assertTrue("NETWORK_UNREACHABLE must be retryable", c.code!!.let { com.shortvideo.downloader.core.Contract.isRetryable(it) })
        assertFalse(c.skipped)
    }

    // ---- 3. Unsupported URL -> skipped, NO code --------------------------

    @Test
    fun `unsupported url is a skip not an invalid link`() {
        val c = classifyExited(1, "ERROR: Unsupported URL: https://example.com/x")
        assertNull("must not be INVALID_URL", c.code)
        assertTrue(c.skipped)
        assertEquals("ytdlp_unsupported_url", c.hint)
    }

    // ---- 4. private -> PRIVATE -------------------------------------------

    @Test
    fun `private video maps to PRIVATE`() {
        val c = classifyExited(1, "ERROR: [youtube] abc: Private video. Sign in if you've been granted access")
        assertEquals(ErrorCode.PRIVATE, c.code)
        assertFalse(c.skipped)
    }

    @Test
    fun `login required also maps to PRIVATE`() {
        assertEquals(
            ErrorCode.PRIVATE,
            classifyExited(1, "ERROR: Login required, use --cookies").code,
        )
    }

    // ---- 5. gone -> NOT_FOUND -------------------------------------------

    @Test
    fun `removed video maps to NOT_FOUND`() {
        assertEquals(
            ErrorCode.NOT_FOUND,
            classifyExited(1, "ERROR: [youtube] abc: Video unavailable. This video has been removed").code,
        )
    }

    @Test
    fun `terminated account maps to NOT_FOUND`() {
        assertEquals(
            ErrorCode.NOT_FOUND,
            classifyExited(1, "ERROR: The account has been terminated").code,
        )
    }

    // ---- 6. anything else -> EXTRACTION_FAILED, never INVALID_URL --------

    @Test
    fun `unknown failure maps to extraction failed and never invalid url`() {
        val c = classifyExited(2, "ERROR: something unexpected happened")
        assertEquals(ErrorCode.EXTRACTION_FAILED, c.code)
        assertTrue("EXTRACTION_FAILED is retryable", com.shortvideo.downloader.core.Contract.isRetryable(c.code!!))
        assertFalse(
            "the URL passed pre-flight, so calling it invalid would be a lie",
            c.code == ErrorCode.INVALID_URL,
        )
    }

    // ---- cross-cutting: skipped never stops the chain ---------------------

    @Test
    fun `no classification maps a capability gap to a terminal code`() {
        // Terminal codes are INVALID_URL / NOT_FOUND / PRIVATE. A skip must not
        // land on any of them, otherwise the chain stops before falling back.
        val skips = listOf(
            YtDlpFailure.classify(YtDlpFailure.Outcome.Unavailable("nope")),
            classifyExited(1, "ERROR: Unsupported URL: https://x.test"),
        )
        for (c in skips) {
            assertNull(c.code)
            assertTrue(c.skipped)
        }
    }

    @Test
    fun `stderr tail is bounded and never empty-padded`() {
        val noisy = (1..50).joinToString("\n") { "line $it" }
        val tail = YtDlpFailure.tail(noisy)
        assertTrue("tail should be short", tail.length <= 600)
        assertTrue("tail should keep the last line", tail.contains("line 50"))
        assertFalse("tail should not start from line 1", tail.contains("line 1 |"))
    }

    // ---- cookies must never leak -----------------------------------------

    @Test
    fun `cookie path is redacted from diagnostics`() {
        val jar = "/data/user/0/com.shortvideo.downloader/files/cookies.txt"
        val raw = "ERROR: could not read $jar (secret-cookie-value)"
        val redacted = YtDlpFailure.redact(raw, jar)
        assertFalse("the cookie PATH must not appear", redacted.contains(jar))
        assertTrue(redacted.contains("<cookies>"))
    }

    // ---- chain ordering must match the plugin -----------------------------

    @Test
    fun `unknown platform puts yt-dlp first so P1 cannot answer 326 first`() {
        // Plugin chain.mjs: chainOrder('unknown') === ['p2','p1','p3'].
        val chain = ProviderId.chainFor(Platform.UNKNOWN)
        assertEquals(
            "P1 answering 326 would be terminal and break the chain before yt-dlp runs",
            ProviderId.YT_DLP,
            chain.first(),
        )
        assertEquals(
            listOf(ProviderId.YT_DLP, ProviderId.XDOWN_API, ProviderId.TIKVIDEO_API),
            chain,
        )
    }

    @Test
    fun `p1 platforms keep the site api first`() {
        // The ordering must NOT become "yt-dlp everywhere": for the hosts P1
        // covers it is the measured-working path.
        assertEquals(ProviderId.XDOWN_API, ProviderId.chainFor(Platform.X).first())
        assertEquals(ProviderId.TIKVIDEO_API, ProviderId.chainFor(Platform.DOUYIN).first())
        assertEquals(ProviderId.TIKVIDEO_API, ProviderId.chainFor(Platform.TIKTOK).first())
        for (p in listOf(Platform.X, Platform.DOUYIN, Platform.TIKTOK)) {
            assertFalse(
                "yt-dlp must not displace P1 for $p",
                ProviderId.chainFor(p).first() == ProviderId.YT_DLP,
            )
        }
    }

    // ---- stale-extractor judge -------------------------------------------
    //
    // Every sample below is quoted with its provenance. Three of them were checked
    // against the script this app actually ships (extract `res/raw/ytdlp` as a
    // zipapp, then read `yt_dlp/…`), because "the message I remember" is how the
    // M4A mistake happened: a name was treated as a fact.

    /** The real device stderr, captured 2026-12-10 from the user's Shorts link. */
    private val deviceStaleSample =
        "ERROR: [youtube] dsRdmVeRXiw: Unable to extract uploader id; please report this issue " +
            "on  https://github.com/yt-dlp/yt-dlp/issues?q= , filling out the appropriate issue " +
            "template. Confirm you are on the latest version using  yt-dlp -U"

    @Test
    fun `the real youtube failure is judged a stale extractor`() {
        assertTrue(YtDlpFailure.looksLikeStaleExtractor(deviceStaleSample))
    }

    @Test
    fun `stale extractor signals are recognised individually`() {
        // Provenance for each, from the bundled 2022.09.01 payload:
        //  - 'Unable to extract %s'      extractor/common.py:1222
        //  - 'nsig extraction failed'    extractor/youtube.py:3333
        //  - 'please report this issue'  utils.py:1012 bug_reports_message()
        //  - 'Confirm you are on the latest version'  same message (utils.py:1016)
        val positives = listOf(
            "ERROR: Unable to extract uploader id",
            "WARNING: [youtube] nsig extraction failed: You may experience throttling for some formats",
            "ERROR: something odd; please report this issue on https://github.com/yt-dlp/yt-dlp/issues",
            "Confirm you are on the latest version using  yt-dlp -U",
        )
        for (sample in positives) {
            assertTrue("should be judged stale: $sample", YtDlpFailure.looksLikeStaleExtractor(sample))
        }
    }

    @Test
    fun `anti-bot and privacy failures are never judged stale`() {
        // 'This video is private' → extractor/generic.py:2064;
        // 'Private video'        → extractor/pornhub.py:226;
        // 'Video unavailable'    → extractor/bitchute.py:66.
        // The anti-bot line postdates the 2022.09.01 snapshot but must still be
        // excluded, because a current script will emit it and it is not our version's
        // fault.
        val negatives = listOf(
            "ERROR: [youtube] xyz: Sign in to confirm you're not a bot. Use --cookies-from-browser",
            "ERROR: [youtube] xyz: Private video. Sign in if you've been granted access",
            "ERROR: This video is private",
            "ERROR: [youtube] xyz: Video unavailable",
            "ERROR: unable to download webpage: Connection reset by peer",
            "ERROR: The read operation timed out",
            "ERROR: Unsupported URL: https://example.invalid/x",
        )
        for (sample in negatives) {
            assertFalse("must NOT be judged stale: $sample", YtDlpFailure.looksLikeStaleExtractor(sample))
        }
    }

    @Test
    fun `a content problem outranks the generic bug-report tail`() {
        // bug_reports_message() is appended to *unexpected* errors only
        // (utils.py:1068 `'' if expected else bug_reports_message()`), but a message
        // can still carry both shapes. Privacy must win: reporting "stale" for a
        // private video would download 2.5 MB for nothing and, worse, teach the user
        // that a content problem is a version problem.
        val mixed = "ERROR: [youtube] abc: Private video; please report this issue on https://github.com/x"
        assertFalse(YtDlpFailure.looksLikeStaleExtractor(mixed))
    }

    @Test
    fun `an empty stderr is not a stale signal`() {
        assertFalse(YtDlpFailure.looksLikeStaleExtractor(null))
        assertFalse(YtDlpFailure.looksLikeStaleExtractor(""))
        assertFalse(YtDlpFailure.looksLikeStaleExtractor("   "))
    }

    @Test
    fun `the stale judge never changes the error code`() {
        // The judge answers "should we try updating?", not "what is wrong with this
        // link". If it also reclassified, "our tool is old" would silently become
        // "your link is bad" — the inversion this project keeps undoing.
        val outcome = YtDlpFailure.Outcome.Exited(1, deviceStaleSample)
        val classification = YtDlpFailure.classify(outcome)
        assertEquals(ErrorCode.EXTRACTION_FAILED, classification.code)
        assertFalse("a stale extractor is retryable, not terminal", !Contract.isRetryable(classification.code!!))
        // And the judge is a separate query over the same text, adding nothing.
        assertTrue(YtDlpFailure.looksLikeStaleExtractor(deviceStaleSample))
        assertEquals(
            "classification must be identical whether or not the judge would fire",
            YtDlpFailure.classify(outcome),
            classification,
        )
    }

    @Test
    fun `a private video is both PRIVATE and not stale`() {
        // The two verdicts are independent and must not be conflated in either
        // direction: wrong code for a private video is terminal, wrong stale signal
        // wastes a download.
        val private = YtDlpFailure.Outcome.Exited(1, "ERROR: Private video")
        assertEquals(ErrorCode.PRIVATE, YtDlpFailure.classify(private).code)
        assertFalse(YtDlpFailure.looksLikeStaleExtractor("ERROR: Private video"))
    }
}
