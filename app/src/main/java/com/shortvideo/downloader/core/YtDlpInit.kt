package com.shortvideo.downloader.core

/**
 * Testable core of yt-dlp init handling.
 *
 * These two functions are extracted from [YtDlpProvider] because they encode
 * decisions that were both *wrong* in earlier revisions and are invisible in a
 * green build:
 *
 *  - [shouldReuse] — the cache policy. Caching every failure poisons the process
 *    for good, so a transient cause (slow write, full disk, killed mid-unzip) made
 *    every later resolve fail with no way back. Only deterministic failures may be
 *    cached.
 *  - [causeChain] — the diagnosis. YouTubedl-android throws the same sentence
 *    ("failed to initialize") from all three init stages, so the message alone
 *    cannot say which stage broke; the cause chain can.
 *
 * They live here, as pure functions, so both can be asserted on the JVM without a
 * device — the alternative (testing through the real singletons) is not possible
 * off-device, and "not testable" is how the bugs above survived.
 */
internal object YtDlpInit {

    /** Upper bound on cause-chain length; guards against a self-referential cause. */
    private const val MAX_CAUSE_DEPTH = 8

    /**
     * True when a cached [YtDlpProvider.InitState] may satisfy a later call.
     *
     * Ok is reusable. A **retryable** failure is NOT: discarding it is the whole
     * point, because the next attempt may well succeed. A deterministic failure is
     * reusable — retrying cannot help, and re-unzipping 60 MB on every resolve
     * would be its own bug.
     */
    fun shouldReuse(cached: YtDlpProvider.InitState?): Boolean = when (cached) {
        null -> false
        is YtDlpProvider.InitState.Ok -> true
        is YtDlpProvider.InitState.Failed -> !cached.retryable
    }

    /**
     * Renders a throwable and its causes, outermost first.
     *
     * Needed because all three init stages raise the identical message; without the
     * chain, "failed to initialize" is the entire diagnostic.
     */
    fun causeChain(t: Throwable, maxDepth: Int = MAX_CAUSE_DEPTH): String {
        val parts = ArrayList<String>(4)
        var current: Throwable? = t
        var depth = 0
        while (current != null && depth < maxDepth) {
            val message = current.message?.takeIf { it.isNotBlank() } ?: "<no message>"
            parts.add("${current.javaClass.simpleName}: $message")
            // Guard against a cause cycle, which would otherwise spin forever.
            val next = current.cause
            if (next === current) break
            current = next
            depth++
        }
        if (current != null && depth >= maxDepth) parts.add("…")
        return parts.joinToString(" <- ")
    }

    /**
     * True when free space is enough to attempt the unpack.
     *
     * Unknown space (negative, e.g. a filesystem that will not report it) is
     * treated as sufficient: refusing to start on a measurement we could not take
     * would disable the feature on devices where it works.
     */
    fun hasEnoughSpace(freeBytes: Long, requiredBytes: Long = YtDlpProvider.MIN_FREE_BYTES): Boolean =
        freeBytes < 0 || freeBytes >= requiredBytes
}

/**
 * One-shot yt-dlp script update, as pure decisions.
 *
 * The shipped `youtubedl-android 0.14.0` bundles `yt-dlp 2022.09.01` (verified: the
 * `res/raw/ytdlp` zipapp's `yt_dlp/version.py`). A 2022 extractor against today's
 * YouTube answers `Unable to extract uploader id` — so **every** YouTube link fails
 * until the script is replaced. That is a structural problem, not a bug: any
 * bundled snapshot is already stale on the day it ships.
 *
 * Two rules govern everything here, and both are about not trading one failure for
 * a worse one:
 *
 *  1. **Updating is an optimisation, never a precondition.** Every path returns a
 *     value; nothing throws out of [runUpdate]. A failed update leaves the app fully
 *     usable on the script it already had.
 *  2. **The version is read back from disk, never taken from the updater's word.**
 *     `updaterReturned ?: bundled` — the obvious shape — would report success for an
 *     update that never happened, and the resulting symptom (still `Unable to
 *     extract uploader id`) would be blamed on YouTube instead of on us.
 */
object YtDlpUpdate {
    /** What the updater claims it did. */
    enum class UpdaterOutcome { UPDATED, ALREADY_CURRENT }

    /**
     * The library call, injected so the failure path can be exercised on the JVM.
     *
     * It returns only a claim; what actually landed on disk is read separately.
     * Implementing it to throw is the interesting case, and it must be supported
     * without any special casing.
     */
    fun interface ExtractorUpdater {
        fun update(): UpdaterOutcome
    }

    enum class Status {
        /** The script on disk changed. */
        UPDATED,

        /** Updater ran and reported the script was already current. */
        ALREADY_CURRENT,

        /** Deliberately not attempted (a version marker exists, or already tried). */
        SKIPPED,

        /** Anything that left the extractor as it was. Never fatal for the app. */
        FAILED,
    }

    /**
     * @param activeVersion the version **read back from disk** after the attempt;
     *   null when it could not be read at all.
     * @param source `bundled` when the script is still the shipped one, `updated`
     *   when disk evidence says otherwise, `unknown` when nothing could be read.
     */
    data class Result(
        val status: Status,
        val attempted: Boolean,
        val activeVersion: String?,
        val source: String,
        val reason: String?,
    )

    /**
     * The CPython that `youtubedl-android 0.14.0` unpacks: **3.8**.
     *
     * Proven on device, not remembered: the interpreter lives at
     * `no_backup/youtubedl-android/packages/python/usr/lib/python3.8/`, and the
     * traceback from a too-new script quotes that path.
     */
    val BUNDLED_PYTHON = 3 to 8

    /**
     * Update when nothing is recorded, when a different target is wanted, or when
     * asked explicitly.
     *
     * [targetVersion] is part of the test because a marker can be *stale in the useful
     * direction*: the device that received a broken 2026.12.06 script also has a marker
     * saying 2026.12.06. Treating "marker present" as "done" would leave that broken
     * script in place forever, which is precisely the state this task fixes.
     */
    fun shouldAttempt(storedVersion: String?, explicit: Boolean, targetVersion: String): Boolean {
        if (explicit) return true
        if (storedVersion.isNullOrBlank()) return true
        return storedVersion != targetVersion
    }

    /**
     * Reads the interpreter guard a candidate script enforces, e.g. `(3, 9)`.
     *
     * Returns null when the script carries **no** guard — the shipped 2022.09.01 has
     * none, which is metadata, not permission: [isCompatible] treats a missing guard as
     * acceptable because there is nothing to violate.
     *
     * The regex is written against the real text, extracted from the 2024.08.06
     * zipapp's `yt_dlp/__init__.py`:
     *
     * ```python
     * if sys.version_info < (3, 8):
     *     raise ImportError(
     *         f'You are using an unsupported version of Python. Only Python versions 3.8 and above are supported by yt-dlp')
     * ```
     */
    fun pythonRequirement(initPy: String?): Pair<Int, Int>? {
        if (initPy.isNullOrBlank()) return null
        val m = Regex("""sys\.version_info\s*<\s*\(\s*(\d+)\s*,\s*(\d+)""").find(initPy) ?: return null
        val major = m.groupValues[1].toIntOrNull() ?: return null
        val minor = m.groupValues[2].toIntOrNull() ?: return null
        return major to minor
    }

    /**
     * Whether a script with this requirement can start on the bundled interpreter.
     *
     * This is the permanent gate, and it exists because the pin alone is not a
     * guarantee. Measured on device (t34): a script was downloaded, installed,
     * reported `status=UPDATED`, and only then died with
     * `ImportError: … Only Python versions 3.11 and above are supported`. The failure
     * must be caught *before* it replaces a working script, so it is decided from the
     * candidate's own bytes.
     */
    fun isCompatible(requirement: Pair<Int, Int>?): Boolean {
        if (requirement == null) return true
        // Compared field by field rather than with `<=`: Pair is not Comparable in
        // Kotlin, and an accidental String comparison of "3.10" vs "3.8" would rank
        // 3.10 below 3.8 — the kind of "looks obvious" mistake this project has paid
        // for before.
        val (wantMajor, wantMinor) = requirement
        val (haveMajor, haveMinor) = BUNDLED_PYTHON
        return wantMajor < haveMajor || (wantMajor == haveMajor && wantMinor <= haveMinor)
    }

    /**
     * Where the running script came from — **from disk evidence, not from
     * [Result.status] and not from the stored marker.**
     *
     * The comparison is deliberately only against [bundledVersion]:
     *
     *  - disk still equals what shipped → `bundled`;
     *  - disk differs → `updated` (an update did land at some point);
     *  - unreadable → `unknown`, never a guess.
     *
     * The stored marker is *not* consulted. Within the same run that just updated,
     * no marker has been written yet, so treating "no marker" as "not updated" would
     * print `source=bundled` for a script that is demonstrably not the bundled one.
     * A status-derived answer would be worse still: an updater that claims success
     * while the disk is untouched would be reported as `updated` — the exact lie this
     * module exists to prevent.
     */
    fun versionSource(bundledVersion: String?, activeVersion: String?): String = when {
        activeVersion.isNullOrBlank() -> "unknown"
        activeVersion == bundledVersion -> "bundled"
        else -> "updated"
    }

    /** The one log line that makes "did the update take effect" answerable later. */
    fun describeVersion(bundledVersion: String?, activeVersion: String?, source: String): String =
        "yt-dlp: bundled=${bundledVersion ?: "unknown"} -> active=${activeVersion ?: "unknown"} (source=$source)"

    fun runUpdate(
        storedVersion: String?,
        explicit: Boolean,
        bundledVersion: String?,
        updater: ExtractorUpdater,
        readOnDisk: () -> String?,
        targetVersion: String,
    ): Result {
        if (!shouldAttempt(storedVersion, explicit, targetVersion)) {
            val active = readOnDisk()
            return Result(
                status = Status.SKIPPED,
                attempted = false,
                activeVersion = active,
                source = versionSource(bundledVersion, active),
                reason = "already at $targetVersion ($storedVersion); not downloading again",
            )
        }

        val claim = try {
            updater.update()
        } catch (t: Throwable) {
            // Cancellation must propagate or a timeout would be swallowed here and
            // reported as an ordinary failure.
            if (t is java.util.concurrent.CancellationException) throw t
            val active = readOnDisk()
            return Result(
                status = Status.FAILED,
                attempted = true,
                activeVersion = active,
                source = versionSource(bundledVersion, active),
                reason = "${t.javaClass.simpleName}: ${t.message ?: "no message"}",
            )
        }

        val active = readOnDisk()
        val source = versionSource(bundledVersion, active)

        // The liar case, and the reason readOnDisk is a separate input at all: a
        // claimed success that left the shipped version in place is a failure. It
        // also matters that this is reported as FAILED rather than UPDATED — a
        // "success" marker would suppress the retry on the next launch.
        if (claim == UpdaterOutcome.UPDATED && bundledVersion != null && active == bundledVersion) {
            return Result(
                status = Status.FAILED,
                attempted = true,
                activeVersion = active,
                source = source,
                reason = "updater reported success but the version on disk is unchanged ($active)",
            )
        }

        return Result(
            status = if (claim == UpdaterOutcome.UPDATED) Status.UPDATED else Status.ALREADY_CURRENT,
            attempted = true,
            activeVersion = active,
            source = source,
            reason = if (claim == UpdaterOutcome.ALREADY_CURRENT) "already up to date" else null,
        )
    }

    /** Reads a version marker; unreadable or empty counts as "no marker". */
    fun readVersion(marker: java.io.File): String? = runCatching {
        marker.takeIf { it.isFile }?.readText()?.trim()?.takeIf { it.isNotEmpty() }
    }.getOrNull()

    /**
     * Persists the version that was **observed on disk**.
     *
     * Writing it is what stops a download on every launch, so a null (unreadable)
     * version writes nothing: an empty marker would then be treated as "already
     * updated" forever while proving nothing.
     */
    fun recordVersion(marker: java.io.File, activeVersion: String?) {
        if (activeVersion.isNullOrBlank()) return
        runCatching {
            marker.parentFile?.mkdirs()
            marker.writeText(activeVersion)
        }
    }

    /**
     * Whether downloaded bytes are plausibly the yt-dlp script.
     *
     * This check exists because of a measured failure, not a hypothetical one: on this
     * device `api.github.com` answers **403** (verified with the device's own curl),
     * so a naive downloader can be handed a 403 HTML page. Writing that over
     * `yt-dlp/yt-dlp` would replace a working script with an error page — the app
     * would still start and still fail on *every* site, which looks exactly like a
     * broken extractor and would send the next person hunting the wrong bug.
     *
     * The shipped script is a Python zipapp, so it begins with `#!`. An HTML error
     * page begins with `<`. Both facts are cheap to test and impossible to get wrong
     * by accident.
     */
    fun looksLikeScript(head: String): Boolean {
        if (head.isBlank()) return false
        val t = head.trimStart()
        if (!t.startsWith("#!")) return false
        val lower = t.take(400).lowercase()
        // A proxy error page can be prefixed by whitespace but never by a shebang; the
        // second check guards against a shebang-prefixed HTML body.
        return !lower.contains("<html") && !lower.contains("<!doctype")
    }
}
