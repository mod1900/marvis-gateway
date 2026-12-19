package app.marvis.gateway.marvis

/**
 * 腾讯 Marvis（马维斯）网关协议常量。
 *
 * 上游只有一个域名：`yybadaccess.3g.qq.com`
 *  - `/v1/chat/completions` OpenAI 兼容推理接口，只要 Ual-Access-* 头，不要签名
 *  - `marvis_client_login/…` QQ / 微信 OAuth 与续期
 *  - `v3/…` 业务接口（额度），要 md5 签名
 */
object MarvisConfig {
    const val BASE = "https://yybadaccess.3g.qq.com"

    const val CHAT_PATH = "/v1/chat/completions"
    const val LOGIN_PATH = "/marvis_client_login/marvis_oauth"
    const val REFRESH_PATH = "/marvis_client_login/marvis_refresh_token"
    const val USER_INFO_PATH = "/marvis_client/marvis_get_user_info"
    const val WALLET_PATH = "/v3/marvis_get_wallet"

    const val QQ_AUTHORIZE = "https://graph.qq.com/oauth2.0/authorize"
    const val WX_AUTHORIZE = "https://open.weixin.qq.com/connect/qrconnect"

    const val QQ_APP_ID = "1903794758"
    const val WX_APP_ID = "wxb650708317d56f88"

    const val BUSINESS_ID = "marvis_client"

    /** v3 业务接口签名用的 accessKey —— 明文写在 Marvis 渲染层里，不是密钥 */
    const val ACCESS_KEY = "fpzkeTlcGLVP37qiOWd29MyaOqaJYxMi"

    /** 模型网关的准入 UA，换成浏览器 UA 会被风控 */
    const val CLIENT_UA = "AsyncOpenAI/Python 2.32.0"

    const val BROWSER_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Marvis/1.60.3300.408 Chrome/152.0.7977.130 Electron/44.7.0 Safari/537.36"

    const val CLIENT_VERSION = "1.60.3300.765"
    const val OS_VERSION = "Windows-10-10.0.26200"

    /** 官方客户端 MarvisAgent 1.60.3400.795 实测值（MarvisExt 用这一组） */
    const val CLIENT_AGENT_VERSION = "1.60.3400.795"
    const val CLIENT_OS_VERSION = "Windows-10-10.0.19045"

    /**
     * 对话链路的 `Ual-Access-Login-Type`。
     *
     * 客户端在这里固定发 6（PC 客户端），和加号时的 QC(1) / WX(2) 不是一个维度。
     */
    const val CHAT_LOGIN_TYPE = "6"

    /** 上游内容过滤拦 system 首行时用的兜底句（不含任何 agent 产品名） */
    const val FALLBACK_FIRST_LINE = "你是运行在开发者终端里的编程助手"
}

enum class LoginType(val code: String, val oauth: String, val label: String) {
    QQ("1", "QC", "QQ"),
    WECHAT("2", "WX", "微信");

    companion object {
        fun from(raw: String?): LoginType {
            val value = raw?.trim()?.uppercase().orEmpty()
            return if (value == "2" || value.startsWith("WX")) WECHAT else QQ
        }
    }
}

data class MarvisAccount(
    val openid: String,
    val guid: String,
    val loginType: LoginType,
    val nickname: String? = null,
    val avatar: String? = null,
) {
    fun maskedOpenid(): String =
        if (openid.length <= 10) openid else openid.take(4) + "…" + openid.takeLast(4)
}

data class MarvisTokens(
    val openid: String,
    val accessToken: String,
    val refreshToken: String,
    val expiresAt: Long,
    val loginType: LoginType,
    val guid: String,
    val nickname: String? = null,
    val avatar: String? = null,
)

data class MarvisWallet(
    val total: Long = 0,
    val used: Long = 0,
    val available: Long = 0,
    val frozen: Long = 0,
) {
    val ratio: Float
        get() = if (total <= 0) 0f else (used.toFloat() / total).coerceIn(0f, 1f)
}