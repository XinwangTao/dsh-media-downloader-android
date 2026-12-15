package com.shortvideo.downloader

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import com.shortvideo.downloader.core.Contract
import com.shortvideo.downloader.core.Measurements
import com.shortvideo.downloader.core.OkHttpPoster
import com.shortvideo.downloader.core.YtDlpProviderSource
import com.shortvideo.downloader.core.ProviderId
import com.shortvideo.downloader.core.Resolver
import com.shortvideo.downloader.core.SnapshotSink
import com.shortvideo.downloader.core.Text
import com.shortvideo.downloader.core.jobj
import com.shortvideo.downloader.core.J
import com.shortvideo.downloader.core.JsonRenderer
import com.shortvideo.downloader.download.DownloadCenter
import com.shortvideo.downloader.download.DownloadEngine
import java.io.File
import java.security.MessageDigest

/**
 * Wiring: one measurements cache, one resolver (with the process-wide 1 req/s
 * limiter), one engine, one notification channel.
 *
 * Everything here is deliberately application-scoped. Two resolvers would mean
 * two rate-limiters and thus bursts the contract forbids (§7).
 */
class App : Application() {

    override fun onCreate() {
        super.onCreate()
        DownloadCenter.attach(this)
        measurements = loadMeasurements()
        resolver = Resolver(
            measurements,
            OkHttpPoster(),
            SnapshotFiles(this),
            // P2 wired for real. Without this the chain would record an honest
            // "not wired" skip, and YouTube/Instagram links could never resolve.
            YtDlpProviderSource(this),
        )
        engine = DownloadEngine(this)
        createNotificationChannels()
    }

    private fun loadMeasurements(): Measurements? {
        return try {
            assets.open("measurements.json").use { input ->
                Measurements.parse(
                    input.readBytes().toString(Charsets.UTF_8),
                    "assets/measurements.json",
                )
            }
        } catch (e: Exception) {
            // Metadata cache missing is a degraded state, not a crash: quality
            // falls back to derived-url/unknown exactly as the contract allows.
            null
        }
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java)
        // Explicit channel creation on 26+: without it, every notification on a
        // fresh install is silently dropped.
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_DOWNLOADS,
                getString(R.string.channel_downloads),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = getString(R.string.channel_downloads_desc)
                setShowBadge(false)
            },
        )
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_EVENTS,
                getString(R.string.channel_events),
                NotificationManager.IMPORTANCE_DEFAULT,
            ),
        )
    }

    /**
     * Persists live upstream bytes so any failure on the phone can be replayed
     * offline by the Node tool: the file is written in the exact
     * `raw-snapshot/v1` shape that `node tools/probe/resolve.mjs --replay`
     * consumes. `adb pull` one of these and the resolve that failed here is
     * reproducible on the desktop with zero requests.
     */
    private class SnapshotFiles(private val app: Application) : SnapshotSink {
        override fun persist(provider: ProviderId, pageUrl: String, bodyText: String): String? {
            return try {
                val sha = MessageDigest.getInstance("SHA-256")
                    .digest(bodyText.toByteArray())
                    .joinToString("") { "%02x".format(it) }
                    .take(16)
                val dir = File(app.filesDir, "snapshots").apply { mkdirs() }
                val file = File(dir, "$sha.json")
                if (!file.exists()) {
                    val doc = jobj(
                        "kind" to J.Str("raw_snapshot"),
                        "snapshot_version" to J.Str("raw-snapshot/v1"),
                        "case_id" to J.Str("live_${provider.host ?: "local"}_$sha"),
                        "case_kind" to J.Str("positive"),
                        "platform" to J.Str(Contract.detectPlatform(pageUrl).wire),
                        "request" to jobj(
                            "url" to J.Str(pageUrl),
                            "transport" to J.Str("POST https://${provider.host}${provider.endpoint}"),
                            "headers_required" to J.Arr(
                                listOf(
                                    J.Str("User-Agent"),
                                    J.Str("X-Requested-With: XMLHttpRequest"),
                                    J.Str("Referer"),
                                    J.Str("Origin"),
                                    J.Str("Content-Type"),
                                ),
                            ),
                        ),
                        "captured_at" to J.Str(Text.nowIso()),
                        "rate_limit_ms" to J.Num(1100.0),
                        "note" to J.Str("written by the Android app's live resolve"),
                        "http_status" to J.Num(200.0),
                        "upstream_json" to com.shortvideo.downloader.core.JsonParser.parse(bodyText),
                    )
                    file.writeText(JsonRenderer.render(doc))
                }
                "snapshots/$sha.json"
            } catch (e: Exception) {
                // A cache write failure must never fail the resolve.
                null
            }
        }
    }

    companion object {
        const val CHANNEL_DOWNLOADS = "downloads"
        const val CHANNEL_EVENTS = "download_events"

        var measurements: Measurements? = null
            private set
        lateinit var resolver: Resolver
            private set
        lateinit var engine: DownloadEngine
            private set
    }
}
