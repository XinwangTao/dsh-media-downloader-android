package com.shortvideo.downloader.core

import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.util.concurrent.TimeUnit
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * The resolver: link -> ResolveResult | ResolveError. Port of
 * tools/probe/resolve.mjs, including its two execution paths:
 *
 *  - [replaySnapshot] — offline, 0 requests, driven by fixtures/raw snapshots.
 *    This is the parity surface: the same upstream bytes must produce the same
 *    result on both implementations (CONTRACT.md §9).
 *  - [resolveLive] — the provider chain with the documented escalation rules.
 *
 * Invariants (CONTRACT.md §3.4, §4.3, §7):
 *  * terminal codes (INVALID_URL / NOT_FOUND / PRIVATE) break the chain at once;
 *    a later provider must never overwrite the real reason with its own 326.
 *  * <= 1 upstream request per second, serial, and only *declared* retries:
 *    one per provider ([P1RetryPolicy]) plus one whole-chain sweep
 *    ([ChainRetryPolicy]) — never an open-ended retry loop.
 *  * never downloads media here, and never caches a signed URL.
 */
/** How one provider in the chain must be executed. */
internal sealed interface ProviderPlan {
    /** P2: run a process, not an HTTP request. */
    data object YtDlp : ProviderPlan

    /** A usable POST /api/ajaxSearch endpoint. */
    data class Http(val host: String, val endpoint: String) : ProviderPlan

    /** Declared in the enum but not reachable from this chain. */
    data class Unreachable(val reason: String) : ProviderPlan
}

/**
 * Decides how to execute a provider — **without ever force-unwrapping**.
 *
 * This is the exact site of the release crash: the loop used to read
 * `providerId.host!!` for every provider, and [ProviderId.YT_DLP] carries a
 * null host by design, so a non-x/douyin/tiktok link killed the process. Pulled
 * out as a pure function so the property "no provider can be planned into an
 * HTTP call with a null host" is asserted directly, instead of being an
 * unreachable branch that a mutation can quietly reintroduce.
 */
internal fun planFor(providerId: ProviderId): ProviderPlan = when (providerId) {
    ProviderId.YT_DLP -> ProviderPlan.YtDlp
    else -> {
        val host = providerId.host
        val endpoint = providerId.endpoint
        if (host == null || endpoint == null) {
            ProviderPlan.Unreachable(
                "provider has no HTTP endpoint (host=$host, endpoint=$endpoint); " +
                    "not attempted by the HTTP chain",
            )
        } else {
            ProviderPlan.Http(host, endpoint)
        }
    }
}

/**
 * CONTRACT.md §7: at most one upstream request per second.
 *
 * The single source of truth for that number on this side: [OkHttpPoster]'s
 * mutex spacing and the `NETWORK_UNREACHABLE` retry backoff both read it, so the
 * two can never drift into two numbers for one rule — that is how a spec rots.
 */
internal const val MIN_REQUEST_GAP_MS: Long = 1_100L

/**
 * How a P1 (site-API) provider failure may be retried. Hash-parity with the
 * plugin side (CONTRACT.md §3.3: `NETWORK_UNREACHABLE` → "back off and retry, or
 * move to the next provider").
 *
 * Only transport-shaped failures qualify: they describe *this moment*, never the
 * link. Both durations come from measurement, not taste:
 *
 *  - `NETWORK_UNREACHABLE` waits [MIN_REQUEST_GAP_MS] — the same 1100 ms the
 *    rate limiter already imposes. A retry cannot beat that gap anyway, so
 *    reusing the constant keeps one number instead of two.
 *  - `RATE_LIMITED` waits 3000 ms: the provider sits behind an nginx 429 quota
 *    (measured: 2 of 5 rapid requests throttled), and §3.3 asks for a
 *    multi-second backoff rather than an immediate re-hit.
 *
 * INVALID_URL / NOT_FOUND / PRIVATE are absent by design — they are verdicts
 * about the link, so a second attempt only costs a request and delays an answer
 * that cannot change.
 *
 * [maxRetries] is 1 (two attempts total). The durations are injectable so unit
 * tests can pin the retry *shape* without sleeping seconds.
 */
data class P1RetryPolicy(
    val maxRetries: Int = 1,
    val networkBackoffMs: Long = MIN_REQUEST_GAP_MS,
    val rateLimitBackoffMs: Long = 3_000,
) {
    /** Backoff for [code], or null when this code must never be retried. */
    fun backoffFor(code: ErrorCode): Long? = when (code) {
        ErrorCode.NETWORK_UNREACHABLE -> networkBackoffMs
        ErrorCode.RATE_LIMITED -> rateLimitBackoffMs
        else -> null
    }
}

/**
 * CONTRACT.md §3.3, the second half of the `EXTRACTION_FAILED` row:
 * "换下一个 provider；全链失败则重试一次".
 *
 * The two halves are different questions, so they live in different places.
 * "Ask the *next* provider" is per-provider escalation and is handled by the
 * chain loop. "Ask the *whole chain* again" is this policy, and it was missing:
 * every provider can fail at once for one transient reason (a dropped socket on
 * a phone radio, one 429 from a shared egress IP), and a single sweep used to be
 * the final answer — a link that would have resolved one second later was
 * reported as unrecoverable.
 *
 * Bounds, so this cannot become a retry storm:
 *  * at most [maxExtraPasses] extra whole-chain passes (2 sweeps total), driven
 *    by a plain loop — never recursion;
 *  * never for a terminal code: INVALID_URL / NOT_FOUND / PRIVATE are verdicts
 *    about the link, so asking again only spends a request (§3.4.1).
 *
 * [backoffMs] is [MIN_REQUEST_GAP_MS], not a new number: §7 already forbids two
 * requests closer together than that, so the second sweep cannot come back
 * faster anyway. Injectable so unit tests can pin the retry *shape* without
 * sleeping out a real second.
 */
data class ChainRetryPolicy(
    val maxExtraPasses: Int = 1,
    val backoffMs: Long = MIN_REQUEST_GAP_MS,
)

/**
 * The only codes a whole-chain retry may be triggered by.
 *
 * This is deliberately **not** "every non-terminal code". Reading CONTRACT.md
 * §3.3 row by row, the matrix promises a whole-chain retry for exactly two:
 *
 *  * `EXTRACTION_FAILED` — "换下一个 provider；**全链失败则重试一次**";
 *  * `URL_EXPIRED`      — "**只能重新解析**", and re-resolving *is* re-running
 *    the chain.
 *
 * `NETWORK_UNREACHABLE` and `RATE_LIMITED` are **excluded on purpose**: each
 * already gets its own backed-off retry at the single-provider level
 * ([P1RetryPolicy]). Sweeping the whole chain again for them would be a *third*
 * attempt at the same thing and would take the worst case from "2 attempts per
 * provider" to "4 × every provider" — without the matrix ever promising it.
 *
 * Same set as `CHAIN_RETRY_CODES` on the Node side; the two must not drift.
 */
internal val CHAIN_RETRY_CODES: Set<ErrorCode> = setOf(
    ErrorCode.EXTRACTION_FAILED,
    ErrorCode.URL_EXPIRED,
)

/**
 * Note prefix that marks an attempt as belonging to the retry sweep.
 *
 * The contract's audit trail is one flat list, so "which sweep saw this?" has to
 * be written into the record itself; an operator looking at a doubled request
 * count must be able to tell the first sweep's failures from the retry's.
 */
internal const val CHAIN_ATTEMPT_2: String = "chain attempt 2"

class Resolver(
    private val measurements: Measurements?,
    private val http: FormPoster = OkHttpPoster(),
    private val snapshotSink: SnapshotSink? = null,
    /**
     * P2 (yt-dlp). Null means "not available in this build/host": the chain then
     * records an honest skip instead of pretending the provider ran.
     */
    private val ytDlp: YtDlpSource? = null,
    /**
     * P1 retry rule (CONTRACT.md §3.3). Injectable so tests can drive the shape
     * of a retry without waiting out a real multi-second backoff.
     */
    private val p1Retry: P1RetryPolicy = P1RetryPolicy(),
    /**
     * Whole-chain retry rule (CONTRACT.md §3.3, "全链失败则重试一次"). Injectable
     * for the same reason as [p1Retry]: the shape of the retry is what must be
     * asserted, not a real second spent waiting.
     */
    private val chainRetry: ChainRetryPolicy = ChainRetryPolicy(),
) {

    // ---- public API --------------------------------------------------------

    /**
     * Offline replay: parse a raw snapshot and assemble the contract result.
     * @param snapshotRef workspace-relative path recorded on the attempt
     * @param resolvedAtOverride the reference replay pins resolved_at to the
     *        fixture's value so parity is exact rather than wall-clock dependent
     */
    suspend fun replaySnapshot(
        snapshotText: String,
        snapshotRef: String,
        resolvedAtOverride: String? = null,
        failedAtOverride: String? = null,
    ): ResolveOutcome {
        val snap = try {
            JsonParser.parse(snapshotText) as J.Obj
        } catch (e: Exception) {
            return buildError(
                sourceUrl = "",
                code = ErrorCode.EXTRACTION_FAILED,
                message = "snapshot is not valid JSON: ${e.message}",
                hint = "replay",
                details = jobj("replay_of" to J.Str(snapshotRef)),
                attempts = listOf(
                    Attempts.replayAttempt(ProviderId.NATIVE_DOUYIN, null, null, "error", ErrorCode.EXTRACTION_FAILED, null, snapshotRef),
                ),
                failedAt = failedAtOverride ?: Text.nowIso(),
            )
        }

        val sourceUrl = snap.obj("request")?.str("url") ?: ""
        val platform = snap.str("platform")?.let { Platform.fromWire(it) } ?: Contract.detectPlatform(sourceUrl)
        val transport = snap.obj("request")?.str("transport") ?: ""
        val host = Regex("https://([^/\\s]+)").find(transport)?.groupValues?.get(1)
        val providerId = if (host != null) snapshotProviderId(host, platform) else ProviderId.NATIVE_DOUYIN
        val endpoint = if (host != null) "/api/ajaxSearch" else null
        val resolvedAt = resolvedAtOverride ?: snap.str("captured_at") ?: Text.nowIso()

        // A transport failure captured as evidence: the bytes never arrived.
        val observedError = snap.str("observed_error")
        if (observedError != null) {
            val code = ErrorCode.fromWire(observedError) ?: ErrorCode.EXTRACTION_FAILED
            return buildError(
                sourceUrl = sourceUrl,
                code = code,
                message = snap.str("observed_message") ?: observedError,
                hint = snap.str("observed_cause"),
                details = jobj(
                    "replay_of" to J.Str(snapshotRef),
                    "elapsed_budget_ms" to (snap.long("elapsed_budget_ms")?.toDouble()?.let { J.Num(it) } ?: J.Null),
                ),
                attempts = listOf(
                    Attempts.replayAttempt(
                        providerId, host, endpoint, "unreachable", code,
                        snap.long("elapsed_budget_ms"), snapshotRef,
                    ),
                ),
                failedAt = failedAtOverride ?: Text.nowIso(),
            )
        }

        val body = snap.obj("upstream_json") ?: J.Obj(LinkedHashMap())

        // Same §3.4.1 judge as the live path, and it has to run *here* too.
        //
        // Replay used to jump straight to [Contract.fromUpstreamBody], so a 326
        // snapshot from a provider that does not cover the host became a terminal
        // INVALID_URL — the exact defect the live path was just fixed for. The
        // defect exists once per code path, so fixing only one of them leaves a
        // copy behind: `fixtures/raw/neg_unsupported_no_p.json` (a real capture of
        // a YouTube Shorts link answered by xdown) replays as "invalid link" here
        // while the live chain correctly skips.
        //
        // A replay has no remaining providers, so "this provider declined" is
        // reported as a retryable extraction failure with the attempt recorded as
        // `skipped` — the same outcome the live chain reaches when every provider
        // skips. What it must never do is call the link invalid.
        if (Contract.isUnsupportedPlatform(body, providerId, sourceUrl)) {
            return buildError(
                sourceUrl = sourceUrl,
                code = ErrorCode.EXTRACTION_FAILED,
                message = "provider does not cover this host (326); a live chain would try the next provider",
                hint = "provider_skipped",
                details = jobj(
                    "replay_of" to J.Str(snapshotRef),
                    "upstream_status_code" to J.Num(326.0),
                ),
                attempts = listOf(
                    Attempts.replayAttempt(
                        providerId, host, endpoint, "skipped", null,
                        snap.long("elapsed_budget_ms"), snapshotRef,
                    ),
                ),
                failedAt = failedAtOverride ?: Text.nowIso(),
            )
        }

        Contract.fromUpstreamBody(body)?.let { up ->
            return buildError(
                sourceUrl = sourceUrl,
                code = up.code,
                message = up.upstreamMsg ?: up.code.wire,
                hint = up.hint,
                details = jobj(
                    "replay_of" to J.Str(snapshotRef),
                    "upstream_status_code" to (body.dbl("statusCode")?.let { J.Num(it) } ?: J.Null),
                ),
                attempts = listOf(
                    Attempts.replayAttempt(providerId, host, endpoint, "error", up.code, null, snapshotRef),
                ),
                failedAt = failedAtOverride ?: Text.nowIso(),
            )
        }

        val parsed = try {
            Parser.parseAjaxSearch(body, sourceUrl, Contract.idFromUrl(sourceUrl, platform))
        } catch (e: ParseException) {
            val mapped = Contract.fromTransport(snap.long("http_status")?.toInt() ?: 0, e.reason)
            return buildError(
                sourceUrl = sourceUrl,
                code = mapped.code,
                message = e.message ?: mapped.hint ?: "parse failed",
                hint = mapped.hint,
                details = jobj("replay_of" to J.Str(snapshotRef)),
                attempts = listOf(
                    Attempts.replayAttempt(providerId, host, endpoint, "error", mapped.code, null, snapshotRef),
                ),
                failedAt = failedAtOverride ?: Text.nowIso(),
            )
        }

        return ResolveOutcome.Ok(
            assemble(
                sourceUrl = sourceUrl,
                platform = platform,
                parsed = parsed,
                providerId = providerId,
                attempts = listOf(
                    Attempts.replayOk(providerId, host, endpoint, snapshotRef, attemptNote(parsed)),
                ),
                resolvedAt = resolvedAt,
                idOverride = null,
            ),
        )
    }

    /** Live resolve through the provider chain. Never throws a contract failure. */
    suspend fun resolveLive(rawInput: String, persistSnapshots: Boolean = true): ResolveOutcome {
        // Extract first: the real input is usually a share blob, not a bare link
        // ("5.89 复制打开抖音… https://v.douyin.com/xxx/ :6pm 05/26"). Demanding
        // `^https?://` here would reject precisely what users paste.
        val url = ResponseText.firstUrl(rawInput) ?: rawInput.trim()

        // Pre-flight: no link in the text can never become a result, so do not
        // spend a request on it. The attempt still names the provider we *would*
        // have used, so the audit trail says "nothing was called" honestly.
        if (!ResponseText.isHttpUrl(url)) {
            return buildError(
                sourceUrl = rawInput,
                code = ErrorCode.INVALID_URL,
                message = if (rawInput.isBlank()) "input is empty" else "input contains no http(s) URL",
                hint = "preflight",
                // Record both forms: it is the evidence that extraction ran and
                // that nothing was attempted with the raw blob.
                details = jobj(
                    "input" to J.Str(rawInput),
                    "extracted" to J.Null,
                    "requests" to J.Num(0.0),
                ),
                attempts = listOf(preflightAttempt(ProviderId.chainFor(Contract.detectPlatform(url)).first())),
                failedAt = Text.nowIso(),
            )
        }

        val platform = Contract.detectPlatform(url)
        val attempts = ArrayList<J.Obj>()
        val chain = ProviderId.chainFor(platform)
        var lastError: ContractError? = null
        var stoppedAt: ProviderId? = null

        // CONTRACT.md §3.3, second half: "全链失败则重试一次". The escalation half
        // ("换下一个 provider") has always been here; the retry half was missing,
        // so one transient bad moment — a dropped socket, one 429 — ended the
        // resolve even though every provider was worth a second ask.
        //
        // The sweep is a *loop*, never recursion, and [ChainRetryPolicy] caps it:
        // a terminal verdict ends the run immediately, because asking again cannot
        // change what the link is.
        val passes = 1 + chainRetry.maxExtraPasses.coerceAtLeast(0)
        var pass = 1
        var lastPassStart = 0
        // Set by the sweep that ends: did any provider actually try and fail, as
        // opposed to every provider skipping? Only a real failure gives a second
        // sweep anything new to learn (§3.3.2 rule 3).
        var sawRealFailure = false

        while (true) {
            // Attempts are one flat, append-only list. Remembering where this
            // sweep begins is what lets the retry sweep be labelled afterwards
            // without every attempt builder having to know about §3.3.
            lastPassStart = attempts.size
            when (val sweep = runChainPass(url, platform, chain, attempts, persistSnapshots)) {
                is PassOutcome.Done -> return ResolveOutcome.Ok(sweep.result)
                is PassOutcome.Exhausted -> {
                    lastError = sweep.lastError
                    stoppedAt = sweep.stoppedAt
                    sawRealFailure = sweep.sawRealFailure
                }
            }
            // Terminal = the link, not this moment, is the problem (§3.4.1).
            // Beyond 'not terminal', §3.3.2 narrows *which* non-terminal codes may
            // sweep again: only the two the matrix actually promises a
            // whole-chain retry for, and only when something really failed. See
            // [CHAIN_RETRY_CODES] for why the network codes are excluded.
            val terminal = lastError != null && lastError!!.code in Contract.TERMINAL_CODES
            val retryPromised = lastError != null && lastError!!.code in CHAIN_RETRY_CODES
            if (terminal || !retryPromised || !sawRealFailure || pass >= passes) break
            pass++
            // §7's floor is the backoff: a second sweep cannot come back faster
            // than the rate limit allows anyway, so there is exactly one number.
            if (chainRetry.backoffMs > 0) delay(chainRetry.backoffMs)
        }

        // The retry sweep belongs *inside* the audit trail, never instead of it:
        // a run that retried and a run that did not must be distinguishable from
        // the record alone. A run that never retried is left untouched, so its
        // envelope stays byte-identical to the single-sweep shape.
        if (pass > 1) markChainRetry(attempts, lastPassStart)

        // Be explicit about providers a terminal stop skipped, so the audit
        // trail explains the absence instead of leaving a silent gap.
        if (stoppedAt != null) {
            val rest = chain.drop(chain.indexOf(stoppedAt) + 1)
            for (providerId in rest) {
                attempts.add(
                    Attempts.notAttempted(
                        providerId,
                        "not attempted: terminal ${lastError?.code?.wire} from ${stoppedAt.wire} means the link, not the provider, is the problem",
                    ),
                )
            }
        }

        // INVALID_URL / NOT_FOUND / PRIVATE are terminal: claiming "we would
        // have tried P3" would be a lie, so only non-terminal failures get the
        // declared-but-unavailable entries.
        val terminal = lastError != null && lastError!!.code in Contract.TERMINAL_CODES
        if (!terminal) {
            // P2 is no longer declared-unavailable: it ran (or was skipped by its
            // own branch above). Emitting a "not shipped" note here would write a
            // false statement into the audit trail — it used to say yt-dlp was
            // absent from the Android build, which stopped being true once
            // youtubedl-android was integrated.
            attempts.add(
                Attempts.notAttempted(
                    if (platform == Platform.DOUYIN) ProviderId.NATIVE_DOUYIN else ProviderId.NATIVE_TIKTOK,
                    "P3 disabled: direct ${if (platform == Platform.DOUYIN) "v.douyin.com" else "target"} fetch is not attempted by the app",
                ),
            )
        }

        val code = lastError?.code ?: ErrorCode.EXTRACTION_FAILED
        val chainJson = J.Arr(chain.map { J.Str(it.wire) })
        val details = LinkedHashMap<String, J>()
        details["platform"] = J.Str(platform.wire)
        details["chain"] = chainJson
        // Only a run that actually retried says so: a single-sweep envelope must
        // stay byte-identical, so this key is absent rather than `1`.
        if (pass > 1) details["chain_attempts"] = J.Num(pass.toDouble())
        lastError?.details?.map?.let { details.putAll(it) }
        return buildError(
            sourceUrl = url,
            code = code,
            message = lastError?.upstreamMsg ?: "all providers failed for ${platform.wire}",
            hint = lastError?.hint,
            details = J.Obj(details),
            attempts = attempts,
            failedAt = Text.nowIso(),
        )
    }

    /** Outcome of one full sweep over the provider chain. */
    private sealed interface PassOutcome {
        /** A provider resolved: the sweep — and the whole resolve — ends here. */
        data class Done(val result: ResolveResult) : PassOutcome

        /**
         * No provider produced a result. [lastError] is the strongest reason the
         * sweep recorded (null when every provider merely skipped: nothing was
         * claimed, so nothing failed), [stoppedAt] the provider whose terminal
         * verdict ended the sweep early.
         *
         * [sawRealFailure] distinguishes "a provider tried and failed" from "no
         * provider could even be tried": every provider skipping produces the
         * same sweep again, so re-running it is pure cost with zero new
         * information (§3.3.2 rule 3).
         */
        data class Exhausted(
            val lastError: ContractError?,
            val stoppedAt: ProviderId?,
            val sawRealFailure: Boolean,
        ) : PassOutcome
    }

    /**
     * One sweep over [chain]: ask every provider in order, exactly once each
     * (plus the per-provider §3.3 retry inside [httpStepWithRetry]).
     *
     * Pulled out of [resolveLive] so that "the chain ran again" is a loop over a
     * named thing rather than a re-indented block: the whole-chain retry is a
     * decision about *sweeps*, while escalation is a decision inside a sweep, and
     * keeping them in one function is how they begin to look like the same rule.
     *
     * Every attempt is appended to [attempts] in order, so a caller can delimit a
     * sweep by position instead of re-deriving it from timestamps.
     */
    private suspend fun runChainPass(
        url: String,
        platform: Platform,
        chain: List<ProviderId>,
        attempts: MutableList<J.Obj>,
        persistSnapshots: Boolean,
    ): PassOutcome {
        var lastError: ContractError? = null
        var stoppedAt: ProviderId? = null
        // A provider that *tried and failed* is the only thing a second sweep can
        // learn something new from; skips are not failures (§3.3.2 rule 3).
        var sawRealFailure = false

        chainLoop@ for (providerId in chain) {
            val started = System.currentTimeMillis()

            // P2 is a *process*, not an HTTP endpoint. Dispatching on the provider
            // rather than dereferencing host/endpoint is what fixes the release
            // crash: YT_DLP carries host == null and endpoint == null by design
            // (see ProviderId), so the old `host!!` threw an NPE for every link
            // that is not x/douyin/tiktok — i.e. every site yt-dlp exists for.
            when (val plan = planFor(providerId)) {
                is ProviderPlan.YtDlp -> {
                    val outcome = resolveViaYtDlp(url, platform, started, attempts)
                    when (outcome) {
                        is YtDlpStep.Done -> return PassOutcome.Done(outcome.result)
                        is YtDlpStep.Terminal -> {
                            lastError = outcome.error
                            stoppedAt = providerId
                            break@chainLoop
                        }
                        is YtDlpStep.Retryable -> {
                            lastError = outcome.error
                            sawRealFailure = true
                        }
                        YtDlpStep.Skip -> Unit
                    }
                    continue@chainLoop
                }

                is ProviderPlan.Unreachable -> {
                    // Declared but not reachable over HTTP (e.g. the native
                    // scrapers, which are a separate code path). Recorded, not
                    // crashed on.
                    attempts.add(Attempts.notAttempted(providerId, plan.reason))
                    continue@chainLoop
                }

                is ProviderPlan.Http -> {
                    // P1 gets one backed-off retry before the chain gives up on
                    // it. §3.3's remedy is "back off and retry, or move to the
                    // next provider", but on the douyin chain the next provider
                    // (yt-dlp / native scrape) fails on these networks too, so
                    // escalating alone was no remedy at all.
                    //
                    // No inline lambda here: `break`/`continue` into the enclosing
                    // loop is not allowed from inside `let` before Kotlin 2.2.
                    val step = httpStepWithRetry(
                        providerId, plan.host, plan.endpoint, url, platform,
                        started, attempts, persistSnapshots,
                    )
                    when (step) {
                        null -> Unit // skip: provider does not handle this platform
                        is HttpStep.Done -> return PassOutcome.Done(step.result)
                        is HttpStep.Terminal -> {
                            lastError = step.error
                            stoppedAt = providerId
                            break@chainLoop
                        }
                        is HttpStep.Retryable -> {
                            lastError = step.error
                            sawRealFailure = true
                        }
                    }
                }
            }
        }
        return PassOutcome.Exhausted(lastError, stoppedAt, sawRealFailure)
    }

    /**
     * Mark every attempt of the retry sweep, in place.
     *
     * The note is *prefixed*, never replaced: the original wording — and the
     * `snapshot_ref` beside it — is the evidence for that attempt and must
     * survive verbatim. Only the retry sweep is touched, so a run that never
     * retried keeps its single-sweep shape exactly (existing fixtures pin the key
     * set, and an extra `"note"` on every attempt would rewrite them all).
     */
    private fun markChainRetry(attempts: MutableList<J.Obj>, fromIndex: Int) {
        for (i in fromIndex until attempts.size) {
            val m = LinkedHashMap(attempts[i].map)
            val note = (m["note"] as? J.Str)?.value
            m["note"] = J.Str(if (note.isNullOrBlank()) CHAIN_ATTEMPT_2 else "$CHAIN_ATTEMPT_2: $note")
            attempts[i] = J.Obj(m)
        }
    }

    // ---- assembly ----------------------------------------------------------

    /** Outcome of one pass through an HTTP provider. */
    private sealed interface HttpStep {
        data class Done(val result: ResolveResult) : HttpStep
        data class Terminal(val error: ContractError) : HttpStep
        data class Retryable(val error: ContractError) : HttpStep
    }

    /**
     * One POST /api/ajaxSearch round trip plus its classification.
     *
     * Extracted verbatim from the loop so the loop itself only dispatches. Returns
     * null when the provider answered "not my platform" (a skip: no error to carry
     * forward, the next provider tries).
     */
    private suspend fun httpStep(
        providerId: ProviderId,
        host: String,
        endpoint: String,
        url: String,
        platform: Platform,
        started: Long,
        attempts: MutableList<J.Obj>,
        persistSnapshots: Boolean,
    ): HttpStep? {
        try {
            val r = http.postForm(host, endpoint, url, 30_000)
            val body = try {
                JsonParser.parse(r.text) as? J.Obj
            } catch (e: Exception) {
                null
            }
            if (body == null) {
                // CONTRACT.md §3.2: when the body is unusable, the *transport
                // status* identifies the failure. A flat EXTRACTION_FAILED here
                // reported a plain rate limit as an extraction bug: nginx answers
                // 429 with an HTML page, so a JSON-shaped body can never arrive
                // and a body-shape-first rule never sees the 429 at all.
                val mapped = Contract.fromTransport(r.status, "not_json")
                attempts.add(
                    Attempts.error(
                        providerId, mapped.code, System.currentTimeMillis() - started, null,
                        "response was not JSON; classified by HTTP status ${r.status} (${mapped.hint}); body kept in error.details",
                    ),
                )
                // §3.4: a terminal mapping (403 → PRIVATE, 404 → NOT_FOUND) is a
                // verdict about the link, so the chain must stop rather than keep
                // escalating — the flat mapping this replaced could not produce one.
                return if (mapped.code in Contract.TERMINAL_CODES) {
                    HttpStep.Terminal(mapped)
                } else {
                    HttpStep.Retryable(mapped)
                }
            }

            // Persist before classification: a *negative* response is just
            // as much evidence as a positive one, and "upstream changed its
            // answer" is only provable if the old answer was kept.
            val snapshotRef = if (persistSnapshots) snapshotSink?.persist(providerId, url, r.text) else null

            // §3.4.1: the decision uses statusCode + the link's host against
            // §6.4.2's coverage table. `p`/`msg` below are recorded for the audit
            // trail only and must never influence the outcome — depending on them
            // once turned a valid link into a terminal INVALID_URL.
            if (Contract.isUnsupportedPlatform(body, providerId, url)) {
                // "wrong provider", not "bad link": record a skip, escalate.
                // `p`/`msg` are quoted into the note so an operator can see what the
                // site claimed, but they took no part in the decision. Absent fields
                // are reported as absent rather than as the string "null".
                val payload = listOfNotNull(
                    body.str("p")?.let { "p=\"$it\"" },
                    body.str("msg")?.takeIf { it.isNotBlank() }?.let { "msg=\"${it.take(120)}\"" },
                ).joinToString(" ")
                val why = if (payload.isEmpty()) "no p/msg given" else payload
                attempts.add(
                    Attempts.skipped(
                        providerId, System.currentTimeMillis() - started, snapshotRef,
                        "provider does not cover this host (326); $why",
                    ),
                )
                return null
            }

            val upstreamError = Contract.fromUpstreamBody(body)
            if (upstreamError != null) {
                attempts.add(
                    Attempts.error(
                        providerId, upstreamError.code, System.currentTimeMillis() - started,
                        snapshotRef, upstreamError.upstreamMsg,
                    ),
                )
                return if (upstreamError.code in Contract.TERMINAL_CODES) {
                    HttpStep.Terminal(upstreamError)
                } else {
                    HttpStep.Retryable(upstreamError)
                }
            }

            val parsed = try {
                Parser.parseAjaxSearch(body, url, Contract.idFromUrl(url, platform))
            } catch (e: ParseException) {
                val mapped = Contract.fromTransport(r.status, e.reason)
                attempts.add(
                    Attempts.error(
                        providerId, mapped.code, System.currentTimeMillis() - started, null, e.message,
                    ),
                )
                return HttpStep.Retryable(mapped)
            }

            attempts.add(
                Attempts.ok(
                    providerId, System.currentTimeMillis() - started, snapshotRef, attemptNote(parsed),
                ),
            )
            return HttpStep.Done(
                assemble(url, platform, parsed, providerId, attempts, Text.nowIso(), null),
            )
        } catch (e: IOException) {
            val code = ErrorCode.NETWORK_UNREACHABLE
            attempts.add(
                Attempts.unreachable(providerId, code, System.currentTimeMillis() - started, e.message),
            )
            return HttpStep.Retryable(ContractError(code, e.javaClass.simpleName, e.message))
        }
    }

    /**
     * One P1 attempt, plus at most [P1RetryPolicy.maxRetries] backed-off retries.
     *
     * The retry lives here rather than in the chain loop because "should *this
     * provider* be asked again?" is a question about its failure, while the loop
     * decides "should the *next* provider be asked?". Keeping them separate is
     * what makes "the next provider is not a retry" provable.
     *
     * [httpStep] appends every attempt to [attempts] itself, so a retry that
     * happened stays visible in the audit trail instead of being collapsed into
     * the final outcome. The retry gets a fresh `started` timestamp: its
     * `elapsed_ms` must measure the retry, not the backoff we inserted.
     */
    private suspend fun httpStepWithRetry(
        providerId: ProviderId,
        host: String,
        endpoint: String,
        url: String,
        platform: Platform,
        started: Long,
        attempts: MutableList<J.Obj>,
        persistSnapshots: Boolean,
    ): HttpStep? {
        var step = httpStep(providerId, host, endpoint, url, platform, started, attempts, persistSnapshots)
        var retriesLeft = p1Retry.maxRetries
        while (retriesLeft > 0) {
            // Terminal codes and non-transport failures are not retryable here:
            // [P1RetryPolicy.backoffFor] returns null for them, and a skip
            // (null step) means "not my platform" — also not a failure.
            val failed = step as? HttpStep.Retryable ?: break
            val backoffMs = p1Retry.backoffFor(failed.error.code) ?: break
            retriesLeft--
            if (backoffMs > 0) delay(backoffMs)
            step = httpStep(
                providerId, host, endpoint, url, platform,
                System.currentTimeMillis(), attempts, persistSnapshots,
            )
        }
        return step
    }

    /** Outcome of one pass through the P2 branch of the chain. */
    private sealed interface YtDlpStep {
        /** Resolved; the chain stops here. */
        data class Done(val result: ResolveResult) : YtDlpStep

        /**
         * A terminal code (INVALID_URL / NOT_FOUND / PRIVATE). The chain must stop
         * *and* a later provider must never overwrite this reason — the link, not
         * the provider, is the problem.
         */
        data class Terminal(val error: ContractError) : YtDlpStep

        /** Recoverable: record it and let the next provider try. */
        data class Retryable(val error: ContractError) : YtDlpStep

        /** Provider not applicable: recorded, no error code (see YtDlpFailure). */
        data object Skip : YtDlpStep
    }

    /**
     * Runs yt-dlp and maps the result into the contract.
     *
     * Never throws: a provider that is missing, slow, banned or confused is a
     * chain event, not an app failure. That is the second half of the release
     * crash fix — the first half is not dereferencing `host`.
     */
    private suspend fun resolveViaYtDlp(
        url: String,
        platform: Platform,
        started: Long,
        attempts: MutableList<J.Obj>,
    ): YtDlpStep {
        val source = ytDlp ?: run {
            attempts.add(
                Attempts.notAttempted(
                    ProviderId.YT_DLP,
                    "yt-dlp source not wired into this Resolver instance (offline replay / test double)",
                ),
            )
            return YtDlpStep.Skip
        }

        val outcome = try {
            source.probe(url)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e // cooperative cancellation must not be swallowed as a failure
        } catch (t: Throwable) {
            // The probe is supposed to return failures as data; if it throws
            // anyway (a bug or an OOM), the chain still must not take the app down.
            attempts.add(
                Attempts.error(
                    ProviderId.YT_DLP, ErrorCode.EXTRACTION_FAILED,
                    System.currentTimeMillis() - started, null,
                    "yt-dlp probe threw ${t.javaClass.simpleName}: ${t.message}",
                ),
            )
            return YtDlpStep.Retryable(
                ContractError(ErrorCode.EXTRACTION_FAILED, "ytdlp_threw", t.message),
            )
        }

        val elapsed = System.currentTimeMillis() - started
        return when (outcome) {
            is YtDlpProvider.ProbeOutcome.Failed -> {
                val c = YtDlpFailure.classify(outcome.outcome)
                // No android.util.Log here: `core` is exercised by plain JVM tests,
                // where android.util.Log is a stub that throws. The diagnosis lives
                // in the attempt record (and the provider logs the init stages),
                // so logging from here would only make the chain untestable.

                if (c.skipped) {
                    attempts.add(
                        Attempts.skipped(ProviderId.YT_DLP, elapsed, null, c.message),
                    )
                    YtDlpStep.Skip
                } else {
                    val code = c.code ?: ErrorCode.EXTRACTION_FAILED
                    attempts.add(Attempts.error(ProviderId.YT_DLP, code, elapsed, null, c.message))
                    val err = ContractError(code, c.hint, c.message)
                    if (code in Contract.TERMINAL_CODES) YtDlpStep.Terminal(err) else YtDlpStep.Retryable(err)
                }
            }

            is YtDlpProvider.ProbeOutcome.Success -> {
                val renditions = YtDlpJson.parse(outcome.json)
                val assets = YtDlpAssets.toAssets(renditions, url, platform).sortedByDescending { it.quality ?: 0 }
                if (assets.isEmpty()) {
                    // Parsed but nothing transferable: report why instead of a bare
                    // "extraction failed", and keep the chain alive — another
                    // provider may still handle it.
                    attempts.add(
                        Attempts.error(
                            ProviderId.YT_DLP, ErrorCode.EXTRACTION_FAILED, elapsed, null,
                            "yt-dlp returned ${renditions.size} rendition(s) but none is transferable " +
                                "(no url / unsupported container)",
                        ),
                    )
                    YtDlpStep.Retryable(
                        ContractError(
                            ErrorCode.EXTRACTION_FAILED, "no_transferable_rendition",
                            "yt-dlp produced no downloadable format",
                        ),
                    )
                } else {
                    attempts.add(Attempts.ok(ProviderId.YT_DLP, elapsed, null, attemptNoteOf(assets)))
                    val parsed = Parsed(
                        title = null,
                        author = null,
                        durationS = null,
                        cover = null,
                        assets = assets,
                        warnings = emptyList(),
                        ttlS = null,
                        stats = jobj("renditions" to J.Num(renditions.size.toDouble())),
                    )
                    YtDlpStep.Done(assemble(url, platform, parsed, ProviderId.YT_DLP, attempts, Text.nowIso(), null))
                }
            }
        }
    }

    private fun attemptNoteOf(assets: List<Asset>): String =
        "yt-dlp: ${assets.size} rendition(s), qualities ${assets.map { it.quality ?: -1 }.joinToString("/")}"

    /**
     * Stamp contract §5.4 `group`/`role` onto a finished asset list.
     *
     * Two passes, and the order matters: `role` depends on whether the *whole*
     * result carries a non-picture subject, which is unknowable until every asset
     * is known. A single pass would have to guess, and guessing "cover" for a pure
     * gallery's first photo removes that photo from the download list — §5.4.2
     * exists because a real X gallery link produced exactly that outcome.
     *
     * Group 0 is the primary resource: every video rendition, a DASH audio
     * rendition of that same video (yt-dlp splits them), and the cover thumbnail.
     * Everything else is independent — a gallery photo, or a track the site offers
     * on its own — and gets its own number, starting at 1 when a primary exists and
     * at 0 when the post has none (an image-only post is a list of equals).
     */
    private fun withGrouping(assets: List<Asset>, cover: String?): List<Asset> {
        if (assets.isEmpty()) return assets

        val hasNonPicture = assets.any { it.isVideo || it.hasAudioOnly }
        val roles = assets.map { a ->
            // A picture that merely equals `cover` is not automatically a cover:
            // in a gallery the site's first <img> *is* the first picture.
            val isPicture = !a.isVideo && !a.hasAudioOnly
            if (hasNonPicture && isPicture && cover != null && a.sourceUrl == cover) "cover" else "main"
        }
        val isPrimary = assets.indices.map { i ->
            val a = assets[i]
            a.isVideo || roles[i] == "cover" || (a.hasAudioOnly && isRenditionOfVideo(a))
        }

        var next = if (isPrimary.any { it }) 1 else 0
        return assets.mapIndexed { i, a ->
            val group = if (isPrimary[i]) 0 else next++
            a.copy(group = group, role = roles[i])
        }
    }

    /**
     * A DASH audio stream belongs to the video it was split from, not to itself.
     *
     * This is the "可互替" test from §5.4.3: choosing 1080p or 720p yields the same
     * video, so those are renditions of one resource; choosing between the video
     * and a site-provided mp3 yields two different things, so those are two.
     */
    private fun isRenditionOfVideo(a: Asset): Boolean =
        a.ytDlpPick != null || a.provider == ProviderId.YT_DLP.wire

    private fun assemble(
        sourceUrl: String,
        platform: Platform,
        parsed: Parsed,
        providerId: ProviderId,
        attempts: List<J.Obj>,
        resolvedAt: String,
        idOverride: String?,
    ): ResolveResult {
        val warnings = ArrayList(parsed.warnings)
        // Stamp provenance once, here: every downstream consumer (download path,
        // UI, task log) then knows which provider produced the asset without
        // re-deriving it from the chain.
        val stamped = parsed.assets.map { it.copy(provider = providerId.wire) }
        val applied = stamped.map { applyMeasurement(it, measurements?.lookup(it)) }

        for (i in applied.indices) {
            val app = applied[i]
            val a = app.asset

            // Magic mismatch is a hard signal the provider handed us something else.
            if (app.magicExts.isNotEmpty() && a.ext.isNotEmpty() &&
                !app.magicExts.contains(a.ext)
            ) {
                val mp4Family = app.magicExts.contains("mp4") && app.magicExts.contains("m4a")
                if (!mp4Family && !(a.ext == "m4a" && app.magicExts.contains("mp4"))) {
                    warnings.add(
                        Warning(
                            "EXT_MAGIC_MISMATCH",
                            "asset \"${a.label}\" claims .${a.ext} but magic bytes say ${app.magicExts.joinToString("/")}",
                            a.label,
                        ),
                    )
                }
            }

            // Pitfall #1 as a warning: the HD-ish label must never beat a plain
            // label on measured quality. "Download MP4 HD" is 576x1024 while
            // "Download MP4 [1]" is 720x1280 — anything that ranks by label
            // ships the smaller file.
            if (a.isHdHint && a.quality != null) {
                val best = applied.filter { it.asset.isVideo && it.asset.quality != null }
                    .maxOfOrNull { it.asset.quality ?: 0 } ?: 0
                if (best > a.quality) {
                    warnings.add(
                        Warning(
                            "HD_HINT_CONTRADICTED",
                            "\"${a.label}\" is flagged HD but measures ${a.quality}p, below the ${best}p maximum; label must not drive selection",
                            a.label,
                        ),
                    )
                }
            }

            // Pitfall #1a: upstream labels use the long side, the contract uses the short side.
            if (a.labelQualityHint != null && a.quality != null && a.labelQualityHint != a.quality) {
                warnings.add(
                    Warning(
                        "LABEL_USES_LONG_SIDE",
                        "\"${a.label}\" advertises ${a.labelQualityHint} but the frame short side is ${a.quality}",
                        a.label,
                    ),
                )
            }
            if (a.isVideo && a.quality == null) {
                warnings.add(
                    Warning(
                        "QUALITY_UNKNOWN",
                        "asset \"${a.label}\" has no measured resolution and no WxH in its URL; quality is null by contract",
                        a.label,
                    ),
                )
            }
        }
        val assets = withGrouping(applied.map { it.asset }, parsed.cover)

        val expiresAt = assets.mapNotNull { it.expiresAt }
            .minByOrNull { Text.parseIso(it) ?: Long.MAX_VALUE }
        val ttl = assets.mapNotNull { it.ttlS }.minOrNull()

        if (ttl != null && ttl <= 0) {
            warnings.add(Warning("TTL_NON_POSITIVE", "token ttl=${ttl}s; result is already expired", null))
        }

        return ResolveResult(
            sourceUrl = sourceUrl,
            platform = platform,
            id = idOverride ?: Contract.idFromUrl(sourceUrl, platform) ?: Contract.idFromAssets(assets),
            title = parsed.title,
            author = parsed.author,
            durationS = parsed.durationS,
            cover = parsed.cover,
            assets = assets,
            provider = providerId.wire,
            providerChain = attempts,
            resolvedAt = resolvedAt,
            expiresAt = expiresAt,
            ttlS = ttl,
            assetsStats = parsed.stats,
            warnings = warnings,
        )
    }

    private fun buildError(
        sourceUrl: String,
        code: ErrorCode,
        message: String,
        hint: String?,
        details: J.Obj?,
        attempts: List<J.Obj>,
        failedAt: String,
    ): ResolveOutcome.Err = ResolveOutcome.Err(
        ResolveError(
            sourceUrl = sourceUrl,
            failureStage = "resolve",
            code = code,
            message = message,
            hint = hint,
            details = details,
            attempts = attempts,
            failedAt = failedAt,
        ),
    )

    private fun preflightAttempt(providerId: ProviderId): J.Obj = jobj(
        "provider" to J.Str(providerId.wire),
        "host" to J.Null,
        "endpoint" to J.Null,
        "outcome" to J.Str("skipped"),
        "error_code" to J.Str(ErrorCode.INVALID_URL.wire),
        "note" to J.Str("rejected before any network call"),
    )
}

/** Identical wording on both paths so offline parity can be exact. */
private fun attemptNote(parsed: Parsed): String =
    "assets=${parsed.assets.size} distinct, deduped=${parsed.stats.int("deduped")}"

private fun snapshotProviderId(host: String, platform: Platform): ProviderId {
    // Match on the brand segment, not the full host: the negative fixture
    // deliberately targets an unresolvable `xdown.app.invalid`.
    if (host.contains("xdown")) return ProviderId.XDOWN_API
    if (host.contains("tikvideo")) return ProviderId.TIKVIDEO_API
    if (platform == Platform.TIKTOK) return ProviderId.NATIVE_TIKTOK
    return if (platform == Platform.DOUYIN) ProviderId.NATIVE_DOUYIN else ProviderId.NATIVE_TIKTOK
}

/**
 * Downloaders MUST call this before using a result (CONTRACT.md §4.3).
 * Expiry means re-resolve; it never means retry the dead URL.
 */
object Freshness {
    class Verdict(val ok: Boolean, val code: ErrorCode?, val message: String, val remainingS: Long?)

    fun assertFresh(result: ResolveResult, nowMs: Long = System.currentTimeMillis()): Verdict {
        val expiresAt = result.expiresAt ?: return Verdict(true, null, "", null)
        val exp = Text.parseIso(expiresAt)
            ?: return Verdict(false, ErrorCode.EXTRACTION_FAILED, "unparseable expires_at", null)
        if (exp <= nowMs) {
            return Verdict(
                false,
                ErrorCode.URL_EXPIRED,
                "result expired at $expiresAt; re-resolve, do not retry the URLs",
                null,
            )
        }
        return Verdict(true, null, "", Math.round((exp - nowMs) / 1000.0))
    }

    /**
     * Turn an expired result into the documented ResolveError envelope: an
     * expired result must not be reported as an ok:false ResolveResult.
     */
    fun expiredError(result: ResolveResult, nowMs: Long = System.currentTimeMillis()): ResolveError {
        val v = assertFresh(result, nowMs)
        val chain = result.providerChain.mapIndexed { i, a ->
            if (i == result.providerChain.lastIndex) {
                val m = LinkedHashMap(a.map)
                m["note"] = J.Str("resolution succeeded, but the signed URLs had already expired")
                J.Obj(m)
            } else {
                a
            }
        }
        return ResolveError(
            sourceUrl = result.sourceUrl,
            failureStage = "resolve",
            code = ErrorCode.URL_EXPIRED,
            message = v.message,
            hint = "expired_token",
            details = jobj(
                "expires_at" to result.expiresAt.jOrNull(),
                "resolved_at" to J.Str(result.resolvedAt),
                "ttl_s" to result.ttlS.jOrNull(),
                "detected_by" to J.Str("assertFresh(pre-flight)"),
            ),
            attempts = chain,
            failedAt = Text.millisIso(nowMs),
        )
    }
}

/** Where a live resolve parks its upstream bytes so any failure can be replayed. */
interface SnapshotSink {
    fun persist(provider: ProviderId, pageUrl: String, bodyText: String): String?
}

/** HTTP POST form transport. Abstracted so tests never touch the network. */
interface FormPoster {
    suspend fun postForm(host: String, endpoint: String, q: String, timeoutMs: Int): PostResult
}

class PostResult(val status: Int, val text: String)

/**
 * The single client every P1 request goes through.
 *
 * `retryOnConnectionFailure(true)`（OkHttp 默认值）必须保持开启：它重试的是「连接池里那条
 * 已被对端关掉的陈旧连接」和瞬时失败。关掉它时请求被写进死套接字，然后一直等到
 * readTimeout(30s) —— 正是真机上报 `hint=SocketTimeoutException`、`elapsed_ms=30022` 的成因
 * （同一时刻 curl 每次新建连接，0.9s 就返回）。§7 的「≤1 请求/秒」由 [OkHttpPoster] 的互斥
 * 间隔负责，不靠「拒绝重试」实现，所以两者并不冲突。
 */
internal fun buildOkHttpClient(): OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(20, TimeUnit.SECONDS)
    .readTimeout(30, TimeUnit.SECONDS)
    .callTimeout(35, TimeUnit.SECONDS)
    .followRedirects(true)
    .retryOnConnectionFailure(true)
    .build()

/**
 * OkHttp implementation with the contract's global rate limit: <= 1 request per
 * second, serial (CONTRACT.md §7).
 *
 * "No retries" here means no *application-level* retry — the resolver decides
 * that (see [P1RetryPolicy]). The transport-level reconnect OkHttp performs on a
 * dead pooled socket is a different thing and must stay enabled, otherwise a
 * stale keep-alive costs a full readTimeout (see [buildOkHttpClient]).
 *
 * The limit is a real one, not politeness: the providers are third-party sites
 * we do not own, and the contract forbids bulk scraping. A provider fallback
 * chain therefore also cannot burst — the singleton mutex covers it.
 */
class OkHttpPoster(
    private val minGapMs: Long = MIN_REQUEST_GAP_MS,
) : FormPoster {
    private val mutex = Mutex()
    private var lastAt = 0L

    // Client construction is shared with the retry-policy tests: the property
    // `retryOnConnectionFailure` is the only way to prove the 30 s stall stays fixed.
    private val client: OkHttpClient = buildOkHttpClient()

    override suspend fun postForm(host: String, endpoint: String, q: String, timeoutMs: Int): PostResult {
        mutex.withLock {
            val now = System.currentTimeMillis()
            val wait = lastAt + minGapMs - now
            if (wait > 0) kotlinx.coroutines.delay(wait)
            lastAt = System.currentTimeMillis()
        }
        val body = FormBody.Builder().add("q", q).build()
        val request = Request.Builder()
            .url("https://$host$endpoint")
            .post(body)
            .header("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
            .header("User-Agent", Contract.USER_AGENT)
            // Without X-Requested-With the endpoint answers with an HTML page, not JSON.
            .header("X-Requested-With", "XMLHttpRequest")
            .header("Referer", "https://$host/en")
            .header("Origin", "https://$host")
            .header("Accept", "application/json, text/javascript, */*; q=0.01")
            .header("Accept-Language", "en-US,en;q=0.9")
            .build()
        client.newCall(request).execute().use { res ->
            return PostResult(res.code, res.body?.string() ?: "")
        }
    }
}
