package ai.opencode.app

import java.net.URLDecoder

/**
 * ByteWorld：桌面手机网关信息（`mobile_gateway` 的 `https://<route>.<host>` + Bearer token）。
 *
 * 来源：桌面配对链接 `/auth/connect/<code>?gw=<url-encoded>&gt=<token>`，或配对二维码 JSON
 * `{"code":..,"urls":[..],"gateway":{"url":..,"token":..}}`。配对文本进入 [captureFromPairingText]
 * 即抓出网关地址/口令，供「任务」页的 TasksGatewayClient 使用；旧版配对链接（无 gw/gt）保持为空。
 */
object ByteWorldGateway {
    @Volatile var url: String? = null
    @Volatile var token: String? = null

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
