package com.shortvideo.downloader.util

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.widget.ImageView
import com.shortvideo.downloader.core.Contract
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Loads one poster frame so the user can confirm "this is the thing I meant".
 *
 * No image library on purpose: the app already ships OkHttp, and the whole
 * requirement is one thumbnail per result. Coil/Glide would add a dependency and
 * an APK size bump to existing release plumbing for two call sites.
 *
 * Everything here is defensive because the URL is a **signed** CDN link that may
 * have expired by the time it is shown (CONTRACT.md §4.3): the TTL is an hour and
 * the screen can sit on screen longer than that. A failure must therefore be
 * silent — a broken thumbnail is cosmetic, and a crash or an error banner over it
 * would be much worse.
 */
object CoverLoader {

    /**
     * Six entries, counted in bitmaps rather than bytes.
     *
     * `LruCache.maxSize` is `protected` in the Android class, so it can only be
     * set from inside the subclass and only before use — counting bytes would mean
     * a custom LRU for no benefit here. Six downsampled posters is the whole
     * working set: one result on screen plus a little history.
     */
    private const val MAX_ENTRIES = 6

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(20, java.util.concurrent.TimeUnit.SECONDS)
            .build()
    }

    private val executor = Executors.newFixedThreadPool(2)

    /** The main thread, so callbacks can touch views without knowing about it. */
    private val main = Handler(Looper.getMainLooper())

    private val cache = LruCache<String, Bitmap>(MAX_ENTRIES)

    /**
     * Bind [url] into [view], or hide the view when there is nothing to show.
     *
     * [tag] is set so a late callback for a previous result cannot paint over the
     * current one: results are re-resolved often, and a stale poster is worse than
     * no poster because it is confidently wrong.
     */
    fun load(view: ImageView, url: String?) {
        val tagKey = "cover_url"
        if (url.isNullOrBlank()) {
            view.tag = tagKey to null
            view.setImageDrawable(null)
            view.visibility = ImageView.GONE
            return
        }
        val wanted = tagKey to url
        view.tag = wanted

        cache.get(url)?.let { cached ->
            view.setImageBitmap(cached)
            view.visibility = ImageView.VISIBLE
            return
        }

        view.visibility = ImageView.GONE
        executor.execute {
            val bitmap = fetch(url)
            main.post {
                @Suppress("UNCHECKED_CAST")
                val current = view.tag as? Pair<String, String?>
                if (current?.second != url) return@post // superseded
                if (bitmap == null) {
                    view.visibility = ImageView.GONE
                } else {
                    view.setImageBitmap(bitmap)
                    view.visibility = ImageView.VISIBLE
                }
            }
        }
    }

    private fun fetch(url: String): Bitmap? = try {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", Contract.USER_AGENT)
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                null
            } else {
                val bytes = response.body?.bytes()
                // Decode downsampled: a 1280-wide poster does not need full memory
                // on a list that may hold a few of them.
                if (bytes == null || bytes.isEmpty()) {
                    null
                } else {
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                    val opts = BitmapFactory.Options().apply {
                        inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight)
                    }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                        ?.also { cache.put(url, it) }
                }
            }
        }
    } catch (e: IOException) {
        null
    } catch (e: IllegalStateException) {
        // A malformed or expired URL must not take the screen down.
        null
    }

    private fun sampleSize(width: Int, height: Int): Int {
        val counter = AtomicInteger(1)
        var w = width
        var h = height
        val target = 1024
        while (w > target || h > target) {
            counter.set(counter.get() * 2)
            w /= 2
            h /= 2
        }
        return counter.get()
    }
}
