package com.shortvideo.downloader.download

/**
 * Stage names recorded on a failed download.
 *
 * These are **local** strings, not contract values. The contract has seven wire
 * codes and no code for "the artifact failed verification", so several distinct
 * problems legitimately share `EXTRACTION_FAILED`. The stage lets the UI tell them
 * apart without touching the code — the same idea as the resolver's
 * `failure_stage=resolve` in its audit trail.
 *
 * Wire codes must stay contract-legal; only the headline is localised differently.
 */
object FailureStage {

    /** The downloaded bytes failed magic-number or stream verification. */
    const val VERIFY = "verify"

    /** Resolving the page into renditions failed. */
    const val RESOLVE = "resolve"

    /** The transfer itself failed (HTTP status, network). */
    const val TRANSFER = "transfer"

    /** Writing the final file / MediaStore publish failed. */
    const val LAND = "land"
}
