package com.aoying.monitor.network

import com.aoying.monitor.BuildConfig
import com.aoying.monitor.data.AppRepository
import com.google.gson.Gson
import com.google.gson.JsonParser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * 仅管理员版（BuildConfig.IS_ADMIN_BUILD == true）启用的局域网数据同步出口：
 * 监听 0.0.0.0:18787，供连着手机热点的电脑 web-radar 主动拉取复盘卡片并回传 ACK 确认。
 * 零防火墙配置、零 IP 变动烦恼（电脑自动连手机热点默认网关）。
 */
class MobileBridgeServer(
    private val repo: AppRepository,
    private val scope: CoroutineScope
) {
    private val gson = Gson()
    private var serverSocket: ServerSocket? = null
    private var acceptJob: Job? = null

    fun start() {
        if (!BuildConfig.IS_ADMIN_BUILD) return
        if (acceptJob?.isActive == true) return
        acceptJob = scope.launch(Dispatchers.IO) {
            runCatching {
                val ss = ServerSocket(PORT, 16, InetAddress.getByName("0.0.0.0")).apply {
                    reuseAddress = true
                }
                serverSocket = ss
                while (isActive && !ss.isClosed) {
                    val client = runCatching { ss.accept() }.getOrNull() ?: break
                    launch(Dispatchers.IO) { handleClient(client) }
                }
            }
        }
    }

    fun stop() {
        acceptJob?.cancel()
        acceptJob = null
        runCatching { serverSocket?.close() }
        serverSocket = null
    }

    private fun handleClient(socket: Socket) {
        socket.use { s ->
            s.soTimeout = 4000
            val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.UTF_8))
            val requestLine = reader.readLine() ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val path = parts[1].substringBefore("?")

            val headers = HashMap<String, String>()
            var contentLength = 0
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    val k = line.substring(0, colon).trim().lowercase()
                    val v = line.substring(colon + 1).trim()
                    headers[k] = v
                    if (k == "content-length") {
                        contentLength = v.toIntOrNull() ?: 0
                    }
                }
            }

            if (headers["x-bridge-token"] != BRIDGE_TOKEN) {
                writeResponse(s, 401, """{"ok":false,"error":"unauthorized"}""")
                return
            }

            val body = if (contentLength > 0 && contentLength <= 262_144) {
                val buf = CharArray(contentLength)
                var readTotal = 0
                while (readTotal < contentLength) {
                    val n = reader.read(buf, readTotal, contentLength - readTotal)
                    if (n <= 0) break
                    readTotal += n
                }
                String(buf, 0, readTotal)
            } else ""

            when {
                method == "GET" && path == "/bridge/ping" -> {
                    val resp = mapOf(
                        "ok" to true,
                        "app" to "ganxi-admin",
                        "version" to BuildConfig.VERSION_NAME,
                        "reviewCount" to repo.altReviews.value.size
                    )
                    writeResponse(s, 200, gson.toJson(resp))
                }

                method == "GET" && path == "/bridge/pull" -> {
                    val cutoff = System.currentTimeMillis() - 48L * 3600L * 1000L
                    val syncedSet = repo.syncedReviewIds.value
                    val queuedShadowIds = repo.shadowManualSyncIds.value

                    fun toPayload(r: com.aoying.monitor.model.AltSignalReview, engineVer: String) = mapOf(
                        "id" to r.id,
                        "symbol" to r.symbol,
                        "exchange" to r.exchange,
                        "strategy" to r.strategy.name,
                        "score" to r.score,
                        "entryPrice" to r.entryPrice,
                        "maxHighPrice" to r.maxHighPrice,
                        "lastPrice" to r.lastPrice,
                        "change24hPct" to r.change24hPct,
                        "adviceText" to r.adviceText,
                        "tagsSummary" to r.tagsSummary,
                        "tier" to (r.tier.ifBlank { "A" }),
                        "engineVersion" to engineVer,
                        "createdAt" to r.createdAt,
                        "synced" to syncedSet.contains(r.id)
                    )

                    // 主胜率复盘（v2_main）：默认自动传输
                    val mainReviews = repo.altReviews.value
                        .filter { it.createdAt >= cutoff }
                        .map { toPayload(it, it.engineVersion.ifBlank { "v2_main" }) }

                    // 原胜率复盘（v1_shadow）：仅传输用户手动点击「一键传输」加入队列的记录
                    val shadowReviews = if (queuedShadowIds.isNotEmpty()) {
                        repo.altShadowReviews.value
                            .filter { it.createdAt >= cutoff && queuedShadowIds.contains(it.id) }
                            .map { toPayload(it, "v1_shadow") }
                    } else emptyList()

                    val resp = mapOf(
                        "ok" to true,
                        "version" to BuildConfig.VERSION_NAME,
                        "reviews" to (mainReviews + shadowReviews)
                    )
                    writeResponse(s, 200, gson.toJson(resp))
                }

                method == "POST" && path == "/bridge/ack" -> {
                    val ids = mutableListOf<Long>()
                    runCatching {
                        val obj = JsonParser.parseString(body).asJsonObject
                        val arr = obj.getAsJsonArray("ids")
                        if (arr != null) {
                            for (el in arr) {
                                ids.add(el.asLong)
                            }
                        }
                    }
                    if (ids.isNotEmpty()) {
                        repo.markReviewsSynced(ids)
                    }
                    writeResponse(s, 200, """{"ok":true,"acked":${ids.size}}""")
                }

                else -> writeResponse(s, 404, """{"ok":false,"error":"not_found"}""")
            }
        }
    }

    private fun writeResponse(socket: Socket, code: Int, jsonBody: String) {
        val bytes = jsonBody.toByteArray(Charsets.UTF_8)
        val statusText = when (code) {
            200 -> "OK"
            401 -> "Unauthorized"
            else -> "Not Found"
        }
        val out = OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8)
        out.write("HTTP/1.1 $code $statusText\r\n")
        out.write("Content-Type: application/json; charset=utf-8\r\n")
        out.write("Content-Length: ${bytes.size}\r\n")
        out.write("Connection: close\r\n\r\n")
        out.write(jsonBody)
        out.flush()
    }

    companion object {
        const val PORT = 18787
        const val BRIDGE_TOKEN = "aoying-admin-2026"
    }
}
