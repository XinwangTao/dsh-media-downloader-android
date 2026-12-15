package com.shortvideo.downloader.core

import android.content.Context

/**
 * The probe seam between [Resolver] and [YtDlpProvider].
 *
 * `Resolver` must not touch Android singletons: that would make the resolve chain
 * untestable off-device, and the chain is precisely where a null `host` produced a
 * release-build crash. With this interface the resolver can be driven by a fake
 * that returns a scripted manifest, so success mapping, error mapping and the
 * "terminal code wins" rule are all asserted on the JVM.
 */
fun interface YtDlpSource {
    suspend fun probe(url: String): YtDlpProvider.ProbeOutcome
}

/** The production adapter: a real CPython + yt-dlp run on the device. */
class YtDlpProviderSource(private val appContext: Context) : YtDlpSource {
    private val provider by lazy { YtDlpProvider(appContext) }

    override suspend fun probe(url: String): YtDlpProvider.ProbeOutcome = provider.probe(url)

    /** Exposed so the debug probe hook can reuse the same instance/settings. */
    fun provider(): YtDlpProvider = provider
}

/**
 * Maps yt-dlp renditions onto contract [Asset]s.
 *
 * Pure and separate from the provider so the *quality* rules — the part the
 * contract is strict about — are checkable without a device.
 */
object YtDlpAssets {

    /**
     * Builds assets for [renditions].
     *
     * Only renditions that can actually be transferred become assets:
     *  - no [Asset.url] means nothing to fetch;
     *  - audio-only tracks are kept (the UI offers "audio only"), but a
     *    video-stream-only track is kept too, because the merge stage is what
     *    reunites it with its audio.
     *
     * The quality is the measured SHORT side (`min(width, height)`), and its
     * source is `provider-metadata`: yt-dlp reports geometry, but nothing was probed
     * on our side, so claiming `measured` would overstate the evidence. The
     * measurement pass may later promote it through [Resolver.applyMeasurement].
     */
    fun toAssets(
        renditions: List<YtDlpJson.Rendition>,
        sourceUrl: String,
        platform: Platform,
    ): List<Asset> = renditions.mapNotNull { r ->
        val url = r.url.trim()
        if (url.isEmpty()) return@mapNotNull null
        val ext = r.ext.lowercase().ifEmpty { "mp4" }
        Asset(
            quality = r.quality,
            // Contract §4.1: provider-metadata is the lowest usable tier but it is
            // the honest one here — geometry from the provider, nothing measured.
            qualitySource = "provider-metadata",
            label = r.label,
            labels = listOfNotNull(r.label, r.formatNote?.takeIf { it.isNotBlank() }).distinct(),
            ext = ext,
            bytes = r.bytes,
            url = url,
            sourceUrl = sourceUrl,
            // yt-dlp hands back the media origin directly; there is no signing
            // gateway in front of it, so claiming one would be a lie.
            gatewayUrl = null,
            via = "direct",
            filename = null,
            suggestedFilename = suggestedFilename(sourceUrl, platform, r, ext),
            headers = r.httpHeaders,
            isHdHint = r.isHdHint,
            // A label like "1080p" is a *hint*, not a measurement; yt-dlp's own
            // height lands in `quality` above, so this stays null rather than
            // duplicating a number the provider already told us precisely.
            labelQualityHint = null,
            // yt-dlp publishes no expiry. Fabricating one would create fake
            // freshness evidence and could trigger a needless re-resolve.
            expiresAt = null,
            ttlS = null,
            measures = measures(r),
            verified = null,
            ytDlpPick = YtDlpPick(
                formatId = r.formatId,
                videoPresence = r.videoPresence,
                audioPresence = r.audioPresence,
            ),
        )
    }

    /**
     * Probe evidence in the contract's shape, only from numbers we were given.
     *
     * Emitted as a plain object (not a fabricated "verified" block) so it reads as
     * provider-reported rather than locally measured.
     */
    private fun measures(r: YtDlpJson.Rendition): J.Obj? {
        val entries = LinkedHashMap<String, J>()
        r.width?.let { entries["width"] = J.Num(it.toDouble()) }
        r.height?.let { entries["height"] = J.Num(it.toDouble()) }
        r.vcodec?.takeIf { it.isNotBlank() && it != "none" }?.let { entries["vcodec"] = J.Str(it) }
        r.acodec?.takeIf { it.isNotBlank() && it != "none" }?.let { entries["acodec"] = J.Str(it) }
        return if (entries.isEmpty()) null else J.Obj(entries)
    }

    /**
     * A filename the user can recognise.
     *
     * Uses the provider's height when known because that is what people compare,
     * and falls back to the label so two renditions never collide on one name.
     *
     * The stem is the platform's canonical id when the link belongs to one of the
     * three supported sites. For anything else `Contract.idFromUrl` returns null,
     * and the old fallback was `platform.wire` — which produced
     * `unknown_video.mp4` for a perfectly ordinary URL. The URL's own basename is
     * more useful (`mov_bbb_...`), so it is tried before giving up on a generic
     * name.
     */
    fun suggestedFilename(
        sourceUrl: String,
        platform: Platform,
        rendition: YtDlpJson.Rendition,
        ext: String,
    ): String {
        val stem = Contract.idFromUrl(sourceUrl, platform)?.takeIf { it.isNotBlank() }
            ?: basenameStem(sourceUrl)
            ?: platform.wire
        val q = rendition.quality?.let { "${it}p" } ?: "video"
        return "${stem}_${q}.$ext"
    }

    /**
     * The last path segment of a URL without its extension, sanitised.
     *
     * Returns null when there is nothing usable, so the caller keeps its existing
     * fallback instead of naming a file `_.mp4`.
     */
    fun basenameStem(url: String): String? {
        val withoutQuery = url.substringBefore('?').substringBefore('#')
        // A path ending in '/' names a directory, not a file. Taking its parent
        // segment would name the download after a folder that has nothing to do
        // with the media, so report "nothing usable" instead.
        if (withoutQuery.isEmpty() || withoutQuery.endsWith("/")) return null
        val last = withoutQuery.substringAfterLast('/')
        val stem = if (last.contains('.')) last.substringBeforeLast('.') else last
        val cleaned = stem.map { c ->
            if (c.isLetterOrDigit() || c == '-' || c == '_') c else '_'
        }.joinToString("")
        return cleaned.takeIf { it.isNotBlank() && it != "_" }
    }
}
