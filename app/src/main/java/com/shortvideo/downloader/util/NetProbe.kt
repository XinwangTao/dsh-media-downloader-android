package com.shortvideo.downloader.util

import android.util.Log
import java.net.InetSocketAddress
import java.net.Socket
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Phone-side reachability probe.
 *
 * The project brief calls this out as a real risk: "手机侧网络 ≠ PC 侧". The PC
 * reaches the providers, but the phone is on its own Wi-Fi, its own DNS and
 * possibly its own carrier NAT — so before blaming the parser, check the hop.
 *
 * Deliberately TCP-connect only: it answers "can this device open a socket to
 * that host on 443" without spending a request on the providers' search API
 * (which the contract caps at 1 req/s and forbids hammering).
 */
object NetProbe {

    class HostResult(
        val host: String,
        val reachable: Boolean,
        val elapsedMs: Long,
        val detail: String,
    )

    private val HOSTS = listOf("xdown.app", "tikvideo.app", "dl.snapcdn.app")

    suspend fun run(): List<HostResult> = withContext(Dispatchers.IO) {
        HOSTS.map { host ->
            val t0 = System.currentTimeMillis()
            try {
                Socket().use { socket ->
                    socket.connect(InetSocketAddress(host, 443), 6000)
                    val ms = System.currentTimeMillis() - t0
                    HostResult(host, true, ms, "TCP 443 连接成功（${ms}ms）")
                }
            } catch (e: Exception) {
                val ms = System.currentTimeMillis() - t0
                val detail = "${e.javaClass.simpleName}: ${e.message ?: "连接失败"}"
                HostResult(host, false, ms, detail)
            }
        }.also { results ->
            // Also into logcat: the probe is evidence, and evidence that only
            // exists in a dialog is not evidence.
            results.forEach { Log.i(TAG, "probe ${it.host} reachable=${it.reachable} ${it.elapsedMs}ms ${it.detail}") }
        }
    }

    private const val TAG = "NetProbe"
}
