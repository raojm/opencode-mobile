package ai.opencode.app

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** ByteWorld 桌面统一任务目录（GET /api/mobile/catalog）。 */
data class GatewayModel(
    val id: String, val name: String, val provider: String, val reasoning: Boolean,
    val cost: String, val variants: List<String>, val defaultVariant: String,
)

data class GatewayExecutor(
    val id: String, val label: String, val source: String, val defaultOnly: Boolean,
    val models: List<GatewayModel>,
)

data class TaskEvent(val kind: String, val text: String, val title: String, val name: String, val id: String, val input: String, val at: Long)

data class TaskTurn(
    val id: String, val prompt: String,
    val executor: String, val executorLabel: String,
    val model: String, val modelLabel: String,
    val status: String, val progress: String, val resultText: String, val error: String,
    val events: List<TaskEvent>,
) {
    val busy: Boolean get() = status == "running" || status == "queued"
}

data class TaskThread(
    val id: String, val remoteId: String, val title: String, val updatedAt: Long,
    val turns: List<TaskTurn>,
)

/**
 * ByteWorld 手机端任务网关客户端（桌面 mobile_gateway 的 HTTP JSON 接口，Bearer token）。
 * 网关地址/口令来自配对时抓到的 [ByteWorldGateway]。
 */
object TasksGatewayClient {
    private const val TAG = "ByteWorldPair"

    /** 最近一次请求失败原因（显示在任务页红色提示里）。 */
    @Volatile var lastError: String? = null

    private val http = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()
    private val ioExec = java.util.concurrent.Executors.newCachedThreadPool()
    private fun <T> io(block: () -> T): T = ioExec.submit(block).get()
    private val jsonType = "application/json; charset=utf-8".toMediaType()

    /** 把底层异常转成用户能看懂的一句话（避免把 java.net.SocketTimeoutException: failed to connect to … 整段甩到界面上）。 */
    private fun friendlyError(t: Throwable): String = when (t) {
        is java.net.SocketTimeoutException -> "连接超时（网络慢或电脑端离线）"
        is java.net.ConnectException -> "连接失败（电脑端可能已离线）"
        is java.net.UnknownHostException -> "域名解析失败，请检查网络"
        is javax.net.ssl.SSLException -> "安全连接失败，请重试"
        else -> {
            val m = t.message ?: t.javaClass.simpleName
            when {
                m.contains("unexpected end of stream", true) || m.contains("ResponseEnded", true) ||
                    m.contains("Connection reset", true) || m.contains("Broken pipe", true) ||
                    m.contains("unexpected end of file", true) -> "连接中断（公共隧道抖动，正在重试）"
                else -> m.take(120)
            }
        }
    }

    private fun authed(path: String): Request.Builder? {
        val base = ByteWorldGateway.url?.trim()?.trimEnd('/') ?: return null
        val tok = ByteWorldGateway.token ?: return null
        return Request.Builder().url(base + path).header("Authorization", "Bearer $tok")
    }

    /** 桌面 5 个执行器及其实时模型清单（含 cost 倍率）。 */
    fun catalog(): List<GatewayExecutor>? = io { runCatching {
        val b = authed("/api/mobile/catalog")?.get()?.build() ?: return@runCatching null
        http.newCall(b).execute().use { r ->
            if (!r.isSuccessful) return@runCatching null
            val root = JSONObject(r.body?.string() ?: return@runCatching null)
            val arr = root.optJSONArray("executors") ?: JSONArray()
            (0 until arr.length()).map { i ->
                val e = arr.getJSONObject(i)
                val ms = e.optJSONArray("models") ?: JSONArray()
                GatewayExecutor(
                    id = e.optString("id"), label = e.optString("label"), source = e.optString("source"),
                    defaultOnly = e.optBoolean("defaultOnly", false),
                    models = (0 until ms.length()).map { j ->
                        val m = ms.getJSONObject(j)
                        val vs = m.optJSONArray("variants") ?: JSONArray()
                        GatewayModel(
                            id = m.optString("id"), name = m.optString("name"), provider = m.optString("provider"),
                            reasoning = m.optBoolean("reasoning", false), cost = m.optString("cost"),
                            variants = (0 until vs.length()).map { vs.optString(it) },
                            defaultVariant = m.optString("default_variant"),
                        )
                    },
                )
            }
        }
    }.onFailure { lastError = friendlyError(it) }.getOrNull() }

    /** 手机端统一任务线程快照（含每个 turn 的执行 Agent/模型标签、状态、过程 events、结果、错误）。 */
    fun threads(): List<TaskThread>? = io { runCatching {
        val b = authed("/api/mobile/threads")?.get()?.build() ?: return@runCatching null
        http.newCall(b).execute().use { r ->
            if (!r.isSuccessful) { lastError = "HTTP ${r.code}"; return@runCatching null }
            val root = JSONObject(r.body?.string() ?: return@runCatching null)
            val arr = root.optJSONArray("threads") ?: JSONArray()
            (0 until arr.length()).map { i -> parseThread(arr.getJSONObject(i)) }
        }
    }.onFailure { lastError = friendlyError(it) }.getOrNull() }

    /** 新建任务（threadId 为空）或在同一线程追问/切换 agent+模型（threadId 非空）。成功返回线程远程 id（用于立即打开详情），失败 null。 */
    fun dispatch(threadId: String?, title: String, executor: String, model: String, prompt: String): String? = io { runCatching {
        val body = JSONObject().apply {
            if (!threadId.isNullOrBlank()) put("thread_id", threadId)
            if (title.isNotBlank()) put("title", title)
            put("executor", executor)
            put("model", model)
            put("prompt", prompt)
        }.toString()
        val b = authed("/api/mobile/turns")?.post(body.toRequestBody(jsonType))?.build() ?: return@runCatching null
        http.newCall(b).execute().use { r ->
            if (!r.isSuccessful) { lastError = "HTTP ${r.code}"; return@runCatching null }
            val root = runCatching { JSONObject(r.body?.string() ?: "{}") }.getOrNull() ?: JSONObject()
            if (!root.optBoolean("ok", true)) return@runCatching null
            // 响应 thread_id 是远程 id（mt…），快照里的 remote_id 与之一致，可直接用作打开详情的 key；缺省返回 ""（成功但不知道 id）。
            root.optString("thread_id").ifBlank { root.optString("id") }
        }
    }.onFailure { lastError = friendlyError(it) }.getOrNull() }

    fun cancel(turnId: String): Boolean = io { runCatching {
        val b = authed("/api/mobile/turns/$turnId/cancel")?.post(ByteArray(0).toRequestBody(null))?.build() ?: return@runCatching false
        http.newCall(b).execute().use { it.isSuccessful }
    }.getOrDefault(false) }

    /** 用 6 位数字配对码向桌面网关兑换 {url, token}（一次性，无需 Bearer）。成功后写入 ByteWorldGateway。 */
    fun claim(baseUrl: String, code: String): Boolean = io {
        runCatching {
            val base = baseUrl.trim().trimEnd('/')
            if (base.isEmpty()) return@runCatching false
            val body = JSONObject().put("code", code.trim()).toString()
            val req = Request.Builder().url("$base/api/mobile/pair/claim").post(body.toRequestBody(jsonType)).build()
            http.newCall(req).execute().use { r ->
                val text = r.body?.string() ?: ""
                if (!r.isSuccessful) {
                    // 桌面 claim 端点防护：错码过多自动作废 / 滑动窗口限速（429）→ 给出可操作的中文提示。
                    val err = runCatching { JSONObject(text).optString("error") }.getOrDefault("")
                    lastError = when (err) {
                        "code_voided" -> "配对码错误次数过多已作废，请在电脑端刷新 6 位配对码后重试（HTTP ${r.code}）"
                        "rate_limited" -> "尝试次数过多，请稍等片刻再试，或在电脑端刷新 6 位配对码（HTTP ${r.code}）"
                        else -> "HTTP ${r.code}"
                    }
                    return@runCatching false
                }
                val root = JSONObject(text)
                val gw = root.optJSONObject("gateway") ?: return@runCatching false
                val u = gw.optString("url"); val tk = gw.optString("token")
                if (u.isBlank() || tk.isBlank()) return@runCatching false
                ByteWorldGateway.setManual(u, tk)
                true
            }
        }.onFailure { lastError = friendlyError(it) }.getOrDefault(false)
    }

    /**
     * 6 位配对码配对（按顺序尝试三条路径）：
     * 1) 同局域网：UDP 广播 6 位码到 48321 → 桌面回端口 → http://<来源IP>:<端口>/api/mobile/pair/claim；
     * 2) 公网会合（[PairingRendezvous]）：仅凭 6 位码从公共公告板解出桌面网关的 OpenTunnel 公网地址 → claim。
     *    非同局域网、且是首次打开 App（没有任何历史网关信息）时走这条；
     * 3) 兜底：会合服务不可达时，用上次配对保存的网关地址直接 claim（一次性新码）。
     */
    fun discoverAndClaim(code: String): Boolean = io {
        runCatching {
            val clean = code.trim()
            if (clean.length != 6 || clean.any { !it.isDigit() }) { lastError = "配对码应为 6 位数字"; return@runCatching false }
            lastError = null
            // 先记下上次配对过的网关地址（经 OpenTunnel 公网可达），用于 UDP 发现不到时的跨网络兜底。
            val lastKnownUrl = ByteWorldGateway.url
            val sock = java.net.DatagramSocket()
            sock.soTimeout = 400
            sock.broadcast = true
            val msg = "{\"code\":\"$clean\"}".toByteArray(Charsets.UTF_8)
            for (t in listOf("255.255.255.255", "127.0.0.1")) {
                try { sock.send(java.net.DatagramPacket(msg, msg.size, java.net.InetAddress.getByName(t), 48321)) } catch (_: Exception) {}
            }
            var claimed = false
            var via = ""
            val deadline = System.currentTimeMillis() + 1800
            val buf = ByteArray(1024)
            while (System.currentTimeMillis() < deadline && !claimed) {
                val pkt = java.net.DatagramPacket(buf, buf.size)
                try { sock.receive(pkt) } catch (_: java.net.SocketTimeoutException) { continue } catch (_: Exception) { break }
                val text = String(pkt.data, 0, pkt.length, Charsets.UTF_8)
                val port = Regex("\"port\"\\s*:\\s*(\\d+)").find(text)?.groupValues?.get(1)?.toIntOrNull() ?: continue
                val ip = pkt.address.hostAddress ?: continue
                val base = if (ip.contains(':')) "http://[$ip]:$port" else "http://$ip:$port"
                if (claim(base, clean)) { claimed = true; via = "lan-udp $base" }
            }
            sock.close()
            if (!claimed) android.util.Log.i(TAG, "code=$clean LAN UDP discovery miss (no desktop reply) → try public rendezvous")
            // 非同局域网 / 首次打开：用 6 位码向公网会合公告板查桌面的公网网关地址（ntfy 公告 → AES-GCM 解密）。
            if (!claimed) {
                val gwUrl = PairingRendezvous.resolveGatewayUrl(clean)
                if (!gwUrl.isNullOrBlank()) {
                    android.util.Log.i(TAG, "code=$clean rendezvous resolved gateway=$gwUrl → claim")
                    if (claim(gwUrl, clean)) { claimed = true; via = "rendezvous $gwUrl" }
                    else if (lastError?.startsWith("HTTP ") == true) {
                        lastError = "已找到电脑端，但配对码无效或已过期（${lastError}），请在电脑端重新生成 6 位码"
                    }
                } else {
                    android.util.Log.i(TAG, "code=$clean rendezvous miss (no valid announcement)")
                }
            }
            // 兜底：会合查询不到时，用上次配对过的网关地址（OpenTunnel 公网隧道）直接 claim 新的 6 位码。
            if (!claimed && !lastKnownUrl.isNullOrBlank()) {
                android.util.Log.i(TAG, "code=$clean try last-known gateway=$lastKnownUrl → claim")
                if (claim(lastKnownUrl, clean)) { claimed = true; via = "last-known $lastKnownUrl" }
            }
            if (claimed) android.util.Log.i(TAG, "code=$clean claim ok via=$via")
            if (!claimed && lastError == null) lastError = "未找到电脑端网关：请确认电脑端已显示新的 6 位配对码，且手机网络可访问互联网（同一 Wi-Fi 或外网均可）"
            claimed
        }.onFailure { lastError = friendlyError(it) }.getOrDefault(false)
    }

    private fun parseThread(o: JSONObject): TaskThread {
        val ts = o.optJSONArray("turns") ?: JSONArray()
        return TaskThread(
            id = o.optString("remote_id").ifBlank { o.optString("id") },
            remoteId = o.optString("remote_id"),
            title = o.optString("title"),
            updatedAt = o.optLong("updated_at"),
            turns = (0 until ts.length()).map { i -> parseTurn(ts.getJSONObject(i)) },
        )
    }

    private fun parseTurn(o: JSONObject): TaskTurn {
        val es = o.optJSONArray("events") ?: JSONArray()
        return TaskTurn(
            id = o.optString("remote_id").ifBlank { o.optString("id") },
            prompt = o.optString("prompt"),
            executor = o.optString("executor"),
            executorLabel = o.optString("executor_label").ifBlank { o.optString("executor") },
            model = o.optString("model"),
            modelLabel = o.optString("model_label").ifBlank { o.optString("model") },
            status = o.optString("status"),
            progress = o.optString("progress"),
            resultText = o.optString("result_text"),
            error = o.optString("error"),
            events = (0 until es.length()).map { i ->
                val e = es.getJSONObject(i)
                TaskEvent(
                    kind = e.optString("kind"), text = e.optString("text"), title = e.optString("title"),
                    name = e.optString("name"), id = e.optString("id"), input = e.optString("input"), at = e.optLong("at"),
                )
            },
        )
    }
}
