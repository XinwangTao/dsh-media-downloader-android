package com.shortvideo.downloader.core

import java.text.Normalizer
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException

/**
 * Text primitives shared by the parser — a direct port of tools/probe/lib/entities.mjs.
 *
 * The two upstream defects this exists for (CONTRACT.md §4.2):
 *  1. tikvideo emits `Download MP3 &nbsp; &nbsp; …` — entities survive into the
 *     visible label, so labels must be decoded *and* whitespace-collapsed.
 *  2. Links embed `&amp;` in their query string; using the href verbatim makes
 *     params literally `amp;mime_type`, which the CDN rejects.
 */
object Text {

    private val NAMED: Map<String, String> = mapOf(
        "amp" to "&",
        "lt" to "<",
        "gt" to ">",
        "quot" to "\"",
        "apos" to "'",
        "nbsp" to "\u00a0",
        "ensp" to "\u2002",
        "emsp" to "\u2003",
        "thinsp" to "\u2009",
        "zwj" to "\u200d",
        "zwnj" to "\u200c",
        "shy" to "\u00ad",
        "hellip" to "\u2026",
        "mdash" to "\u2014",
        "ndash" to "\u2013",
        "lsquo" to "\u2018",
        "rsquo" to "\u2019",
        "ldquo" to "\u201c",
        "rdquo" to "\u201d",
        "middot" to "\u00b7",
        "bull" to "\u2022",
        "copy" to "\u00a9",
        "reg" to "\u00ae",
        "trade" to "\u2122",
        "deg" to "\u00b0",
        "times" to "\u00d7",
        "divide" to "\u00f7",
    )

    private val ENTITY = Regex("&(#[0-9]{1,7}|#[xX][0-9a-fA-F]{1,6}|[a-zA-Z][a-zA-Z0-9]{1,7});")

    /**
     * Decode named + numeric entities repeatedly (3 passes) so double escaping
     * such as `&amp;nbsp;` resolves. Bounded so a crafted payload cannot loop.
     */
    fun decodeEntities(input: String?): String {
        if (input == null || input.isEmpty()) return ""
        var s: String = input
        for (pass in 0 until 3) {
            val next = ENTITY.replace(s) { m ->
                val body = m.groupValues[1]
                if (body[0] == '#') {
                    val cp = if (body[1] == 'x' || body[1] == 'X') {
                        body.substring(2).toIntOrNull(16)
                    } else {
                        body.substring(1).toIntOrNull(10)
                    }
                    if (cp == null || cp <= 0 || cp > 0x10ffff) {
                        m.value
                    } else {
                        String(Character.toChars(cp))
                    }
                } else {
                    NAMED[body.lowercase()] ?: m.value
                }
            }
            if (next == s) return s
            s = next
        }
        return s
    }

    private val TAG = Regex("<[^>]*>")
    private val UNI_SPACES = Regex("[\\u00a0\\u2000-\\u200b\\u202f\\u205f\\u3000]")
    private val WS = Regex("\\s+")

    fun stripTags(html: String?): String = TAG.replace(html ?: "", "")

    /** Decode entities, strip tags, collapse every whitespace flavour (incl. NBSP). */
    fun normLabel(raw: String?): String =
        WS.replace(UNI_SPACES.replace(decodeEntities(stripTags(raw)), " "), " ").trim()

    private val WINDOWS_RESERVED: Set<String> = buildSet {
        addAll(listOf("CON", "PRN", "AUX", "NUL", "CLOCK$"))
        for (i in 1..9) add("COM$i")
        for (i in 1..9) add("LPT$i")
    }

    private val EXT_TAIL = Regex("\\.([A-Za-z0-9]{1,8})$")
    private val FORBIDDEN = Regex("[\\\\/:*?\"<>|]")
    private val KEEP = Regex("[^\\p{L}\\p{N}._-]+")
    private val UNDERSCORE_RUN = Regex("_+")
    private val LEADING_PUNCT = Regex("^[._]+")
    private val TRAILING_PUNCT = Regex("[._]+$")
    private val DOT_RUN = Regex("\\.{2,}")
    private val CONTROL_CHARS = Regex("[\\u0000-\\u001f\\u007f-\\u009f\\u200b-\\u200f\\u202a-\\u202e]")

    /**
     * Whitelist sanitiser, port of entities.mjs#sanitizeFilename.
     *
     * Whitelist (not blacklist) because the upstream filename is
     * attacker-influenced and three different filesystems reject three
     * different character sets: Android's FUSE rejects `:` and `*`, Windows
     * rejects a second set plus the reserved device names, and a blacklist
     * would have to enumerate all of them correctly to be safe.
     *
     * maxLen default 120 mirrors the reference implementation (the contract's
     * 200-char ceiling is an upper bound, not the working default).
     */
    fun sanitizeFilename(input: String?, maxLen: Int = 120, fallback: String = "download"): String {
        var name = input ?: ""
        name = Normalizer.normalize(name, Normalizer.Form.NFKC)
        name = CONTROL_CHARS.replace(name, "")

        var ext = ""
        EXT_TAIL.find(name)?.let { m ->
            ext = m.groupValues[1].lowercase()
            name = name.substring(0, name.length - (m.groupValues[1].length + 1))
        }

        var base = name
            .replace(FORBIDDEN, "_")
            .replace(KEEP, "_")
            .replace(UNDERSCORE_RUN, "_")
            .replace(LEADING_PUNCT, "")
            .replace(TRAILING_PUNCT, "")
            .replace(DOT_RUN, ".")

        if (base.isEmpty()) base = fallback
        if (WINDOWS_RESERVED.contains(base.uppercase())) base = "_$base"

        val budget = maxLen - if (ext.isNotEmpty()) ext.length + 1 else 0
        if (base.length > budget) {
            var cut = base.substring(0, maxOf(budget, 0)).replace(Regex("[._-]+$"), "")
            if (cut.isEmpty()) cut = fallback
            base = cut
        }
        if (WINDOWS_RESERVED.contains(base.uppercase())) base = "_$base"

        return if (ext.isNotEmpty()) "$base.$ext" else base
    }

    // ---- URL parsing -------------------------------------------------------
    //
    // java.net.URI is stricter than the WHATWG URL parser the reference uses
    // (it rejects raw spaces, for instance), which would make the Kotlin side
    // disagree on exactly the odd inputs that matter — a link a user pasted.
    // A tiny WHATWG-shaped splitter keeps both implementations aligned.

    class UrlParts(val scheme: String, val host: String, val path: String, val query: String?)

    fun parseUrl(u: String?): UrlParts? {
        if (u == null) return null
        val s = u.trim()
        if (s.isEmpty()) return null
        val schemeEnd = s.indexOf("://")
        if (schemeEnd <= 0) return null
        val scheme = s.substring(0, schemeEnd).lowercase()
        var rest = s.substring(schemeEnd + 3)
        val hashAt = rest.indexOf('#')
        if (hashAt >= 0) rest = rest.substring(0, hashAt)
        var query: String? = null
        val qAt = rest.indexOf('?')
        if (qAt >= 0) {
            query = rest.substring(qAt + 1)
            rest = rest.substring(0, qAt)
        }
        // WHATWG ignores surplus slashes: `https:///x.com` has host x.com, not an
        // empty authority. Kotlin's naive split would call that hostless and
        // return null, while the contract's step-5 acceptance only requires a
        // NON-EMPTY host (CONTRACT.md §11.2) — so the reference extracts it.
        rest = rest.trimStart('/')
        val slashAt = rest.indexOf('/')
        val authority = if (slashAt >= 0) rest.substring(0, slashAt) else rest
        val path = if (slashAt >= 0) rest.substring(slashAt) else "/"
        if (authority.isEmpty()) return null
        // Strip userinfo, lowercase the host (WHATWG does the same).
        val hostPort = authority.substringAfterLast('@').lowercase()
        val host = hostPort.substringBefore(':')
        if (host.isEmpty()) return null
        return UrlParts(scheme, host, path, query)
    }

    fun queryParam(query: String?, name: String): String? {
        if (query == null) return null
        for (pair in query.split('&')) {
            val eq = pair.indexOf('=')
            val k = if (eq >= 0) pair.substring(0, eq) else pair
            if (k == name) return if (eq >= 0) pair.substring(eq + 1) else ""
        }
        return null
    }

    // ---- time --------------------------------------------------------------

    /** exp (epoch seconds) -> "2026-12-09T05:06:47Z": second precision, like the reference. */
    fun expToIso(exp: Double?): String? {
        if (exp == null || exp.isNaN() || exp.isInfinite()) return null
        val sec = exp.toLong()
        return Instant.ofEpochSecond(sec).toString()
    }

    fun nowIso(): String = jsIso(System.currentTimeMillis())

    fun millisIso(ms: Long): String = jsIso(ms)

    /**
     * JS `new Date(ms).toISOString()` — always millisecond precision, always Z.
     * Instant.toString() drops a zero millisecond field, which would make
     * `failed_at` disagree with the fixtures by three characters.
     */
    fun jsIso(ms: Long): String {
        val fmt = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC)
        return fmt.format(Instant.ofEpochMilli(ms))
    }

    fun parseIso(s: String?): Long? {
        if (s == null) return null
        return try {
            Instant.parse(s).toEpochMilli()
        } catch (e: DateTimeParseException) {
            try {
                OffsetDateTime.parse(s, DateTimeFormatter.ISO_OFFSET_DATE_TIME).toInstant().toEpochMilli()
            } catch (e2: DateTimeParseException) {
                null
            }
        }
    }
}
