package com.shortvideo.downloader

import com.shortvideo.downloader.core.Asset
import com.shortvideo.downloader.core.Preview
import com.shortvideo.downloader.core.Selection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The selection rules behind the rendition list.
 *
 * These matter because the screen has no UI test: without them the only evidence
 * that a gallery offers both photos would be "I looked at it once".
 */
class SelectionTest {

    private fun asset(
        label: String,
        ext: String = "mp4",
        quality: Int? = null,
        group: Int = 0,
        role: String = "main",
    ) = Asset(
        quality = quality,
        qualitySource = if (quality == null) "not_applicable" else "measured",
        label = label,
        labels = listOf(label),
        ext = ext,
        bytes = null,
        url = "https://cdn.example/$label",
        sourceUrl = "https://cdn.example/$label",
        gatewayUrl = null,
        via = "cdn",
        filename = null,
        suggestedFilename = label,
        headers = emptyMap(),
        isHdHint = false,
        labelQualityHint = null,
        expiresAt = null,
        ttlS = null,
        measures = null,
        verified = null,
        group = group,
        role = role,
    )

    // ---- the bug the user reported -------------------------------------------

    @Test
    fun `a two-photo gallery offers both photos`() {
        // Real X gallery: two independent images, and the result's cover is the
        // first of them. Offering one image is the reported bug.
        val gallery = listOf(
            asset("photo 1", ext = "jpg", group = 0),
            asset("photo 2", ext = "jpg", group = 1),
        )
        assertEquals(2, Selection.downloadable(gallery).size)
        assertEquals(listOf("photo 1", "photo 2"), Selection.defaults(gallery).map { it.label })
        assertEquals(2, Selection.groupCount(gallery))
    }

    @Test
    fun `a cover is never offered for download`() {
        // X video post: five renditions plus the poster frame.
        val post = listOf(
            asset("2160p", quality = 2160),
            asset("1080p", quality = 1080),
            asset("poster", ext = "jpg", role = "cover"),
        )
        assertEquals(listOf("2160p", "1080p"), Selection.downloadable(post).map { it.label })
        assertEquals(listOf("2160p"), Selection.defaults(post).map { it.label })
    }

    // ---- defaults -------------------------------------------------------------

    @Test
    fun `one default per resource, best quality inside a resource`() {
        // Douyin: two renditions of the clip plus a separate music track.
        val post = listOf(
            asset("720", quality = 720, group = 0),
            asset("576", quality = 576, group = 0),
            asset("music", ext = "mp3", group = 1),
        )
        assertEquals(listOf("720", "music"), Selection.defaults(post).map { it.label })
    }

    @Test
    fun `unknown quality never beats a measured one`() {
        val group = listOf(
            asset("unmeasured", quality = null),
            asset("measured-low", quality = 144),
        )
        assertEquals("measured-low", Selection.bestOf(group)?.label)
    }

    @Test
    fun `a resource with only unmeasured renditions still gets a default`() {
        // Better to offer something the user can judge by eye than nothing.
        val group = listOf(asset("unmeasured", quality = null))
        assertEquals(listOf("unmeasured"), Selection.defaults(group).map { it.label })
    }

    // ---- ordering -------------------------------------------------------------

    @Test
    fun `display order is resource first, then best rendition first`() {
        val post = listOf(
            asset("576", quality = 576, group = 0),
            asset("1080", quality = 1080, group = 0),
            asset("photo", ext = "jpg", group = 1),
            asset("poster", ext = "jpg", role = "cover", group = 0),
        )
        assertEquals(
            listOf("1080", "576", "photo"),
            Selection.ordered(post).map { it.label },
        )
    }

    // ---- wording --------------------------------------------------------------

    @Test
    fun `a single-resource post is not labelled with a number`() {
        val post = listOf(asset("1080p", quality = 1080), asset("720p", quality = 720))
        assertNull(Selection.resourceLabel(post[0], post))
        assertEquals(1, Selection.groupCount(post))
    }

    @Test
    fun `a multi-resource post numbers its resources in display order`() {
        val post = listOf(
            asset("photo 1", ext = "jpg", group = 0),
            asset("photo 2", ext = "jpg", group = 1),
            asset("photo 3", ext = "jpg", group = 2),
        )
        assertEquals("资源 1/3", Selection.resourceLabel(post[0], post))
        assertEquals("资源 3/3", Selection.resourceLabel(post[2], post))
    }

    @Test
    fun `an empty asset list is not an error`() {
        assertTrue(Selection.downloadable(emptyList()).isEmpty())
        assertTrue(Selection.defaults(emptyList()).isEmpty())
        assertEquals(0, Selection.groupCount(emptyList()))
    }

    // ---- preview URL ----------------------------------------------------------

    private fun assetWithUrls(
        label: String,
        url: String,
        sourceUrl: String,
        ext: String = "jpg",
        role: String = "main",
        group: Int = 0,
    ) = asset(label, ext = ext, group = group, role = role).copy(url = url, sourceUrl = sourceUrl)

    @Test
    fun `a gallery previews through the asset url, not the origin cover`() {
        // Measured: pbs.twimg.com fails the TLS handshake on this network while
        // the signed gateway answers 200. The preview must use what the download
        // stage would use, otherwise the result is "解析成功但看不到图".
        val origin = "https://pbs.twimg.com/media/AAA.jpg"
        val gateway = "https://dl.snapcdn.app/get?token=x"
        val gallery = listOf(assetWithUrls("photo 1", gateway, origin))
        assertEquals(gateway, Preview.url(gallery, origin))
    }

    @Test
    fun `a video post previews through its cover slot`() {
        val origin = "https://pbs.twimg.com/amplify_video_thumb/1/img/x.jpg"
        val gateway = "https://dl.snapcdn.app/get?token=y"
        val post = listOf(
            assetWithUrls("1080p", "https://video.twimg.com/a.mp4", "https://video.twimg.com/a.mp4", ext = "mp4"),
            assetWithUrls("poster", gateway, origin, role = "cover"),
        )
        assertEquals(gateway, Preview.url(post, origin))
    }

    @Test
    fun `an unrelated cover falls back to itself`() {
        // Nothing in the list matches, so the origin URL is the only candidate —
        // a failure is silent, and hiding the image is better than a wrong one.
        val origin = "https://example.test/poster.jpg"
        val post = listOf(assetWithUrls("clip", "https://cdn.test/a.mp4", "https://cdn.test/a.mp4", ext = "mp4"))
        assertEquals(origin, Preview.url(post, origin))
    }

    @Test
    fun `no cover means no preview`() {
        assertNull(Preview.url(emptyList(), null))
        assertNull(Preview.url(emptyList(), ""))
    }
}
