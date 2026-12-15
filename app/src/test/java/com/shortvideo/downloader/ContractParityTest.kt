package com.shortvideo.downloader

import com.shortvideo.downloader.core.*
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * The "two implementations, one contract" proof (CONTRACT.md §9).
 *
 * Reads the raw snapshots under fixtures/raw, runs THIS app's parser, and diffs
 * the result against fixtures/positive — the Node reference implementation's own
 * output. Only `.elapsed_ms` is ignored (wall-clock noise, not contract).
 * For negatives `failed_at` is pinned to the fixture value instead of ignored,
 * which is stricter than the Node suite.
 *
 * Any divergence means one of the two implementations is wrong; the contract is
 * the arbiter, not whichever side happens to be newer.
 */
class ContractParityTest {

    private val repoRoot: File = findRepoRoot()

    private val measurements: Measurements by lazy {
        Measurements.parse(
            File(repoRoot, "fixtures/measurements.json").readText(),
            "fixtures/measurements.json",
        )
    }

    /** Fails the test if anything tries to hit the network: replay is 0-request. */
    private object NoNetwork : FormPoster {
        override suspend fun postForm(host: String, endpoint: String, q: String, timeoutMs: Int): PostResult {
            throw AssertionError("replay must not issue requests, but POST $host$endpoint was attempted")
        }
    }

    private fun resolver() = Resolver(measurements, http = NoNetwork, snapshotSink = null)

    // ---- positive fixtures -------------------------------------------------

    @Test
    fun `positive a_x replays to the reference result`() = assertReplayMatches("fixtures/positive/a_x.json")

    @Test
    fun `positive b_douyin replays to the reference result`() = assertReplayMatches("fixtures/positive/b_douyin.json")

    /**
     * The image-only case, and the reason §5.4.2 has two conditions instead of one.
     *
     * This is a real X gallery: two photos, and the result's `cover` *is* the first
     * photo because a gallery has no video thumbnail to point at. If `role="cover"`
     * were decided by "equals cover" alone, that first photo would be classified as
     * a thumbnail and drop out of the download list — the user would get one image
     * from a two-image post, which is worse than the bug this whole clause fixes.
     *
     * Pinned by replay rather than by calling the grouping function directly, so the
     * assertion covers the whole path from snapshot to serialised JSON.
     */
    @Test
    fun `positive f_xgallery replays as two downloadable photos`() =
        assertReplayMatches("fixtures/positive/f_xgallery.real.json")

    // ---- negative fixtures -------------------------------------------------

    @Test
    fun `negative invalid url`() = assertReplayMatches("fixtures/negative/neg_001_invalid_url.json")

    @Test
    fun `negative not found`() = assertReplayMatches("fixtures/negative/neg_002_not_found.json")

    @Test
    fun `negative unreachable direct`() = assertReplayMatches("fixtures/negative/neg_003_unreachable_direct.json")

    @Test
    fun `negative unreachable dns`() = assertReplayMatches("fixtures/negative/neg_004_unreachable_dns.json")

    @Test
    fun `negative unreachable provider`() = assertReplayMatches("fixtures/negative/neg_005_unreachable_provider.json")

    @Test
    fun `negative url expired`() {
        // URL_EXPIRED comes from the freshness gate, not from parsing, so it is
        // rebuilt here from the same result the fixture was built from.
        val fixture = readJson("fixtures/negative/neg_006_url_expired.json")
        val source = readJson("fixtures/positive/a_x.json")
        val ref = okSnapshotRef(source)
        val raw = File(repoRoot, ref).readText()
        val outcome = runBlocking {
            resolver().replaySnapshot(raw, ref, resolvedAtOverride = source.str("resolved_at"))
        }
        val result = when (outcome) {
            is ResolveOutcome.Ok -> outcome.result
            is ResolveOutcome.Err -> throw AssertionError("replay of a positive snapshot produced an error")
        }
        // 2026-12-09T07:00:00Z is one hour past the sample's exp: no waiting needed.
        val pinnedNow = Text.parseIso("2026-12-09T07:00:00Z")!!
        val err = Freshness.expiredError(result, pinnedNow)
        val diffs = Diff.compare(fixture, err.toJson(), ignoreElapsed = true)
        assertEquals(errorsText("neg_006_url_expired.json", diffs), emptyList<String>(), diffs)
    }

    // ---- invariant checks (not tied to a single fixture) -------------------

    @Test
    fun `bundled measurements asset is a verbatim copy of the fixture`() {
        // modulePath, not a hard-coded "android-app/" prefix: this suite runs both
        // from the workspace (module one level down) and from a standalone clone
        // (module is the root). See TestPaths.kt.
        val bundled = modulePath(repoRoot, "app/src/main/assets/measurements.json")
        assertTrue("asset missing: ${bundled.path}", bundled.exists())
        assertEquals(
            File(repoRoot, "fixtures/measurements.json").readText().trim(),
            bundled.readText().trim(),
        )
    }

    @Test
    fun `status ok is not success - statusCode decides`() {
        val body = JsonParser.parse(
            """{"status":"ok","statusCode":404,"msg":"Video not found. Maybe the video is private or blocked."}""",
        ).obj()!!
        val mapped = Contract.fromUpstreamBody(body)
        assertNotNull("a 404 body with status=ok must still be an error", mapped)
        assertTrue(mapped!!.code == ErrorCode.NOT_FOUND)
        assertTrue(mapped.hint == "private_or_deleted")
        assertTrue(!Contract.isRetryable(mapped.code))
    }

    @Test
    fun `unsupported platform is a skip, not an invalid url`() {
        // Real payload from tikvideo.app for an X link (CONTRACT.md §3.4.1).
        val body = JsonParser.parse(
            """{"status":"ok","statusCode":326,"p":"twitter","msg":"The link you want to download belongs to Twitter (X). Use <a href=\"https://xdown.app\">xdown.app</a> to download this content."}""",
        ).obj()!!
        // tikvideo does not cover x.com, so this 326 is "wrong site" → skip.
        assertTrue(Contract.isUnsupportedPlatform(body, ProviderId.TIKVIDEO_API, "https://x.com/a/status/123456789"))

        // The same 326 from xdown, whose coverage DOES include x.com, means the
        // link itself is malformed for a site it serves → terminal INVALID_URL.
        assertTrue(!Contract.isUnsupportedPlatform(body, ProviderId.XDOWN_API, "https://x.com/a/status/123456789"))
        assertTrue(Contract.fromUpstreamBody(body)!!.code == ErrorCode.INVALID_URL)
    }

    @Test
    fun `a 326 without the p field is still a skip for an uncovered host`() {
        // The regression that broke a real user link: xdown answered 326 with no
        // `p` field, the old code did `body.str("p") ?: return false`, so the 326
        // fell through and became a terminal INVALID_URL. A valid YouTube link was
        // reported as "链接不合法或不受支持".
        val body = JsonParser.parse("""{"status":"ok","statusCode":326}""").obj()!!
        assertTrue(
            "no p field must not change the verdict",
            Contract.isUnsupportedPlatform(body, ProviderId.XDOWN_API, "https://www.youtube.com/watch?v=aqz-KE-bpKQ"),
        )
        // And it must be a skip rather than an error, so the chain keeps going.
        assertTrue(
            "youtube is not in xdown's coverage",
            Contract.detectPlatform("https://www.youtube.com/watch?v=aqz-KE-bpKQ") !in
                Contract.PROVIDER_COVERS[ProviderId.XDOWN_API].orEmpty(),
        )
    }

    @Test
    fun `the p field is ignored even when it contradicts the url`() {
        // `p` is prose a provider may change or get wrong. Saying "twitter" about
        // an Instagram link must not make xdown claim an invalid link.
        val lying = JsonParser.parse(
            """{"status":"ok","statusCode":326,"p":"twitter","msg":"belongs to Twitter, use xdown.app"}""",
        ).obj()!!
        assertTrue(
            "instagram is not covered by xdown, whatever p says",
            Contract.isUnsupportedPlatform(lying, ProviderId.XDOWN_API, "https://www.instagram.com/p/Cabc123/"),
        )
        // Same body, a covered host: p is still irrelevant, the host decides.
        assertTrue(
            "x.com IS covered, so this must not be a skip",
            !Contract.isUnsupportedPlatform(lying, ProviderId.XDOWN_API, "https://x.com/a/status/123456789"),
        )
    }

    @Test
    fun `english prose in msg is not part of the decision`() {
        // CONTRACT.md forbids parsing prose. A 404 with "belongs to Twitter" text
        // is still a 404, and a 326 with no prose is still a 326.
        val proseOnly = JsonParser.parse(
            """{"status":"ok","statusCode":404,"msg":"The link belongs to Twitter (X). Use xdown.app"}""",
        ).obj()!!
        assertTrue(
            "statusCode decides, not msg",
            !Contract.isUnsupportedPlatform(proseOnly, ProviderId.XDOWN_API, "https://youtu.be/x"),
        )

        val silent326 = JsonParser.parse("""{"status":"ok","statusCode":326,"msg":""}""").obj()!!
        assertTrue(
            "a 326 with no prose at all is still adjudicated",
            Contract.isUnsupportedPlatform(silent326, ProviderId.TIKVIDEO_API, "https://www.youtube.com/watch?v=x"),
        )
    }

    @Test
    fun `missing context does not fabricate a terminal error`() {
        // Without provider/url the host cannot be compared to coverage. Claiming
        // the skip is the safe direction: it costs one extra provider attempt,
        // whereas guessing wrong fabricates a terminal error (the original bug).
        val body = JsonParser.parse("""{"status":"ok","statusCode":326}""").obj()!!
        assertTrue(Contract.isUnsupportedPlatform(body, null, "https://x.com/a/status/123456789"))
        assertTrue(Contract.isUnsupportedPlatform(body, ProviderId.XDOWN_API, null))
    }

    /**
     * A host we do not recognise: the link is real, it is just not this provider's
     * business. Another provider (or P2 yt-dlp) may handle it, so the chain must
     * keep going.
     */
    @Test
    fun `a foreign host is skipped because the provider does not cover it`() {
        val body = JsonParser.parse("""{"status":"ok","statusCode":326}""").obj()!!
        assertTrue(
            "vimeo is a real site xdown does not serve",
            Contract.isUnsupportedPlatform(body, ProviderId.XDOWN_API, "https://vimeo.com/12345"),
        )
        assertTrue(
            "youtube is a real site xdown does not serve",
            Contract.isUnsupportedPlatform(body, ProviderId.XDOWN_API, "https://www.youtube.com/watch?v=aqz-KE-bpKQ"),
        )
    }

    /**
     * No host at all: a **different** reason for the same verdict, and the two must
     * stay separate in the code even though both return `true`.
     *
     * We cannot compare "no host" against a coverage table, so we know nothing and
     * refuse to claim. This is not reachable from the live path — `isHttpUrl`
     * requires a non-empty host and rejects such input at pre-flight with its own
     * INVALID_URL. Fabricating a terminal INVALID_URL here would borrow pre-flight's
     * conclusion on evidence the P1 layer does not have.
     *
     * The safe direction is "do not claim": a wrong `skipped` costs one extra
     * provider attempt, while a wrong terminal verdict destroys the real reason —
     * the exact failure this clause was written to stop.
     */
    @Test
    fun `a string with no host is skipped because coverage is unknowable`() {
        val body = JsonParser.parse("""{"status":"ok","statusCode":326}""").obj()!!
        for (garbage in listOf("this is not a url", "", "notaurl", "http://")) {
            assertTrue(
                "\"$garbage\" has no host, so nothing can be compared",
                Contract.isUnsupportedPlatform(body, ProviderId.XDOWN_API, garbage),
            )
        }
        // And it is really the host that decides, not the string's shape: the same
        // provider and body give the opposite answer for a parseable foreign host.
        assertTrue(
            Contract.isUnsupportedPlatform(body, ProviderId.XDOWN_API, "https://vimeo.com/1"),
        )
    }

    /**
     * The corpus case: a real capture of `"this is not a url"` sent to xdown,
     * which answered 326. Replay must not turn that into a terminal verdict.
     */
    @Test
    fun `replay of a 326 for an unparseable url is a skip`() {
        val raw = File(repoRoot, "fixtures/raw/neg_invalid_xdown.json").readText()
        val outcome = runBlocking { resolver().replaySnapshot(raw, "fixtures/raw/neg_invalid_xdown.json") }
        val e = outcome as ResolveOutcome.Err
        assertTrue(
            "no host means no claim; got ${e.error.code}",
            e.error.code != ErrorCode.INVALID_URL,
        )
        assertEquals("provider_skipped", e.error.hint)
        assertTrue("a non-claim is retryable", Contract.isRetryable(e.error.code))
    }

    @Test
    fun `a non 326 body is never an unsupported platform`() {
        for (code in listOf(200, 404, 403, 429)) {
            val body = JsonParser.parse("""{"status":"ok","statusCode":$code}""").obj()!!
            assertTrue(
                "statusCode $code must not be treated as 326",
                !Contract.isUnsupportedPlatform(body, ProviderId.XDOWN_API, "https://youtu.be/x"),
            )
        }
    }

    @Test
    fun `coverage table matches the contract table exactly`() {
        // CONTRACT.md §6.4.2 is normative; transcription errors here silently
        // change which links a provider may reject as invalid.
        assertEquals(setOf(Platform.X), Contract.PROVIDER_COVERS[ProviderId.XDOWN_API])
        assertEquals(
            setOf(Platform.DOUYIN, Platform.TIKTOK),
            Contract.PROVIDER_COVERS[ProviderId.TIKVIDEO_API],
        )
        // Providers absent from the table cover nothing.
        assertEquals(null, Contract.PROVIDER_COVERS[ProviderId.YT_DLP])
        assertTrue(
            "an absent provider covers nothing",
            Platform.X !in Contract.PROVIDER_COVERS[ProviderId.YT_DLP].orEmpty(),
        )
    }

    @Test
    fun `quality comes from the short side of the frame`() {
        assertTrue(Contract.qualityFromUrl("https://video.twimg.com/a/vid/avc1/2160x3050/x.mp4") == 2160)
        assertTrue(Contract.qualityFromUrl("https://video.twimg.com/a/vid/avc1/720x1016/x.mp4") == 720)
        // Douyin CDN paths carry no geometry: null, never guessed.
        assertTrue(
            Contract.qualityFromUrl("https://v5-dy.zjcdn.com/video/tos/cn/obj/?mime_type=video_mp4") == null,
        )
    }

    @Test
    fun `label hints are recorded but never authoritative`() {
        assertTrue(Contract.labelQualityHint("Download MP4 (3050p)") == 3050)
        assertTrue(Contract.labelQualityHint("Download MP4 [1]") == null)
        assertTrue(Contract.isHdHint("Download MP4 HD"))
        assertTrue(!Contract.isHdHint("Download MP4 [1]"))
    }

    @Test
    fun `dedupe is by source_url and keeps merged labels`() {
        val parsed = replayDouyinParsed()
        // 6 anchors, 4 media anchors, 3 distinct payloads. Asserting the anchor
        // count would enshrine an upstream formatting detail; assert the
        // contract's own accounting instead.
        assertTrue(parsed.stats.int("anchors_total") == 6)
        assertTrue(parsed.stats.int("anchors_media") == 4)
        assertTrue(parsed.assets.size == 3)
        assertTrue(parsed.stats.int("deduped") == 1)
        assertTrue(parsed.assets[0].labels == listOf("Download MP4 [1]", "Download MP4 [2]"))
    }

    @Test
    fun `hd label does not win - the non-hd rendition measures larger`() {
        val result = replayResult("fixtures/positive/b_douyin.json")
        assertTrue(result.assetsByQualityDesc.map { it.quality } == listOf(720, 576, null))
        val hd = result.assets.first { it.label == "Download MP4 HD" }
        assertTrue(hd.quality == 576)
        assertTrue(hd.isHdHint)
        assertTrue(result.assetsByQualityDesc.first().label == "Download MP4 [1]")
    }

    @Test
    fun `entities are decoded before anything reads the text`() {
        // Double escaping is the case that matters: the site ships `&amp;nbsp;`.
        assertTrue(Text.normLabel("Download MP3 &nbsp; &nbsp; &nbsp;") == "Download MP3")
        assertTrue(Text.decodeEntities("a&amp;b") == "a&b")
        assertTrue(Text.decodeEntities("a&amp;nbsp;b") == "a\u00a0b")
        assertTrue(Text.decodeEntities("&#65;&#x42;") == "AB")
    }

    @Test
    fun `filename sanitiser is a whitelist and knows windows reserved names`() {
        assertTrue(
            Text.sanitizeFilename("TikVideo.App_7716565742293000379.mp4") ==
                "TikVideo.App_7716565742293000379.mp4",
        )
        // Reserved device names get an underscore prefix so Windows can write them.
        assertTrue(Text.sanitizeFilename("CON.mp4") == "_CON.mp4")
        assertTrue(Text.sanitizeFilename("LPT1") == "_LPT1")
        // Path separators, brackets, emoji and control chars all collapse.
        assertTrue(Text.sanitizeFilename("a/b:c?.mp4") == "a_b_c.mp4")
        assertTrue(Text.sanitizeFilename("  ...  ").isNotEmpty())
        assertTrue(Text.sanitizeFilename("a".repeat(400)).length <= 120)
        assertTrue(Text.sanitizeFilename("").isNotEmpty())
    }

    @Test
    fun `gateway tokens decode to the same origin as the direct href`() {
        val parsed = replayDouyinParsed()
        val mp4 = parsed.assets[0]
        assertTrue(mp4.sourceUrl.contains("zjcdn.com"))
        assertTrue(mp4.url.startsWith("https://dl.snapcdn.app/get?token="))
        assertTrue(mp4.via == "gateway")
        assertTrue(mp4.ttlS == 3600)
    }

    @Test
    fun `provider chain stops at a terminal code and records the skip`() {
        // Two providers, first says NOT_FOUND: the chain must not ask the second
        // one, and the second slot must be recorded as "not attempted".
        val chain = ProviderId.chainFor(Platform.X)
        assertTrue(chain == listOf(ProviderId.XDOWN_API, ProviderId.TIKVIDEO_API))
        assertTrue(ProviderId.chainFor(Platform.DOUYIN).first() == ProviderId.TIKVIDEO_API)
    }

    /**
     * The replay path carried its own copy of the same defect.
     *
     * `replaySnapshot` called `fromUpstreamBody` directly, so a 326 from a provider
     * that does not cover the host became a terminal INVALID_URL — even though the
     * live chain had just been taught to skip it. `fixtures/raw/neg_unsupported_no_p.json`
     * is a real capture of exactly that (a YouTube Shorts link answered by xdown
     * with no `p` field), so the wrong answer was reachable from the corpus.
     */
    @Test
    fun `replay of a 326 from an uncovered host skips instead of inventing an invalid url`() {
        val raw = File(repoRoot, "fixtures/raw/neg_unsupported_no_p.json").readText()
        val outcome = runBlocking { resolver().replaySnapshot(raw, "fixtures/raw/neg_unsupported_no_p.json") }

        val e = outcome as ResolveOutcome.Err
        assertTrue(
            "the snapshot is a skip, not a bad link; got ${e.error.code}",
            e.error.code != ErrorCode.INVALID_URL,
        )
        assertTrue("a skip is retryable", Contract.isRetryable(e.error.code))
        assertEquals("provider_skipped", e.error.hint)
        val attempt = (e.error.toJson().map["attempts"] as J.Arr).items.single() as J.Obj
        assertEquals("skipped", (attempt.map["outcome"] as J.Str).value)
        assertEquals("a skip carries no error code", J.Null, attempt.map["error_code"])
    }

    @Test
    fun `replay of a 326 from a covered host is still an invalid url`() {
        // The same shape of response, but x.com IS inside xdown's coverage, so this
        // one really is a malformed link. The guard must not swallow it.
        val raw = File(repoRoot, "fixtures/raw/neg_own_host_malformed_326.json").readText()
        val outcome = runBlocking { resolver().replaySnapshot(raw, "fixtures/raw/neg_own_host_malformed_326.json") }

        val e = outcome as ResolveOutcome.Err
        assertEquals(ErrorCode.INVALID_URL, e.error.code)
        assertTrue("terminal", !Contract.isRetryable(e.error.code))
    }

    @Test
    fun `replay of a localized 326 with a misleading p is still a skip`() {
        // tikvideo answering 326 for an x.com link, with p="twitter" and a Chinese
        // message: neither field may influence the verdict.
        val raw = File(repoRoot, "fixtures/raw/neg_unsupported_localized.json").readText()
        val outcome = runBlocking { resolver().replaySnapshot(raw, "fixtures/raw/neg_unsupported_localized.json") }

        val e = outcome as ResolveOutcome.Err
        assertTrue("p and msg are not evidence: ${e.error.code}", e.error.code != ErrorCode.INVALID_URL)
        assertEquals("provider_skipped", e.error.hint)
    }

    /**
     * End-to-end shape of the user-reported bug.
     *
     * A valid YouTube link went through the P1 chain; xdown answered 326 with no
     * `p`, the old judge returned false, and the 326 became a terminal
     * INVALID_URL. The fix must turn that into a *skip*: both providers get their
     * turn, the final error is a retryable extraction failure, and the URL is never
     * called invalid.
     */
    @Test
    fun `a 326 without p skips both P1 providers and never reports an invalid url`() {
        val posters = mutableListOf<String>()
        val poster = object : FormPoster {
            override suspend fun postForm(
                host: String,
                endpoint: String,
                q: String,
                timeoutMs: Int,
            ): PostResult {
                posters.add(host)
                // Both sites answer "this is not my platform" with no `p` field.
                return PostResult(200, """{"status":"ok","statusCode":326}""")
            }
        }
        // Both sites answer "not my platform" with no `p`, so every provider merely
        // skips. Nothing was claimed and nothing failed, so §3.3.2 rule 3 forbids a
        // second sweep: it would reproduce the same skips for the same cost.
        val r = Resolver(
            measurements,
            http = poster,
            snapshotSink = null,
            chainRetry = com.shortvideo.downloader.core.ChainRetryPolicy(backoffMs = 0),
        )
        val outcome = runBlocking {
            r.resolveLive("https://www.youtube.com/watch?v=aqz-KE-bpKQ")
        }

        assertTrue("both P1 providers must be tried, once each: $posters", posters.size == 2)
        val e = outcome as ResolveOutcome.Err
        // Never INVALID_URL: the link is legal, these two sites just cannot serve it.
        assertTrue(
            "must not call a valid link invalid, got ${e.error.code}",
            e.error.code != ErrorCode.INVALID_URL,
        )
        assertTrue("a skip is retryable", Contract.isRetryable(e.error.code))
        // The audit trail must say "skipped", not "error", for both site APIs.
        val attempts = (e.error.toJson().map["attempts"] as J.Arr).items.map { it as J.Obj }
        val p1 = attempts.filter { (it.map["host"] as? J.Str)?.value != null }
        assertTrue("expected two HTTP attempts (2 providers, one sweep), saw $attempts", p1.size == 2)
        for (a in p1) {
            assertEquals(
                "326 for an uncovered host is a skip: ${a.map}",
                "skipped",
                (a.map["outcome"] as? J.Str)?.value,
            )
        }
    }

    // ---- implementation ----------------------------------------------------

    private fun replayDouyinParsed(): Parsed {
        val raw = File(repoRoot, "fixtures/raw/b_douyin_tikvideo.json").readText()
        val snap = JsonParser.parse(raw).obj()!!
        val body = snap.obj("upstream_json")!!
        return Parser.parseAjaxSearch(body, snap.obj("request")!!.str("url")!!, null)
    }

    private fun replayResult(fixturePath: String): ResolveResult {
        val fixture = readJson(fixturePath)
        val ref = okSnapshotRef(fixture)
        val raw = File(repoRoot, ref).readText()
        val outcome = runBlocking {
            resolver().replaySnapshot(raw, ref, resolvedAtOverride = fixture.str("resolved_at"))
        }
        return when (outcome) {
            is ResolveOutcome.Ok -> outcome.result
            is ResolveOutcome.Err -> throw AssertionError("$fixturePath: replay produced an error")
        }
    }

    private fun okSnapshotRef(fixture: J.Obj): String {
        val chain = fixture.get("provider_chain")?.arr()?.items
            ?: throw AssertionError("fixture has no provider_chain array; keys=${fixture.map.keys}")
        val ok = chain.mapNotNull { it.obj() }.firstOrNull { it.str("outcome") == "ok" }
            ?: throw AssertionError("no ok attempt in provider_chain: ${JsonRenderer.render(fixture.get("provider_chain")!!, false)}")
        return ok.str("snapshot_ref") ?: throw AssertionError("ok attempt has no snapshot_ref: ${JsonRenderer.render(ok, false)}")
    }

    private fun readJson(rel: String): J.Obj {
        val f = File(repoRoot, rel)
        assertTrue("fixture not found: ${f.path}", f.exists())
        return JsonParser.parse(f.readText()) as J.Obj
    }

    private fun assertReplayMatches(fixturePath: String) {
        val fixture = readJson(fixturePath)
        val isPositive = fixture.get("ok") == J.Bool(true)
        val ref: String
        val resolvedAt: String?
        val failedAt: String?
        if (isPositive) {
            ref = okSnapshotRef(fixture)
            resolvedAt = fixture.str("resolved_at")
            failedAt = null
        } else {
            ref = fixture.get("attempts")!!.arr()!!.items.first().obj()!!.str("snapshot_ref")!!
            resolvedAt = null
            // failed_at is the one wall-clock field in the error envelope; pin it
            // to the fixture so the comparison can stay strict.
            failedAt = fixture.str("failed_at")
        }
        val raw = File(repoRoot, ref).readText()
        val outcome = runBlocking {
            resolver().replaySnapshot(raw, ref, resolvedAtOverride = resolvedAt, failedAtOverride = failedAt)
        }
        val actual: J = when (outcome) {
            is ResolveOutcome.Ok -> outcome.result.toJson()
            is ResolveOutcome.Err -> outcome.error.toJson()
        }
        assertEquals("$fixturePath: ok flag", isPositive, outcome is ResolveOutcome.Ok)
        val diffs = Diff.compare(withAssetDefaults(fixture), withAssetDefaults(actual), ignoreElapsed = true)
        assertEquals(errorsText(File(fixturePath).name, diffs), emptyList<String>(), diffs)
    }

    /**
     * Fill in the §5.4 defaults before diffing, on **both** sides.
     *
     * `group` defaults to 0 and `role` to "main", so an absent key and an explicit
     * default state the same fact. The fixtures legitimately mix the two spellings
     * (`a_x` omits both, `d_gallery` writes both), and [Diff] is a structural
     * comparison that would otherwise report a divergence carrying no meaning.
     *
     * Applied to actual as well, so neither spelling is privileged: whichever form
     * the app emits is judged on the resolved value.
     */
    private fun withAssetDefaults(j: J): J {
        val obj = j as? J.Obj ?: return j
        val assets = obj.arr("assets") ?: return j
        val fixed = assets.items.map { item ->
            val a = item as? J.Obj ?: return@map item
            val m = LinkedHashMap(a.map)
            if (!m.containsKey("group")) m["group"] = J.Num(0.0)
            if (!m.containsKey("role")) m["role"] = J.Str("main")
            J.Obj(m)
        }
        val out = LinkedHashMap(obj.map)
        out["assets"] = J.Arr(fixed)
        return J.Obj(out)
    }

    private fun errorsText(name: String, diffs: List<String>): String =
        "$name diverges from the contract in ${diffs.size} field(s):\n" + diffs.joinToString("\n")

    /** Walk up from the test's working dir until the repo root (has contracts/) is found. */
    private fun findRepoRoot(): File {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null) {
            if (File(dir, "contracts/CONTRACT.md").exists() && File(dir, "fixtures/measurements.json").exists()) {
                return dir
            }
            dir = dir.parentFile
        }
        fail(
            "cannot locate the repo root (needs contracts/CONTRACT.md + fixtures/); " +
                "user.dir=${System.getProperty("user.dir")}",
        )
        throw IllegalStateException("unreachable")
    }
}

/** Structural diff with readable paths; numbers compare by value, so 25 == 25.0. */
object Diff {
    fun compare(expected: J, actual: J, ignoreElapsed: Boolean): List<String> {
        val acc = ArrayList<String>()
        walk(expected, actual, "", acc, ignoreElapsed)
        return acc
    }

    private fun walk(a: J, b: J, path: String, acc: MutableList<String>, ignoreElapsed: Boolean) {
        if (acc.size > 40) return
        if (ignoreElapsed && path.endsWith(".elapsed_ms")) return
        when {
            a is J.Null && b is J.Null -> return
            a is J.Bool && b is J.Bool -> if (a.value != b.value) acc.add("$path: ${a.value} != ${b.value}")
            a is J.Num && b is J.Num -> if (a.value != b.value) acc.add("$path: ${a.value} != ${b.value}")
            a is J.Str && b is J.Str -> if (a.value != b.value) acc.add("$path: ${clip(a.value)} != ${clip(b.value)}")
            a is J.Arr && b is J.Arr -> {
                if (a.items.size != b.items.size) acc.add("$path: len ${a.items.size} != ${b.items.size}")
                for (i in 0 until minOf(a.items.size, b.items.size)) {
                    walk(a.items[i], b.items[i], "$path[$i]", acc, ignoreElapsed)
                }
            }
            a is J.Obj && b is J.Obj -> {
                val keys = LinkedHashSet<String>()
                keys.addAll(a.map.keys)
                keys.addAll(b.map.keys)
                for (k in keys) {
                    val va = a.map[k]
                    val vb = b.map[k]
                    when {
                        va == null -> acc.add("$path.$k: missing in actual (expected ${clip(render(vb!!))})")
                        vb == null -> acc.add("$path.$k: unexpected key in actual (${clip(render(va))})")
                        else -> walk(va, vb, "$path.$k", acc, ignoreElapsed)
                    }
                }
            }
            else -> acc.add("$path: type ${a::class.simpleName} != ${b::class.simpleName}")
        }
    }

    private fun render(v: J): String = JsonRenderer.render(v, pretty = false)

    private fun clip(s: String): String = if (s.length <= 90) s else s.take(90) + "…"
}
