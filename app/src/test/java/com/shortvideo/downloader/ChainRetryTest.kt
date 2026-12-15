package com.shortvideo.downloader

import com.shortvideo.downloader.core.CHAIN_ATTEMPT_2
import com.shortvideo.downloader.core.ChainRetryPolicy
import com.shortvideo.downloader.core.ErrorCode
import com.shortvideo.downloader.core.FormPoster
import com.shortvideo.downloader.core.J
import com.shortvideo.downloader.core.MIN_REQUEST_GAP_MS
import com.shortvideo.downloader.core.P1RetryPolicy
import com.shortvideo.downloader.core.Platform
import com.shortvideo.downloader.core.PostResult
import com.shortvideo.downloader.core.ProviderId
import com.shortvideo.downloader.core.ResolveOutcome
import com.shortvideo.downloader.core.Resolver
import com.shortvideo.downloader.core.str
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * CONTRACT.md §3.3, `EXTRACTION_FAILED` → "换下一个 provider；全链失败则重试一次".
 *
 * The escalation half ("ask the next provider") has always existed; the retry
 * half ("ask the whole chain again") did not. It is the same defect shape as the
 * missing P1 retry that [P1RetryTest] pins, one level up: every provider can fail
 * at once for a reason that says nothing about the link, and one bad sweep used to
 * be the final answer.
 *
 * Two limits are asserted rather than commented, because each is a way this rule
 * can go wrong: **exactly one** extra sweep (never a loop), and **never** for a
 * terminal code (asking again cannot change what the link is).
 *
 * Every test drives [P1RetryPolicy.maxRetries] to 0 so "one sweep = one request
 * per provider": the per-provider retry is a separate rule and must not be
 * mistakable for the whole-chain one.
 */
class ChainRetryTest {

    // The douyin chain is [tikvideo, xdown]: two HTTP providers, no P2 process, so
    // a sweep is exactly two requests and the arithmetic below is unambiguous.
    private val douyinUrl = "https://v.douyin.com/abc/"
    private val sweepSize = ProviderId.chainFor(Platform.DOUYIN).size

    /** One scripted provider answer. */
    private sealed interface Reply {
        data class Body(val body: String) : Reply

        /**
         * A transport-level failure: IOException, which the chain maps to
         * `NETWORK_UNREACHABLE`. That code gets a per-provider retry but
         * deliberately **not** a whole-chain sweep (§3.3.2).
         */
        data object Fail : Reply

        /**
         * An HTTP status with no usable body. 5xx parses to nothing, so the chain
         * maps it to `EXTRACTION_FAILED` — the code the matrix *does* promise a
         * whole-chain retry for.
         */
        data class Status(val code: Int) : Reply
    }

    /**
     * Answers by `(host, call index for that host)` and records every call, so
     * "a sweep ran again" is proven by requests instead of inferred from the
     * result shape.
     */
    private class ScriptedPoster(
        private val script: (host: String, callIndex: Int) -> Reply,
    ) : FormPoster {
        val calls = ArrayList<String>()

        override suspend fun postForm(host: String, endpoint: String, q: String, timeoutMs: Int): PostResult {
            calls.add(host)
            return when (val reply = script(host, calls.count { it == host })) {
                is Reply.Body -> PostResult(200, reply.body)
                is Reply.Status -> PostResult(reply.code, "")
                Reply.Fail -> throw IOException("unexpected end of stream on stale connection")
            }
        }
    }

    /** The smallest body Parser accepts as one downloadable asset. */
    private fun okBody(): String =
        """{"status":"ok","data":"<h3>t</h3><a href=\"https://cdn.example/v.mp4\">720p</a>"}"""

    private fun notFoundBody(): String =
        """{"status":"error","statusCode":404,"msg":"Video unavailable"}"""

    private fun privateBody(): String =
        """{"status":"error","statusCode":403,"msg":"Forbidden"}"""

    /** 326 from a provider that *does* cover douyin: a verdict about the link. */
    private fun invalidUrlBody(): String =
        """{"status":"ok","statusCode":326,"msg":"The link you want to download is not valid."}"""

    /** Shapes kept, waiting removed: the backoff number is asserted, not slept. */
    private fun noBackoff() = ChainRetryPolicy(backoffMs = 0)

    private fun resolver(poster: FormPoster, chainRetry: ChainRetryPolicy = noBackoff()) =
        Resolver(null, poster, null, null, P1RetryPolicy(maxRetries = 0), chainRetry)

    private fun err(outcome: ResolveOutcome) = (outcome as ResolveOutcome.Err).error

    // ---- 1. the retry exists and can rescue a real run ---------------------

    @Test
    fun `a fully failed chain is swept once more and the second sweep can succeed`() = runBlocking {
        // Sweep 1 fails everywhere with EXTRACTION_FAILED (5xx, nothing parsed);
        // sweep 2's first provider answers.
        val poster = ScriptedPoster { host, n ->
            if (host == ProviderId.TIKVIDEO_API.host && n == 2) Reply.Body(okBody()) else Reply.Status(500)
        }

        val outcome = resolver(poster).resolveLive(douyinUrl, persistSnapshots = false)

        assertTrue(
            "a chain that failed as a whole must be asked again, and the retry can win: $outcome",
            outcome is ResolveOutcome.Ok,
        )
        assertEquals(
            "the retry — not a different provider — is what must succeed",
            ProviderId.TIKVIDEO_API.wire,
            (outcome as ResolveOutcome.Ok).result.provider,
        )
        // tikvideo x2 + xdown x1: the sweep stopped as soon as a provider answered.
        assertEquals(3, poster.calls.size)
    }

    // ---- 2. it is exactly one extra sweep, not a loop ----------------------

    @Test
    fun `a permanent chain failure is retried exactly once - two sweeps, never three`() = runBlocking {
        val poster = ScriptedPoster { _, _ -> Reply.Status(500) }

        val outcome = resolver(poster).resolveLive(douyinUrl, persistSnapshots = false)

        assertEquals(ErrorCode.EXTRACTION_FAILED, err(outcome).code)
        assertEquals(
            "1 try + 1 retry per provider, so $sweepSize providers = ${2 * sweepSize} requests",
            2 * sweepSize,
            poster.calls.size,
        )
        assertTrue(
            "a third sweep would mean the retry is a loop, not a rule (saw ${poster.calls.size})",
            poster.calls.size < 3 * sweepSize,
        )
        assertEquals("each provider is asked once per sweep", 2, poster.calls.count { it == ProviderId.TIKVIDEO_API.host })
        assertEquals("each provider is asked once per sweep", 2, poster.calls.count { it == ProviderId.XDOWN_API.host })
    }

    // ---- 2b. only the codes the matrix promises may sweep again ------------

    @Test
    fun `NETWORK_UNREACHABLE does not sweep the whole chain again`() = runBlocking {
        // This code already got its own backed-off retry inside the provider
        // (P1RetryPolicy) — but that policy is set to 0 here, so the request count
        // below isolates the *chain* rule. Sweeping again would be a third attempt
        // at the same thing while the matrix only promises the per-provider one.
        val poster = ScriptedPoster { _, _ -> Reply.Fail }

        val outcome = resolver(poster).resolveLive(douyinUrl, persistSnapshots = false)

        assertEquals(ErrorCode.NETWORK_UNREACHABLE, err(outcome).code)
        assertEquals(
            "one sweep only: the chain must not re-run for a code §3.3.1 already handled",
            sweepSize,
            poster.calls.size,
        )
        assertNull(
            "and the envelope must not claim a chain retry: ${err(outcome).details?.map}",
            err(outcome).details?.map?.get("chain_attempts"),
        )
    }

    @Test
    fun `RATE_LIMITED does not sweep the whole chain again`() = runBlocking {
        val poster = ScriptedPoster { _, _ -> Reply.Status(429) }

        val outcome = resolver(poster).resolveLive(douyinUrl, persistSnapshots = false)

        assertEquals(ErrorCode.RATE_LIMITED, err(outcome).code)
        assertEquals(
            "429 means back off and lower concurrency, not re-run every provider",
            sweepSize,
            poster.calls.size,
        )
    }

    @Test
    fun `a chain where every provider merely skips is not swept twice`() = runBlocking {
        // vimeo.com is UNKNOWN, so its chain is [yt-dlp, xdown, tikvideo]. yt-dlp is
        // absent in this resolver, and neither site covers that host, so both answer
        // 326 and are *skipped* — nothing was claimed and nothing failed, so a
        // second sweep would reproduce the same skips for the same cost
        // (§3.3.2 rule 3). Contrast `a fully failed chain …`, which really did fail.
        val poster = ScriptedPoster { _, _ -> Reply.Body("""{"status":"ok","statusCode":326,"p":"twitter","msg":"belongs to Twitter"}""") }

        val outcome = resolver(poster).resolveLive("https://vimeo.com/76979871", persistSnapshots = false)

        assertEquals(
            "two HTTP providers, one sweep: a skip-only chain has nothing to re-learn",
            2,
            poster.calls.size,
        )
        assertNull(
            "a skip-only chain must not advertise a retry: ${(outcome as? ResolveOutcome.Err)?.error?.details?.map}",
            (outcome as? ResolveOutcome.Err)?.error?.details?.map?.get("chain_attempts"),
        )
    }

    // ---- 3. terminal codes never reach the retry --------------------------

    @Test
    fun `INVALID_URL is never retried by the chain`() = runBlocking {
        val poster = ScriptedPoster { _, _ -> Reply.Body(invalidUrlBody()) }

        val outcome = resolver(poster).resolveLive(douyinUrl, persistSnapshots = false)

        assertEquals(ErrorCode.INVALID_URL, err(outcome).code)
        assertEquals(
            "a terminal verdict is about the link: one sweep, no second ask, no next provider",
            1,
            poster.calls.size,
        )
        assertNull(
            "and the envelope must not claim a retry: ${err(outcome).details?.map}",
            err(outcome).details?.map?.get("chain_attempts"),
        )
    }

    @Test
    fun `NOT_FOUND is never retried by the chain`() = runBlocking {
        val poster = ScriptedPoster { _, _ -> Reply.Body(notFoundBody()) }

        val outcome = resolver(poster).resolveLive(douyinUrl, persistSnapshots = false)

        assertEquals(ErrorCode.NOT_FOUND, err(outcome).code)
        assertEquals("terminal: one request in total", 1, poster.calls.size)
    }

    @Test
    fun `PRIVATE is never retried by the chain`() = runBlocking {
        val poster = ScriptedPoster { _, _ -> Reply.Body(privateBody()) }

        val outcome = resolver(poster).resolveLive(douyinUrl, persistSnapshots = false)

        assertEquals(ErrorCode.PRIVATE, err(outcome).code)
        assertEquals("terminal: one request in total", 1, poster.calls.size)
    }

    // ---- 4. both sweeps are auditable -------------------------------------

    @Test
    fun `both sweeps keep every attempt and the second one is marked`() = runBlocking {
        val poster = ScriptedPoster { _, _ -> Reply.Status(500) }

        val outcome = resolver(poster).resolveLive(douyinUrl, persistSnapshots = false)
        val error = err(outcome)

        val tikvideo = error.attempts.filter { it.str("provider") == ProviderId.TIKVIDEO_API.wire }
        assertEquals(
            "the first sweep's failure must not be overwritten by the retry: $tikvideo",
            2,
            tikvideo.size,
        )
        assertEquals(
            "the retry attempt is still an attempt with its own outcome",
            listOf("error", "error"),
            tikvideo.map { it.str("outcome") },
        )

        val notes = tikvideo.map { it.str("note") ?: "" }
        assertTrue(
            "the first sweep must not be labelled as a retry: $notes",
            !notes[0].contains(CHAIN_ATTEMPT_2),
        )
        assertTrue(
            "the second sweep must be identifiable from the record alone: $notes",
            notes[1].startsWith(CHAIN_ATTEMPT_2),
        )
        assertTrue(
            "marking the sweep must not erase the original reason ($notes)",
            notes[1].endsWith(notes[0]),
        )

        assertEquals(
            "the envelope must state that two sweeps ran",
            2.0,
            error.details?.map?.get("chain_attempts")?.let { (it as? J.Num)?.value },
        )
    }

    @Test
    fun `a run that did not retry writes no retry fields`() = runBlocking {
        // Byte stability: a single-sweep envelope must look exactly as it did
        // before this rule existed, which is what the fixtures and the plugin-side
        // audit comparisons rely on.
        val poster = ScriptedPoster { _, _ -> Reply.Body(invalidUrlBody()) }

        val error = err(resolver(poster).resolveLive(douyinUrl, persistSnapshots = false))

        assertFalse(
            "no retry happened, so no chain_attempts key may appear: ${error.details?.map}",
            error.details?.map?.containsKey("chain_attempts") ?: false,
        )
        val first = error.attempts.first()
        assertEquals(
            "an un-retried attempt keeps its note verbatim",
            "The link you want to download is not valid.",
            first.str("note"),
        )
    }

    // ---- 5. the backoff and the policy numbers ----------------------------

    @Test
    fun `the retry sweep really waits the injected backoff`() = runBlocking {
        // The duration is injectable so the suite stays fast, but it must not
        // become decorative: this proves the value is the delay actually used.
        val poster = ScriptedPoster { _, _ -> Reply.Status(500) }

        val started = System.currentTimeMillis()
        resolver(poster, ChainRetryPolicy(backoffMs = 150)).resolveLive(douyinUrl, persistSnapshots = false)
        val elapsed = System.currentTimeMillis() - started

        assertTrue("the retry sweep came back after ${elapsed}ms; the 150ms backoff was not waited", elapsed >= 145)
    }

    @Test
    fun `the shipped policy retries once and reuses the rate-limit gap`() {
        val policy = ChainRetryPolicy()

        assertEquals("整条链合计跑 2 遍", 1, policy.maxExtraPasses)
        assertEquals(
            "the retry backoff must be the §7 gap itself, not a second number invented next to it",
            MIN_REQUEST_GAP_MS,
            policy.backoffMs,
        )
        assertTrue(
            "§7 floor: a second sweep may not come back faster than 1 request/second (was ${policy.backoffMs}ms)",
            policy.backoffMs >= 1_100L,
        )
        assertEquals(1_100L, MIN_REQUEST_GAP_MS)
    }
}
