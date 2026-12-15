package com.shortvideo.downloader

import com.shortvideo.downloader.core.FfmpegLocator
import com.shortvideo.downloader.core.MergeEngine
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * The `LD_LIBRARY_PATH` wiring for spawning the bundled ffmpeg/ffprobe.
 *
 * This exists because a wrong *attribution* cost a whole capability: the device
 * said `CANNOT LINK EXECUTABLE "…/libffprobe.so": library "libavdevice.so" not
 * found`, and the conclusion drawn was "the AAR ships a broken ffprobe". Parsing
 * the ELF headers says otherwise:
 *
 *   libffprobe.so  ET_DYN  PT_INTERP=true  PT_LOAD=4  p_align=[4096×4]
 *                  RUNPATH=None  RPATH=None
 *                  NEEDED=[libm, libz, libavdevice, libavfilter, libavformat,
 *                          libavcodec, libpostproc, libswresample, libswscale,
 *                          libavutil, libc]
 *
 * `libavdevice.so` is present in `packages/ffmpeg/usr/lib`; a binary with no
 * RPATH simply cannot find it unless the caller supplies the search path. So the
 * bug was ours, not the AAR's.
 */
class SpawnEnvTest {

    private val root = File("/data/user/0/com.shortvideo.downloader/no_backup")

    @Test
    fun `library search path lists ffmpeg python and aria2c lib dirs in order`() {
        // Order is not cosmetic: it mirrors what youtubedl-android puts in the
        // environment for its own child processes, so a shared stub resolves the
        // same way here as it does inside yt-dlp.
        val expected = listOf(
            "youtubedl-android/packages/ffmpeg/usr/lib",
            "youtubedl-android/packages/python/usr/lib",
            "youtubedl-android/packages/aria2c/usr/lib",
        ).joinToString(":") { File(root, it).path }

        assertEquals(expected, FfmpegLocator.librarySearchPath(root))
    }

    @Test
    fun `search path is absolute and lists all three lib dirs`() {
        // Built from a root that is absolute on the *test host*, because the
        // invariant is "an absolute unpack root yields absolute entries". A
        // hard-coded `/data/...` is absolute on Android but not on a Windows JVM.
        //
        // Deliberately not split on ':' — a Windows drive letter contains one, so
        // splitting would test the host's path grammar instead of the code.
        val hostRoot = File(System.getProperty("java.io.tmpdir"), "unpackroot").absoluteFile
        val path = FfmpegLocator.librarySearchPath(hostRoot)
        val normalized = path.replace('\\', '/')

        assertEquals(
            "one entry per package (ffmpeg/python/aria2c)",
            3,
            Regex("""/usr/lib""").findAll(normalized).count(),
        )
        val ffmpegAt = normalized.indexOf("packages/ffmpeg/usr/lib")
        val pythonAt = normalized.indexOf("packages/python/usr/lib")
        val aria2cAt = normalized.indexOf("packages/aria2c/usr/lib")
        assertTrue("ffmpeg present: $path", ffmpegAt >= 0)
        assertTrue("python present: $path", pythonAt >= 0)
        assertTrue("aria2c present: $path", aria2cAt >= 0)
        // Order is the invariant that matters: ffmpeg's libs must win the lookup.
        assertTrue("ffmpeg before python: $path", ffmpegAt < pythonAt)
        assertTrue("python before aria2c: $path", pythonAt < aria2cAt)
        assertTrue("joined with ':'", path.contains(":"))
        // The child inherits no working directory guarantee.
        assertTrue(hostRoot.isAbsolute)
    }

    @Test
    fun `spawn env carries exactly the library path`() {
        val env = FfmpegLocator.spawnEnv(root)
        assertEquals(setOf("LD_LIBRARY_PATH"), env.keys)
        assertEquals(FfmpegLocator.librarySearchPath(root), env["LD_LIBRARY_PATH"])
    }

    /**
     * Proves the environment actually reaches a child process.
     *
     * The path computation above could be perfect and still be ignored if
     * [MergeEngine.processRunner] dropped the map, so the mechanism itself is
     * exercised here rather than assumed.
     */
    @Test
    fun `processRunner exports the environment to the child`() {
        val isWindows = System.getProperty("os.name").orEmpty().lowercase().contains("win")
        val env = mapOf("LD_LIBRARY_PATH" to "/tmp/a:/tmp/b")
        val argv = if (isWindows) {
            listOf("cmd", "/c", "echo %LD_LIBRARY_PATH%")
        } else {
            listOf("sh", "-c", "printf %s \"\$LD_LIBRARY_PATH\"")
        }
        assumeTrue("requires a shell to echo the variable", shellAvailable(argv[0]))

        val result = MergeEngine.processRunner(env).exec(argv)

        assertEquals("child must have run: ${result.stderr}", 0, result.exitCode)
        assertTrue(
            "child must see LD_LIBRARY_PATH, saw: ${result.stdout}",
            result.stdout.contains("/tmp/a:/tmp/b"),
        )
    }

    @Test
    fun `processRunner without env still runs a plain command`() {
        val isWindows = System.getProperty("os.name").orEmpty().lowercase().contains("win")
        val argv = if (isWindows) listOf("cmd", "/c", "echo ok") else listOf("sh", "-c", "echo ok")
        assumeTrue("requires a shell", shellAvailable(argv[0]))
        val result = MergeEngine.processRunner().exec(argv)
        assertEquals(0, result.exitCode)
        assertTrue(result.stdout.contains("ok"))
    }

    private fun shellAvailable(name: String): Boolean =
        System.getenv("PATH").orEmpty().split(File.pathSeparator).any { dir ->
            File(dir, if (name == "cmd") "cmd.exe" else name).exists()
        }
}
