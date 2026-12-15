package com.shortvideo.downloader

import com.shortvideo.downloader.core.ChainRetryPolicy
import com.shortvideo.downloader.core.ErrorCode
import com.shortvideo.downloader.core.FormPoster
import com.shortvideo.downloader.core.MIN_REQUEST_GAP_MS
import com.shortvideo.downloader.core.P1RetryPolicy
import com.shortvideo.downloader.core.PostResult
import com.shortvideo.downloader.core.ProviderId
import com.shortvideo.downloader.core.ResolveOutcome
import com.shortvideo.downloader.core.Resolver
import com.shortvideo.downloader.core.buildOkHttpClient
import com.shortvideo.downloader.core.str
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * P1 (site-API) retry + the transport-level connection retry.
 *
 * Two defects are pinned here, both from the same real report: a phone with a
 * perfectly good network got `NETWORK_UNREACHABLE` / `hint=SocketTimeoutException`
 * after `elapsed_ms=30022`, while `curl` answered the identical request in 0.89 s.
 *
 *  1. **The chain never retried a P1 provider.** CONTRACT.md §3.3 asks for
 *     "back off and retry, or move to the next provider", the implementation did
 *     only the second half, and on the douyin chain the next provider cannot win
 *     on that network — so one 429 or one dropped socket was the whole answer.
 *  2. **`retryOnConnectionFailure(false)`** made a stale keep-alive socket cost
 *     the full 30 s `readTimeout`: the request went into a connection the server
 *     had already closed, and nothing re-dialled. That is the 30022 ms. `curl`
 *     opens a fresh connection every time, which is why it was never affected.
 *
 * The retry rule is deliberately narrow, and every "must not retry" case below is
 * a test rather than a comment: a retry on a terminal code would report "this
 * link is bad" as "this moment was bad" (the §3.4.1 mistake in another costume).
 */
class P1RetryTest {

    private val xUrl = "https://x.com/a/status/1234567890"

    /** One scripted provider answer. */
    private sealed interface Reply {
        data class Body(val status: Int, val body: String) : Reply
        data class Fail(val message: String) : Reply
    }

    /**
     * Answers by `(host, call index for that host)` and records every call, so a
     * test can assert *how many times* a provider was actually asked — the only
     * honest way to prove "retried once" as opposed to "retried until it worked".
     */
    private class ScriptedPoster(
        private val script: (host: String, callIndex: Int) -> Reply,
    ) : FormPoster {
        val calls = ArrayList<String>()

        override suspend fun postForm(host: String, endpoint: String, q: String, timeoutMs: Int): PostResult {
            calls.add(host)
            return when (val reply = script(host, calls.count { it == host })) {
                is Reply.Body -> PostResult(reply.status, reply.body)
                is Reply.Fail -> throw IOException(reply.message)
            }
        }
    }

    /** The smallest body Parser accepts as one downloadable asset. */
    private fun okBody(): String =
        """{"status":"ok","data":"<h3>t</h3><a href=\"https://cdn.example/v.mp4\">720p</a>"}"""

    private fun throttledBody(): String =
        """{"status":"error","statusCode":429,"msg":"Too Many Requests"}"""

    private fun resolver(poster: FormPoster, policy: P1RetryPolicy) =
        // The whole-chain retry (§3.3, see ChainRetryTest) waits a real second by
        // default. This suite is about the per-provider retry, so that wait is
        // neutralised here and asserted in its own test.
        Resolver(null, poster, null, null, policy, ChainRetryPolicy(backoffMs = 0))

    /** A policy that keeps the shapes but never makes the test wait. */
    private fun instantPolicy() = P1RetryPolicy(networkBackoffMs = 0, rateLimitBackoffMs = 0)

    // ---- 1. the retry exists and can rescue a real run -------------------

    @Test
    fun `a transport failure is retried once and the retry can succeed`() = runBlocking {
        val poster = ScriptedPoster { _, n ->
            if (n == 1) Reply.Fail("unexpected end of stream on stale connection") else Reply.Body(200, okBody())
        }

        val outcome = resolver(poster, instantPolicy()).resolveLive(xUrl, persistSnapshots = false)

        assertTrue("a retry must be able to turn a dropped socket into a result, got $outcome", outcome is ResolveOutcome.Ok)
        val result = (outcome as ResolveOutcome.Ok).result
        assertEquals(
            "the retry — not the next provider — is what must succeed",
            ProviderId.XDOWN_API.wire,
            result.provider,
        )
        assertEquals("exactly one retry, then stop", listOf("xdown.app", "xdown.app"), poster.calls)
        assertEquals(
            "the attempt that failed must not be erased: the audit trail has to show the retry",
            2,
            result.providerChain.count { it.str("provider") == ProviderId.XDOWN_API.wire },
        )
        assertEquals(
            "first attempt failed, second succeeded",
            listOf("unreachable", "ok"),
            result.providerChain
                .filter { it.str("provider") == ProviderId.XDOWN_API.wire }
                .map { it.str("outcome") },
        )
    }

    @Test
    fun `the retry really waits the injected backoff`() = runBlocking {
        // The durations are injectable so the suite stays fast, but they must not
        // become decorative: this proves the value is the delay actually used.
        val poster = ScriptedPoster { _, n ->
            if (n == 1) Reply.Fail("boom") else Reply.Body(200, okBody())
        }
        val started = System.currentTimeMillis()
        resolver(poster, P1RetryPolicy(networkBackoffMs = 150)).resolveLive(xUrl, persistSnapshots = false)
        val elapsed = System.currentTimeMillis() - started

        assertTrue("retry came back after ${elapsed}ms; the 150ms backoff was not waited", elapsed >= 145)
    }

    // ---- 2. it is a *single* retry, not a loop ---------------------------

    @Test
    fun `a permanent transport failure is retried exactly once per provider`() = runBlocking {
        val poster = ScriptedPoster { _, _ -> Reply.Fail("timeout") }

        val outcome = resolver(poster, instantPolicy()).resolveLive(xUrl, persistSnapshots = false)

        assertEquals(
            ErrorCode.NETWORK_UNREACHABLE,
            (outcome as ResolveOutcome.Err).error.code,
        )
        // x.com's chain is [xdown, tikvideo]: two attempts each, never a third —
        // and no extra sweep, because NETWORK_UNREACHABLE is not one of the codes
        // the matrix promises a whole-chain retry for (§3.3.2): this provider-level
        // retry already *is* its remedy.
        assertEquals("2 providers x (1 try + 1 retry), one sweep", 4, poster.calls.size)
        assertEquals(2, poster.calls.count { it == "xdown.app" })
        assertEquals(2, poster.calls.count { it == "tikvideo.app" })
        assertEquals(
            "all four attempts belong in the audit trail",
            4,
            outcome.error.attempts.count { it.str("outcome") == "unreachable" },
        )
    }

    @Test
    fun `RATE_LIMITED is retried too`() = runBlocking {
        val poster = ScriptedPoster { _, n ->
            if (n == 1) Reply.Body(200, throttledBody()) else Reply.Body(200, okBody())
        }

        val outcome = resolver(poster, instantPolicy()).resolveLive(xUrl, persistSnapshots = false)

        assertTrue("a 429 is about this moment, so it gets a second chance: $outcome", outcome is ResolveOutcome.Ok)
        assertEquals(2, poster.calls.size)
    }

    // ---- 3. everything else must NOT be retried --------------------------

    @Test
    fun `INVALID_URL is never retried`() = runBlocking {
        // 326 from the provider that *does* cover x.com is a verdict about the
        // link. Retrying it would spend a request on a foregone conclusion.
        val poster = ScriptedPoster { _, _ ->
            Reply.Body(
                200,
                """{"status":"ok","statusCode":326,"msg":"The link you want to download belongs to Twitter (X)."}""",
            )
        }

        val outcome = resolver(poster, instantPolicy()).resolveLive(xUrl, persistSnapshots = false)

        assertEquals(ErrorCode.INVALID_URL, (outcome as ResolveOutcome.Err).error.code)
        assertEquals("terminal: one attempt, no retry, no next provider either", 1, poster.calls.size)
    }

    @Test
    fun `NOT_FOUND is never retried`() = runBlocking {
        val poster = ScriptedPoster { _, _ ->
            Reply.Body(200, """{"status":"error","statusCode":404,"msg":"Video unavailable"}""")
        }

        val outcome = resolver(poster, instantPolicy()).resolveLive(xUrl, persistSnapshots = false)

        assertEquals(ErrorCode.NOT_FOUND, (outcome as ResolveOutcome.Err).error.code)
        assertEquals("terminal: one attempt only", 1, poster.calls.size)
    }

    @Test
    fun `only transport shaped failures are retried`() = runBlocking {
        // A non-JSON body is an extraction failure, not a transport one: it gets
        // one attempt per provider and no retry.
        val poster = ScriptedPoster { _, _ -> Reply.Body(200, "<html>not json</html>") }

        val outcome = resolver(poster, instantPolicy()).resolveLive(xUrl, persistSnapshots = false)

        assertEquals(ErrorCode.EXTRACTION_FAILED, (outcome as ResolveOutcome.Err).error.code)
        // No per-provider retry; but the chain as a whole failed non-terminally,
        // so §3.3 sweeps it twice: 2 providers x 2 sweeps.
        assertEquals("no P1 retry, one sweep retry", 4, poster.calls.size)
    }

    // ---- 4. the policy numbers themselves --------------------------------

    @Test
    fun `the shipped policy keeps one backoff number and stays above one request per second`() {
        val policy = P1RetryPolicy()

        assertEquals(1, policy.maxRetries)
        assertEquals(
            "the network backoff must be the §7 gap itself, not a second number invented next to it",
            MIN_REQUEST_GAP_MS,
            policy.networkBackoffMs,
        )
        assertTrue(
            "§7 floor: a retry may not come back faster than 1 request/second (was ${policy.networkBackoffMs}ms)",
            policy.networkBackoffMs >= 1_100L,
        )
        assertEquals(
            "§3.3 asks for a multi-second backoff on a quota answer",
            3_000L,
            policy.rateLimitBackoffMs,
        )
        assertEquals(1_100L, MIN_REQUEST_GAP_MS)
        assertEquals(MIN_REQUEST_GAP_MS, policy.backoffFor(ErrorCode.NETWORK_UNREACHABLE))
        assertEquals(3_000L, policy.backoffFor(ErrorCode.RATE_LIMITED))
        for (code in listOf(
            ErrorCode.INVALID_URL,
            ErrorCode.NOT_FOUND,
            ErrorCode.PRIVATE,
            ErrorCode.EXTRACTION_FAILED,
            ErrorCode.URL_EXPIRED,
        )) {
            assertNull("$code is a verdict about the link, not about this moment: never retried", policy.backoffFor(code))
        }
    }

    // ---- 5. the 30 s stall itself ---------------------------------------

    @Test
    fun `the shared OkHttp client retries stale pooled connections again`() {
        val client = buildOkHttpClient()

        assertTrue(
            "retryOnConnectionFailure(false) is what made a stale keep-alive socket cost a full 30s readTimeout",
            client.retryOnConnectionFailure,
        )
        assertEquals(
            "the 30s the device spent waiting is the readTimeout this flag bypassed",
            30_000,
            client.readTimeoutMillis,
        )
    }
}
