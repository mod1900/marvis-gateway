package app.marvis.gateway.proxy

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.marvis.gateway.BuildConfig
import app.marvis.gateway.data.SettingsRepository
import app.marvis.gateway.marvis.AccountState
import app.marvis.gateway.marvis.LoginType
import app.marvis.gateway.marvis.MarvisAccountManager
import app.marvis.gateway.marvis.MarvisAuth
import app.marvis.gateway.marvis.BeaconTicket
import app.marvis.gateway.marvis.MarvisAuthException
import app.marvis.gateway.marvis.MarvisCatalog
import app.marvis.gateway.marvis.MarvisModel
import app.marvis.gateway.marvis.MarvisTokens
import app.marvis.gateway.marvis.MarvisWallet
import app.marvis.gateway.marvis.SavedAccount
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class ProxyUiState(
    val account: AccountState = AccountState.SignedOut,
    val status: ProxyStatus = ProxyStatus(),
    val models: List<MarvisModel> = MarvisCatalog.models,
    val wallet: MarvisWallet? = null,
    val walletLoading: Boolean = false,
    val busy: Boolean = false,
    val loginType: LoginType? = null,
    val message: String? = null,
    val error: String? = null,
    val localChatApplied: Boolean = false,
    val firstLineMode: FirstLineMode = FirstLineMode.BLOCKED,
    val firstLine: String = "",
    val probe: String? = null,
    val probeLoading: Boolean = false,
    val logBodies: Boolean = true,
    val accounts: List<SavedAccount> = emptyList(),
)

class ProxyViewModel(application: Application) : AndroidViewModel(application) {
    private val accounts = MarvisAccountManager.get(application)
    private val proxy = ProxyController.get(application)
    private val config = ProxyConfigStore(application)
    private val settingsRepository = SettingsRepository(application)
    private val auth = MarvisAuth()

    private val _state = MutableStateFlow(
        ProxyUiState(
            account = accounts.state.value,
            accounts = accounts.accountList.value,
            status = proxy.status.value,
            firstLineMode = config.firstLineMode(),
            firstLine = config.firstLine(),
            logBodies = config.logBodies(),
        ),
    )
    val state: StateFlow<ProxyUiState> = _state.asStateFlow()

    private var lastAccountOpenid: String? = null

    init {
        viewModelScope.launch {
            accounts.state.collect { account ->
                val openid = (account as? AccountState.SignedIn)?.account?.openid
                val switched = openid != null && lastAccountOpenid != null && openid != lastAccountOpenid
                lastAccountOpenid = openid
                _state.update { it.copy(account = account) }
                // 账号变化（手动切换或风控自动切换）：额度是跟着账号走的，清掉旧的重新拉。
                if (switched) {
                    _state.update { it.copy(wallet = null, probe = null) }
                    refreshWallet()
                }
            }
        }
        viewModelScope.launch {
            accounts.accountList.collect { list ->
                _state.update { it.copy(accounts = list) }
            }
        }
        viewModelScope.launch {
            proxy.status.collect { status ->
                _state.update { it.copy(status = status) }
            }
        }
        if (accounts.state.value is AccountState.SignedIn) {
            viewModelScope.launch { refreshWallet() }
        }
    }

    fun beginLogin(type: LoginType) {
        _state.update { it.copy(loginType = type, error = null, message = null) }
    }

    fun cancelLogin() {
        _state.update { it.copy(loginType = null) }
    }

    fun completeLogin(tokens: MarvisTokens) {
        val existed = accounts.savedAccounts().any { it.openid == tokens.openid }
        accounts.signIn(tokens)
        _state.update { it.copy(loginType = null, busy = true, wallet = null) }
        ProxyService.start(getApplication())
        ProxyLog.info("账号", if (existed) "已刷新 ${tokens.loginType.label} 账号登录态与设备标识" else "已添加 ${tokens.loginType.label} 账号（独立设备标识）并设为当前")
        viewModelScope.launch {
            runCatching { accounts.enrichProfile() }
            runCatching { refreshWallet() }
            applyLocalChat(silent = true)
            _state.update {
                it.copy(
                    busy = false,
                    message = if (existed) "已更新账号，服务已启动" else "已添加账号并切换，服务已启动",
                )
            }
        }
    }

    /** 切换当前账号：后续请求立即使用新账号，不需要重启服务。 */
    fun switchAccount(openid: String) {
        if (!accounts.switchTo(openid)) return
        val account = accounts.account()
        val name = account?.nickname ?: "${account?.loginType?.label ?: ""} 账号"
        val invalid = accounts.isInvalid(openid)
        ProxyLog.info("账号", if (invalid) "已切换到 $name（登录已失效，需要重新登录）" else "已切换到 $name")
        _state.update {
            it.copy(
                wallet = null,
                probe = null,
                message = if (invalid) "已切换到 $name，但该账号登录已失效，请重新登录" else "已切换到 $name",
            )
        }
    }

    /** 从账号列表移除指定账号；删的是当前账号时由管理器自动切到下一个。 */
    fun removeAccount(openid: String) {
        val target = accounts.savedAccounts().firstOrNull { it.openid == openid }?.account
        val wasActive = accounts.activeOpenid() == openid
        if (!accounts.remove(openid)) return
        val name = target?.nickname ?: "${target?.loginType?.label ?: ""} 账号"
        ProxyLog.info("账号", "已移除 $name")
        if (!wasActive) {
            _state.update { it.copy(message = "已移除 $name") }
            return
        }
        val next = accounts.account()
        if (next != null) {
            _state.update { it.copy(wallet = null, probe = null, message = "已移除 $name，已切换到 ${next.nickname ?: "下一个账号"}") }
        } else {
            ProxyService.stop(getApplication())
            _state.update { it.copy(wallet = null, probe = null, localChatApplied = false, message = "已移除 $name，已退出登录") }
        }
    }

    fun loginFailed(message: String) {
        _state.update { it.copy(loginType = null, error = message) }
    }

    fun startProxy() {
        ProxyService.start(getApplication())
        _state.update { it.copy(busy = true, message = null) }
        viewModelScope.launch {
            kotlinx.coroutines.delay(400)
            _state.update { it.copy(busy = false) }
        }
    }

    fun stopProxy() {
        ProxyService.stop(getApplication())
        _state.update { it.copy(busy = false) }
    }

    fun refreshCredentials() {
        _state.update { it.copy(busy = true, message = null, error = null) }
        viewModelScope.launch {
            try {
                accounts.validAccessToken()
                runCatching { accounts.enrichProfile() }
                runCatching { refreshWallet() }
                _state.update { it.copy(busy = false, message = "登录态已刷新") }
            } catch (error: MarvisAuthException) {
                _state.update { it.copy(busy = false, error = error.message ?: "刷新失败") }
            } catch (error: Exception) {
                _state.update { it.copy(busy = false, error = error.message ?: "刷新失败") }
            }
        }
    }

    fun refreshWallet() {
        if (accounts.state.value !is AccountState.SignedIn) return
        _state.update { it.copy(walletLoading = true) }
        viewModelScope.launch {
            val wallet = runCatching { accounts.wallet() }.getOrNull()
            _state.update {
                it.copy(
                    wallet = wallet ?: it.wallet,
                    walletLoading = false,
                    error = if (wallet == null) it.error else null,
                )
            }
        }
    }

    /** 上游自检：绕过本机网关直接打上游，用来区分「网关问题」和「上游按账号/出口拦截」。 */
    private var lastProbeAt = 0L

    fun selfCheck() {
        if (accounts.state.value !is AccountState.SignedIn) {
            _state.update { it.copy(error = "请先登录 Marvis 账号") }
            return
        }
        if (_state.value.probeLoading) return
        // 《供应商修复说明》：刚恢复时连续自检 / 压测容易再次触发风控，这里做 5 秒节流。
        val now = System.currentTimeMillis()
        if (now - lastProbeAt < 5_000L) {
            _state.update { it.copy(message = "自检太频繁容易触发风控，请稍等几秒再试") }
            return
        }
        lastProbeAt = now
        _state.update { it.copy(probeLoading = true, probe = null, message = null, error = null) }
        viewModelScope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    val account = accounts.account() ?: throw MarvisAuthException("请先登录 Marvis 账号")
                    val token = accounts.validAccessToken()
                    val slot = MarvisCatalog.canonical(proxy.status.value.model)
                    val probe = auth.probe(account, token, slot)
                    // 被风控拦截：同样进入冷却期，避免连续探测把风控坐实。
                    if (probe.blocked) accounts.markRiskBlocked(account.openid)
                    probe
                }
            }
            _state.update { it.copy(probeLoading = false, probe = result.toProbeReport()) }
        }
    }

    /**
     * 换一台设备：清掉当前 qimei36 并换新设备代号，然后立刻重新自检一次。
     *
     * 上游判过 4100404 的指纹继续用，换票也没用；参考实现的做法就是换一枚设备码再试。
     */
    fun rotateFingerprint() {
        if (accounts.state.value !is AccountState.SignedIn) {
            _state.update { it.copy(error = "请先登录 Marvis 账号") }
            return
        }
        val account = runCatching { accounts.account() }.getOrNull()
        if (account == null) {
            _state.update { it.copy(error = "请先登录 Marvis 账号") }
            return
        }
        auth.rotateDevice(account.openid)
        _state.update { it.copy(message = "已更换设备指纹，正在重新自检…") }
        selfCheck()
    }

    private fun Result<MarvisAuth.Probe>.toProbeReport(): String = fold(
        onSuccess = { probe ->
            when {
                probe.httpCode in 200..299 -> "上游正常：HTTP ${probe.httpCode}，账号与当前网络可以对话。"
                probe.blocked -> "上游风控拦截（4100404）：HTTP ${probe.httpCode}。\n" +
                    "本机已用官方 SDK 按本次请求现签票据（${BeaconTicket.status()}），仍被拦通常是账号 / 出口网络的风险判定。\n" +
                    "上游原话：${probe.body.take(200)}\n" +
                    "建议：先用官方 Marvis 客户端在同一网络确认该账号能对话；再切换 Wi-Fi 与移动数据对比。"
                probe.expired -> "登录态已过期（4100403）：点「刷新登录态与额度」后再试。"
                else -> "上游返回 HTTP ${probe.httpCode}：${probe.body.take(300)}"
            }
        },
        onFailure = { error ->
            "自检失败：${error.message ?: error::class.java.simpleName}"
        },
    )

    fun setModel(model: String) {
        proxy.setModel(model)
        _state.update { it.copy(status = proxy.status.value) }
        autoReapplyLocalChat()
    }

    fun setLan(enabled: Boolean) {
        proxy.setLan(enabled)
        _state.update { it.copy(status = proxy.status.value) }
    }

    fun regenerateKey() {
        proxy.regenerateKey()
        _state.update {
            it.copy(status = proxy.status.value, message = "已生成新的本地 Key")
        }
        autoReapplyLocalChat()
    }

    fun setFirstLineMode(mode: FirstLineMode) {
        proxy.setFirstLineMode(mode)
        _state.update { it.copy(firstLineMode = mode) }
    }

    fun setFirstLine(text: String) {
        proxy.setFirstLine(text)
        _state.update { it.copy(firstLine = text) }
    }

    fun signOut() {
        val active = accounts.activeOpenid() ?: return
        removeAccount(active)
    }

    fun applyLocalChat(silent: Boolean = false) {
        val status = proxy.status.value
        val settings = settingsRepository.load()
        settingsRepository.save(
            settings.copy(
                baseUrl = "http://127.0.0.1:${status.port}/v1",
                apiKey = status.apiKey,
                model = status.model,
            ),
        )
        _state.update {
            it.copy(
                localChatApplied = true,
                message = if (silent) it.message else "App 内对话已切换到本机反代",
            )
        }
    }

    private fun autoReapplyLocalChat() {
        if (_state.value.localChatApplied) applyLocalChat(silent = true)
    }

    fun clearNotice() {
        _state.update { it.copy(message = null, error = null) }
    }

    fun clearLogs() {
        ProxyLog.clear()
        _state.update { it.copy(message = "已清空运行日志") }
    }

    fun setLogBodies(enabled: Boolean) {
        config.setLogBodies(enabled)
        _state.update { it.copy(logBodies = enabled) }
        ProxyLog.info("日志", if (enabled) "已开启请求正文记录" else "已关闭请求正文记录")
    }

    /** 一键复制用的诊断文本：版本、服务、账号、票据状态 + 最近的日志。 */
    fun diagnosticsText(): String {
        val snapshot = _state.value
        val status = snapshot.status
        val account = (snapshot.account as? AccountState.SignedIn)?.account
        val head = buildString {
            appendLine("Marvis 反代 ${BuildConfig.VERSION_NAME} 诊断日志")
            appendLine("时间：${java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date())}")
            appendLine("服务：${status.address}（${status.phase}，端口 ${status.port}，${if (status.lan) "局域网" else "本机"}）")
            appendLine("模型：${MarvisCatalog.canonical(status.model)}")
            appendLine(
                if (account != null) {
                    "账号：${account.loginType.label} · ${account.maskedOpenid()}"
                } else {
                    "账号：未登录"
                },
            )
            appendLine("票据：${BeaconTicket.status()}")
            appendLine("--- 日志（新 → 旧）---")
        }
        return head + ProxyLog.snapshot().ifBlank { "（暂无日志）" }
    }
}