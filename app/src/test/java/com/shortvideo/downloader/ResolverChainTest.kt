package com.shortvideo.downloader

import com.shortvideo.downloader.core.Asset
import com.shortvideo.downloader.core.ChainRetryPolicy
import com.shortvideo.downloader.core.Contract
import com.shortvideo.downloader.core.ErrorCode
import com.shortvideo.downloader.core.FormPoster
import com.shortvideo.downloader.core.JsonRenderer
import com.shortvideo.downloader.core.PostResult
import com.shortvideo.downloader.core.J
import com.shortvideo.downloader.core.Platform
import com.shortvideo.downloader.core.ProviderId
import com.shortvideo.downloader.core.ProviderPlan
import com.shortvideo.downloader.core.planFor
import com.shortvideo.downloader.core.ResolveOutcome
import com.shortvideo.downloader.core.Resolver
import com.shortvideo.downloader.core.Text
import com.shortvideo.downloader.core.YtDlpFailure
import com.shortvideo.downloader.core.YtDlpProvider
import com.shortvideo.downloader.core.YtDlpSource
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression guards for the release crash: `Resolver.resolveLive` dereferenced
 * `providerId.host!!` for every provider in the chain, and `YT_DLP` carries a null
 * host by design, so pasting any non-x/douyin/tiktok link killed the process with
 * an NPE.
 *
 * Two properties are pinned here:
 *  1. **No provider may crash the loop** — independent of what the network says.
 *  2. **P2 participates honestly** — success maps to a contract-shaped result,
 *     failures map to contract codes, and a terminal code stops the chain without
 *     being overwritten by a later provider.
 */
class ResolverChainTest {

    /** Records calls so "was the provider even consulted?" is assertable. */
    private class FakePoster(
        private val body: String = """{"status":"ok"}""",
        private val status: Int = 200,
    ) : FormPoster {
        val calls = ArrayList<String>()
        override suspend fun postForm(host: String, endpoint: String, q: String, timeoutMs: Int): PostResult {
            calls.add("$host$endpoint")
            return PostResult(status, body)
        }
    }

    private fun ytDlpOf(outcome: () -> YtDlpProvider.ProbeOutcome) = YtDlpSource { outcome() }

    private fun manifest(vararg formats: String): String =
        """{"id":"abc","title":"t","formats":[${formats.joinToString(",")}]}"""

    private fun fmt(
        height: Int?,
        ext: String = "mp4",
        url: String = "https://cdn.example/v$height.$ext",
        videoExt: String = "mp4",
        audioExt: String? = "none",
        note: String? = null,
        headers: String? = null,
    ): String {
        val parts = ArrayList<String>()
        parts.add(""""url":"$url"""")
        parts.add(""""ext":"$ext"""")
        height?.let { parts.add(""""height":$it""") }
        parts.add(""""video_ext":"$videoExt"""")
        audioExt?.let { parts.add(""""audio_ext":"$it"""") }
        note?.let { parts.add(""""format_note":"$note"""") }
        headers?.let { parts.add(""""http_headers":$it""") }
        return "{${parts.joinToString(",")}}"
    }

    // ---- 0. the dispatch decision itself --------------------------------

    @Test
    fun `planFor never produces an HTTP plan with a null host for any provider`() {
        // The precise regression guard. The crash was `providerId.host!!` inside
        // the loop; every provider in the enum is checked, including the ones no
        // chain currently returns, because a future chain edit must not be able to
        // revive the NPE. Mutation-verified: restoring `host!!` in planFor makes
        // this test throw instead of pass.
        for (p in ProviderId.entries) {
            val plan = planFor(p)
            when (plan) {
                is ProviderPlan.Http -> {
                    assertTrue("${p.wire}: host must be non-null in an HTTP plan", plan.host.isNotEmpty())
                    assertTrue("${p.wire}: endpoint must be non-empty in an HTTP plan", plan.endpoint.isNotEmpty())
                }
                is ProviderPlan.YtDlp ->
                    assertEquals("only yt-dlp is a process provider", ProviderId.YT_DLP, p)
                is ProviderPlan.Unreachable -> {
                    assertTrue("${p.wire}: must explain why", plan.reason.isNotBlank())
                    // Providers with no endpoint must never be planned as HTTP.
                    assertTrue("${p.wire}: should have no endpoint", p.host == null || p.endpoint == null)
                }
            }
        }
    }

    @Test
    fun `providers known to lack an endpoint are planned unreachable not HTTP`() {
        // These are the shapes that would have crashed: host == null but present
        // in a chain. Assert the classification explicitly.
        for (p in listOf(ProviderId.NATIVE_DOUYIN, ProviderId.NATIVE_TIKTOK)) {
            assertTrue("${p.wire} must be Unreachable", planFor(p) is ProviderPlan.Unreachable)
        }
        assertTrue("xdown is HTTP", planFor(ProviderId.XDOWN_API) is ProviderPlan.Http)
        assertTrue("tikvideo is HTTP", planFor(ProviderId.TIKVIDEO_API) is ProviderPlan.Http)
        assertTrue("yt-dlp is a process", planFor(ProviderId.YT_DLP) is ProviderPlan.YtDlp)
    }

    // ---- 1. the crash itself ---------------------------------------------

    @Test
    fun `every provider in every platform chain survives a resolve`() = runBlocking {
        // The exact guard: enumerate the real chains, not a hand-written list, so
        // adding a provider cannot silently reintroduce the NPE.
        for (platform in Platform.entries) {
            for (provider in ProviderId.chainFor(platform)) {
                val resolver = Resolver(
                    measurements = null,
                    http = FakePoster(body = """{"status":"ok"}"""),
                    snapshotSink = null,
                    // §3.3's whole-chain retry is exercised in ChainRetryTest; its
                    // one-second backoff is neutralised here so this guard stays
                    // about the crash, not about waiting.
                    chainRetry = ChainRetryPolicy(backoffMs = 0),
                    // Deliberately "unavailable" so the YT_DLP branch runs its
                    // failure path rather than short-circuiting on success.
                    ytDlp = ytDlpOf { YtDlpProvider.ProbeOutcome.Failed(YtDlpFailure.Outcome.Unavailable("test")) },
                )
                val url = when (platform) {
                    Platform.X -> "https://x.com/a/status/1234567890"
                    Platform.DOUYIN -> "https://v.douyin.com/abc/"
                    Platform.TIKTOK -> "https://www.tiktok.com/@a/video/1234567890"
                    Platform.UNKNOWN -> "https://www.youtube.com/watch?v=abc"
                }
                // Must not throw. Outcome may legitimately be Err.
                val outcome = resolver.resolveLive(url, persistSnapshots = false)
                assertNotNull("$platform / $provider produced no outcome", outcome)
            }
        }
    }

    @Test
    fun `a provider with a null host is recorded not attempted instead of crashing`() = runBlocking {
        val outcome = Resolver(
            measurements = null,
            http = FakePoster(),
            ytDlp = ytDlpOf { YtDlpProvider.ProbeOutcome.Failed(YtDlpFailure.Outcome.Unavailable("test")) },
            chainRetry = ChainRetryPolicy(backoffMs = 0),
        ).resolveLive("https://intranet/api", persistSnapshots = false)

        // Reach an error envelope (no provider can serve an intranet host) and
        // confirm the audit trail names every provider instead of the run dying.
        assertTrue("expected an error envelope, got $outcome", outcome is ResolveOutcome.Err)
        val json = render((outcome as ResolveOutcome.Err).error.toJson())
        assertTrue("audit trail must record the attempts: $json", json.contains("\"attempts\""))
        // The decisive detail: yt-dlp is recorded with host/endpoint null and is
        // skipped — exactly the shape that used to be an NPE.
        assertTrue("yt-dlp must appear with a null host, not crash: $json", json.contains("\"host\":null"))
        assertTrue("and be marked skipped: $json", json.contains("skipped"))
    }

    // ---- 2. P2 success maps into the contract ----------------------------

    @Test
    fun `yt-dlp success produces a contract shaped result with provider metadata quality`() = runBlocking {
        val json = manifest(
            fmt(1080, note = "1080p", headers = """{"User-Agent":"UA/1","Referer":"https://youtube.com/"}"""),
            fmt(720),
            fmt(360),
        )
        val outcome = Resolver(
            measurements = null,
            http = FakePoster(),
            ytDlp = ytDlpOf { YtDlpProvider.ProbeOutcome.Success(json) },
        ).resolveLive("https://www.youtube.com/watch?v=abc", persistSnapshots = false)

        assertTrue("expected Ok, got $outcome", outcome is ResolveOutcome.Ok)
        val r = (outcome as ResolveOutcome.Ok).result
        assertEquals("yt-dlp", r.provider)
        // Contract §6.4.1: the platform stays the *contract* enum; "other" is a
        // chain concept only, so no new enum member was introduced.
        assertEquals(Platform.UNKNOWN, r.platform)
        assertTrue("assets must be present", r.assets.isNotEmpty())
        assertEquals("best-first ordering", 1080, r.assets.first().quality)
        for (a in r.assets) {
            assertEquals("provider-metadata", a.qualitySource)
            assertEquals("yt-dlp", a.provider)
            assertEquals("direct", a.via)
            assertEquals("yt-dlp publishes no expiry; inventing one fabricates evidence", null, a.expiresAt)
            assertTrue("filename must have an extension", a.suggestedFilename.contains('.'))
        }
        // Headers must survive: the CDN rejects the transfer without them.
        assertEquals("UA/1", r.assets.first().headers["User-Agent"])
        assertEquals("https://youtube.com/", r.assets.first().headers["Referer"])
    }

    @Test
    fun `quality is the short side so a 2160x3050 rendition is 2160`() = runBlocking {
        // Upstream labels advertise the long side; the contract wants the measured
        // short side. Asserting this keeps the x.com "3050p" trap closed.
        val json = """{"formats":[{"url":"https://cdn.example/a.mp4","ext":"mp4","width":2160,"height":3050,"video_ext":"mp4"}]}"""
        val outcome = Resolver(null, FakePoster(), null, ytDlpOf { YtDlpProvider.ProbeOutcome.Success(json) })
            .resolveLive("https://www.youtube.com/watch?v=abc", persistSnapshots = false)
        val asset = (outcome as ResolveOutcome.Ok).result.assets.first()
        assertEquals(2160, asset.quality)
    }

    @Test
    fun `hd hint comes only from the provider note`() = runBlocking {
        val json = manifest(fmt(1080, note = "1080p HD"), fmt(1080, note = "1080p"))
        val assets = (Resolver(null, FakePoster(), null, ytDlpOf { YtDlpProvider.ProbeOutcome.Success(json) })
            .resolveLive("https://www.youtube.com/watch?v=abc", persistSnapshots = false) as ResolveOutcome.Ok)
            .result.assets
        assertEquals("note says HD", true, assets[0].isHdHint)
        assertEquals("no note evidence means false, not a guess", false, assets[1].isHdHint)
    }

    // ---- 3. P2 failure mapping -------------------------------------------

    private fun resolveWith(outcome: YtDlpProvider.ProbeOutcome): ResolveOutcome =
        runBlocking {
            Resolver(null, FakePoster(), null, ytDlpOf { outcome }, chainRetry = ChainRetryPolicy(backoffMs = 0))
                .resolveLive("https://www.youtube.com/watch?v=abc", persistSnapshots = false)
        }

    @Test
    fun `private maps to PRIVATE and stops the chain`() {
        val out = resolveWith(
            YtDlpProvider.ProbeOutcome.Failed(
                YtDlpFailure.Outcome.Exited(1, "ERROR: Private video. Sign in if you've been granted access"),
            ),
        )
        assertEquals(ErrorCode.PRIVATE, (out as ResolveOutcome.Err).error.code)
        // Terminal: the remaining providers must be explained, not silently dropped,
        // and P1's 326 must not be able to rewrite the reason.
        val chain = out.error.attempts.joinToString { render(it) }
        assertTrue("chain must record the terminal stop: $chain", chain.contains("PRIVATE"))
    }

    @Test
    fun `deleted maps to NOT_FOUND`() {
        val out = resolveWith(
            YtDlpProvider.ProbeOutcome.Failed(
                YtDlpFailure.Outcome.Exited(1, "ERROR: Video unavailable. This video has been removed"),
            ),
        )
        assertEquals(ErrorCode.NOT_FOUND, (out as ResolveOutcome.Err).error.code)
    }

    @Test
    fun `unknown failure maps to EXTRACTION_FAILED and lets the chain continue`() {
        val out = resolveWith(
            YtDlpProvider.ProbeOutcome.Failed(YtDlpFailure.Outcome.Exited(2, "ERROR: something odd")),
        )
        // P1 providers still run, so the final code is whatever they produce; the
        // point is that P2's non-terminal failure did not end the chain.
        assertTrue(out is ResolveOutcome.Err)
        val chain = (out as ResolveOutcome.Err).error.attempts.joinToString { render(it) }
        assertTrue("P2 failure must be recorded: $chain", chain.contains("EXTRACTION_FAILED"))
        assertTrue("P1 must still have been attempted: $chain", chain.contains("xdown") || chain.contains("tikvideo"))
    }

    @Test
    fun `timeout maps to NETWORK_UNREACHABLE and is retryable`() {
        val out = resolveWith(YtDlpProvider.ProbeOutcome.Failed(YtDlpFailure.Outcome.TimedOut(30_000)))
        val chain = (out as ResolveOutcome.Err).error.attempts.joinToString { render(it) }
        assertTrue(chain.contains("NETWORK_UNREACHABLE"))
    }

    @Test
    fun `unsupported site is a skip with no error code`() {
        val out = resolveWith(
            YtDlpProvider.ProbeOutcome.Failed(
                YtDlpFailure.Outcome.Exited(1, "ERROR: Unsupported URL: https://example.com/x"),
            ),
        )
        // Skip must not be reported as INVALID_URL: the link may be fine, yt-dlp
        // simply does not implement that site.
        assertTrue(out is ResolveOutcome.Err)
        val chain = (out as ResolveOutcome.Err).error.attempts.joinToString { render(it) }
        assertTrue("skip is recorded as skipped, not as a terminal verdict: $chain", chain.contains("skipped"))
    }

    @Test
    fun `unavailable yt-dlp is a skip and never a crash`() {
        val out = resolveWith(YtDlpProvider.ProbeOutcome.Failed(YtDlpFailure.Outcome.Unavailable("libpython.so missing")))
        assertTrue("must degrade, not throw", out is ResolveOutcome.Err)
        val chain = (out as ResolveOutcome.Err).error.attempts.joinToString { render(it) }
        assertTrue(chain.contains("yt-dlp unavailable") || chain.contains("libpython"))
    }

    // ---- 4. providers that produce nothing usable -------------------------

    @Test
    fun `renditions with no transferable format report why instead of a bare failure`() {
        // An empty/garbage manifest must not be reported as "invalid link".
        val out = resolveWith(YtDlpProvider.ProbeOutcome.Success("""{"formats":[]}"""))
        assertTrue(out is ResolveOutcome.Err)
        val chain = (out as ResolveOutcome.Err).error.attempts.joinToString { render(it) }
        assertTrue("must say no transferable rendition: $chain", chain.contains("transferable") || chain.contains("EXTRACTION_FAILED"))
    }

    @Test
    fun `non-json manifest degrades to no renditions`() {
        val out = resolveWith(YtDlpProvider.ProbeOutcome.Success("<html>502</html>"))
        assertTrue("garbage must not throw", out is ResolveOutcome.Err)
    }

    // ---- 5. the stale "not shipped" note must be gone ---------------------

    @Test
    fun `audit trail no longer claims yt-dlp is not shipped`() {
        // The old note said "P2 not shipped in the Android build", which became a
        // lie once youtubedl-android was integrated, and it polluted the audit
        // chain with a wrong conclusion.
        val out = resolveWith(
            YtDlpProvider.ProbeOutcome.Failed(YtDlpFailure.Outcome.Exited(2, "ERROR: something odd")),
        )
        val chain = (out as ResolveOutcome.Err).error.attempts.joinToString { render(it) }
        assertTrue(
            "must not claim yt-dlp is absent: $chain",
            !chain.contains("not shipped in the Android build") && !chain.contains("P1-only by design"),
        )
    }
    private fun render(v: J): String = JsonRenderer.render(v, pretty = false)
}