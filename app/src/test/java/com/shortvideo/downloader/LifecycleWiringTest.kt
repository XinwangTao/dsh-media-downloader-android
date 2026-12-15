package com.shortvideo.downloader

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Guards the intent-entry wiring in [MainActivity].
 *
 * Why a source-level test instead of a normal unit test: the regression that
 * motivated it is not a wrong value, it is a *missing call*. `onCreate` ran both
 * entry points while `onNewIntent` ran only one, so with `singleTop` a second
 * `am start` (share sheet, or the debug yt-dlp probe) silently did nothing
 * whenever the activity was already alive.
 *
 * Reproducing that in a JVM test would need Robolectric to drive a real Activity
 * lifecycle — a heavy dependency for one assertion, and one that would still
 * describe lifecycle *mechanics* rather than *this wiring*. What must not
 * regress is precisely "both entry points are invoked from both lifecycle
 * methods", so that is what is asserted, directly against the source.
 *
 * Trade-off, stated plainly: this test cannot prove the calls have the right
 * effect at runtime. It proves they exist in both places, which is the failure
 * mode that actually occurred. Runtime behaviour is covered by the t15/t18
 * on-device verification.
 */
class LifecycleWiringTest {

    private val source: String by lazy {
        // modulePath handles both checkout shapes; a hard-coded "android-app/"
        // prefix pointed at android-app/android-app/... in a standalone clone.
        val file = modulePath(
            findRepoRoot(),
            "app/src/main/java/com/shortvideo/downloader/MainActivity.kt",
        )
        assertTrue("MainActivity.kt not found at ${file.path}", file.isFile)
        file.readText()
    }

    private fun body(declaration: String): String = bodyOf(source, declaration)

    private val onCreateBody by lazy { body("override fun onCreate(savedInstanceState: Bundle?)") }
    private val onNewIntentBody by lazy { body("override fun onNewIntent(intent: Intent)") }

    // ---- the scanner itself ----------------------------------------------
    //
    // A scanner nobody tests is another "written but not exercised" assertion,
    // so its behaviour is pinned against synthetic sources.

    @Test
    fun `scanner ignores braces inside strings and comments`() {
        // Every brace below is deliberately UNBALANCED inside its literal or
        // comment. A balanced pair would make this test vacuous: naive counting
        // would net to zero and pass despite never skipping anything (verified
        // by mutation).
        val synthetic = """
            fun target() {
                Log.i(TAG, "only an opening brace: {")
                val c = '}'
                // a line comment with only a closing brace: }
                /* block comment with only an opening brace: {
                */
                println("done")
            }
            fun after() { }
        """.trimIndent()

        val extracted = bodyOf(synthetic, "fun target()")
        assertTrue("must reach the real closing brace", extracted.trimEnd().endsWith("}"))
        assertTrue("string content preserved verbatim", extracted.contains("\"only an opening brace: {\""))
        assertTrue("comment content preserved verbatim", extracted.contains("only a closing brace: }"))
        // The discriminator: `println` sits AFTER every stray brace. A scanner
        // that counts braces inside literals closes the body early and loses it,
        // while still satisfying the softer assertions above (verified by
        // mutation — the earlier version of this test passed against a naive
        // counter).
        assertTrue("must not close early at a brace inside a literal", extracted.contains("println(\"done\")"))
        assertTrue("must stop before the next function", !extracted.contains("fun after"))
        // The body itself contains exactly one unmatched '{' (the literal text
        // inside the string) and one unmatched '}' (inside the char literal).
        assertEquals(1, extracted.count { it == '{' } - extracted.count { it == '}' } + 1)
    }

    @Test
    fun `scanner handles escaped quotes`() {
        val synthetic = """
            fun target() {
                val s = "a \" quote then an opening brace {"
                println(s)
            }
        """.trimIndent()
        val extracted = bodyOf(synthetic, "fun target()")
        // If the escaped quote ended the literal early, the `{` inside it would be
        // counted as code and the body would either close at the wrong place or
        // fail to balance at all.
        assertTrue("body must balance and end at its own brace", extracted.trimEnd().endsWith("}"))
        assertTrue("the whole literal is inside the body", extracted.contains("opening brace {"))
        assertTrue("statements after the literal stay inside the body", extracted.contains("println(s)"))
    }

    @Test
    fun `scanner reports an unbalanced body instead of silently truncating`() {
        val broken = "fun target() { if (true) { }"
        val e = runCatching { bodyOf(broken, "fun target()") }.exceptionOrNull()
        assertTrue("must fail loudly, was: $e", e is AssertionError)
        assertTrue(
            "message must hint at the scanner, not at the wiring: ${e?.message}",
            e?.message?.contains("scanner") == true,
        )
    }

    @Test
    fun `onCreate dispatches both intent entry points`() {
        assertTrue(
            "onCreate must apply share/VIEW intents:\n$onCreateBody",
            onCreateBody.contains("applyIncomingIntent(intent)"),
        )
        assertTrue(
            "onCreate must run the debug yt-dlp probe:\n$onCreateBody",
            onCreateBody.contains("runYtDlpProbeIfRequested(intent)"),
        )
    }

    @Test
    fun `onNewIntent dispatches both intent entry points`() {
        // This is the regression: singleTop delivers the second start here, so a
        // missing call means the feature works exactly once per process.
        assertTrue(
            "onNewIntent must apply share/VIEW intents (second share would be lost):\n$onNewIntentBody",
            onNewIntentBody.contains("applyIncomingIntent(intent)"),
        )
        assertTrue(
            "onNewIntent must run the debug yt-dlp probe (verification would need force-stop):\n$onNewIntentBody",
            onNewIntentBody.contains("runYtDlpProbeIfRequested(intent)"),
        )
    }

    @Test
    fun `onNewIntent stores the new intent so getIntent reflects it`() {
        // Without setIntent, a later getIntent() in the same instance returns the
        // original launch intent.
        assertTrue(
            "onNewIntent must call setIntent(intent):\n$onNewIntentBody",
            onNewIntentBody.contains("setIntent(intent)"),
        )
    }

    @Test
    fun `probe hook stays debug-only`() {
        // The probe is a verification channel, not shipped behaviour: it must be
        // gated so a release build cannot be driven by an intent extra.
        val probeBody = body("private fun runYtDlpProbeIfRequested(intent: Intent?)")
        assertTrue(
            "probe must be gated by BuildConfig.DEBUG:\n$probeBody",
            probeBody.contains("if (!BuildConfig.DEBUG) return"),
        )
    }

    private fun findRepoRoot(): File {
        // The marker is the contract itself, not an "android-app" subdirectory:
        // requiring the latter encoded the workspace layout (module one level down)
        // and made every test in this file fail in a standalone clone, where the
        // module IS the root and no such subdirectory exists.
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null) {
            if (File(dir, "contracts/CONTRACT.md").exists() && File(dir, "fixtures/input").isDirectory) {
                return dir
            }
            dir = dir.parentFile
        }
        throw AssertionError(
            "cannot locate repo root (needs contracts/CONTRACT.md + fixtures/input); " +
                "user.dir=${System.getProperty("user.dir")}",
        )
    }
    /**
     * Finds the body of [declaration] inside [text], skipping string literals,
     * char literals and comments while counting braces.
     *
     * Why a scanner and not a `depth++`/`depth--` loop: braces inside `"…{…"`
     * or `// …}…` would end the body early or trip the balance check, and the
     * resulting failure reads "onCreate must apply share/VIEW intents" — it
     * accuses the *wiring* of being broken when in fact the *parser* is. A
     * misleading signal is worse than no signal.
     *
     * `${…}` templates need no special case: Kotlin requires the braces inside a
     * template expression to balance, so treating the whole literal as opaque
     * cannot change the enclosing depth.
     *
     * Limitation, stated rather than discovered later: this is a scanner, not a
     * Kotlin parser. It does not understand raw strings or interpolated
     * expressions that themselves contain unbalanced quoting; it is exact for the
     * constructs this file actually uses, and it fails loudly (never silently) if
     * it loses track.
     */
    private fun bodyOf(text: String, declaration: String): String {
        val start = text.indexOf(declaration)
        assertTrue("declaration not found: $declaration", start >= 0)
        val open = text.indexOf('{', start)
        assertTrue("no body for: $declaration", open >= 0)

        var depth = 0
        var i = open
        while (i < text.length) {
            when {
                text.startsWith("//", i) -> {
                    i = text.indexOf('\n', i).let { if (it < 0) text.length else it }
                    continue
                }
                text.startsWith("/*", i) -> {
                    val end = text.indexOf("*/", i + 2)
                    assertTrue("unterminated block comment in: $declaration", end >= 0)
                    i = end + 2
                    continue
                }
                text[i] == '\'' -> {
                    i++
                    while (i < text.length && text[i] != '\'') {
                        if (text[i] == '\\') i++
                        i++
                    }
                    i++
                    continue
                }
                text[i] == '"' -> {
                    i++
                    while (i < text.length && text[i] != '"') {
                        if (text[i] == '\\') i++
                        i++
                    }
                    i++
                    continue
                }
                text[i] == '{' -> depth++
                text[i] == '}' -> {
                    depth--
                    if (depth == 0) return text.substring(open, i + 1)
                }
            }
            i++
        }
        throw AssertionError(
            "unbalanced braces in: $declaration — if the method is balanced, the " +
                "scanner in bodyOf() failed to skip a string or comment",
        )
    }
}
