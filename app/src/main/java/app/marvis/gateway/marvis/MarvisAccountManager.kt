package app.marvis.gateway.marvis

import android.content.Context
import app.marvis.gateway.security.CredentialCipher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

sealed interface AccountState {
    data object SignedOut : AccountState
    data class SignedIn(val account: MarvisAccount, val expiresAt: Long) : AccountState
    data class Error(val message: String) : AccountState
}

/** 界面上展示的已保存账号。 */
data class SavedAccount(
    val account: MarvisAccount,
    val expiresAt: Long,
    val active: Boolean,
    /** 续期 / 刷新被上游判定为登录失效（-107 / -101），保留在列表里等用户重新登录。 */
    val invalid: Boolean = false,
) {
    val openid: String get() = account.openid
}

/**
 * 多账号管理。
 *
 * 每个账号独立保存（openid / guid / 昵称 / 加密后的 access + refresh / 过期时间），
 * 同一时间只有一个「当前账号」：本机反代、额度、自检、App 内对话都用它。
 * 切换账号后，后续请求立即改用新账号的令牌，不需要重启服务。
 *
 * 所有账号数据都缓存在内存里：网关每条请求都要取 access token，
 * 之前每次都要读 SharedPreferences 并做一次 Keystore 解密，属于热路径浪费；
 * 现在只在登录 / 续期 / 切换时才读写磁盘。
 */
class MarvisAccountManager private constructor(context: Context) {
    private data class Record(
        val account: MarvisAccount,
        val expiresAt: Long,
        val access: String,
        val refresh: String,
        val invalid: Boolean = false,
    )

    @Serializable
    private data class StoredAccount(
        val openid: String,
        val guid: String,
        val loginType: String,
        val nickname: String? = null,
        val avatar: String? = null,
        val access: String = "",
        val refresh: String = "",
        val expiresAt: Long = 0L,
        val invalid: Boolean = false,
    )

    private val preferences = context.getSharedPreferences("marvis_account", Context.MODE_PRIVATE)
    private val cipher = CredentialCipher()
    private val auth = MarvisAuth()
    private val json = Json { ignoreUnknownKeys = true }
    private val lock = Any()
    private val refreshMutex = Mutex()

    private val records = LinkedHashMap<String, Record>()
    private var order: MutableList<String> = ArrayList()
    private var activeOpenid: String? = null

    /**
     * 风控冷却：某个账号刚被上游 4100404 拦过，短时间内不再打上游。
     * 依据《供应商修复说明》：刚恢复时连续并发压测容易再次触发风控，先用一次真实请求确认。
     */
    private val riskUntil = ConcurrentHashMap<String, Long>()

    private val _state: MutableStateFlow<AccountState>
    val state: StateFlow<AccountState>

    private val _accountList = MutableStateFlow<List<SavedAccount>>(emptyList())
    val accountList: StateFlow<List<SavedAccount>> = _accountList.asStateFlow()

    init {
        migrateLegacyIfNeeded()
        synchronized(lock) {
            preferences.getString(KEY_ORDER, null)?.let { raw ->
                runCatching { json.decodeFromString<List<String>>(raw) }.getOrNull()?.let { saved ->
                    order = saved.toMutableList()
                }
            }
            for (openid in order) {
                val stored = readStored(openid) ?: continue
                records[openid] = Record(
                    account = MarvisAccount(
                        openid = openid,
                        guid = stored.guid.ifBlank { legacyGuid() },
                        loginType = runCatching { LoginType.valueOf(stored.loginType) }.getOrDefault(LoginType.QQ),
                        nickname = stored.nickname,
                        avatar = stored.avatar,
                    ),
                    expiresAt = stored.expiresAt,
                    access = cipher.decrypt(stored.access),
                    refresh = cipher.decrypt(stored.refresh),
                    invalid = stored.invalid,
                )
            }
            order.retainAll(records.keys)
            val savedActive = preferences.getString(KEY_ACTIVE, null)
            activeOpenid = if (savedActive != null && records.containsKey(savedActive)) {
                savedActive
            } else {
                order.firstOrNull()
            }
        }
        _state = MutableStateFlow(computeState())
        state = _state.asStateFlow()
        publishList()
    }

    /**
     * 旧版（2.5.x 及 0.0.1）的全局设备标识，仅用于把老的 QQ / 微信登录态迁移成账号记录。
     *
     * 新登录不再使用它：上游会把登录态绑定到「登录时用的 guid（客户端实例 ID）」上，
     * 多个账号共用一个 guid 登录会互相顶号。现在每次登录都由 [MarvisAuth.newGuid] 生成
     * 一枚独立的 guid，跟着账号一起保存，之后刷新、对话、出票都用这个账号自己的 guid。
     */
    fun legacyGuid(): String {
        val saved = preferences.getString("guid", null)?.takeIf { it.length == 32 }
        if (saved != null) return saved
        val created = auth.newGuid()
        preferences.edit().putString("guid", created).apply()
        return created
    }

    /** 当前账号。 */
    fun account(): MarvisAccount? = synchronized(lock) { activeOpenid?.let { records[it]?.account } }

    /** 所有已保存账号（active 标记当前账号，顺序为添加顺序）。 */
    fun savedAccounts(): List<SavedAccount> = _accountList.value

    fun activeOpenid(): String? = synchronized(lock) { activeOpenid }

    fun expiresAt(): Long = synchronized(lock) { activeOpenid?.let { records[it]?.expiresAt } ?: 0L }

    fun accessToken(): String = synchronized(lock) { activeOpenid?.let { records[it]?.access } ?: "" }

    fun refreshToken(): String = synchronized(lock) { activeOpenid?.let { records[it]?.refresh } ?: "" }

    /** 登录成功：新账号加入列表并设为当前账号；已存在则更新令牌。 */
    fun signIn(tokens: MarvisTokens) {
        synchronized(lock) {
            val existing = records[tokens.openid]
            val account = MarvisAccount(
                openid = tokens.openid,
                guid = tokens.guid.ifBlank { existing?.account?.guid ?: legacyGuid() },
                loginType = tokens.loginType,
                nickname = tokens.nickname ?: existing?.account?.nickname,
                avatar = tokens.avatar ?: existing?.account?.avatar,
            )
            records[tokens.openid] = Record(
                account = account,
                expiresAt = tokens.expiresAt,
                access = tokens.accessToken,
                refresh = tokens.refreshToken,
                invalid = false,
            )
            if (tokens.openid !in order) order.add(tokens.openid)
            activeOpenid = tokens.openid
            riskUntil.remove(tokens.openid)
            persistAccount(tokens.openid)
            persistOrder()
            preferences.edit().putString(KEY_ACTIVE, tokens.openid).apply()
        }
        publish()
    }

    /** 切换当前账号；返回是否切换成功。 */
    fun switchTo(openid: String): Boolean {
        synchronized(lock) {
            if (!records.containsKey(openid)) return false
            if (activeOpenid == openid) return true
            activeOpenid = openid
            riskUntil.remove(openid)
            preferences.edit().putString(KEY_ACTIVE, openid).apply()
        }
        publish()
        return true
    }

    /** 移除指定账号；如果删的是当前账号，自动切到剩下的第一个账号。 */
    fun remove(openid: String): Boolean {
        synchronized(lock) {
            if (records.remove(openid) == null) return false
            order.remove(openid)
            riskUntil.remove(openid)
            preferences.edit().remove(recordKey(openid)).apply()
            if (activeOpenid == openid) {
                activeOpenid = order.firstOrNull()
                preferences.edit().putString(KEY_ACTIVE, activeOpenid.orEmpty()).apply()
            }
            persistOrder()
        }
        publish()
        return true
    }

    /** 退出当前账号（不影响其它已保存账号）。 */
    fun signOut() {
        activeOpenid()?.let { remove(it) }
    }

    // ---------------- 风控冷却与自动故障转移 ----------------

    /** 标记某个账号刚被 4100404 拦截，冷却期内不再向它发请求。 */
    fun markRiskBlocked(openid: String, cooldownMs: Long = RISK_COOLDOWN_MS) {
        riskUntil[openid] = System.currentTimeMillis() + cooldownMs
    }

    fun riskRemainingMs(openid: String): Long {
        val until = riskUntil[openid] ?: return 0L
        val left = until - System.currentTimeMillis()
        if (left <= 0L) {
            riskUntil.remove(openid)
            return 0L
        }
        return left
    }

    fun isRiskBlocked(openid: String): Boolean = riskRemainingMs(openid) > 0L

    /** 该账号是否已被上游判定登录失效（需要重新登录，不再自动删除）。 */
    fun isInvalid(openid: String): Boolean = synchronized(lock) { records[openid]?.invalid == true }

    /** 账号续期失败（refresh token 已失效）：保留记录并标记失效，等用户重新登录或移除。 */
    fun markInvalid(openid: String) {
        val changed = synchronized(lock) {
            val rec = records[openid] ?: return@synchronized false
            if (rec.invalid) return@synchronized false
            records[openid] = rec.copy(invalid = true, expiresAt = 0L)
            persistAccount(openid)
            true
        }
        if (changed) publish()
    }

    /** 当前账号被风控时，自动切到下一个不在冷却期、登录态仍有效的已保存账号；没有则返回 null。 */
    fun switchToNextHealthyAccount(currentOpenid: String): String? {
        val candidates = synchronized(lock) {
            order.filter { it != currentOpenid && records[it]?.invalid != true }
        }
        val next = candidates.firstOrNull { !isRiskBlocked(it) } ?: return null
        return if (switchTo(next)) next else null
    }

    fun updateProfile(nickname: String?, avatar: String?, expiresAt: Long = expiresAt()) {
        val changed = synchronized(lock) {
            val id = activeOpenid ?: return@synchronized false
            val rec = records[id] ?: return@synchronized false
            records[id] = rec.copy(
                account = rec.account.copy(
                    nickname = nickname ?: rec.account.nickname,
                    avatar = avatar ?: rec.account.avatar,
                ),
                expiresAt = expiresAt,
            )
            persistAccount(id)
            true
        }
        if (changed) publish()
    }

    /** 上游 401 / 4100403 后强制下一次刷新一次，账号仍保留。 */
    fun invalidateAccess() {
        val changed = synchronized(lock) {
            val id = activeOpenid ?: return@synchronized false
            val rec = records[id] ?: return@synchronized false
            records[id] = rec.copy(expiresAt = 0L)
            persistAccount(id)
            true
        }
        if (changed) publish()
    }

    /**
     * 返回当前账号可用的 access token。refresh token 会成对轮换，所有刷新串行化，
     * 成功后先更新内存与磁盘再返回，避免并发把一次性 refresh 消耗掉。
     */
    suspend fun validAccessToken(): String = withContext(Dispatchers.IO) {
        refreshMutex.withLock {
            val rec = synchronized(lock) { activeOpenid?.let { records[it] } }
                ?: throw MarvisAuthException("请先登录 Marvis 账号", fatal = false)
            if (!rec.invalid && rec.access.isNotBlank() && rec.expiresAt - System.currentTimeMillis() > 5 * 60_000L) {
                return@withLock rec.access
            }
            if (rec.refresh.isBlank()) {
                markInvalid(rec.account.openid)
                throw MarvisAuthException("登录已失效，请重新登录", fatal = true)
            }
            try {
                val refreshed = auth.refresh(rec.account, rec.access, rec.refresh)
                synchronized(lock) {
                    val current = records[rec.account.openid]
                    if (current != null) {
                        records[rec.account.openid] = current.copy(
                            access = refreshed.accessToken,
                            refresh = refreshed.refreshToken,
                            expiresAt = refreshed.expiresAt,
                            invalid = false,
                        )
                        persistAccount(rec.account.openid)
                    }
                }
                publish()
                refreshed.accessToken
            } catch (error: MarvisAuthException) {
                if (error.fatal) {
                    // 不再静默删掉账号：保留在账号列表里标成「登录已失效」，用户可以重新登录或手动移除。
                    markInvalid(rec.account.openid)
                    throw MarvisAuthException("登录已失效，请重新登录", fatal = true)
                }
                _state.value = AccountState.Error(error.message ?: "续期失败")
                throw error
            }
        }
    }

    suspend fun wallet(): MarvisWallet = withContext(Dispatchers.IO) {
        val account = account() ?: throw MarvisAuthException("请先登录 Marvis 账号")
        auth.wallet(account, validAccessToken())
    }

    /** 昵称/头像不是登录必需项：失败就保持原样，不打断流程。 */
    suspend fun enrichProfile() = withContext(Dispatchers.IO) {
        val account = account() ?: return@withContext
        if (!account.nickname.isNullOrBlank() && !account.avatar.isNullOrBlank()) return@withContext
        val profile = runCatching {
            auth.fetchProfile(account, validAccessToken(), refreshToken())
        }.getOrNull() ?: return@withContext
        updateProfile(profile.first, profile.second)
    }

    private fun computeState(): AccountState {
        val id = activeOpenid ?: return AccountState.SignedOut
        val rec = records[id] ?: return AccountState.SignedOut
        return AccountState.SignedIn(rec.account, rec.expiresAt)
    }

    private fun publish() {
        _state.value = synchronized(lock) { computeState() }
        publishList()
    }

    private fun publishList() {
        _accountList.value = synchronized(lock) {
            val active = activeOpenid
            order.mapNotNull { id ->
                records[id]?.let { rec -> SavedAccount(rec.account, rec.expiresAt, id == active, rec.invalid) }
            }
        }
    }

    // ---------------- 落盘 ----------------

    private fun persistAccount(openid: String) {
        val rec = records[openid] ?: return
        val stored = StoredAccount(
            openid = rec.account.openid,
            guid = rec.account.guid,
            loginType = rec.account.loginType.name,
            nickname = rec.account.nickname,
            avatar = rec.account.avatar,
            access = cipher.encrypt(rec.access),
            refresh = cipher.encrypt(rec.refresh),
            expiresAt = rec.expiresAt,
            invalid = rec.invalid,
        )
        preferences.edit().putString(recordKey(openid), json.encodeToString(stored)).apply()
    }

    private fun persistOrder() {
        preferences.edit().putString(KEY_ORDER, json.encodeToString(order.toList())).apply()
    }

    private fun readStored(openid: String): StoredAccount? {
        val raw = preferences.getString(recordKey(openid), null) ?: return null
        return runCatching { json.decodeFromString<StoredAccount>(raw) }.getOrNull()
    }

    private fun recordKey(openid: String): String = "rec_" + sha256(openid).take(16)

    private fun sha256(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    /** 把 2.5.x 的单账号数据迁移成多账号格式（只执行一次）。 */
    private fun migrateLegacyIfNeeded() {
        if (preferences.contains(KEY_ORDER)) return
        val openid = preferences.getString("openid", null)?.takeIf { it.isNotBlank() } ?: return
        val stored = StoredAccount(
            openid = openid,
            // 迁移过来的账号保留原来的全局 guid（它就是该账号登录时用的设备标识）
            guid = preferences.getString("guid", null)?.takeIf { it.length == 32 } ?: auth.newGuid(),
            loginType = runCatching {
                LoginType.valueOf(preferences.getString("login_type", LoginType.QQ.name) ?: LoginType.QQ.name)
            }.getOrDefault(LoginType.QQ).name,
            nickname = preferences.getString("nickname", null),
            avatar = preferences.getString("avatar", null),
            access = preferences.getString("access", "").orEmpty(),
            refresh = preferences.getString("refresh", "").orEmpty(),
            expiresAt = preferences.getLong("expires_at", 0L),
        )
        preferences.edit()
            .putString(recordKey(openid), json.encodeToString(stored))
            .putString(KEY_ORDER, json.encodeToString(listOf(openid)))
            .putString(KEY_ACTIVE, openid)
            .apply()
    }

    companion object {
        private const val KEY_ORDER = "order"
        private const val KEY_ACTIVE = "active"

        /** 4100404 之后的冷却时长：1 分钟内不再向被拦账号发请求。 */
        const val RISK_COOLDOWN_MS = 60_000L

        @Volatile
        private var instance: MarvisAccountManager? = null

        fun get(context: Context): MarvisAccountManager =
            instance ?: synchronized(this) {
                instance ?: MarvisAccountManager(context.applicationContext).also { instance = it }
            }
    }
}