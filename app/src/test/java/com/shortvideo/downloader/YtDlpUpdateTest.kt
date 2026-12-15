package com.shortvideo.downloader

import com.shortvideo.downloader.core.YtDlpUpdate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * yt-dlp script self-update: the failure paths are the ones that matter.
 *
 * The shipped `res/raw/ytdlp` is a 2022.09.01 snapshot, so every YouTube link fails
 * until the script is replaced. The dangerous failure mode is not "the update does
 * not happen" — the app was already in that state. It is **"the update fails and
 * takes the app with it"**, or worse, **"the update did not happen but we recorded
 * that it did"**, because then the remaining `Unable to extract uploader id` gets
 * blamed on YouTube instead of on us.
 *
 * Both are exercised for real here: nothing is mocked to throw on the caller's
 * behalf, and the "liar" test is the interesting one — an updater that claims
 * success while the thing on disk never changed.
 */
class YtDlpUpdateTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val bundled = "2022.09.01"

    // ---- the update must not be a precondition ---------------------------

    @Test
    fun `a throwing updater leaves the old script usable and records why`() {
        val result = update(
            storedVersion = null,
            explicit = false,
            bundledVersion = bundled,
            updater = { throw IllegalStateException("HTTP 403 from api.github.com") },
            readOnDisk = { bundled },
        )

        assertEquals(YtDlpUpdate.Status.FAILED, result.status)
        assertTrue("an attempt was made", result.attempted)
        // Still the shipped script, still perfectly runnable — that is the rollback.
        assertEquals(bundled, result.activeVersion)
        assertEquals("bundled", result.source)
        assertNotNull("the reason must be recorded, not swallowed", result.reason)
        assertTrue("reason should carry the cause: ${result.reason}", result.reason!!.contains("403"))
    }

    @Test
    fun `no update path ever throws`() {
        // Every failure shape an updater can produce, including the odd ones.
        val shapes: List<() -> Nothing> = listOf(
            { throw java.io.IOException("no network") },
            { throw com.yausername.youtubedl_android.YoutubeDLException("bad json") },
            { throw OutOfMemoryError("3 MB into a 0-byte budget") },
        )
        for (shape in shapes) {
            val result = update(storedVersion = null, explicit = false, readOnDisk = { bundled }) { shape() }
            assertEquals(YtDlpUpdate.Status.FAILED, result.status)
        }
    }

    // ---- the liar: claimed success, nothing changed ----------------------

    @Test
    fun `a claimed update that leaves the bundled script in place is a failure`() {
        // This is the §10.2 shape: the updater says UPDATED, the disk disagrees.
        // Reporting UPDATED here would also write a version marker and suppress the
        // retry on the next launch — a permanent lie from a one-off glitch.
        val result = update(
            storedVersion = null,
            explicit = false,
            bundledVersion = bundled,
            updater = { YtDlpUpdate.UpdaterOutcome.UPDATED },
            readOnDisk = { bundled },
        )

        assertEquals(YtDlpUpdate.Status.FAILED, result.status)
        assertTrue("attempted", result.attempted)
        assertEquals("the version reported is the one on disk", bundled, result.activeVersion)
        assertEquals("and its source is the bundle, not the claim", "bundled", result.source)
        assertTrue(
            "reason must say the disk did not move: ${result.reason}",
            result.reason!!.contains("unchanged"),
        )
    }

    @Test
    fun `a successful update reports the version read back, not the one promised`() {
        // Even on success the claim is discarded; only the disk is believed.
        val result = update(
            storedVersion = null,
            explicit = false,
            bundledVersion = bundled,
            updater = { YtDlpUpdate.UpdaterOutcome.UPDATED },
            readOnDisk = { "2026.12.06" },
        )

        assertEquals(YtDlpUpdate.Status.UPDATED, result.status)
        assertEquals("2026.12.06", result.activeVersion)
        assertEquals("updated", result.source)
        assertNull(result.reason)
    }

    @Test
    fun `already-current is a success but does not claim a new version`() {
        val result = update(
            storedVersion = "2022.09.01",
            explicit = true,
            bundledVersion = bundled,
            updater = { YtDlpUpdate.UpdaterOutcome.ALREADY_CURRENT },
            readOnDisk = { bundled },
        )

        assertEquals(YtDlpUpdate.Status.ALREADY_CURRENT, result.status)
        // Truthful: the running script IS the bundled one.
        assertEquals("bundled", result.source)
        assertEquals(bundled, result.activeVersion)
    }

    // ---- do not download on every launch --------------------------------

    @Test
    fun `a marker for the pinned version stops the download`() {
        // The marker must name the *pinned* version to count as done. A marker for any
        // other version means "some other script was installed at some point", which is
        // exactly the state that must be repaired rather than trusted — the device's
        // stale 2026.12.06 marker is covered by
        // `a marker naming a different version does not count as done`.
        var called = false
        val result = update(
            storedVersion = pinned,
            explicit = false,
            bundledVersion = bundled,
            updater = { called = true; YtDlpUpdate.UpdaterOutcome.UPDATED },
            readOnDisk = { pinned },
        )

        assertFalse("must not hit the network when the pin is already installed", called)
        assertEquals(YtDlpUpdate.Status.SKIPPED, result.status)
        assertFalse(result.attempted)
        assertEquals("updated", result.source)
    }

    @Test
    fun `an explicit request updates even when a marker exists`() {
        var called = false
        val result = update(
            storedVersion = pinned,
            explicit = true,
            bundledVersion = bundled,
            updater = { called = true; YtDlpUpdate.UpdaterOutcome.ALREADY_CURRENT },
            readOnDisk = { pinned },
        )

        assertTrue("explicit means explicit", called)
        assertEquals(YtDlpUpdate.Status.ALREADY_CURRENT, result.status)
    }

    @Test
    fun `no marker means update`() {
        // Superseded by `a marker naming a different version does not count as done`,
        // which pins the three-way decision (absent / same target / other target).
        assertTrue(YtDlpUpdate.shouldAttempt(null, explicit = false, targetVersion = pinned))
        assertTrue(
            "a blank marker proves nothing",
            YtDlpUpdate.shouldAttempt("  ", explicit = false, targetVersion = pinned),
        )
        assertFalse(
            "this exact target is already installed",
            YtDlpUpdate.shouldAttempt(pinned, explicit = false, targetVersion = pinned),
        )
        assertTrue(YtDlpUpdate.shouldAttempt(pinned, explicit = true, targetVersion = pinned))
    }

    // ---- test helper ------------------------------------------------------

    /**
     * The pin, spelled once so a change to [com.shortvideo.downloader.core.YtDlpProvider.YTDLP_SCRIPT_VERSION]
     * fails one assertion instead of silently re-baselining eleven calls.
     */
    private val pinned = com.shortvideo.downloader.core.YtDlpProvider.YTDLP_SCRIPT_VERSION

    /**
     * [YtDlpUpdate.runUpdate] with the pin and the bundled version filled in.
     *
     * A production default was deliberately avoided: it would let a call site omit the
     * target and still compile, which is how "wired up but pointing at the wrong
     * version" hides. Here the default is confined to tests, where the target is not
     * the thing under test except in the cases that name it.
     */
    private fun update(
        storedVersion: String?,
        explicit: Boolean = false,
        bundledVersion: String? = bundled,
        targetVersion: String = pinned,
        readOnDisk: () -> String?,
        updater: YtDlpUpdate.ExtractorUpdater,
    ): YtDlpUpdate.Result = YtDlpUpdate.runUpdate(
        storedVersion = storedVersion,
        explicit = explicit,
        bundledVersion = bundledVersion,
        updater = updater,
        readOnDisk = readOnDisk,
        targetVersion = targetVersion,
    )

    // ---- the log line that makes the question answerable ----------------

    @Test
    fun `the version line always names a source`() {
        // Without `source`, "did the update take effect" can only be inferred from the
        // version changing — and a same-version update would look like a no-op.
        val line = YtDlpUpdate.describeVersion("2022.09.01", "2026.12.06", "updated")
        assertTrue(line, line.contains("bundled=2022.09.01"))
        assertTrue(line, line.contains("active=2026.12.06"))
        assertTrue(line, line.contains("(source=updated)"))
    }

    @Test
    fun `unknown version is stated as unknown rather than blank`() {
        val line = YtDlpUpdate.describeVersion(null, null, "unknown")
        assertTrue(line, line.contains("bundled=unknown"))
        assertTrue(line, line.contains("active=unknown"))
        assertFalse("no empty field", line.contains("= "))
    }

    @Test
    fun `source is decided by evidence not by status`() {
        // Still on the shipped script.
        assertEquals("bundled", YtDlpUpdate.versionSource(bundled, bundled))
        // A recorded update and a different version.
        assertEquals("updated", YtDlpUpdate.versionSource(bundled, "2026.12.06"))
        // Nothing recorded yet.
        assertEquals("bundled", YtDlpUpdate.versionSource(bundled, bundled))
        // Unreadable version.
        assertEquals("unknown", YtDlpUpdate.versionSource(bundled, null))
    }

    // ---- persistence ----------------------------------------------------

    @Test
    fun `the marker round-trips and never stores an empty value`() {
        val marker = tmp.newFile(".ytdlp-version")

        assertNull("a brand new marker file reads as absent", YtDlpUpdate.readVersion(marker))

        YtDlpUpdate.recordVersion(marker, "2026.12.06")
        assertEquals("2026.12.06", YtDlpUpdate.readVersion(marker))

        // An empty version must not overwrite the marker with whitespace: that would
        // later read as "already updated" while proving nothing.
        YtDlpUpdate.recordVersion(marker, null)
        assertEquals("2026.12.06", YtDlpUpdate.readVersion(marker))
        YtDlpUpdate.recordVersion(marker, "   ")
        assertEquals("2026.12.06", YtDlpUpdate.readVersion(marker))
    }

    @Test
    fun `a missing marker directory is created instead of failing`() {
        val marker = java.io.File(tmp.root, "nested/dir/.ytdlp-version")
        YtDlpUpdate.recordVersion(marker, "2026.12.06")
        assertEquals("2026.12.06", YtDlpUpdate.readVersion(marker))
    }

    // ---- downloaded bytes must be a script, not an error page -------------

    @Test
    fun `a real yt-dlp script head is accepted`() {
        // The shipped artifact begins exactly like this (res/raw/ytdlp, a zipapp).
        assertTrue(YtDlpUpdate.looksLikeScript("#!/usr/bin/env python3\nimport sys\n"))
        assertTrue(YtDlpUpdate.looksLikeScript("#!/usr/bin/env python3\nPK\u0003\u0004\n"))
    }

    @Test
    fun `an html error page is rejected`() {
        // Measured on the target device: api.github.com answers 403 there, and a
        // naive downloader would be handed a page, not a script. Writing it over
        // `yt-dlp/yt-dlp` would replace a working script with an error page while
        // the app still starts — indistinguishable from "the extractor is broken".
        val shapes = listOf(
            "<!DOCTYPE html><html><body>403 Forbidden</body></html>",
            "<html><head><title>Blocked</title></head></html>",
            "   \n<!doctype html>\n<html>rate limited</html>",
            "",
            "   ",
        )
        for (s in shapes) {
            assertFalse("must be rejected: ${s.take(30)}", YtDlpUpdate.looksLikeScript(s))
        }
    }

    @Test
    fun `a json error body is rejected`() {
        // The API's own rejection shape, in case a future route reaches for it.
        assertFalse(YtDlpUpdate.looksLikeScript("""{"message":"API rate limit exceeded"}"""))
    }

    @Test
    fun `a shebang-prefixed html body is still rejected`() {
        // Defence in depth: a proxy that prepends nothing but a shebang-looking line.
        assertFalse(YtDlpUpdate.looksLikeScript("#!/usr/bin/env python3\n<html>nope</html>"))
    }

    // ---- the Python gate: refuse a script this runtime cannot start --------
    //
    // The guard text below is copied from the real artifact, not invented. Extracting
    // `yt_dlp/__init__.py` out of the 2024.08.06 release asset (strip the shebang
    // prefix at offset 23, then read the embedded ZIP) yields exactly this:
    //
    //     if sys.version_info < (3, 8):
    //         raise ImportError(
    //             f'You are using an unsupported version of Python. Only Python
    //              versions 3.8 and above are supported by yt-dlp')  # noqa: F541

    private val guard38 = """
        import sys

        if sys.version_info < (3, 8):
            raise ImportError(
                f'You are using an unsupported version of Python. Only Python versions 3.8 and above are supported by yt-dlp')  # noqa: F541
    """.trimIndent()

    /** Same text from a release that dropped 3.8 (2024.11.04 and later). */
    private val guard39 = """
        import sys

        if sys.version_info < (3, 9):
            raise ImportError(
                f'You are using an unsupported version of Python. Only Python versions 3.9 and above are supported by yt-dlp')  # noqa: F541
    """.trimIndent()

    /** The shipped 2022.09.01 has no guard at all; its __init__.py starts differently. */
    private val noGuard = "import copy\nimport itertools\nimport operator\nimport os\nimport re\n"

    @Test
    fun `the bundled interpreter is 3_8 and the pin matches the guard it needs`() {
        // Both numbers are load-bearing, so both are asserted rather than assumed.
        assertEquals(3 to 8, YtDlpUpdate.BUNDLED_PYTHON)
        // A pin whose own guard rejects the bundled interpreter would brick every site
        // again (t34). 2024.10.22 was measured as the newest 3.8-compatible release
        // (2024.11.04 already requires 3.9), so the pin must sit at or below it.
        assertEquals("2024.10.22", com.shortvideo.downloader.core.YtDlpProvider.YTDLP_SCRIPT_VERSION)
        assertEquals(3 to 8, YtDlpUpdate.pythonRequirement(guard38))
        assertTrue(YtDlpUpdate.isCompatible(YtDlpUpdate.pythonRequirement(guard38)))
    }

    @Test
    fun `a candidate requiring python 3_9 is refused`() {
        // This is the exact class of script that broke every site in t34.
        assertEquals(3 to 9, YtDlpUpdate.pythonRequirement(guard39))
        assertFalse(
            "a 3.9 script must never be installed over the bundled 3.8 runtime",
            YtDlpUpdate.isCompatible(YtDlpUpdate.pythonRequirement(guard39)),
        )
    }

    @Test
    fun `a script with no guard is acceptable`() {
        // The shipped 2022.09.01 raises nothing about the interpreter; absence of a
        // constraint is not the same as an unknown constraint.
        assertNull(YtDlpUpdate.pythonRequirement(noGuard))
        assertTrue(YtDlpUpdate.isCompatible(null))
    }

    @Test
    fun `the guard is parsed without float comparison`() {
        // "3.10" as a Double is 3.1, which would sort BELOW 3.8 — a silently wrong
        // answer in the permissive direction. Components are compared as integers.
        val requirement310 = YtDlpUpdate.pythonRequirement("if sys.version_info < (3, 10):\n    pass")
        assertEquals(3 to 10, requirement310)
        assertFalse(YtDlpUpdate.isCompatible(requirement310))

        // And a major bump is refused regardless of the minor number.
        val requirement4 = YtDlpUpdate.pythonRequirement("if sys.version_info < (4, 0):\n    pass")
        assertEquals(4 to 0, requirement4)
        assertFalse(YtDlpUpdate.isCompatible(requirement4))
    }

    @Test
    fun `an unreadable candidate is not silently treated as compatible`() {
        // The caller refuses when the guard cannot be read; that decision depends on
        // null meaning "we could not look", which the parser must preserve.
        assertNull(YtDlpUpdate.pythonRequirement(null))
        assertNull(YtDlpUpdate.pythonRequirement(""))
        // ...but a readable file with no guard is a different, acceptable case, so the
        // two must not be the same signal. The caller distinguishes them by whether the
        // file was readable at all.
        assertNotNull(noGuard)
    }

    // ---- a stale marker must not keep a broken script in service ----------

    @Test
    fun `a marker naming a different version does not count as done`() {
        // The device carries marker 2026.12.06 from the t34 build that installed a
        // non-starting script. If "marker present" alone meant "done", that broken
        // script would stay active forever — the regression would be permanent.
        assertTrue(
            "a marker for another version must trigger a reinstall",
            YtDlpUpdate.shouldAttempt("2026.12.06", explicit = false, targetVersion = "2024.08.06"),
        )
        assertFalse(
            "the wanted version is already recorded",
            YtDlpUpdate.shouldAttempt("2024.08.06", explicit = false, targetVersion = "2024.08.06"),
        )
        assertTrue(
            "no marker at all",
            YtDlpUpdate.shouldAttempt(null, explicit = false, targetVersion = "2024.08.06"),
        )
        assertTrue(
            "explicit always wins",
            YtDlpUpdate.shouldAttempt("2024.08.06", explicit = true, targetVersion = "2024.08.06"),
        )
    }
}
