package com.shortvideo.downloader.core

/**
 * Pure derivations + error mapping — port of tools/probe/lib/derive.mjs and
 * tools/probe/lib/errors.mjs.
 *
 * One definition per decision ("what platform is this", "how do we derive
 * quality", "what error code does this upstream body mean") so that when the
 * Kotlin side and the Node side disagree about a fixture, the diff points here
 * instead of into two half-identical helpers.
 */
object Contract {

    const val SCHEMA_VERSION = "resolve-result/v1"
    const val ERROR_SCHEMA_VERSION = "resolve-error/v1"
    const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    val VIDEO_EXTS = setOf("mp4", "webm")
    val AUDIO_EXTS = setOf("mp3", "m4a")

    /** Label text is the ONLY input an HD hint may look at — never used for ranking. */
    private val HD_HINT = Regex(
        "(?:\\b(?:HD|FHD|UHD|4K|2K|1080p?|720p?|1440p?|2160p?)\\b|高清|超清|蓝光)",
        RegexOption.IGNORE_CASE,
    )

    fun isHdHint(label: String?): Boolean = label != null && HD_HINT.containsMatchIn(label)

    fun detectPlatform(u: String?): Platform {
        val host = Text.parseUrl(u)?.host ?: return Platform.UNKNOWN
        if (Regex("(^|\\.)(x\\.com|twitter\\.com)$").containsMatchIn(host)) return Platform.X
        if (Regex("(^|\\.)tiktok\\.com$").containsMatchIn(host)) return Platform.TIKTOK
        if (Regex("(^|\\.)(douyin\\.com|iesdouyin\\.com)$").containsMatchIn(host)) return Platform.DOUYIN
        return Platform.UNKNOWN
    }

    /**
     * Content id from the URL path when the platform puts it there.
     * Douyin short links (v.douyin.com/<code>) do NOT; [idFromAssets] covers them.
     */
    fun idFromUrl(u: String?, platform: Platform): String? {
        val path = Text.parseUrl(u)?.path ?: return null
        var m: MatchResult? = null
        when (platform) {
            Platform.X -> m = Regex("/status(?:es)?/(\\d{5,25})").find(path)
            Platform.DOUYIN -> m = Regex("/(?:video|note|slides|share/video)/(\\d{5,25})").find(path)
            Platform.TIKTOK -> m = Regex("/video/(\\d{5,25})").find(path)
            Platform.UNKNOWN -> {}
        }
        if (m == null) m = Regex("/(\\d{15,25})(?:/|$)").find(path)
        return m?.groupValues?.get(1)
    }

    /** Provider filenames embed the content id: `TikVideo.App_<awemeId>[-hd].mp4`. */
    fun idFromAssets(assets: List<Asset>): String? {
        for (a in assets) {
            val m = Regex("_(\\d{15,25})(?:-hd)?\\.(?:mp4|mp3|m4a|jpg)$").find(a.filename ?: "")
            if (m != null) return m.groupValues[1]
        }
        return null
    }

    /** Integer advertised in a label, e.g. "Download MP4 (3050p)" -> 3050. */
    fun labelQualityHint(label: String?): Int? {
        val s = label ?: return null
        val m = Regex("\\((\\d{2,4})p\\)", RegexOption.IGNORE_CASE).find(s)
            ?: Regex("\\b(\\d{3,4})p\\b", RegexOption.IGNORE_CASE).find(s)
            ?: return null
        return m.groupValues[1].toIntOrNull()
    }

    /**
     * Quality from the origin URL path ONLY.
     *
     * X encodes real frame geometry: `/vid/avc1/2160x3050/hash.mp4` -> min = 2160.
     * Douyin CDN paths carry no geometry -> null; measure it, never guess.
     * Short side because a 720x1280 portrait clip is a "720p" clip, and because
     * upstream labels use the long side ("3050p"), which is exactly why labels
     * are display-only.
     */
    fun qualityFromUrl(u: String?): Int? {
        val path = Text.parseUrl(u)?.path ?: return null
        val m = Regex("/(\\d{2,4})x(\\d{2,4})(?:/|$)").find(path) ?: return null
        val w = m.groupValues[1].toIntOrNull() ?: return null
        val h = m.groupValues[2].toIntOrNull() ?: return null
        if (w <= 0 || h <= 0 || w > 16384 || h > 16384) return null
        return minOf(w, h)
    }

    // ---- ext derivation (CONTRACT.md §5.2) ---------------------------------

    private val EXT_BY_MIME = listOf(
        Regex("video/mp4", RegexOption.IGNORE_CASE) to "mp4",
        Regex("video/webm", RegexOption.IGNORE_CASE) to "webm",
        Regex("audio/mpeg|audio/mp3", RegexOption.IGNORE_CASE) to "mp3",
        Regex("audio/aac|audio/mp4", RegexOption.IGNORE_CASE) to "m4a",
        Regex("image/jpe?g", RegexOption.IGNORE_CASE) to "jpg",
    )

    private val EXT_BY_PATH = listOf(
        Regex("\\.mp4$", RegexOption.IGNORE_CASE) to "mp4",
        Regex("\\.mp3$", RegexOption.IGNORE_CASE) to "mp3",
        Regex("\\.m4a$", RegexOption.IGNORE_CASE) to "m4a",
        Regex("\\.webm$", RegexOption.IGNORE_CASE) to "webm",
        Regex("\\.jpe?g$", RegexOption.IGNORE_CASE) to "jpg",
        Regex("\\.png$", RegexOption.IGNORE_CASE) to "png",
        Regex("\\.webp$", RegexOption.IGNORE_CASE) to "webp",
    )

    fun extFromFilename(name: String?): String? {
        val m = Regex("\\.([A-Za-z0-9]{1,8})$").find(name ?: "") ?: return null
        val e = m.groupValues[1].lowercase()
        return if (e == "jpeg") "jpg" else e
    }

    fun extFromUrl(u: String?): String? {
        val p = Text.parseUrl(u) ?: return null
        val mime = Text.queryParam(p.query, "mime_type") ?: ""
        for ((re, ext) in EXT_BY_MIME) if (re.containsMatchIn(mime)) return ext
        for ((re, ext) in EXT_BY_PATH) if (re.containsMatchIn(p.path)) return ext
        // Douyin CDN paths are extensionless; mime_type is the only hint there.
        if (Regex("/video/tos/").containsMatchIn(p.path)) return "mp4"
        if (Regex("ies-music|/music/").containsMatchIn(p.path)) return "mp3"
        return null
    }

    // ---- error codes (CONTRACT.md §3.3) ------------------------------------

    val ERROR_CODES = listOf(
        ErrorCode.INVALID_URL,
        ErrorCode.NOT_FOUND,
        ErrorCode.PRIVATE,
        ErrorCode.NETWORK_UNREACHABLE,
        ErrorCode.RATE_LIMITED,
        ErrorCode.EXTRACTION_FAILED,
        ErrorCode.URL_EXPIRED,
    )

    /** Codes for which retrying the same request can never help. */
    val TERMINAL_CODES = setOf(ErrorCode.INVALID_URL, ErrorCode.NOT_FOUND, ErrorCode.PRIVATE)

    fun isRetryable(code: ErrorCode): Boolean = code !in TERMINAL_CODES

    /**
     * Which platforms each site-API provider actually serves.
     *
     * Copied verbatim from CONTRACT.md §6.4.2, which is the **normative** source:
     * both implementations must use this table rather than infer coverage from
     * anything a provider happens to say. It exists solely to adjudicate `326`
     * (see [isUnsupportedPlatform]) — it does not change the try order of §6.4,
     * because "who do I ask first" and "who may declare this link legal" are
     * different questions.
     *
     * A provider absent from this map covers nothing, which is why every lookup
     * uses `orEmpty()`.
     */
    val PROVIDER_COVERS: Map<ProviderId, Set<Platform>> = mapOf(
        ProviderId.XDOWN_API to setOf(Platform.X),
        ProviderId.TIKVIDEO_API to setOf(Platform.DOUYIN, Platform.TIKTOK),
    )

    /**
     * A provider that does not handle this platform answers 326 with a pointer
     * to a sibling site ("belongs to Twitter (X). Use xdown.app …"). That is
     * "wrong provider", NOT "bad link": treating it as INVALID_URL lets a
     * fallback provider overwrite the real reason the primary failed
     * (observed: xdown said 404 NOT_FOUND, tikvideo then said 326, caller was
     * told INVALID_URL). CONTRACT.md §3.4.1.
     *
     * The decision is made **only** from `statusCode` plus the input URL's host —
     * never from `p` or `msg`. Those two are prose a provider is free to change or
     * omit, and depending on them broke a real user link: xdown answered 326
     * without a `p` field, this function returned false, the 326 fell through to
     * [fromUpstreamBody] and became a terminal INVALID_URL, so a perfectly valid
     * YouTube link was reported as "链接不合法". `p`/`msg` now only reach the audit
     * note (see the caller).
     *
     * `326` means "this provider cannot handle this link", and there are two very
     * different reasons. Only the host can tell them apart (CONTRACT.md §6.4.2):
     *
     *  - host IS inside the provider's coverage → the link is malformed for a site
     *    the provider does serve → terminal INVALID_URL;
     *  - host is NOT covered → "you are at the wrong site" → skipped, keep trying.
     *
     * @param providerId which provider produced this body; null means "unknown
     *   caller" and is treated as not-claimed (see below).
     * @param sourceUrl the link being resolved; null likewise.
     */
    fun isUnsupportedPlatform(
        body: J.Obj?,
        providerId: ProviderId? = null,
        sourceUrl: String? = null,
    ): Boolean {
        if (body == null) return false
        // Only the number identifies 326. Prose and `p` are deliberately ignored.
        if (body.dbl("statusCode")?.toInt() != 326) return false
        // Without both pieces of context we cannot compare host against coverage,
        // so we do not claim it. Guessing here would either fabricate a terminal
        // error (the bug being fixed) or silently drop a real one.
        val pid = providerId ?: return true
        val url = sourceUrl ?: return true
        // Two different paths reach "skipped" here, and they must not be conflated:
        //
        //  1. The URL has a host, but no `detectPlatform` pattern knows it
        //     (`https://vimeo.com/…` → UNKNOWN). The link is real and simply not
        //     this provider's business, so another provider (or P2 yt-dlp) may well
        //     handle it. Covered by the table lookup at the end.
        //
        //  2. The string has no parseable host at all. We cannot compare a host to
        //     the coverage table when there is no host, so we know nothing and must
        //     not claim. This branch exists for replay and defensive callers: the
        //     live path can never reach a provider this way, because
        //     `ResponseText.isHttpUrl` (which requires a non-empty host) rejects
        //     such input at pre-flight with its own INVALID_URL.
        //
        // Both return `true` = "we are not claiming this link", but for opposite
        // epistemic reasons: (1) knows the link is foreign, (2) does not know.
        // Recording a terminal INVALID_URL from the P1 layer for case (2) would be
        // borrowing pre-flight's conclusion on evidence P1 does not have — and a
        // terminal verdict is the expensive mistake this whole clause exists to
        // prevent.
        if (Text.parseUrl(url)?.host.isNullOrBlank()) return true
        // A platform missing from the table is not covered by definition
        // (`orEmpty()`), which is what §6.4.2 requires.
        return detectPlatform(url) !in PROVIDER_COVERS[pid].orEmpty()
    }

    /**
     * Derive a contract error from an upstream ajaxSearch body.
     *
     * The trap (CONTRACT.md §3.2): `status` is the string "ok" on BOTH failures,
     * so a client keying on status=="ok" reports an invalid link as success.
     * `statusCode` is the only reliable discriminator.
     *
     * **Order dependency for 326 (do not "simplify" this away):** callers must
     * consult [isUnsupportedPlatform] *first*. If it returned true the 326 was
     * "wrong site", the attempt is skipped, and this function is never reached;
     * if it returned false the host IS inside that provider's coverage, so the 326
     * really does mean the link is malformed for a site the provider serves, and
     * mapping it to a terminal `INVALID_URL` here is correct. Calls that bypass
     * the first check would report every cross-site 326 as an invalid link — the
     * exact bug §3.4.1 exists to prevent.
     */
    fun fromUpstreamBody(body: J.Obj?): ContractError? {
        if (body == null) return null
        val msg = body.str("msg")
        val code = body.dbl("statusCode")?.toInt()
        if (code == 326) return ContractError(ErrorCode.INVALID_URL, "not_a_supported_link", msg)
        if (code == 404) {
            // Upstream conflates deleted with private; keep the coarse code and
            // record the ambiguity instead of inventing a distinction it cannot make.
            val hint = if (Regex("private|blocked|protect", RegexOption.IGNORE_CASE).containsMatchIn(msg ?: "")) {
                "private_or_deleted"
            } else {
                "deleted"
            }
            return ContractError(ErrorCode.NOT_FOUND, hint, msg)
        }
        if (code == 403) return ContractError(ErrorCode.PRIVATE, "forbidden", msg)
        if (code == 429) return ContractError(ErrorCode.RATE_LIMITED, "throttled", msg)
        val status = body.str("status")
        if (status == "error" || status == "fail") {
            return ContractError(ErrorCode.EXTRACTION_FAILED, "upstream_error_status", msg)
        }
        return null
    }

    /** Map an HTTP status + thrown parser reason to a contract error. */
    fun fromTransport(httpStatus: Int, parserReason: String?): ContractError {
        if (httpStatus == 429) return ContractError(ErrorCode.RATE_LIMITED, "http_429", null)
        if (httpStatus == 403) return ContractError(ErrorCode.PRIVATE, "http_403", null)
        if (httpStatus == 404) return ContractError(ErrorCode.NOT_FOUND, "http_404", null)
        if (httpStatus >= 400) return ContractError(ErrorCode.EXTRACTION_FAILED, "http_$httpStatus", null)
        return ContractError(ErrorCode.EXTRACTION_FAILED, parserReason ?: "parser_rejected", null)
    }
}

enum class Platform(val wire: String) {
    X("x"),
    DOUYIN("douyin"),
    TIKTOK("tiktok"),
    UNKNOWN("unknown");

    companion object {
        fun fromWire(s: String?): Platform = entries.firstOrNull { it.wire == s } ?: UNKNOWN
    }
}

enum class ErrorCode(val wire: String) {
    INVALID_URL("INVALID_URL"),
    NOT_FOUND("NOT_FOUND"),
    PRIVATE("PRIVATE"),
    NETWORK_UNREACHABLE("NETWORK_UNREACHABLE"),
    RATE_LIMITED("RATE_LIMITED"),
    EXTRACTION_FAILED("EXTRACTION_FAILED"),
    URL_EXPIRED("URL_EXPIRED");

    companion object {
        fun fromWire(s: String?): ErrorCode? = entries.firstOrNull { it.wire == s }
    }
}

/** Upstream/provider error before it is shaped into a ResolveError envelope. */
data class ContractError(
    val code: ErrorCode,
    val hint: String?,
    val upstreamMsg: String?,
    val details: J.Obj? = null,
)

/**
 * Provider ids, in the exact wire spelling the contract uses. Using an enum
 * rather than free strings keeps `provider_chain[].provider` schema-valid by
 * construction.
 */
enum class ProviderId(val wire: String, val host: String?, val endpoint: String?) {
    XDOWN_API("xdown.api/ajaxSearch", "xdown.app", "/api/ajaxSearch"),
    TIKVIDEO_API("tikvideo.api/ajaxSearch", "tikvideo.app", "/api/ajaxSearch"),
    YT_DLP("yt-dlp", null, null),
    NATIVE_DOUYIN("native.douyin", null, null),
    NATIVE_TIKTOK("native.tiktok", null, null);

    companion object {
        fun fromWire(s: String?): ProviderId? = entries.firstOrNull { it.wire == s }

        /**
         * Priority encodes *measured* capability, not preference
         * (CONTRACT.md §6.4): tikvideo is the one that produced a working
         * douyin result; xdown is the one that produced a working X result.
         * Both hosts serve the same request contract, so each is a real
         * fallback for the other — but tikvideo answers 326 for X and is then
         * recorded as `skipped`, not as a failure.
         */
        /**
         * Provider order, by platform capability (CONTRACT.md §6.4.1).
         *
         * For a platform the P1 sites cover (x/douyin/tiktok) P1 goes first: it is
         * the path measured to work for those hosts.
         *
         * For ANY other host yt-dlp (P2) must go first. Both P1 sites answer
         * `statusCode:326` ("this link belongs to Twitter, use xdown.app") for
         * every host they do not cover. 326 maps to a TERMINAL `INVALID_URL`, so
         * a chain that asks P1 first breaks on the spot and P2 never runs — the
         * user gets "invalid link" for a YouTube/Instagram URL that yt-dlp could
         * have resolved. The plugin side (chain.mjs) orders it `[p2, p1, p3]`;
         * this must match, and the order is asserted in ChainOrderTest.
         */
        fun chainFor(platform: Platform): List<ProviderId> = when (platform) {
            Platform.X -> listOf(XDOWN_API, TIKVIDEO_API)
            Platform.DOUYIN -> listOf(TIKVIDEO_API, XDOWN_API)
            Platform.TIKTOK -> listOf(TIKVIDEO_API, XDOWN_API)
            Platform.UNKNOWN -> listOf(YT_DLP, XDOWN_API, TIKVIDEO_API)
        }
    }
}
