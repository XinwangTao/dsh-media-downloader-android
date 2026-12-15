package com.shortvideo.downloader.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.shortvideo.downloader.App
import com.shortvideo.downloader.core.Asset
import com.shortvideo.downloader.core.ErrorCode
import com.shortvideo.downloader.core.ResolveOutcome
import com.shortvideo.downloader.core.ResolveResult
import com.shortvideo.downloader.core.ResponseText
import com.shortvideo.downloader.core.Selection
import com.shortvideo.downloader.data.DownloadTask
import com.shortvideo.downloader.data.TaskStatus
import com.shortvideo.downloader.download.DownloadCenter
import com.shortvideo.downloader.download.DownloadService
import com.shortvideo.downloader.util.NetProbe
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Resolve screen state.
 *
 * The download half of the state does NOT live here — it lives in
 * [DownloadCenter], because it has to outlive this ViewModel (rotation clears a
 * ViewModel; a running download must not stop). This class only owns what is
 * genuinely screen-scoped: the input, the last resolve result, the selection.
 */
class MainViewModel(app: Application) : AndroidViewModel(app) {

    enum class Phase { EMPTY, LOADING, OK, ERROR }

    data class Ui(
        val input: String = "",
        val phase: Phase = Phase.EMPTY,
        val result: ResolveResult? = null,
        val ordered: List<Asset> = emptyList(),
        /**
         * Labels the user has ticked. A post can contain several independent
         * resources (a gallery's photos), so one selected label could only ever
         * express "download the first one" — the reported bug.
         */
        val selectedLabels: Set<String> = emptySet(),
        val errorCode: String? = null,
        val errorMessage: String? = null,
        val errorDetail: String? = null,
        val clipboardUrl: String? = null,
        /** The URL actually resolved (extracted from the user's text). */
        val resolvedUrl: String? = null,
        /** True when the link was found inside a longer text, not pasted bare. */
        val linkWasExtracted: Boolean = false,
    )

    private val _ui = MutableStateFlow(Ui())
    val ui: StateFlow<Ui> = _ui

    val tasks: StateFlow<List<DownloadTask>> = DownloadCenter.tasks
    val active: StateFlow<DownloadCenter.Active?> = DownloadCenter.active

    private val _probe = MutableStateFlow<List<NetProbe.HostResult>?>(null)
    val probe: StateFlow<List<NetProbe.HostResult>?> = _probe

    private val eventChannel = Channel<String>(Channel.BUFFERED)
    val events = eventChannel.receiveAsFlow()

    private val seenFailures = HashSet<String>()

    init {
        // Surface task outcomes as one-shot messages (Snackbar), without the
        // Activity having to know which ids it has already reported.
        viewModelScope.launch {
            DownloadCenter.tasks.collect { list ->
                for (t in list) {
                    if (t.status == TaskStatus.FAILED && seenFailures.add(t.id)) {
                        val head = com.shortvideo.downloader.util.Format.errorText(
                            getApplication(), t.errorCode, t.failureStage,
                        )
                        val detail = t.errorMessage?.takeIf { it.isNotBlank() }
                        eventChannel.send(if (detail != null) "$head（$detail）" else head)
                    }
                }
            }
        }
    }

    fun setInput(text: String) {
        _ui.value = _ui.value.copy(input = text)
    }

    fun clearInput() {
        _ui.value = _ui.value.copy(input = "", clipboardUrl = null)
    }

    fun suggestClipboard(url: String?) {
        // Never auto-resolve: reading the clipboard is a hint, not consent.
        if (url != null && url != _ui.value.clipboardUrl) {
            _ui.value = _ui.value.copy(clipboardUrl = url)
        }
    }

    fun acceptClipboardSuggestion() {
        val url = _ui.value.clipboardUrl ?: return
        _ui.value = _ui.value.copy(input = url, clipboardUrl = null)
    }

    fun resolve() {
        val raw = _ui.value.input.trim()
        // Keep the user's text in the field; extract the link to send upstream.
        // A share blob must resolve, and a text with no link must never reach
        // the network (the resolver's pre-flight proves 0 requests).
        val extracted = ResponseText.extract(raw)
        val url = extracted.url ?: raw
        if (url.isEmpty()) {
            _ui.value = _ui.value.copy(
                phase = Phase.ERROR,
                errorCode = ErrorCode.INVALID_URL.wire,
                errorMessage = if (raw.isEmpty()) "请输入链接" else "这段文本里没有可识别的链接",
                errorDetail = if (raw.isEmpty()) {
                    "输入为空，没有发起任何请求"
                } else {
                    "已扫描输入文本，未找到 http(s) 链接；没有发起任何请求"
                },
                resolvedUrl = null,
            )
            return
        }
        _ui.value = _ui.value.copy(
            phase = Phase.LOADING,
            result = null,
            resolvedUrl = url,
            linkWasExtracted = extracted.extraction == ResponseText.Extraction.EMBEDDED,
            ordered = emptyList(),
            selectedLabels = emptySet(),
            errorCode = null,
            errorMessage = null,
            errorDetail = null,
        )
        viewModelScope.launch {
            val outcome = withContext(Dispatchers.IO) { App.resolver.resolveLive(url) }
            when (outcome) {
                is ResolveOutcome.Ok -> {
                    // Covers are excluded and every resource contributes one
                    // default: a gallery must offer all of its photos, not just
                    // the best-measured one (§5.4, and the reported bug).
                    val ordered = Selection.ordered(outcome.result.assets)
                    _ui.value = _ui.value.copy(
                        phase = Phase.OK,
                        result = outcome.result,
                        ordered = ordered,
                        selectedLabels = Selection.defaults(outcome.result.assets)
                            .map { it.label }
                            .toSet(),
                    )
                }
                is ResolveOutcome.Err -> {
                    val e = outcome.error
                    val chain = e.attempts.joinToString(" → ") { a ->
                        val provider = (a.map["provider"] as? com.shortvideo.downloader.core.J.Str)?.value ?: "?"
                        val result = (a.map["outcome"] as? com.shortvideo.downloader.core.J.Str)?.value ?: "?"
                        "$provider($result)"
                    }
                    _ui.value = _ui.value.copy(
                        phase = Phase.ERROR,
                        errorCode = e.code.wire,
                        errorMessage = e.message,
                        errorDetail = buildString {
                            append("failure_stage=").append(e.failureStage)
                            if (e.hint != null) append(" · hint=").append(e.hint)
                            append(" · retryable=").append(e.retryable)
                            if (chain.isNotEmpty()) append("\n").append(chain)
                        },
                    )
                }
            }
        }
    }

    /** Tick or untick one rendition. Several can be ticked at once (§5.4). */
    fun toggle(label: String) {
        val current = _ui.value.selectedLabels
        _ui.value = _ui.value.copy(
            selectedLabels = if (label in current) current - label else current + label,
        )
    }

    /**
     * Queue every ticked rendition.
     *
     * "Download" is plural once a post holds more than one resource: a gallery's
     * photos are separate files, and queueing only the first is exactly the bug
     * this replaced. Falls back to the first row so the button is never a no-op.
     */
    fun downloadSelected() {
        val state = _ui.value
        val result = state.result ?: return
        val picks = state.ordered
            .filter { it.label in state.selectedLabels }
            .ifEmpty { state.ordered.take(1) }
        if (picks.isEmpty()) return
        // Persist the *page* URL, not the signed media URL: retry re-resolves it
        // and therefore can never reuse an expired signature (CONTRACT.md §4.3).
        val pageUrl = state.resolvedUrl ?: ResponseText.firstUrl(state.input) ?: state.input.trim()
        for (asset in picks) {
            val id = DownloadCenter.enqueue(pageUrl, result, asset)
            DownloadService.start(getApplication(), id)
        }
    }

    fun cancelTask(id: String) {
        DownloadCenter.cancel(id)
    }

    fun retryTask(id: String) {
        DownloadCenter.retry(id)
        DownloadService.start(getApplication(), id)
    }

    fun removeTask(id: String) {
        DownloadCenter.remove(id)
    }

    fun clearFinished() {
        DownloadCenter.clearFinished()
    }

    fun runProbe() {
        viewModelScope.launch {
            _probe.value = NetProbe.run()
        }
    }

    fun clearProbe() {
        _probe.value = null
    }
}
