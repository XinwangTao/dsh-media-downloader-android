package com.shortvideo.downloader.core

/**
 * Cached measurement evidence — the ONLY source that may promote
 * `quality_source` to "measured", and the only place `bytes` / `verified` are
 * filled in before a download happens (CONTRACT.md §4.3).
 *
 * This is metadata, never a URL: it describes the *content* (which does not
 * change in an hour) and is matched by filename first, then by origin URL.
 */
class Measurements(val path: String, val entries: List<Entry>) {

    class Entry(val filename: String?, val sourceUrl: String?, val verified: J.Obj)

    fun lookup(asset: Asset): Entry? {
        asset.filename?.let { name ->
            entries.firstOrNull { it.filename != null && it.filename == name }?.let { return it }
        }
        return entries.firstOrNull { it.sourceUrl != null && it.sourceUrl == asset.sourceUrl }
    }

    companion object {
        /**
         * Build the `verified` block exactly as the reference does: it drops the
         * raw `ffprobe` dump and adds `content_type` / `declared_length` as
         * explicit nulls (this run went through the gateway, which does not
         * report them). `measures` is copied verbatim — its 9 keys already match.
         */
        fun parse(text: String, path: String): Measurements {
            val doc = JsonParser.parse(text) as? J.Obj ?: return Measurements(path, emptyList())
            val raw = doc.arr("entries") ?: return Measurements(path, emptyList())
            val entries = raw.items.mapNotNull { item ->
                val e = item as? J.Obj ?: return@mapNotNull null
                val v = e.obj("verified") ?: return@mapNotNull null
                val verified = jobj(
                    "at" to v.str("at").jOrNull(),
                    "http_status" to v.int("http_status").jOrNull(),
                    "content_type" to v.str("content_type").jOrNull(),
                    "declared_length" to v.long("declared_length").jOrNull(),
                    "bytes" to (v.long("bytes")?.toDouble() ?: 0.0).let { J.Num(it) },
                    "sha256" to J.Str(v.str("sha256") ?: ""),
                    "magic" to (v.arr("magic") ?: J.Arr(emptyList())),
                    "playable" to v.bool("playable").jOrNull(),
                    "measures" to (v.obj("measures") ?: J.Null),
                )
                Entry(
                    filename = e.str("filename"),
                    sourceUrl = e.str("source_url"),
                    verified = verified,
                )
            }
            return Measurements(path, entries)
        }
    }
}

/** Result of attaching measurement evidence; `magicExts` feeds the mismatch audit. */
class Applied(val asset: Asset, val magicExts: List<String>)

/**
 * Attach cached evidence to an asset. Mirrors applyMeasurement in resolve.mjs:
 * quality is promoted to "measured" only when the probe actually produced a
 * number; an audio/image asset stays not_applicable; a video with no measured
 * geometry keeps whatever the URL derivation gave it.
 */
fun applyMeasurement(asset: Asset, entry: Measurements.Entry?): Applied {
    val v = entry?.verified ?: return Applied(asset, emptyList())
    val measures = v.obj("measures")
    val quality = measures?.int("quality")
    val magicExts = (v.arr("magic")?.items ?: emptyList()).mapNotNull { (it as? J.Obj)?.str("ext") }

    var out = asset.copy(
        bytes = v.long("bytes"),
        measures = measures,
        verified = v,
    )
    if (quality != null) {
        out = out.copy(quality = quality, qualitySource = "measured")
    } else if (!out.isVideo) {
        out = out.copy(quality = null, qualitySource = "not_applicable")
    }
    return Applied(out, magicExts)
}
