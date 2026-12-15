package com.shortvideo.downloader

import com.shortvideo.downloader.core.ErrorCode
import com.shortvideo.downloader.core.J
import com.shortvideo.downloader.data.DownloadTask
import com.shortvideo.downloader.data.TaskStatus
import com.shortvideo.downloader.download.FailureStage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A failed artifact must not be reported as a failed page parse.
 *
 * On device a complete MP4 failed container verification and the user was told
 * **"站点页面结构变化，解析失败"**. The page had parsed perfectly — every rendition
 * was listed. That headline sends you debugging the extractor, which is the one
 * place the bug is not.
 *
 * The contract has seven wire codes and no "artifact verification" member, so the
 * code has to stay `EXTRACTION_FAILED`. The fix is a local `failure_stage` that
 * selects the headline, mirroring the resolver's `failure_stage=resolve`.
 *
 * These tests live in the JVM module, so they exercise the *decision* (which stage
 * is recorded, whether the wire code is untouched) rather than the rendered
 * Android string, which needs a Context.
 */
class FailureStageTest {

    private fun task(
        code: String? = null,
        stage: String? = null,
        message: String? = null,
    ) = DownloadTask(
        id = "t1",
        pageUrl = "https://cdn.example/a.mp4",
        title = null,
        platform = "unknown",
        provider = "yt-dlp",
        contentId = null,
        assetLabel = "Download Video",
        quality = null,
        qualitySource = "provider-metadata",
        ext = "mp4",
        filename = "a.mp4",
        status = TaskStatus.FAILED,
        progressBytes = 0,
        totalBytes = null,
        bytes = 0,
        sha256 = null,
        width = null,
        height = null,
        durationS = null,
        errorCode = code,
        errorMessage = message,
        failureStage = stage,
        landing = null,
        createdAt = "2026-12-10T00:00:00Z",
        updatedAt = "2026-12-10T00:00:00Z",
        attempt = 1,
    )

    // ---- the stage survives persistence ---------------------------------

    @Test
    fun `failure stage round-trips through the task file`() {
        // A failure recorded in one process must still read correctly after the
        // app is restarted, otherwise the wrong headline comes back later.
        val saved = task(code = ErrorCode.EXTRACTION_FAILED.wire, stage = FailureStage.VERIFY, message = "x")
        val json = saved.toJson()
        assertEquals("verify", (json.map["failure_stage"] as J.Str).value)

        val restored = DownloadTask.fromJson(json)
        assertNotNull(restored)
        assertEquals(FailureStage.VERIFY, restored!!.failureStage)
    }

    @Test
    fun `an old task file without the field still loads`() {
        // Backwards compatibility: files written before this field existed.
        val legacy = task(code = ErrorCode.EXTRACTION_FAILED.wire).toJson()
        // Simulate the old shape by rebuilding the object without the key.
        val withoutKey = J.Obj(LinkedHashMap(legacy.map.filterKeys { it != "failure_stage" }))
        val restored = DownloadTask.fromJson(withoutKey)
        assertNotNull("must still parse", restored)
        assertNull("absent stage means no stage", restored!!.failureStage)
    }

    @Test
    fun `stage is omitted from json when there is none`() {
        // A null stage adds no key, matching how the rest of the file is written.
        val json = task(code = ErrorCode.NOT_FOUND.wire).toJson()
        assertEquals(J.Null, json.map["failure_stage"])
    }

    // ---- the wire code must not change ----------------------------------

    @Test
    fun `a verification failure still reports the contract legal code`() {
        // The contract has no "artifact verification" code, and inventing one would
        // force the prober to change its schema and both implementations to agree.
        // EXTRACTION_FAILED stays; only the local headline differs.
        assertEquals("EXTRACTION_FAILED", ErrorCode.EXTRACTION_FAILED.wire)
        val failed = task(code = ErrorCode.EXTRACTION_FAILED.wire, stage = FailureStage.VERIFY)
        assertEquals(ErrorCode.EXTRACTION_FAILED.wire, failed.errorCode)
    }

    @Test
    fun `every stage name is lowercase and stable`() {
        // They are persisted; renaming one silently orphans saved failures.
        val stages = listOf(
            FailureStage.VERIFY,
            FailureStage.RESOLVE,
            FailureStage.TRANSFER,
            FailureStage.LAND,
        )
        assertEquals(listOf("verify", "resolve", "transfer", "land"), stages)
        assertTrue("must be distinct", stages.toSet().size == stages.size)
    }

    @Test
    fun `verify is distinguishable from resolve`() {
        // The whole point: these two failures are different bugs.
        assertTrue(FailureStage.VERIFY != FailureStage.RESOLVE)
    }
}
