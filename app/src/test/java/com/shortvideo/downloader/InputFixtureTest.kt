package com.shortvideo.downloader

import com.shortvideo.downloader.core.Contract
import com.shortvideo.downloader.core.J
import com.shortvideo.downloader.core.JsonParser
import com.shortvideo.downloader.core.Platform
import com.shortvideo.downloader.core.ResponseText
import com.shortvideo.downloader.core.Text
import com.shortvideo.downloader.core.str
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Corpus-driven equivalence for input normalisation (review item B1).
 *
 * The rule this test exists to enforce: **a new case under `fixtures/input/` must
 * be covered without editing this file.** There is no list of case ids and no
 * table of expected values here — every expectation is read from the corpus. If
 * someone adds `39-whatever.json`, this test exercises it on the next run.
 *
 * Why that matters more than the assertions themselves: the previous version of
 * the input tests was 24 hand-written assertions, which passed forever while the
 * corpus grew to 34 cases. Hand-written tests do not grow with the corpus, so
 * "two implementations agree" silently degrades into "they agreed once".
 *
 * Consequence to accept: when the corpus gains a case this implementation gets
 * wrong, this test goes RED. That is the intended behaviour — it means either fix
 * the implementation or change the contract, never delete the assertion.
 */
class InputFixtureTest {

    private val repoRoot: File = findRepoRoot()
    private val corpusDir = File(repoRoot, "fixtures/input")

    private data class Case(
        val id: String,
        val input: String,
        val expectedUrl: String?,
        val expectedPlatform: String?,
        val category: String,
        val file: String,
    )

    private fun loadCorpus(): List<Case> {
        assertTrue("corpus dir missing: ${corpusDir.path}", corpusDir.isDirectory)
        val files = corpusDir.listFiles { f -> f.isFile && f.name.endsWith(".json") }?.sortedBy { it.name }
            ?: emptyList()
        assertTrue("no input fixtures found in ${corpusDir.path}", files.isNotEmpty())
        return files.map { f ->
            val doc = JsonParser.parse(f.readText()) as? J.Obj
                ?: throw AssertionError("${f.name}: not a JSON object")
            val input = doc.str("input") ?: throw AssertionError("${f.name}: missing `input`")
            Case(
                id = doc.str("id") ?: f.nameWithoutExtension,
                input = input,
                // A JSON null means "nothing should be extracted"; absence of the
                // key is a malformed fixture, so the two are distinguished here.
                expectedUrl = when (val v = doc.map["expected_extracted_url"]) {
                    null -> throw AssertionError("${f.name}: missing `expected_extracted_url`")
                    is J.Null -> null
                    is J.Str -> v.value
                    else -> throw AssertionError("${f.name}: unexpected `expected_extracted_url` type")
                },
                expectedPlatform = when (val v = doc.map["expected_platform"]) {
                    null, is J.Null -> null
                    is J.Str -> v.value
                    else -> throw AssertionError("${f.name}: unexpected `expected_platform` type")
                },
                category = doc.str("category") ?: "?",
                file = f.name,
            )
        }
    }

    // ---- 1. extraction: url + platform, every case ------------------------

    @Test
    fun `every corpus case extracts exactly the expected url`() {
        val failures = ArrayList<String>()
        for (c in loadCorpus()) {
            val actual = ResponseText.firstUrl(c.input)
            if (actual != c.expectedUrl) {
                failures.add(
                    "[${c.id}] (${c.category}, ${c.file})\n" +
                        "    input    = ${c.input.take(120)}\n" +
                        "    expected = ${c.expectedUrl}\n" +
                        "    actual   = $actual",
                )
            }
        }
        assertEquals(
            "${failures.size} input-corpus case(s) diverge:\n" + failures.joinToString("\n"),
            emptyList<String>(),
            failures,
        )
    }

    @Test
    fun `platform is detected from the extracted url, never from the raw text`() {
        val failures = ArrayList<String>()
        for (c in loadCorpus()) {
            val actual = ResponseText.firstUrl(c.input)?.let { Contract.detectPlatform(it).wire }
            // When nothing is extracted there is no platform to derive.
            val expected = if (c.expectedUrl == null) null else c.expectedPlatform
            if (actual != expected) {
                failures.add("[${c.id}] expected platform=$expected actual=$actual")
            }
        }
        assertEquals(
            "${failures.size} case(s) disagree on platform:\n" + failures.joinToString("\n"),
            emptyList<String>(),
            failures,
        )
    }

    // ---- 2. the properties the corpus is meant to pin ---------------------

    @Test
    fun `no extracted url ever contains a non-ascii or control character`() {
        // Worth asserting corpus-wide rather than per-case: it is the invariant
        // behind "we never send a user's sentence to a third-party resolver".
        val offenders = loadCorpus().mapNotNull { c ->
            val url = ResponseText.firstUrl(c.input) ?: return@mapNotNull null
            val bad = url.filter { ch -> ch.code !in 0x21..0x7E }
            if (bad.isEmpty()) null else "[${c.id}] url contains ${bad.map { "U+%04X".format(it.code) }}: $url"
        }
        assertEquals(offenders.joinToString("\n"), emptyList<String>(), offenders)
    }

    @Test
    fun `extraction never invents a url from text without one`() {
        // "0 requests" depends on this: prose must reach the network layer as null.
        val noUrlCases = loadCorpus().filter { it.expectedUrl == null }
        assertTrue("corpus should contain at least one no-url case", noUrlCases.isNotEmpty())
        for (c in noUrlCases) {
            assertEquals("[${c.id}] must extract nothing", null, ResponseText.firstUrl(c.input))
        }
    }

    @Test
    fun `bare urls are returned unchanged - no normalisation`() {
        // Contract invariant N7: a bare URL comes back byte-identical. This is the
        // property that keeps `source_url` faithful to what the user supplied.
        val bare = loadCorpus().filter { it.category == "bare_url" }
        assertTrue("corpus should contain bare_url cases", bare.isNotEmpty())
        for (c in bare) {
            assertEquals("[${c.id}] bare url must be identity", c.input.trim(), ResponseText.firstUrl(c.input))
        }
    }

    @Test
    fun `corpus is actually being read - it has a meaningful number of cases`() {
        // Guards against a silently empty/copied corpus making every assertion vacuous.
        val cases = loadCorpus()
        assertTrue("expected >= 20 input cases, found ${cases.size}", cases.size >= 20)
        assertTrue("expected several categories", cases.map { it.category }.toSet().size >= 5)
    }

    private fun findRepoRoot(): File {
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
}
