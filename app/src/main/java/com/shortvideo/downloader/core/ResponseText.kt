package com.shortvideo.downloader.core

/**
 * What a *user* actually pastes.
 *
 * Real share outputs are blobs, not links:
 *   5.89 复制打开抖音，看看【The wang的作品】大肥鱼AI助力… https://v.douyin.com/wbFtQ58c5NI/ :6pm 05/26 Q@K.Ji kcN:/
 * An implementation that demands `^https?://` rejects exactly the thing users
 * copy, so extraction has to happen before any pre-flight check. This object is
 * the single place that decides "which URL is in this text", used by the input
 * field, the clipboard path, the share/VIEW intent and the resolver's pre-flight.
 *
 * Three Java-vs-JavaScript traps are encoded here explicitly, because each one
 * was measured (Java 21 vs Node 24) rather than assumed:
 *
 *  1. `\s` in Java/Kotlin is ASCII-only: it does NOT match U+3000 (ideographic
 *     space), U+00A0 (NBSP) or zero-width U+200B. JavaScript's `\s` does. Using
 *     `[^\s…]` would therefore swallow the Chinese sentence that follows a link
 *     and send it to a third-party resolver. The separator set is spelled out.
 *  2. A URL glued to CJK text (`看这个https://host/abc好继续`) must stop at the
 *     first CJK character, or the tail of the sentence becomes part of the path.
 *  3. Entity-encoded spaces (`&nbsp;`, `&#160;`) appear in escaped share text
 *     and must become real spaces *before* matching.
 */
object ResponseText {

    /**
     * A URL body is printable ASCII minus the characters that wrap or escape it.
     *
     * Whitelist, not blacklist, and that is the whole point: a blacklist has to
     * enumerate every character that might follow a link (ideographic space,
     * NBSP, emoji, Cyrillic, fullwidth punctuation, zero-width joiners …) and it
     * only takes one omission to send a user's sentence to a third-party
     * resolver. `\\u0021-\\u007E` is the entire printable ASCII range, so
     * *anything else* terminates the URL by construction.
     *
     * Deliberately excluded from the whitelist: `"` `'` `<` `>` `` ` `` `\`
     * (they wrap/escape rather than belong). Deliberately INCLUDED because real
     * URLs use them: `~ | ? & / % # = + :`.
     */
    private val URL_PATTERN = Regex("https?://[\\u0021-\\u007E]+", RegexOption.IGNORE_CASE)

    /** Locates the first scheme marker; the URL body is only ever accepted from there. */
    private val SCHEME_PATTERN = Regex("https?://", RegexOption.IGNORE_CASE)

    /**
     * Characters that can legally sit inside an ASCII URL but almost always
     * belong to the surrounding sentence instead (a quoted link, a Markdown
     * link, a shell-escaped path). The URL ends at the first one.
     */
    private val URL_WRAPPER = Regex("[\"'<>`\\\\]")

    /** HTML space/ampersand entities, which survive into escaped share text. */
    private val URL_ENTITY = Regex("&(?:(amp|nbsp)|#(\\d{1,7})|#[xX]([0-9a-fA-F]{1,6}));", RegexOption.IGNORE_CASE)

    /**
     * URL-context entity decoding. Deliberately NOT [Text.decodeEntities]:
     * labels want recursive decoding (`&amp;nbsp;` -> space) and a broad named
     * table, while a URL needs exactly ONE predictable layer over `&` and space
     * only.
     *
     * Why one layer: `&amp;amp;` has no fact-of-the-matter answer (is it `&` or
     * the literal `&amp;`?), so the contract picks the predictable reading
     * instead of inventing an equivalence class. Why the narrow table: guessing
     * named entities amounts to rewriting the user's link, and `?b=1&amp;c=2`
     * with `&amp;` left in it fetches a *different* resource.
     *
     * `Regex.replace` scans the original string once, so replacements are never
     * re-decoded — that is what enforces "one layer".
     */
    private fun decodeUrlEntities(s: String): String = URL_ENTITY.replace(s) { m ->
        val named = m.groupValues[1].lowercase()
        when {
            named == "amp" -> "&"
            named == "nbsp" -> " "
            m.groupValues[2].isNotEmpty() -> when (m.groupValues[2].toIntOrNull()) {
                38 -> "&"    // &#38;
                160 -> " "   // &#160;
                else -> m.value
            }
            else -> when (m.groupValues[3].toIntOrNull(16)) {
                0x26 -> "&"  // &#x26; / &#X26;
                0xa0 -> " "  // &#xa0; / &#XA0;
                else -> m.value
            }
        }
    }

    /**
     * Table A of CONTRACT.md §11.2 step 4 (`SENTENCE_TRAILING_STRIP`, verbatim):
     * ASCII sentence punctuation plus closing brackets, stripped only from the
     * END of the candidate and repeated until stable.
     *
     * Deliberately NOT in this set:
     *  - `/ = & % ? # _ - ~ +` — table B (`URL_BODY_KEEP`); a trailing `/` is part
     *    of the resource, and `?` mid-URL is a real query (only a trailing `?` goes).
     *  - `(` — the contract strips closing brackets only; `https://x.com/a(` keeps
     *    its opening paren (review item M8).
     *  - CJK punctuation — non-ASCII, already terminated by the whitelist in
     *    step 3, so listing it here would describe a state that cannot occur.
     */
    private val TRAILING_NOISE = setOf('.', ',', ';', ':', '!', '?', ')', ']', '}', '>', '"', '\'')

    /** Where the link came from, so the UI can say what it followed. */
    enum class Extraction { DIRECT, EMBEDDED, NONE }

    class Result(val raw: String, val url: String?, val extraction: Extraction)

    /** True when the value is exactly one http(s) URL (nothing before or after). */
    fun isHttpUrl(text: String?): Boolean {
        val t = text?.trim() ?: return false
        if (t.isEmpty() || t.length > 2048) return false
        if (!URL_PATTERN.matches(t)) return false
        val host = Text.parseUrl(t)?.host
        // CONTRACT.md §11.2 step 5: host must be NON-EMPTY; requiring a dot would
        // be an extra rule both sides must remember, and `localhost`/`intranet`
        // links are supposed to be extracted and refused downstream by providers.
        return !host.isNullOrEmpty()
    }

    /**
     * Full extraction result: the URL plus where it came from relative to the
     * raw input. `DIRECT` means the input was already just a link (so nothing
     * was normalised away); `EMBEDDED` means it was found inside a share blob.
     */
    fun extract(text: String?): Result {
        val raw = text ?: return Result("", null, Extraction.NONE)
        // Decode the URL-relevant entities before matching: escaped share text
        // ships `&amp;` inside the query string, and leaving it in requests a
        // different resource (`b=1&amp;c=2` -> param name `amp;c`).
        val prepared = decodeUrlEntities(raw)

        // Step 2 of CONTRACT.md §11.2 is "take the FIRST scheme", and step 5's
        // acceptance applies only to that single candidate — there is NO
        // backtracking to a later link. `https:// https://x.com/a` therefore
        // yields null (the first candidate has no body), not the second URL.
        //
        // Why no backtracking: it would need "how far do we keep looking?", an
        // extra degree of freedom both implementations could get wrong, and the
        // conservative answer (null -> INVALID_URL + 0 requests) is the one that
        // cannot leak anything. Pinned by fixtures/input/38-empty-scheme-then-url.
        val scheme = SCHEME_PATTERN.find(prepared) ?: return Result(raw, null, Extraction.NONE)
        // matchAt anchors the match to the scheme we just found, so a failed
        // candidate cannot be satisfied by a later one.
        val match = URL_PATTERN.matchAt(prepared, scheme.range.first)
            ?: return Result(raw, null, Extraction.NONE)

        var url = match.value

        // The whitelist already stops at the first non-ASCII character, so CJK,
        // emoji and fullwidth text can never be swallowed (no per-script range
        // table to keep in sync). What is left is ASCII that wraps a link:
        // "https://host/x" with quotes, <...>, a backtick or a backslash.
        URL_WRAPPER.find(url)?.let { url = url.substring(0, it.range.first) }

        while (url.isNotEmpty() && url.last() in TRAILING_NOISE) url = url.dropLast(1)
        if (url.length <= "https://".length) return Result(raw, null, Extraction.NONE)

        val host = Text.parseUrl(url)?.host
        if (host.isNullOrEmpty()) return Result(raw, null, Extraction.NONE)

        val direct = raw.trim() == url
        return Result(raw, url, if (direct) Extraction.DIRECT else Extraction.EMBEDDED)
    }

    /**
     * First http(s) URL inside a longer string, or null when there is none.
     *
     * Guarantees relied on elsewhere: a plain URL comes back unchanged, a share
     * blob yields just the link (no surrounding text, no trailing space, no
     * trailing CJK), and text with no link yields null — which is what makes
     * "0 requests" provable.
     */
    fun firstUrl(text: String?): String? = extract(text).url

    /** True when the text contains a link at all (used for the clipboard hint). */
    fun looksLikeLink(text: String?): Boolean = firstUrl(text) != null
}
