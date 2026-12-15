package com.shortvideo.downloader.core

/**
 * Which assets the screen may offer for download, and which start selected.
 *
 * Kept as pure functions on purpose: the UI itself has no test coverage, and
 * "the list looked right when I tapped it once" is not a check. Everything here
 * is decided from the asset list alone, so it is testable on the JVM.
 *
 * CONTRACT.md §5.4: a `role="cover"` asset is a video's poster, not a rendition.
 * Offering it is how a post with one video and one thumbnail appeared as two
 * unrelated things — and in a pure gallery it was worse, because the poster *is*
 * the first photo.
 */
object Selection {

    /** Assets a user may actually download. Covers are previews, never downloads. */
    fun downloadable(assets: List<Asset>): List<Asset> = assets.filter { it.role != "cover" }

    /**
     * One default pick per resource.
     *
     * A multi-resource post must not silently drop everything but its first item,
     * so every `group` contributes one default: choosing a quality is a rendition
     * question, choosing a resource is not. This is what turns a two-photo gallery
     * from "one downloadable image" into "two".
     */
    fun defaults(assets: List<Asset>): List<Asset> =
        downloadable(assets)
            .groupBy { it.group }
            .toSortedMap()
            .mapNotNull { (_, group) -> bestOf(group) }

    /**
     * Highest measured quality wins; unknown quality ranks last, never first.
     *
     * `quality` is null whenever nothing measured the frame size, and treating
     * null as 0 would let an unmeasured asset lose to a measured 144p one — which
     * is right — but treating it as "missing, so ignore" would let it win.
     */
    fun bestOf(group: List<Asset>): Asset? =
        group.maxWithOrNull(compareBy<Asset> { it.quality != null }.thenBy { it.quality ?: 0 })

    /** Display order: resource groups in ascending order, best rendition first. */
    fun ordered(assets: List<Asset>): List<Asset> =
        downloadable(assets)
            .groupBy { it.group }
            .toSortedMap()
            .values
            .flatMap { group ->
                group.sortedWith(
                    compareByDescending<Asset> { it.quality != null }
                        .thenByDescending { it.quality ?: 0 },
                )
            }

    /** How many separate things the post contains, for wording like "资源 2/3". */
    fun groupCount(assets: List<Asset>): Int =
        downloadable(assets).map { it.group }.distinct().size

    /**
     * Human label for one row: only mention the resource when there are several.
     *
     * Numbering starts at 1 and follows display order, so the number matches the
     * position the user sees rather than the raw `group` value.
     */
    fun resourceLabel(asset: Asset, assets: List<Asset>): String? {
        if (groupCount(assets) <= 1) return null
        val order = downloadable(assets).map { it.group }.distinct().sorted()
        val index = order.indexOf(asset.group)
        return if (index >= 0) "资源 ${index + 1}/${order.size}" else null
    }
}

/**
 * Which URL the poster frame should actually be fetched from.
 *
 * `ResolveResult.cover` is the **origin** CDN address, and on this network the
 * origin is frequently unreachable — measured: `pbs.twimg.com` fails the TLS
 * handshake while the provider's signed gateway (`dl.snapcdn.app`) answers 200.
 * That is the same asymmetry the download stage already handles: assets carry
 * `url` (what to fetch) separately from `source_url` (where it came from), and
 * the transfer uses `url`.
 *
 * So the preview must use an asset's `url`, not the raw `cover`, whenever the
 * cover corresponds to an asset we already know about. Loading `cover` directly
 * is what produced "解析成功但看不到预览".
 */
object Preview {

    fun url(assets: List<Asset>, cover: String?): String? {
        // A video post emits the poster as a real slot with role="cover"; its
        // `url` is the gateway, and it is excluded from the download list but
        // still the right thing to show.
        assets.firstOrNull { it.role == "cover" && it.url.isNotBlank() }?.let { return it.url }
        // A gallery has no poster slot: its cover *is* its first photo, so the
        // match is on provenance rather than role.
        if (!cover.isNullOrBlank()) {
            assets.firstOrNull { it.sourceUrl == cover && it.url.isNotBlank() }?.let { return it.url }
        }
        // Nothing better available: the origin URL is still worth a try, and a
        // failure is silent by design.
        return cover?.takeIf { it.isNotBlank() }
    }
}
