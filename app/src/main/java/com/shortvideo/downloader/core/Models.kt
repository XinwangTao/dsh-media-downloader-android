package com.shortvideo.downloader.core

/**
 * Contract models — the Kotlin side of contracts/resolve-result.schema.json.
 *
 * Design note: attempts / measures / verified are built as [J.Obj] with the
 * exact key sets the reference implementation emits, instead of data classes
 * with nullable fields. A nullable data class would serialise absent-vs-null
 * identically, and the parity test compares against fixtures that *do*
 * distinguish them (a skipped attempt has no `snapshot_ref` key at all). Making
 * the key set explicit is what keeps "two implementations agree" provable.
 */
data class Asset(
    val quality: Int?,
    val qualitySource: String,
    val label: String,
    val labels: List<String>,
    val ext: String,
    val bytes: Long?,
    val url: String,
    val sourceUrl: String,
    val gatewayUrl: String?,
    val via: String,
    val filename: String?,
    val suggestedFilename: String,
    val headers: Map<String, String>,
    val isHdHint: Boolean,
    val labelQualityHint: Int?,
    val expiresAt: String?,
    val ttlS: Int?,
    val measures: J.Obj?,
    val verified: J.Obj?,
    /**
     * Which provider produced this asset (`yt-dlp`, `xdown.api/ajaxSearch`, …).
     *
     * The transfer stage branches on it: a yt-dlp rendition needs the merge
     * pipeline (separate DASH audio+video), everything else is a plain HTTP GET
     * of an already-complete file. Defaulted so every existing construction site
     * stays valid; [Resolver.assemble] stamps the real value.
     */
    val provider: String = "",
    /**
     * Which resource this asset belongs to (CONTRACT.md §5.4.1).
     *
     * Same `group` = alternative renditions of one thing (pick one); different
     * `group` = independent resources (a gallery's photos, a track the site
     * offers on its own). Assigned where the assets are produced, never inferred
     * from URL similarity: on douyin the two renditions of one clip live on
     * unrelated hosts with no shared id, so URL heuristics split them.
     *
     * Defaulted to 0 and **omitted from JSON when 0**, so the single-resource
     * case (the overwhelming majority) serialises byte-identically to before.
     */
    val group: Int = 0,
    /**
     * Whether this asset is content or a thumbnail (CONTRACT.md §5.4.2).
     *
     * `"cover"` requires *two* conditions, not one: the asset's source equals the
     * result's `cover` **and** its group contains a non-picture subject. A pure
     * gallery has no video thumbnail, so its `cover` is simply its first photo —
     * marking that photo as a cover would drop it from the download list and
     * leave the user with one image fewer than the post actually contains.
     *
     * Defaulted to `"main"` and **omitted from JSON when `"main"`**.
     */
    val role: String = "main",
    /**
     * yt-dlp selection data for this rendition; null for every other provider.
     *
     * Deliberately **not** part of [toJson]: the contract has no such field, and
     * adding one would force both implementations to agree on a shape the spec
     * never defined. It travels inside the app only, so the download stage can
     * honour the user's pick instead of always taking "best".
     */
    val ytDlpPick: YtDlpPick? = null,
) {
    val isVideo: Boolean get() = ext in Contract.VIDEO_EXTS
    val hasAudioOnly: Boolean get() = ext in Contract.AUDIO_EXTS

    /** Width/height read out of the probe evidence, when present. */
    val measuredWidth: Int? get() = measures?.int("width")
    val measuredHeight: Int? get() = measures?.int("height")
    val measuredDurationS: Double? get() = measures?.dbl("duration_s")

    fun toJson(): J.Obj {
        val fields = mutableListOf(
            "quality" to quality.jOrNull(),
            "quality_source" to J.Str(qualitySource),
            "label" to J.Str(label),
            "labels" to J.Arr(labels.map { J.Str(it) }),
            "ext" to J.Str(ext),
            "bytes" to bytes.jOrNull(),
            "url" to J.Str(url),
            "source_url" to J.Str(sourceUrl),
            "gateway_url" to gatewayUrl.jOrNull(),
            "via" to J.Str(via),
            "filename" to filename.jOrNull(),
            "suggested_filename" to J.Str(suggestedFilename),
            "headers" to headers.toJson(),
            "is_hd_hint" to J.Bool(isHdHint),
            "label_quality_hint" to labelQualityHint.jOrNull(),
            "expires_at" to expiresAt.jOrNull(),
            "ttl_s" to ttlS.jOrNull(),
            "measures" to (measures ?: J.Null),
            "verified" to (verified ?: J.Null),
        )
        // §5.4: both keys are optional and carry defaults, so the default value is
        // not written at all. Emitting `"group": 0` on every single-resource asset
        // would inflate every result and, because §5.4 only gives them meaning for
        // multi-resource posts, add noise to the diffs that need to stay readable.
        if (group != 0) fields.add("group" to J.Num(group.toDouble()))
        if (role != "main") fields.add("role" to J.Str(role))
        return jobj(*fields.toTypedArray())
    }
}

data class Warning(val code: String, val message: String, val assetLabel: String?) {
    fun toJson(): J.Obj = jobj(
        "code" to J.Str(code),
        "message" to J.Str(message),
        // The reference only emits asset_label on asset-scoped warnings; a
        // null here would add a key the fixture does not have.
        *if (assetLabel != null) arrayOf("asset_label" to J.Str(assetLabel)) else emptyArray<Pair<String, J>>(),
    )
}

data class ResolveResult(
    val sourceUrl: String,
    val platform: Platform,
    val id: String?,
    val title: String?,
    val author: String?,
    val durationS: Double?,
    val cover: String?,
    val assets: List<Asset>,
    val provider: String,
    val providerChain: List<J.Obj>,
    val resolvedAt: String,
    val expiresAt: String?,
    val ttlS: Int?,
    val assetsStats: J.Obj?,
    val warnings: List<Warning>,
) {
    /** Assets in descending quality; nulls last. Sorting is display-only. */
    val assetsByQualityDesc: List<Asset>
        get() = assets.sortedWith(
            compareByDescending<Asset> { it.quality != null }.thenByDescending { it.quality ?: 0 },
        )

    fun toJson(): J.Obj = jobj(
        "schema_version" to J.Str(Contract.SCHEMA_VERSION),
        "ok" to J.Bool(true),
        "source_url" to J.Str(sourceUrl),
        "platform" to J.Str(platform.wire),
        "id" to id.jOrNull(),
        "title" to title.jOrNull(),
        "author" to author.jOrNull(),
        "duration_s" to durationS.jOrNull(),
        "cover" to cover.jOrNull(),
        "assets" to J.Arr(assets.map { it.toJson() }),
        "provider" to J.Str(provider),
        "provider_chain" to J.Arr(providerChain),
        "resolved_at" to J.Str(resolvedAt),
        "expires_at" to expiresAt.jOrNull(),
        "ttl_s" to ttlS.jOrNull(),
        "assets_stats" to (assetsStats ?: J.Null),
        "warnings" to J.Arr(warnings.map { it.toJson() }),
    )

    fun toJsonText(): String = JsonRenderer.render(toJson())
}

data class ResolveError(
    val sourceUrl: String,
    val failureStage: String,
    val code: ErrorCode,
    val message: String,
    val hint: String?,
    val details: J.Obj?,
    val attempts: List<J.Obj>,
    val failedAt: String,
) {
    val retryable: Boolean get() = Contract.isRetryable(code)

    fun toJson(): J.Obj = jobj(
        "schema_version" to J.Str(Contract.ERROR_SCHEMA_VERSION),
        "ok" to J.Bool(false),
        "source_url" to J.Str(sourceUrl),
        "failure_stage" to J.Str(failureStage),
        "error" to jobj(
            "code" to J.Str(code.wire),
            "message" to J.Str(message),
            "retryable" to J.Bool(retryable),
            "hint" to hint.jOrNull(),
            "details" to (details ?: J.Null),
        ),
        "attempts" to J.Arr(attempts),
        "failed_at" to J.Str(failedAt),
    )

    fun toJsonText(): String = JsonRenderer.render(toJson())
}

/** Either branch of the contract; resolve() never throws an untyped error. */
sealed interface ResolveOutcome {
    data class Ok(val result: ResolveResult) : ResolveOutcome
    data class Err(val error: ResolveError) : ResolveOutcome
}

// ---- attempt builders (exact key sets, mirroring the reference literals) ----

object Attempts {
    fun ok(provider: ProviderId, elapsedMs: Long?, snapshotRef: String?, note: String?): J.Obj = jobj(
        "provider" to J.Str(provider.wire),
        "host" to provider.host.jOrNull(),
        "endpoint" to provider.endpoint.jOrNull(),
        "outcome" to J.Str("ok"),
        "elapsed_ms" to elapsedMs.jOrNull(),
        "snapshot_ref" to snapshotRef.jOrNull(),
        "note" to note.jOrNull(),
    )

    fun error(
        provider: ProviderId,
        code: ErrorCode,
        elapsedMs: Long?,
        snapshotRef: String?,
        note: String?,
        includeNote: Boolean = true,
    ): J.Obj = jobj(
        "provider" to J.Str(provider.wire),
        "host" to provider.host.jOrNull(),
        "endpoint" to provider.endpoint.jOrNull(),
        "outcome" to J.Str("error"),
        "error_code" to J.Str(code.wire),
        "elapsed_ms" to elapsedMs.jOrNull(),
        "snapshot_ref" to snapshotRef.jOrNull(),
        *if (includeNote) arrayOf("note" to note.jOrNull()) else emptyArray<Pair<String, J>>(),
    )

    /** Replay-shaped unreachable attempt: the offline path records no `note` key. */
    fun unreachable(
        provider: ProviderId,
        code: ErrorCode,
        elapsedMs: Long?,
        note: String?,
        includeNote: Boolean = true,
    ): J.Obj = jobj(
        "provider" to J.Str(provider.wire),
        "host" to provider.host.jOrNull(),
        "endpoint" to provider.endpoint.jOrNull(),
        "outcome" to J.Str("unreachable"),
        "error_code" to J.Str(code.wire),
        "elapsed_ms" to elapsedMs.jOrNull(),
        *if (includeNote) arrayOf("note" to note.jOrNull()) else emptyArray<Pair<String, J>>(),
    )

    /** Replay-shaped attempt: carries a snapshot_ref but no note. */
    fun replayAttempt(
        provider: ProviderId,
        host: String?,
        endpoint: String?,
        outcome: String,
        code: ErrorCode?,
        elapsedMs: Long?,
        snapshotRef: String?,
    ): J.Obj = jobj(
        "provider" to J.Str(provider.wire),
        "host" to host.jOrNull(),
        "endpoint" to endpoint.jOrNull(),
        "outcome" to J.Str(outcome),
        "error_code" to (code?.let { J.Str(it.wire) } ?: J.Null),
        "elapsed_ms" to elapsedMs.jOrNull(),
        "snapshot_ref" to snapshotRef.jOrNull(),
    )

    /** Replay-shaped successful attempt: has `note`, no error_code key. */
    fun replayOk(
        provider: ProviderId,
        host: String?,
        endpoint: String?,
        snapshotRef: String?,
        note: String?,
    ): J.Obj = jobj(
        "provider" to J.Str(provider.wire),
        "host" to host.jOrNull(),
        "endpoint" to endpoint.jOrNull(),
        "outcome" to J.Str("ok"),
        "elapsed_ms" to J.Null,
        "snapshot_ref" to snapshotRef.jOrNull(),
        "note" to note.jOrNull(),
    )

    /** A provider that does not handle this platform: no error_code, by design. */
    fun skipped(provider: ProviderId, elapsedMs: Long?, snapshotRef: String?, note: String?): J.Obj = jobj(
        "provider" to J.Str(provider.wire),
        "host" to provider.host.jOrNull(),
        "endpoint" to provider.endpoint.jOrNull(),
        "outcome" to J.Str("skipped"),
        "error_code" to J.Null,
        "elapsed_ms" to elapsedMs.jOrNull(),
        "snapshot_ref" to snapshotRef.jOrNull(),
        "note" to note.jOrNull(),
    )

    /** P2/P3: declared, not attempted. Host-less, so no snapshot_ref key (as the reference). */
    fun notAttempted(provider: ProviderId, note: String): J.Obj = jobj(
        "provider" to J.Str(provider.wire),
        "host" to J.Null,
        "endpoint" to J.Null,
        "outcome" to J.Str("skipped"),
        "error_code" to J.Null,
        "elapsed_ms" to J.Null,
        "note" to J.Str(note),
    )
}
