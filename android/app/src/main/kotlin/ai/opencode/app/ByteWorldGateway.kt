package ai.opencode.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.net.URLDecoder

/**
 * ByteWorld：桌面手机网关信息（`mobile_gateway` 的 `https://<route>.<host>` + Bearer token）。
 *
 * 来源：桌面配对链接 `/auth/connect/<code>?gw=<url-encoded>&gt=<token>`，或配对二维码 JSON
 * `{"code":..,"urls":[..],"gateway":{"url":..,"token":..}}`。配对文本进入 [captureFromPairingText]
 * 即抓出网关地址/口令；在任务页输入 6 位配对码经局域网 UDP 发现后也写入这里。
 * 状态用 Compose state，保存后界面即时重组；并持久化到 SharedPreferences，App 重启/重装更新后免重配对。
 */
object ByteWorldGateway {
    private var urlState by mutableStateOf<String?>(null)
    private var tokenState by mutableStateOf<String?>(null)
    private var loaded = false

    private val prefs: android.content.SharedPreferences? by lazy {
        runCatching {
            val app = Class.forName("android.app.ActivityThread")
                .getMethod("currentApplication")
                .invoke(null) as android.content.Context
            app.getSharedPreferences("byteworld_gateway", android.content.Context.MODE_PRIVATE)
        }.getOrNull()
    }

    private fun ensureLoaded() {
        if (loaded) return
        loaded = true
        val p = prefs ?: return
        if (urlState == null) urlState = p.getString("url", null)
        if (tokenState == null) tokenState = p.getString("token", null)
    }

    private fun persist() {
        val p = prefs ?: return
        runCatching { p.edit().putString("url", urlState).putString("token", tokenState).apply() }
    }

    var url: String?
        get() { ensureLoaded(); return urlState }
        set(v) { urlState = v; persist() }
    var token: String?
        get() { ensureLoaded(); return tokenState }
        set(v) { tokenState = v; persist() }

    val isReady: Boolean get() = !url.isNullOrBlank() && !token.isNullOrBlank()

    /** 手动设置（任务页「网关未配置」表单用）。 */
    fun setManual(gatewayUrl: String, gatewayToken: String) {
        url = gatewayUrl.trim().trimEnd('/')
        token = gatewayToken.trim()
    }

    fun captureFromPairingText(text: String) {
        val raw = text.trim()
        val gw = Regex("""[?&]gw=([^&#\s]+)""").find(raw)
        val gt = Regex("""[?&]gt=([^&#\s]+)""").find(raw)
        if (gw != null && gt != null) {
            url = URLDecoder.decode(gw.groupValues[1].replace("+", "%2B"), "UTF-8")
            token = URLDecoder.decode(gt.groupValues[1].replace("+", "%2B"), "UTF-8")
            return
        }
        // 二维码 JSON：{"...","gateway":{"url":"...","token":"..."}}
        val block = Regex(""""gateway"\s*:\s*\{[^}]*\}""").find(raw) ?: return
        Regex(""""url"\s*:\s*"([^"]+)"""").find(block.value)?.let { url = it.groupValues[1] }
        Regex(""""token"\s*:\s*"([^"]+)"""").find(block.value)?.let { token = it.groupValues[1] }
    }
}