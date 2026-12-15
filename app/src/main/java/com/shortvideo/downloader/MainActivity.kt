package com.shortvideo.downloader

import android.Manifest
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.View
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import android.util.Log
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.shortvideo.downloader.core.Preview
import com.shortvideo.downloader.core.ResponseText
import com.shortvideo.downloader.core.Selection
import com.shortvideo.downloader.databinding.ActivityMainBinding
import com.shortvideo.downloader.ui.AssetAdapter
import com.shortvideo.downloader.util.CoverLoader
import com.shortvideo.downloader.ui.HistoryAdapter
import com.shortvideo.downloader.ui.MainViewModel
import com.shortvideo.downloader.util.Format
import com.shortvideo.downloader.util.NetProbe
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * The single screen: paste -> resolve -> pick a rendition -> download.
 *
 * Deliberately one Activity plus a ViewModel: the pipeline has five stages but
 * only one of them is interactive, and splitting the flow across screens would
 * hide the signed-URL time budget from the user exactly when it matters.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val viewModel: MainViewModel by viewModels()

    private lateinit var assetAdapter: AssetAdapter
    private lateinit var historyAdapter: HistoryAdapter

    private var lastClipboardSeen: String? = null
    /** True while any task is queued or transferring. */
    private var busy: Boolean = false

    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (!granted) {
                Snackbar.make(binding.root, R.string.notif_permission_denied, Snackbar.LENGTH_LONG).show()
            }
        }

    private val storagePermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (!granted) {
                Snackbar.make(binding.root, R.string.storage_permission_needed, Snackbar.LENGTH_LONG).show()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applyWindowInsets()

        assetAdapter = AssetAdapter(this) { asset -> viewModel.toggle(asset.label) }
        historyAdapter = HistoryAdapter(
            context = this,
            onCancel = viewModel::cancelTask,
            onRetry = viewModel::retryTask,
            onRemove = viewModel::removeTask,
        )

        // The EditText is the input the user actually types into, so it must feed
        // the ViewModel — otherwise resolve() reads an empty string and the
        // "re-enter your link after rotation" bug appears.
        binding.inputLayout.editText?.doAfterTextChanged { editable ->
            viewModel.setInput(editable?.toString() ?: "")
        }

        binding.listAssets.layoutManager = LinearLayoutManager(this)
        binding.listAssets.adapter = assetAdapter
        binding.listHistory.layoutManager = LinearLayoutManager(this)
        binding.listHistory.adapter = historyAdapter

        binding.buttonResolve.setOnClickListener {
            clearFocusAndResolve()
        }
        binding.buttonClear.setOnClickListener {
            // Write the field explicitly (the TextWatcher then re-syncs the
            // ViewModel with ""), because render() will not touch a focused field.
            binding.inputUrl.setText("")
            viewModel.clearInput()
        }
        binding.buttonPaste.setOnClickListener {
            val fromClipboard = readClipboardUrl()
            if (fromClipboard != null) {
                lastClipboardSeen = fromClipboard
                viewModel.setInput(fromClipboard)
            } else {
                Snackbar.make(binding.root, "剪贴板里没有可用链接", Snackbar.LENGTH_SHORT).show()
            }
        }
        binding.chipClipboard.setOnClickListener {
            val suggestion = viewModel.ui.value.clipboardUrl
            viewModel.acceptClipboardSuggestion()
            if (suggestion != null) binding.inputUrl.setText(suggestion)
        }
        binding.buttonDownload.setOnClickListener {
            if (busy) {
                Snackbar.make(binding.root, "已有下载在进行中", Snackbar.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            ensurePermissionsThen {
                viewModel.downloadSelected()
            }
        }
        binding.buttonClearFinished.setOnClickListener { viewModel.clearFinished() }
        binding.buttonSelftest.setOnClickListener { viewModel.runProbe() }

        observe()
        applyIncomingIntent(intent)
        runYtDlpProbeIfRequested(intent)
    }

    /**
     * Debug-only yt-dlp probe hook.
     *
     * Verification needs to run the real P2 provider on a handset, and this
     * device's ROM blocks `adb shell input text`/`keyevent`, so there is no way
     * to type a URL into the field. Driving it from an intent extra keeps the
     * evidence real (same code path as production resolve) without adding a
     * keyboard dependency.
     *
     * Compiled out of release builds: `BuildConfig.DEBUG` is a constant, so this
     * hook cannot be triggered in a shipped APK.
     */
    private fun runYtDlpProbeIfRequested(intent: Intent?) {
        if (!BuildConfig.DEBUG) return
        val url = intent?.getStringExtra(EXTRA_YTDLP_PROBE) ?: return
        lifecycleScope.launch {
            val provider = com.shortvideo.downloader.core.YtDlpProvider(applicationContext)
            val init = provider.ensureReady()
            Log.i(TAG_PROBE, "init=$init packagesDir=${provider.packagesDir()}")
            when (val outcome = provider.probe(url)) {
                is com.shortvideo.downloader.core.YtDlpProvider.ProbeOutcome.Success -> {
                    // Parsing is the one step that consumes an external program's
                    // output, so it must never be allowed to reach the default
                    // handler: a malformed payload used to kill the process with
                    // FATAL EXCEPTION on the main dispatcher. Report it as a
                    // normal failure instead — the probe is diagnostics, and
                    // diagnostics that take the app down are worse than useless.
                    val renditions = try {
                        com.shortvideo.downloader.core.YtDlpJson.parse(outcome.json)
                    } catch (t: Throwable) {
                        Log.e(TAG_PROBE, "RESULT=UNPARSEABLE ${t.javaClass.simpleName}: ${t.message}")
                        Log.e(TAG_PROBE, "  first 200 chars: ${outcome.json.take(200)}")
                        return@launch
                    }
                    Log.i(TAG_PROBE, "probe=ok renditions=${renditions.size}")
                    // Dump the raw payload shape once: the mapped fields can all
                    // be null for extractors that do not probe codecs, and
                    // guessing "why" from the mapped view is how you end up
                    // fixing the wrong layer.
                    Log.i(TAG_PROBE, "raw[0..400]=${outcome.json.take(400).replace('\n', ' ')}")
                    renditions.sortedByDescending { it.quality ?: 0 }.forEach {
                        Log.i(
                            TAG_PROBE,
                            "  label=${it.label} ext=${it.ext} quality=${it.quality} " +
                                "v=${it.vcodec} a=${it.acodec} bytes=${it.bytes} " +
                                "url=${it.url.take(80)}",
                        )
                    }
                    Log.i(TAG_PROBE, "RESULT=OK count=${renditions.size}")
                }
                is com.shortvideo.downloader.core.YtDlpProvider.ProbeOutcome.Failed -> {
                    val c = com.shortvideo.downloader.core.YtDlpFailure.classify(outcome.outcome)
                    Log.w(TAG_PROBE, "RESULT=FAILED code=${c.code} skipped=${c.skipped} msg=${c.message}")
                }
            }
        }
    }

    companion object {
        /** adb: `am start -n … --es ytdlp_probe <url>` (debug builds only). */
        const val EXTRA_YTDLP_PROBE = "ytdlp_probe"
        private const val TAG_PROBE = "YtDlpProbe"
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // singleTop + onNewIntent is what makes `am start -a SEND …` land in the
        // already-running instance instead of stacking a second one.
        setIntent(intent)
        // Both entry points must run from BOTH lifecycle methods. onCreate alone
        // is not enough: with `singleTop`, a second `am start` delivers here, so
        // an `--es ytdlp_probe` / `EXTRA_TEXT` that only ran from onCreate would
        // silently do nothing whenever the activity was already alive — which is
        // exactly how the yt-dlp verification became unreproducible.
        applyIncomingIntent(intent)
        runYtDlpProbeIfRequested(intent)
    }

    /**
     * Share sheet (ACTION_SEND) and link opening (ACTION_VIEW).
     *
     * This is a real feature — "share to the downloader" is how people actually
     * use such an app — and it doubles as the deterministic automation channel:
     * `adb shell am start -a android.intent.action.SEND -t text/plain
     *  --es android.intent.extra.TEXT "<link>"` fills the field without any key
     * injection, which several ColorOS-class ROMs block entirely.
     *
     * It only FILLS the field. It never auto-resolves: handing us text is not
     * consent to fetch, and the user still presses 解析.
     */
    private fun applyIncomingIntent(intent: Intent?) {
        if (intent == null) return
        val incoming = when (intent.action) {
            Intent.ACTION_SEND -> intent.getStringExtra(Intent.EXTRA_TEXT)
            Intent.ACTION_VIEW -> intent.dataString
            Intent.ACTION_PROCESS_TEXT -> intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString()
            else -> null
        } ?: return
        val url = ResponseText.firstUrl(incoming) ?: return
        binding.inputUrl.setText(url)
        viewModel.setInput(url)
    }

    /**
     * Edge-to-edge insets.
     *
     * targetSdk 36 + a Material3 theme means the window is drawn behind the
     * status bar and the gesture bar by default (Android 15 removed the implicit
     * `fitsSystemWindows` behaviour). Without this, the toolbar title renders
     * under the clock/battery icons and the primary button sits on the gesture
     * bar. Applying the system-bar insets as root padding fixes both ends.
     */
    private fun applyWindowInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        ViewCompat.requestApplyInsets(binding.root)
    }

    private fun clearFocusAndResolve() {
        // Hiding the IME keeps the result rows reachable right after a resolve,
        // which is also what makes UI automation (uiautomator dump) deterministic.
        binding.inputUrl.clearFocus()
        (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
            .hideSoftInputFromWindow(binding.inputUrl.windowToken, 0)
        viewModel.resolve()
    }

    private fun observe() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { viewModel.ui.collect { render(it) } }
                launch {
                    combine(viewModel.tasks, viewModel.active) { tasks, active -> tasks to active }
                        .collect { (tasks, active) ->
                            historyAdapter.submit(tasks, active)
                            binding.listHistory.visibility =
                                if (tasks.isEmpty()) View.GONE else View.VISIBLE
                            busy = active != null || tasks.any {
                                it.status == com.shortvideo.downloader.data.TaskStatus.QUEUED ||
                                    it.status == com.shortvideo.downloader.data.TaskStatus.RUNNING
                            }
                            // Re-render so the button reflects the new busy state.
                            render(viewModel.ui.value)
                        }
                }
                launch {
                    viewModel.events.collect { message ->
                        Snackbar.make(binding.root, message, Snackbar.LENGTH_LONG)
                            .setAction(R.string.action_retry) { /* user can retry from the row */ }
                            .show()
                    }
                }
                launch { viewModel.probe.collect { results -> if (results != null) showProbeDialog(results) } }
            }
        }
    }

    private fun render(ui: MainViewModel.Ui) {
        // Only push state -> view when the user is not editing: writing while the
        // field has focus fights the IME for the cursor and can drop characters.
        if (!binding.inputUrl.hasFocus() && binding.inputUrl.text?.toString() != ui.input) {
            binding.inputUrl.setText(ui.input)
        }
        binding.chipClipboard.visibility = if (ui.clipboardUrl != null) View.VISIBLE else View.GONE
        binding.buttonResolve.isEnabled = ui.phase != MainViewModel.Phase.LOADING

        binding.stateEmpty.visibility = if (ui.phase == MainViewModel.Phase.EMPTY) View.VISIBLE else View.GONE
        binding.stateSkeleton.visibility = if (ui.phase == MainViewModel.Phase.LOADING) View.VISIBLE else View.GONE
        binding.stateError.visibility = if (ui.phase == MainViewModel.Phase.ERROR) View.VISIBLE else View.GONE

        if (ui.phase == MainViewModel.Phase.ERROR) {
            binding.errorCode.text = Format.errorText(this, ui.errorCode)
            binding.errorMessage.text = ui.errorMessage ?: ""
            binding.errorDetail.text = ui.errorDetail ?: ""
            binding.errorDetail.visibility = if (ui.errorDetail.isNullOrBlank()) View.GONE else View.VISIBLE
        }

        val result = ui.result
        val showResult = ui.phase == MainViewModel.Phase.OK && result != null
        binding.metaCard.visibility = if (showResult) View.VISIBLE else View.GONE
        binding.assetsHeader.visibility = if (showResult) View.VISIBLE else View.GONE
        binding.listAssets.visibility = if (showResult) View.VISIBLE else View.GONE
        binding.buttonDownload.visibility = if (showResult) View.VISIBLE else View.GONE
        // Guard against a double tap: each tap is a real transfer, and a second
        // one silently produces a " (1)" duplicate in Download/. `busy` is fed by
        // the task list below, not guessed here.
        binding.buttonDownload.isEnabled = ui.selectedLabels.isNotEmpty() && showResult && !busy

        if (showResult && result != null) {
            binding.metaTitle.text = result.title ?: result.id ?: result.sourceUrl
            binding.metaLine.text = buildString {
                // When the user pasted a share blob, say which link was followed:
                // the extraction is a judgement call, so it must be visible.
                if (ui.linkWasExtracted && ui.resolvedUrl != null) {
                    append("跟随链接 ").append(ui.resolvedUrl).append("\n")
                }
                append("平台 ").append(result.platform.wire)
                if (result.durationS != null) append(" · 时长 ").append(result.durationS).append("s")
                append(" · ")
                // A gallery is N things, not N renditions of one thing. Saying
                // "4 个档位" for four photos would read as four qualities of one
                // image, which is what made the old single-select look correct.
                val resources = Selection.groupCount(result.assets)
                if (resources > 1) {
                    append(resources).append(" 个资源 · ")
                }
                append(ui.ordered.size).append(" 个可下载项")
                append(" · 由 ").append(result.provider).append(" 解析")
                if (result.warnings.isNotEmpty()) append(" · ").append(result.warnings.size).append(" 条提示")
                if (result.expiresAt != null) {
                    append(" · 链接有效期至 ").append(result.expiresAt)
                }
            }
            assetAdapter.submit(ui.ordered, ui.selectedLabels)
            // Poster frame: shows what the link actually contains before the user
            // commits, and is the only way to tell two gallery photos apart.
            // Preview.url picks the *fetchable* address — the raw `cover` is the
            // origin CDN, which fails the TLS handshake on this network while the
            // provider's gateway answers 200.
            CoverLoader.load(binding.metaCover, Preview.url(result.assets, result.cover))
        }
    }

    // ---- clipboard ---------------------------------------------------------

    /**
     * Clipboard detection without permission nagging.
     *
     * On Android 10+ an app can read the clipboard only while it has focus, and
     * Android 13 shows the system's own "copied" affordance. So: read on focus
     * gain, use it as a *suggestion* (a chip), and never auto-resolve — reading
     * a clipboard is not user consent to make a network request.
     */
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) return
        val url = readClipboardUrl() ?: return
        if (url == lastClipboardSeen) return
        lastClipboardSeen = url
        viewModel.suggestClipboard(url)
    }

    private fun readClipboardUrl(): String? {
        return try {
            val cm = getSystemService(ClipboardManager::class.java) ?: return null
            if (!cm.hasPrimaryClip()) return null
            val clip = cm.primaryClip ?: return null
            if (clip.itemCount == 0) return null
            // Same extractor as the input field and the resolver pre-flight, so
            // "paste button works but the field does not" cannot happen. A share
            // blob on the clipboard yields its link; prose yields null.
            return ResponseText.firstUrl(clip.getItemAt(0).text?.toString())
        } catch (e: Exception) {
            // Some OEM builds throw when the clipboard is empty or restricted.
            null
        }
    }

    // ---- permissions -------------------------------------------------------

    private fun ensurePermissionsThen(action: () -> Unit) {
        val missing = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            missing.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            missing.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
        if (missing.isEmpty()) {
            action()
            return
        }
        // Ask, but never block the download on the answer: the in-app progress
        // and the history keep working when notifications are denied (the spec's
        // required degradation).
        if (missing.contains(Manifest.permission.POST_NOTIFICATIONS)) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (missing.contains(Manifest.permission.WRITE_EXTERNAL_STORAGE)) {
            storagePermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
        action()
    }

    // ---- self-test dialog --------------------------------------------------

    private fun showProbeDialog(results: List<NetProbe.HostResult>) {
        val message = results.joinToString("\n") { r ->
            val mark = if (r.reachable) "可达" else "不可达"
            "• ${r.host}：$mark（${r.elapsedMs}ms）\n  ${r.detail}"
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.selftest_title)
            .setMessage(message)
            .setPositiveButton(R.string.selftest_close) { d, _ -> d.dismiss() }
            .show()
        viewModel.clearProbe()
    }

}
