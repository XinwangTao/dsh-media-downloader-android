package com.shortvideo.downloader.core

/**
 * Magic-number detection, port of tools/probe/lib/magic.mjs.
 *
 * The failure this guards against is the one that fools every naive downloader:
 * a provider or gateway answers HTTP 200 with an HTML/JSON error page. Size > 0
 * and 200 OK are not proof that the bytes are playable media.
 */
object Magic {

    class Hit(val ext: String?, val name: String, val at: Int)

    private val SIGNATURES = listOf(
        Triple("mp4", 4, "66747970"),   // ftyp
        Triple("mp3", 0, "494433"),     // ID3
        Triple("jpg", 0, "ffd8ff"),     // JPEG SOI
        Triple("png", 0, "89504e47"),
        Triple("webm", 0, "1a45dfa3"),  // EBML
    )

    private val MEDIA_EXTS = setOf("mp4", "mp3", "jpg", "png", "webm")

    fun detect(buf: ByteArray): List<Hit> {
        val hits = ArrayList<Hit>()
        if (buf.size < 12) {
            hits.add(Hit(null, "too_short", 0))
            return hits
        }
        for ((ext, offset, hex) in SIGNATURES) {
            if (buf.size < offset + hex.length / 2) continue
            val slice = buf.copyOfRange(offset, offset + hex.length / 2)
                .joinToString("") { b -> "%02x".format(b) }
            if (slice == hex) hits.add(Hit(ext, nameOf(ext), offset))
        }
        // MPEG audio frame sync, for mp3 without an ID3 tag.
        if (hits.isEmpty() && (buf[0].toInt() and 0xff) == 0xff && (buf[1].toInt() and 0xe0) == 0xe0) {
            hits.add(Hit("mp3", "MPEG frame sync", 0))
        }
        val head = String(buf.copyOfRange(0, minOf(64, buf.size)), Charsets.UTF_8).trimStart()
        if (head.startsWith("<") || head.startsWith("{")) {
            hits.add(Hit(null, if (head.startsWith("<")) "HTML/text error body" else "JSON error body", 0))
        }
        return hits
    }

    /** True when at least one signature positively identifies real media. */
    fun looksLikeMedia(hits: List<Hit>): Boolean = hits.any { it.ext != null && it.ext in MEDIA_EXTS }

    /** The ext label the caller should trust; first positive hit wins. */
    fun extOf(hits: List<Hit>): String? = hits.firstOrNull { it.ext != null }?.ext

    private fun nameOf(ext: String): String = when (ext) {
        "mp4" -> "ftyp"
        "mp3" -> "ID3"
        "jpg" -> "JPEG SOI"
        "png" -> "PNG"
        "webm" -> "EBML"
        else -> ext
    }

    /** `verified.magic[]` in the contract's shape. */
    fun toJson(hits: List<Hit>): J.Arr = J.Arr(
        hits.map { h ->
            jobj(
                "ext" to h.ext.jOrNull(),
                "name" to J.Str(h.name),
                "at" to J.Num(h.at.toDouble()),
            )
        },
    )
}
