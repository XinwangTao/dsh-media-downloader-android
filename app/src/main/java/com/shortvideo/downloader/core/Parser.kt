package com.shortvideo.downloader.core

/**
 * Parser for the `{status, data}` HTML fragment from POST /api/ajaxSearch on
 * xdown.app and tikvideo.app — a port of tools/probe/lib/parse-ajaxsearch.mjs.
 *
 * Pure function: (upstream JSON body) -> neutral extraction. No network, no
 * clock. That is what makes the parity test possible: the same upstream bytes
 * must yield the same assets on both implementations.
 */
class ParseException(val reason: String, message: String) : Exception(message)

class Parsed(
    val title: String?,
    val author: String?,
    val durationS: Double?,
    val cover: String?,
    val assets: List<Asset>,
    val warnings: List<Warning>,
    val ttlS: Int?,
    val stats: J.Obj,
)

object Parser {

    private val GATEWAY_HOSTS = setOf("dl.snapcdn.app")

    private val TITLE_RE = Regex("<h3[^>]*>([\\s\\S]*?)</h3>", RegexOption.IGNORE_CASE)
    private val DURATION_RE = Regex("<p[^>]*>\\s*((?:\\d{1,2}:)?\\d{1,2}:\\d{2})\\s*</p>", RegexOption.IGNORE_CASE)
    private val IMG_RE = Regex("<img[^>]*\\bsrc\\s*=\\s*\"([^\"]+)\"", RegexOption.IGNORE_CASE)
    private val ANCHOR_RE = Regex("<a\\b([^>]*)>([\\s\\S]*?)</a>", RegexOption.IGNORE_CASE)
    private val HREF_DQ = Regex("\\bhref\\s*=\\s*\"([^\"]*)\"", RegexOption.IGNORE_CASE)
    private val HREF_SQ = Regex("\\bhref\\s*=\\s*'([^']*)'", RegexOption.IGNORE_CASE)
    private val TOKEN_PARAM = Regex("[?&]token=")
    private val LOOKS_MEDIA = Regex(
        "mime_type=|\\.mp3(?:$|\\?)|\\.mp4(?:$|\\?)|\\.m4a|ies-music|zjcdn|douyinstatic|twimg",
        RegexOption.IGNORE_CASE,
    )

    /**
     * @param body parsed upstream JSON (`{status, data}` / `{statusCode, msg}`)
     * @param sourceUrl the user's link, for logging only
     * @param id        content id, used as the filename fallback prefix
     */
    fun parseAjaxSearch(body: J.Obj?, sourceUrl: String, id: String?): Parsed {
        val html = body?.str("data") ?: ""
        if (html.isBlank()) throw ParseException("empty_data", "provider returned no data field")

        val warnings = ArrayList<Warning>()

        val title = TITLE_RE.find(html)?.let { Text.normLabel(it.groupValues[1]) }?.takeIf { it.isNotEmpty() }
        if (title == null) {
            warnings.add(Warning("TITLE_MISSING", "no <h3> title found", null))
        }

        var durationS: Double? = null
        DURATION_RE.find(html)?.let { m ->
            val parts = m.groupValues[1].split(':').mapNotNull { it.toIntOrNull() }
            if (parts.size == 3) {
                durationS = (parts[0] * 3600 + parts[1] * 60 + parts[2]).toDouble()
            } else if (parts.size == 2) {
                durationS = (parts[0] * 60 + parts[1]).toDouble()
            }
        }

        val cover = IMG_RE.find(html)?.let { Text.decodeEntities(it.groupValues[1]) }

        // ---- anchors ---------------------------------------------------------
        val anchors = ArrayList<Anchor>()
        var anchorsTotal = 0
        for (m in ANCHOR_RE.findAll(html)) {
            anchorsTotal++
            val attrs = m.groupValues[1]
            val hrefRaw = HREF_DQ.find(attrs)?.groupValues?.get(1)
                ?: HREF_SQ.find(attrs)?.groupValues?.get(1)
                ?: continue
            val href = Text.decodeEntities(hrefRaw)
            val label = Text.normLabel(m.groupValues[2])
            val host = Text.parseUrl(href)?.host ?: ""
            val isGateway = GATEWAY_HOSTS.contains(host) && TOKEN_PARAM.containsMatchIn(href)
            val looksMedia = LOOKS_MEDIA.containsMatchIn(href)
            if (!isGateway && !looksMedia) continue
            anchors.add(Anchor(hrefRaw, href, label, isGateway))
        }

        if (anchors.isEmpty()) {
            throw ParseException("no_media_anchors", "no downloadable anchors in data")
        }

        val assets = ArrayList<Asset>()
        val indexByOrigin = HashMap<String, Int>()
        var entityDecodedHrefs = 0
        val ttls = ArrayList<Int>()

        for (a in anchors) {
            if (a.hrefRaw != a.href) entityDecodedHrefs++
            var originUrl = a.href
            var filename: String? = null
            var gatewayUrl: String? = null
            var via = "direct"
            var expiresAt: String? = null
            var ttlS: Int? = null

            if (a.isGateway) {
                val token = a.href.split(TOKEN_PARAM)[1].substringBefore('&')
                val payload = try {
                    Jwt.decodePayload(token)
                } catch (e: Exception) {
                    // A single unreadable token must not kill the whole result.
                    warnings.add(
                        Warning(
                            "JWT_DECODE_FAILED",
                            "${e.message ?: "decode failed"} (label=\"${a.label}\")",
                            a.label,
                        ),
                    )
                    continue
                }
                val claimedUrl = payload?.str("url")
                if (claimedUrl.isNullOrEmpty()) {
                    warnings.add(Warning("JWT_NO_URL_CLAIM", "label=\"${a.label}\"", a.label))
                    continue
                }
                originUrl = claimedUrl
                filename = payload.str("filename")
                expiresAt = Text.expToIso(payload.dbl("exp"))
                val exp = payload.dbl("exp")
                val iat = payload.dbl("iat")
                if (exp != null && iat != null) ttlS = (exp - iat).toInt()
                via = "gateway"
                gatewayUrl = a.href
                if (ttlS != null) ttls.add(ttlS!!)
            }

            val key = originUrl.trim()
            val prevIdx = indexByOrigin[key]
            if (prevIdx != null) {
                // Same bytes reachable twice: douyin exposes both the signed
                // gateway and the raw CDN href for one rendition (4 anchors, 3
                // distinct payloads). Emitting both would double the download
                // and make the asset count disagree between implementations.
                val prev = assets[prevIdx]
                if (a.label.isNotEmpty() && !prev.labels.contains(a.label)) {
                    assets[prevIdx] = prev.copy(labels = prev.labels + a.label)
                }
                warnings.add(
                    Warning(
                        "ASSET_DEDUPED",
                        "\"${a.label}\" resolves to the same origin as \"${prev.label}\"; merged",
                        a.label,
                    ),
                )
                continue
            }

            val ext = Contract.extFromFilename(filename)
                ?: Contract.extFromUrl(originUrl)
                ?: Contract.extFromUrl(a.href)
            if (ext == null) {
                warnings.add(Warning("EXT_UNKNOWN", "label=\"${a.label}\"", a.label))
            }

            val isVideo = ext != null && ext in Contract.VIDEO_EXTS
            val q = if (isVideo) Contract.qualityFromUrl(originUrl) else null
            val qualitySource = when {
                !isVideo -> "not_applicable"
                q == null -> "unknown"
                else -> "derived-url"
            }

            val asset = Asset(
                quality = q,
                qualitySource = qualitySource,
                label = a.label.ifEmpty { "asset_${assets.size + 1}" },
                labels = if (a.label.isNotEmpty()) listOf(a.label) else emptyList(),
                ext = ext ?: "unknown",
                bytes = null,
                url = if (via == "gateway") gatewayUrl!! else originUrl,
                sourceUrl = originUrl,
                gatewayUrl = gatewayUrl,
                via = via,
                filename = filename,
                suggestedFilename = Text.sanitizeFilename(
                    filename,
                    fallback = "${id ?: "media"}_${assets.size + 1}",
                ),
                headers = mapOf("User-Agent" to Contract.USER_AGENT),
                isHdHint = Contract.isHdHint(a.label),
                labelQualityHint = Contract.labelQualityHint(a.label),
                expiresAt = expiresAt,
                ttlS = ttlS,
                measures = null,
                verified = null,
            )
            indexByOrigin[key] = assets.size
            assets.add(asset)
        }

        if (assets.isEmpty()) {
            throw ParseException("all_anchors_unusable", "anchors present but none yielded a usable asset")
        }

        val stats = jobj(
            "anchors_total" to J.Num(anchorsTotal.toDouble()),
            "anchors_media" to J.Num(anchors.size.toDouble()),
            "assets_distinct" to J.Num(assets.size.toDouble()),
            "deduped" to J.Num((anchors.size - assets.size).toDouble()),
            "entity_decoded_hrefs" to J.Num(entityDecodedHrefs.toDouble()),
            "gateway_assets" to J.Num(assets.count { it.via == "gateway" }.toDouble()),
            "direct_assets" to J.Num(assets.count { it.via == "direct" }.toDouble()),
        )

        return Parsed(
            title = title,
            // Neither P1 provider exposes an author node (CONTRACT.md §2.1).
            author = null,
            durationS = durationS,
            cover = cover,
            assets = assets,
            warnings = warnings,
            ttlS = ttls.minOrNull(),
            stats = stats,
        )
    }

    private class Anchor(val hrefRaw: String, val href: String, val label: String, val isGateway: Boolean)
}

/** JWT payload (HS256) read-only decode — CONTRACT.md §4.3. Signature is never verified. */
object Jwt {
    private val B64URL = Regex("^[A-Za-z0-9_-]+$")

    fun decodePayload(token: String?): J.Obj {
        val parts = (token ?: "").split('.')
        if (parts.size != 3) throw IllegalArgumentException("expected 3 JWT segments, got ${parts.size}")
        val payloadBytes = b64urlDecode(parts[1])
        val text = payloadBytes.toString(Charsets.UTF_8)
        val parsed = JsonParser.parse(text)
        return parsed as? J.Obj ?: throw IllegalArgumentException("JWT payload is not a JSON object")
    }

    private fun b64urlDecode(seg: String): ByteArray {
        if (!B64URL.matches(seg)) throw IllegalArgumentException("not base64url: ${seg.take(24)}")
        val pad = if (seg.length % 4 == 0) "" else "=".repeat(4 - (seg.length % 4))
        return java.util.Base64.getUrlDecoder().decode(seg + pad)
    }

    /** True when the token's own claims say it is already dead. */
    fun isExpired(payload: J.Obj?, nowMs: Long): Boolean {
        val exp = payload?.dbl("exp") ?: return false
        return (exp * 1000.0) <= nowMs
    }
}
