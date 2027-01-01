package ai.opencode.app

import android.util.Base64
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 公网 6 位配对码会合（非同局域网、首次打开 App 只输 6 位码的配对路径）。
 *
 * 桌面端（btweditor-opencode `chat/mobile_gateway.rs`）每次生成 6 位配对码时，会把
 * 「码 → 网关公网地址（OpenTunnel https）+ 过期时间」用**由 6 位码派生的 AES-256-GCM 密钥**密封，
 * 发布到免费公共公告板（默认 ntfy.sh）。手机只凭 6 位码算出同一个 topic 与密钥 → 拉取公告 → 解密出
 * 网关地址 → 再经公网隧道 `POST /api/mobile/pair/claim` 兑换 token（一次性、5 分钟有效）。
 *
 * 两端算法必须逐字节一致：
 *   topic = "btw-pair-v1-" + hex(sha256("btw-pair-topic-v1:" + code))[..24]
 *   key   = sha256("btw-pair-key-v1:" + code)
 *   wire  = standard_base64(nonce[12] || AES-256-GCM(ciphertext+tag))，明文 {"v":1,"url":..,"exp":<unix_ms>}
 */
object PairingRendezvous {
    /** 公共公告板地址（桌面端默认同一个；可用桌面端环境变量 BTW_MOBILE_RENDEZVOUS 改）。 */
    const val BASE_URL = "https://ntfy.sh"

    private val http = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .build()

    private fun sha256(text: String): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))

    /** 6 位码 → 公告板 topic。 */
    fun topic(code: String): String {
        val h = sha256("btw-pair-topic-v1:${code.trim()}")
        return "btw-pair-v1-" + h.take(12).joinToString("") { "%02x".format(it) }
    }

    /**
     * 解密一条公告；成功且未过期返回 (网关地址, 过期 unix 毫秒)，否则 null。
     * 码不对/密文被篡改时 GCM 校验失败，doFinal 抛 AEADBadTagException → 返回 null。
     */
    fun open(code: String, sealedBase64: String): Pair<String, Long>? = runCatching {
        val wire = Base64.decode(sealedBase64.trim(), Base64.DEFAULT)
        if (wire.size < 12 + 16 + 2) return@runCatching null
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(sha256("btw-pair-key-v1:${code.trim()}"), "AES"),
            GCMParameterSpec(128, wire, 0, 12),
        )
        val plain = cipher.doFinal(wire, 12, wire.size - 12)
        val o = JSONObject(String(plain, Charsets.UTF_8))
        val url = o.optString("url").trim().trimEnd('/')
        val exp = o.optLong("exp")
        if (o.optInt("v") != 1 || url.isEmpty() || exp <= System.currentTimeMillis()) null else Pair(url, exp)
    }.getOrNull()

    /**
     * 用 6 位码向公共公告板查询桌面发布的网关地址（poll 模式一次性拉取该 topic 的历史消息，新的在前）。
     * 没有公告 / 已过期 / 网络失败都返回 null（调用方继续走其他兜底）。
     */
    fun resolveGatewayUrl(code: String): String? = runCatching {
        val url = "${BASE_URL.trimEnd('/')}/${topic(code)}/json?poll=1&since=all"
        val req = Request.Builder().url(url).build()
        http.newCall(req).execute().use { r ->
            if (!r.isSuccessful) return@runCatching null
            val body = r.body?.string() ?: return@runCatching null
            // ntfy poll 返回 NDJSON：每行一个事件对象；只认 event=message，逐条尝试解密（倒序=最新优先）。
            for (line in body.lineSequence().filter { it.isNotBlank() }.toList().asReversed()) {
                val obj = runCatching { JSONObject(line) }.getOrNull() ?: continue
                if (obj.optString("event") != "message") continue
                val msg = obj.optString("message")
                if (msg.isBlank()) continue
                open(code, msg)?.let { return@runCatching it.first }
            }
            null
        }
    }.getOrNull()
}
