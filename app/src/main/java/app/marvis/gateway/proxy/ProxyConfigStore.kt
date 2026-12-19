package app.marvis.gateway.proxy

import android.content.Context
import app.marvis.gateway.marvis.MarvisCatalog
import app.marvis.gateway.security.CredentialCipher
import java.security.SecureRandom
import java.util.Base64

class ProxyConfigStore(context: Context) {
    private val preferences = context.getSharedPreferences("marvis_proxy", Context.MODE_PRIVATE)
    private val cipher = CredentialCipher()

    fun apiKey(): String {
        val saved = cipher.decrypt(preferences.getString("api_key", "").orEmpty())
        if (saved.isNotBlank()) return saved
        return regenerateApiKey()
    }

    fun regenerateApiKey(): String {
        val bytes = ByteArray(24)
        SecureRandom().nextBytes(bytes)
        val key = "mv-" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        preferences.edit().putString("api_key", cipher.encrypt(key)).apply()
        return key
    }

    fun lanEnabled(): Boolean = preferences.getBoolean("lan", false)

    fun setLanEnabled(enabled: Boolean) {
        preferences.edit().putBoolean("lan", enabled).apply()
    }

    fun model(): String {
        val saved = preferences.getString("model", DEFAULT_MODEL).orEmpty()
        // 旧版本保存过 main-auto / 数组下标 / marvis 前缀，统一迁移到当前目录 ID。
        return MarvisCatalog.find(saved)?.id ?: DEFAULT_MODEL
    }

    fun setModel(model: String) {
        preferences.edit().putString("model", model.trim()).apply()
    }

    fun firstLineMode(): FirstLineMode = runCatching {
        FirstLineMode.valueOf(preferences.getString("first_line_mode", FirstLineMode.BLOCKED.name)!!)
    }.getOrDefault(FirstLineMode.BLOCKED)

    fun setFirstLineMode(mode: FirstLineMode) {
        preferences.edit().putString("first_line_mode", mode.name).apply()
    }

    fun firstLine(): String = preferences.getString("first_line", "").orEmpty()

    fun setFirstLine(text: String) {
        preferences.edit().putString("first_line", text.trim()).apply()
    }

    /** 是否把请求 / 响应正文片段写进运行日志（只存本机，截断 1.5KB）。 */
    fun logBodies(): Boolean = preferences.getBoolean("log_bodies", true)

    fun setLogBodies(enabled: Boolean) {
        preferences.edit().putBoolean("log_bodies", enabled).apply()
    }

    fun options(): ProxyOptions = ProxyOptions(
        model = model(),
        firstLineMode = firstLineMode(),
        firstLine = firstLine(),
    )

    companion object {
        const val DEFAULT_PORT = 8787
        val DEFAULT_MODEL: String = MarvisCatalog.defaultModel.id
    }
}