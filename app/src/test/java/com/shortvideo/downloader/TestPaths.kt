package com.shortvideo.downloader

import java.io.File

/**
 * Resolves a path that is relative to the *module* root, in either checkout shape.
 *
 * This project is developed inside a workspace where the module sits one level
 * down (`<workspace>/android-app/`) and is also published as a standalone
 * repository where the module *is* the root. Tests that only need `fixtures/` do
 * not care, because [repoRoot][findRepoRoot] finds it either way — but tests that
 * reach into the module's own files (`app/src/...`) do care, and hard-coding the
 * `android-app/` prefix is what made a clean clone fail with
 * `android-app/android-app/app/src/...`.
 *
 * So: try the path as given, then try it under `android-app/`. Whichever exists
 * wins, and if neither does the caller's own assertion reports the first candidate.
 */
internal fun modulePath(repoRoot: File, relative: String): File {
    val direct = File(repoRoot, relative)
    if (direct.exists()) return direct
    val nested = File(repoRoot, "android-app/$relative")
    return if (nested.exists()) nested else direct
}
