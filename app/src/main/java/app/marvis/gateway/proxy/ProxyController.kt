package app.marvis.gateway.proxy

import android.content.Context
import app.marvis.gateway.marvis.BeaconTicket
import app.marvis.gateway.marvis.MarvisAccountManager
import app.marvis.gateway.marvis.MarvisCatalog
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.IOException

enum class ProxyPhase { STOPPED, STARTING, RUNNING, ERROR }

data class ProxyStatus(
    val phase: ProxyPhase = ProxyPhase.STOPPED,
    val port: Int = ProxyConfigStore.DEFAULT_PORT,
    val lan: Boolean = false,
    val apiKey: String = "",
    val model: String = ProxyConfigStore.DEFAULT_MODEL,
    val requestCount: Int = 0,
    val startedAt: Long = 0L,
    val message: String? = null,
) {
    val address: String
        get() = "http://127.0.0.1:$port/v1"

    val lanAddress: String
        get() = "http://<本机局域网 IP>:$port/v1"

    val modelName: String
        get() = MarvisCatalog.displayName(model)
}

class ProxyController private constructor(context: Context) {
    private val appContext = context.applicationContext
    private val config = ProxyConfigStore(appContext)
    private val accounts = MarvisAccountManager.get(appContext)

    private val _status = MutableStateFlow(
        ProxyStatus(
            apiKey = config.apiKey(),
            lan = config.lanEnabled(),
            model = config.model(),
        ),
    )
    val status: StateFlow<ProxyStatus> = _status.asStateFlow()

    private var server: ProxyServer? = null

    @Synchronized
    fun start() {
        if (server != null) {
            _status.value = _status.value.copy(phase = ProxyPhase.RUNNING, message = null)
            return
        }
        _status.value = _status.value.copy(phase = ProxyPhase.STARTING, message = null)
        val lan = config.lanEnabled()
        val key = config.apiKey()
        val host = if (lan) "0.0.0.0" else "127.0.0.1"
        var lastError: IOException? = null
        for (offset in 0 until 8) {
            val port = ProxyConfigStore.DEFAULT_PORT + offset
            try {
                val candidate = ProxyServer(
                    hostname = host,
                    port = port,
                    apiKeyProvider = { config.apiKey() },
                    accountProvider = { accounts.account() },
                    accessTokenProvider = { accounts.validAccessToken() },
                    onAuthRejected = { accounts.invalidateAccess() },
                    optionsProvider = { config.options() },
                    onRequest = {
                        _status.update { it.copy(requestCount = it.requestCount + 1) }
                    },
                    onError = { message ->
                        ProxyLog.error("网关", message)
                        _status.update { it.copy(message = message) }
                    },
                    logBodiesProvider = { config.logBodies() },
                    isRiskBlocked = { accounts.isRiskBlocked(it) },
                    onRiskBlocked = { accounts.markRiskBlocked(it) },
                    switchToNextHealthy = { accounts.switchToNextHealthyAccount(it) != null },
                )
                // 5 秒读超时对慢速移动网络下的流式请求体偏短，放宽到 15 秒。
                candidate.start(15_000, false)
                server = candidate
                ProxyLog.ok("服务", "已启动 $host:$port")
                warmUp()
                _status.value = ProxyStatus(
                    phase = ProxyPhase.RUNNING,
                    port = port,
                    lan = lan,
                    apiKey = key,
                    model = config.model(),
                    requestCount = 0,
                    startedAt = System.currentTimeMillis(),
                )
                return
            } catch (error: IOException) {
                lastError = error
            } catch (error: Exception) {
                lastError = IOException(error.message, error)
                break
            }
        }
        server = null
        val detail = lastError?.message
        ProxyLog.error("服务", "启动失败：端口被占用${if (detail.isNullOrBlank()) "" else "（$detail）"}")
        _status.value = _status.value.copy(
            phase = ProxyPhase.ERROR,
            message = "端口被占用，无法启动本地服务${lastError?.message?.let { "（$it）" } ?: ""}",
        )
    }

    @Synchronized
    fun stop() {
        val wasRunning = server != null
        server?.shutdown()
        server = null
        if (wasRunning) ProxyLog.info("服务", "已停止")
        _status.value = _status.value.copy(
            phase = ProxyPhase.STOPPED,
            message = null,
            requestCount = 0,
            startedAt = 0L,
        )
    }

    fun isRunning(): Boolean = server != null

    /**
     * 预热：把 1.6MB 的 `libqimei.so` 在后台先加载好。
     *
     * 放在这里而不是第一次请求里，是为了避免「第一条消息」多等一次库加载，
     * 同时把加载失败提前暴露到日志里（而不是等到用户发消息才 503）。
     */
    private fun warmUp() {
        Thread({
            val ok = runCatching { BeaconTicket.warmUp() }.isSuccess
            if (ok) {
                ProxyLog.info("票据", "QIMEI SDK 已就绪")
            } else {
                ProxyLog.warn("票据", BeaconTicket.status())
            }
        }, "marvis-warmup").apply { isDaemon = true }.start()
    }

    fun setLan(enabled: Boolean) {
        config.setLanEnabled(enabled)
        if (isRunning()) {
            stop()
            start()
        } else {
            _status.value = _status.value.copy(lan = enabled)
        }
    }

    fun setModel(model: String) {
        config.setModel(model)
        _status.value = _status.value.copy(model = config.model())
    }

    fun setFirstLineMode(mode: FirstLineMode) {
        config.setFirstLineMode(mode)
    }

    fun setFirstLine(text: String) {
        config.setFirstLine(text)
    }

    fun firstLineMode(): FirstLineMode = config.firstLineMode()

    fun firstLine(): String = config.firstLine()

    fun regenerateKey(): String {
        val key = config.regenerateApiKey()
        if (isRunning()) {
            stop()
            start()
        } else {
            _status.value = _status.value.copy(apiKey = key)
        }
        return key
    }

    companion object {
        @Volatile
        private var instance: ProxyController? = null

        fun get(context: Context): ProxyController =
            instance ?: synchronized(this) {
                instance ?: ProxyController(context.applicationContext).also { instance = it }
            }
    }
}