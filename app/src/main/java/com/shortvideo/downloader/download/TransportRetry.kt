package com.shortvideo.downloader.download

import java.io.IOException

/**
 * Retries a transport operation that fails for a reason a *fresh attempt* could
 * fix.
 *
 * This exists because `retryOnConnectionFailure` is narrower than its name
 * suggests: it covers a connection that dies before it can be used, not a peer
 * that accepts the connection and never answers. The second shape is what this app
 * actually hit — `SocketTimeoutException` after readTimeout, reported to the user
 * as "网络不可达 / timeout" — and no client flag turns it into a retry. Measured in
 * `DownloadClientBehaviourTest`, which pins both shapes.
 *
 * Deliberately a plain function with injected [sleep] so the rule is testable
 * without a device, a socket, or a real second spent waiting.
 *
 * @param attempts total tries, i.e. 1 means "no retry".
 * @param isRetryable decides per failure; returning false rethrows immediately, so
 *   a terminal answer (a 4xx from the CDN, a cancelled job) never becomes a slow
 *   version of itself.
 */
internal fun <T> withTransportRetry(
    attempts: Int,
    gapMs: Long,
    sleep: (Long) -> Unit,
    isRetryable: (IOException) -> Boolean = { true },
    block: (attempt: Int) -> T,
): T {
    require(attempts >= 1) { "attempts must be >= 1, was $attempts" }
    var lastFailure: IOException? = null
    for (attempt in 1..attempts) {
        try {
            return block(attempt)
        } catch (e: IOException) {
            // Not retryable, or out of attempts: surface the original failure so the
            // caller sees the real reason, not a generic "gave up".
            if (!isRetryable(e) || attempt == attempts) throw e
            lastFailure = e
            try {
                sleep(gapMs)
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                throw IOException("interrupted while retrying", interrupted)
            }
        }
    }
    // Unreachable: the loop either returns or throws.
    throw lastFailure ?: IOException("retry loop ended without a result")
}
