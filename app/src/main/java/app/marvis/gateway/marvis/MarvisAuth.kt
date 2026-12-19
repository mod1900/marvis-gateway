package app.marvis.gateway.marvis

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.TimeUnit

class MarvisAuthException(
    message: String,
    val code: Int? = null,
    val fatal: Boolean = false,
) : Exception(message)

data class MarvisRefresh(
    val accessToken: String,
    val refreshToken: String,
    val expiresAt: Long,
)

/**
 * QQ / 微信 OAuth + 续期 + 额度。
 *
 * 协议来自社区插件 magpie-marvis 的实测结论：
 *  - 授权页用固定 redirect_uri（QQ 互联预注册），换取时必须带 `Ual-Access-Guid`
 *  - 换取成功是 **302 + Set-Cookie**（不是 JSON），所以不能跟随重定向
 *  - 续期是 POST `marvis_refresh_token`，body 为 `{userInfo:{...}}`，并且要 md5 签名
 */
class MarvisAuth(
    private val baseUrl: String = MarvisConfig.BASE,
    private val client: OkHttpClient = defaultClient(),
    private val qimeiCache: QimeiCache = QimeiStore,
    private val qimeiProvider: QimeiProvider = SnowflakeQimeiProvider(epoch = { qimeiCache.epoch(it) }),
    private val ticketProvider: TicketProvider = BeaconTicket,
) {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    fun newGuid(): String {
        val bytes = ByteArray(16)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    fun newState(): String =
        String.format(java.util.Locale.US, "%.6f", 1.0 + Math.random() * 99.0)

    fun authorizeUrl(type: LoginType, guid: String, state: String): String {
        val callback = "$baseUrl${MarvisConfig.LOGIN_PATH}?login_type=${type.oauth}"
        return if (type == LoginType.WECHAT) {
            val query = listOf(
                "appid" to MarvisConfig.WX_APP_ID,
                "redirect_uri" to callback,
                "response_type" to "code",
                "scope" to "snsapi_login",
                "state" to guid,
            ).joinToString("&") { (key, value) -> "$key=${encode(value)}" }
            "${MarvisConfig.WX_AUTHORIZE}?$query"
        } else {
            val query = listOf(
                "which" to "Login",
                "display" to "pc",
                "response_type" to "code",
                "client_id" to MarvisConfig.QQ_APP_ID,
                "redirect_uri" to callback,
                "state" to state,
            ).joinToString("&") { (key, value) -> "$key=${encode(value)}" }
            "${MarvisConfig.QQ_AUTHORIZE}?$query"
        }
    }

    fun exchange(code: String, state: String?, type: LoginType, guid: String): MarvisTokens {
        require(code.isNotBlank()) { "没有授权码，请重新登录" }
        require(guid.isNotBlank()) { "缺少设备标识，请重新登录" }
        val params = buildList {
            add("login_type=${type.oauth}")
            add("code=${encode(code)}")
            if (!state.isNullOrBlank()) add("state=${encode(state)}")
        }.joinToString("&")
        val ext = buildJsonObject {
            put("osVersion", MarvisConfig.CLIENT_OS_VERSION)
            put("guid", guid)
            // 登录阶段还没有 openid，拿不到账号级 qimei36 和 bus_info；
            // 与参考实现一致：兑换请求里的 uskey 用同长度的随机字节占位，真实出票只在对话链路做。
            put("uskey", randomLoginUskey())
            put("nonce", UUID.randomUUID().toString())
            put("reqScene", 1)
            put("taskType", "user")
            put("clientVersion", MarvisConfig.CLIENT_AGENT_VERSION)
            put("isIoa", false)
        }.toString()
        val request = Request.Builder()
            .url("$baseUrl${MarvisConfig.LOGIN_PATH}?$params")
            .header("Accept", "text/html,application/xhtml+xml,application/json;q=0.9,*/*;q=0.8")
            .header("User-Agent", MarvisConfig.BROWSER_UA)
            .header("Ual-Access-Guid", guid)
            // 上游很可能在登录时就把 token 绑到当时的设备上下文上（参考实现实测）：
            // 只发 Ual-Access-Guid 等于告诉上游「这个 token 没有设备」，之后带票请求容易被拦。
            // 这里带上和对话链路同一套设备头，guid 用本次登录专属的那一枚。
            .header("X-Device-GUID", guid)
            .header("Ual-Access-Login-Type", MarvisConfig.CHAT_LOGIN_TYPE)
            .header("Marvis-Protocol-Version", "1000")
            .header("Ual-Access-Requestid", UUID.randomUUID().toString())
            .header("Ual-Access-MarvisExt", ext)
            .get()
            .build()
        client.newCall(request).execute().use { response ->
            val cookies = parseSetCookies(response.headers.values("Set-Cookie"))
            val openid = cookies["openid"]
            val access = cookies["accesstoken"] ?: cookies["access_token"]
            if (!openid.isNullOrBlank() && !access.isNullOrBlank()) {
                return tokensFrom(
                    openid = openid,
                    access = access,
                    refresh = cookies["refreshtoken"].orEmpty(),
                    info = cookies,
                    type = type,
                    guid = guid,
                )
            }
            if (response.isRedirect) {
                throw MarvisAuthException(
                    "登录失败：服务端返回 ${response.code}，但没有下发登录 Cookie。" +
                        "请重新走一遍登录（授权码可能已被使用或过期）",
                )
            }
            val text = response.body?.string().orEmpty()
            val root = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull()
            val info = root.childAt("user_info") ?: root.childAt("data") ?: root
            val jsonAccess = info?.string("access_token") ?: info?.string("accessToken")
            val jsonOpenid = info?.string("openid") ?: info?.string("openId") ?: info?.string("open_id")
            val biz = root?.get("code")?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0
            if (!jsonAccess.isNullOrBlank() && !jsonOpenid.isNullOrBlank() && biz == 0) {
                return tokensFrom(
                    openid = jsonOpenid,
                    access = jsonAccess,
                    refresh = info?.string("refresh_token").orEmpty(),
                    info = info ?: JsonObject(emptyMap()),
                    type = type,
                    guid = guid,
                )
            }
            throw MarvisAuthException(
                loginError(biz, root?.string("msg") ?: text.take(200)),
                code = biz,
            )
        }
    }

    fun refresh(account: MarvisAccount, accessToken: String, refreshToken: String): MarvisRefresh {
        if (refreshToken.isBlank()) throw MarvisAuthException("登录已失效，请重新登录", fatal = true)
        val payload = buildJsonObject {
            put("userInfo", buildJsonObject {
                put("openId", account.openid)
                put("refreshToken", refreshToken)
                put("accessToken", accessToken)
                put("loginType", "Marvis")
            })
        }.toString()
        val request = Request.Builder()
            .url("$baseUrl${MarvisConfig.REFRESH_PATH}")
            .post(payload.toRequestBody(JSON))
            .apply { businessHeaders(account, accessToken, payload).forEach { (k, v) -> header(k, v) } }
            .build()
        client.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            val root = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull()
                ?: throw MarvisAuthException("续期接口返回异常（HTTP ${response.code}）")
            val biz = root.string("code")?.toIntOrNull() ?: response.code
            val info = root.childAt("user_info") ?: root.childAt("data")
            val newAccess = info?.string("access_token") ?: info?.string("accessToken")
            if (biz != 0 || newAccess.isNullOrBlank()) {
                throw MarvisAuthException(
                    "续期失败（code=$biz）：${root.string("msg") ?: text.take(200)}",
                    code = biz,
                    fatal = biz == -107 || biz == -101,
                )
            }
            val nextRefresh = info?.string("refresh_token")?.takeIf { it.isNotBlank() } ?: refreshToken
            return MarvisRefresh(
                accessToken = newAccess,
                refreshToken = nextRefresh,
                expiresAt = expiresAtOfJson(info, account.loginType),
            )
        }
    }

    fun fetchProfile(
        account: MarvisAccount,
        accessToken: String,
        refreshToken: String,
    ): Pair<String, String?>? {
        val payload = buildJsonObject {
            put("userInfo", buildJsonObject {
                put("openId", account.openid)
                put("accessToken", accessToken)
                put("refreshToken", refreshToken)
                put("loginType", if (account.loginType == LoginType.WECHAT) "WX" else "QC")
                put("guid", account.guid)
            })
        }.toString()
        val timestamp = System.currentTimeMillis().toString()
        val nonce = (1000 + (Math.random() * 9000).toInt()).toString()
        val request = Request.Builder()
            .url("$baseUrl${MarvisConfig.USER_INFO_PATH}")
            .post(payload.toRequestBody(JSON))
            .header("content-type", "application/json")
            .header("Accept", "application/json")
            .header("Ual-Access-Businessid", MarvisConfig.BUSINESS_ID)
            .header("Ual-Access-Timestamp", timestamp)
            .header("Ual-Access-Nonce", nonce)
            .header("Ual-Access-Signature", signature(payload, timestamp, nonce))
            .build()
        return runCatching {
            client.newCall(request).execute().use { response ->
                val root = json.parseToJsonElement(response.body?.string().orEmpty()).jsonObject
                if (root.string("ret")?.toIntOrNull() != 0) return null
                val nickname = root.string("nick_name")?.let(::percentDecode)?.trim().orEmpty()
                if (nickname.isEmpty()) return null
                nickname to root.string("head_img_url")?.let(::percentDecode)?.takeIf { it.isNotBlank() }
            }
        }.getOrNull()
    }

    fun wallet(account: MarvisAccount, accessToken: String): MarvisWallet {
        val payload = "{}"
        val request = Request.Builder()
            .url("$baseUrl${MarvisConfig.WALLET_PATH}")
            .post(payload.toRequestBody(JSON))
            .apply { businessHeaders(account, accessToken, payload).forEach { (k, v) -> header(k, v) } }
            .build()
        client.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful) throw MarvisAuthException("额度查询失败（HTTP ${response.code}）")
            val root = json.parseToJsonElement(text).jsonObject
            val biz = root.string("code")?.toIntOrNull() ?: 0
            if (biz != 0) {
                throw MarvisAuthException(
                    "额度查询失败（code=$biz）：${root.string("msg") ?: text.take(200)}",
                    code = biz,
                    fatal = biz == -107 || biz == -101,
                )
            }
            val data = root.childAt("data")
            val total = data?.string("total_tokens")?.toLongOrNull() ?: 0
            val used = data?.string("used_tokens")?.toLongOrNull() ?: 0
            return MarvisWallet(
                total = total,
                used = used,
                available = data?.string("avail_tokens")?.toLongOrNull() ?: (total - used).coerceAtLeast(0),
                frozen = data?.string("frozen_tokens")?.toLongOrNull() ?: 0,
            )
        }
    }

    /**
     * 模型网关请求头：`Ual-Access-*` + **SDK 按本次请求现签的 uskey 票据**。
     *
     * 上游校验 uskey 必须由 QIMEI(Beacon) SDK 依据本次请求的 bus_info 现算，
     * 自签或随机字节一律 `403 / 4100404`。所以每次请求都重新生成 conversation /
     * response id 与 nonce，同时写进 bus_info 和 `Marvis-*` 头，再交给 SDK 出票。
     *
     * @param model 必须与请求体里的 `model` 一字不差，否则同样 4100404。
     */
    fun llmHeaders(account: MarvisAccount, accessToken: String, model: String): Map<String, String> {
        val identity = RequestIdentity.fresh(model)
        val busInfo = identity.busInfo(account.openid)
        val qimei = qimeiOf(account.openid)
        val ticket = ticketOf(qimei, account.guid, busInfo)
        val ext = buildJsonObject {
            put("qimei36", qimei)
            put("osVersion", MarvisConfig.CLIENT_OS_VERSION)
            put("guid", account.guid)
            put("uskey", ticket)
            put("nonce", identity.nonce)
            put("reqScene", 1)
            put("taskType", "user")
            put("clientVersion", MarvisConfig.CLIENT_AGENT_VERSION)
            put("isIoa", false)
        }.toString()
        return mapOf(
            "Accept" to "application/json",
            "Content-Type" to "application/json",
            "User-Agent" to MarvisConfig.CLIENT_UA,
            "X-Stainless-Lang" to "python",
            "X-Stainless-Package-Version" to "2.32.0",
            "X-Stainless-OS" to "Windows",
            "X-Stainless-Arch" to "other:amd64",
            "X-Stainless-Runtime" to "CPython",
            "X-Stainless-Runtime-Version" to "3.11.9",
            "X-Stainless-Async" to "async:asyncio",
            "X-Stainless-Raw-Response" to "true",
            "Authorization" to "Bearer placeholder",
            "Ual-Access-Openid" to account.openid,
            "Ual-Access-Access-Token" to accessToken,
            "Ual-Access-Login-Type" to MarvisConfig.CHAT_LOGIN_TYPE,
            "Ual-Access-Guid" to account.guid,
            "Marvis-AgentTag" to identity.agentTag,
            "Marvis-Conversation-ID" to identity.conversationId,
            "Marvis-Response-ID" to identity.responseId,
            "Marvis-Scene" to identity.scene,
            "Marvis-Protocol-Version" to "1000",
            "X-Device-GUID" to account.guid,
            "Ual-Access-Requestid" to UUID.randomUUID().toString(),
            "Ual-Access-MarvisExt" to ext,
        )
    }

    /** 让 SDK 按 bus_info 出一张票；失败就抛 [MarvisAuthException]，不去硬发一个必被拦的请求。 */
    private fun ticketOf(qimei36: String, guid: String, busInfo: String): String = try {
        ticketProvider.mint(qimei36, guid, busInfo)
    } catch (error: Exception) {
        throw MarvisAuthException(
            "设备指纹出票失败：${error.message ?: error::class.java.simpleName}。" +
                "没有 SDK 现签的 uskey，上游一定拒绝。",
        )
    }

    /**
     * 取（或首次申请）这个账号的 qimei36。
     *
     * 拿不到就抛 [MarvisAuthException]：没有真实设备指纹时签出来的 uskey 上游一定拒，
     * 与其让用户看到一句「风控拦截」，不如直接说清楚是设备指纹申请失败。
     */
    private fun qimeiOf(openid: String): String {
        qimeiCache.get(openid)?.let { return it }
        val fresh = try {
            qimeiProvider.obtain(openid)
        } catch (error: Exception) {
            throw MarvisAuthException(
                "设备指纹（qimei36）申请失败：${error.message ?: error::class.java.simpleName}。" +
                    "请检查网络后重试；没有设备指纹就无法签出上游认可的 uskey。",
            )
        }
        qimeiCache.put(openid, fresh)
        return fresh
    }

    /**
     * 换一台「设备」：设备代号 +1 并丢掉当前 qimei36，下次请求会按新 MAC 申请新指纹、出新票。
     *
     * 对应参考实现的「风控后换设备码」：同一个 qimei36 被上游判过风控后继续用，换票也没用。
     */
    fun rotateDevice(openid: String) {
        qimeiCache.setEpoch(openid, qimeiCache.epoch(openid) + 1)
        qimeiCache.remove(openid)
    }

    fun chatRequest(account: MarvisAccount, accessToken: String, body: String): Request {
        val builder = Request.Builder()
            .url("$baseUrl${MarvisConfig.CHAT_PATH}")
            .post(body.toRequestBody(JSON))
        llmHeaders(account, accessToken, modelOf(body)).forEach { (key, value) -> builder.header(key, value) }
        return builder.build()
    }

    /** 请求体里的 `model`：bus_info 必须与它一字不差。 */
    private fun modelOf(body: String): String = runCatching {
        json.parseToJsonElement(body).jsonObject["model"]?.jsonPrimitive?.contentOrNull
    }.getOrNull()?.takeIf { it.isNotBlank() } ?: MarvisCatalog.DEFAULT_SLOT

    /** 上游自检结果：HTTP 状态 + 原始响应体片段（用来判断是风控、登录态还是模型问题）。 */
    data class Probe(val httpCode: Int, val body: String) {
        val blocked: Boolean get() = body.contains("4100404") || body.contains("风控拦截")
        val expired: Boolean get() = body.contains("4100403") || body.contains("登录态过期")
    }

    /**
     * 发一条最小对话请求做自检：不经过本机网关，直接打上游，
     * 用来区分「本机网关的问题」和「上游按账号 / 出口 IP 做的拦截」。
     */
    fun probe(account: MarvisAccount, accessToken: String, slot: String): Probe {
        val payload = buildJsonObject {
            put("model", slot)
            put("stream", false)
            put("messages", buildJsonArray {
                add(buildJsonObject {
                    put("role", "user")
                    put("content", "hi")
                })
            })
        }.toString()
        client.newCall(chatRequest(account, accessToken, payload)).execute().use { response ->
            return Probe(response.code, response.body?.string().orEmpty().take(600))
        }
    }

    fun businessHeaders(
        account: MarvisAccount,
        accessToken: String,
        query: String,
    ): Map<String, String> {
        val timestamp = System.currentTimeMillis().toString()
        val nonce = (1000 + (Math.random() * 9000).toInt()).toString()
        return mapOf(
            "Accept" to "*/*",
            "Content-Type" to "application/json; charset=utf-8",
            "User-Agent" to MarvisConfig.BROWSER_UA,
            "Ual-Access-Businessid" to MarvisConfig.BUSINESS_ID,
            "Ual-Access-Timestamp" to timestamp,
            "Ual-Access-Nonce" to nonce,
            "Ual-Access-Signature" to signature(query, timestamp, nonce),
            "Ual-Access-Guid" to account.guid,
            "Ual-Access-Access-Token" to accessToken,
            "Ual-Access-Login-Type" to account.loginType.code,
            "Ual-Access-Openid" to account.openid,
        )
    }

    private fun tokensFrom(
        openid: String,
        access: String,
        refresh: String,
        info: Map<String, String>,
        type: LoginType,
        guid: String,
    ): MarvisTokens {
        val nickname = info["nickname"]?.let(::percentDecode)?.takeIf { it.isNotBlank() }
        val avatar = info["head_img_url"]?.let(::percentDecode)?.takeIf { it.isNotBlank() }
        return MarvisTokens(
            openid = openid,
            accessToken = access,
            refreshToken = refresh,
            expiresAt = expiresAtOf(info, type),
            loginType = LoginType.from(info["logintype"] ?: type.oauth),
            guid = guid,
            nickname = nickname,
            avatar = avatar,
        )
    }

    private fun tokensFrom(
        openid: String,
        access: String,
        refresh: String,
        info: JsonObject,
        type: LoginType,
        guid: String,
    ): MarvisTokens {
        val nickname = info.string("nick_name") ?: info.string("nickname")
        val avatar = info.string("head_img_url") ?: info.string("avatar")
        return MarvisTokens(
            openid = openid,
            accessToken = access,
            refreshToken = refresh,
            expiresAt = expiresAtOfJson(info, type),
            loginType = type,
            guid = guid,
            nickname = nickname?.takeIf { it.isNotBlank() },
            avatar = avatar?.takeIf { it.isNotBlank() },
        )
    }

    companion object {
        private val JSON = "application/json; charset=utf-8".toMediaType()
        private val random = SecureRandom()

        /** 登录兑换时 MarvisExt 里的占位 uskey 长度（与参考实现 client 形态一致，393 字节随机 → base64）。 */
        private const val LOGIN_USKEY_BYTES = 393

        private fun randomLoginUskey(): String {
            val bytes = ByteArray(LOGIN_USKEY_BYTES)
            random.nextBytes(bytes)
            return java.util.Base64.getEncoder().encodeToString(bytes)
        }

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            // 与 magpie（Node fetch）保持一致走 HTTP/1.1：上游会看连接特征，
            // Android 默认的 h2 协商更容易被风控当成非官方客户端。
            .protocols(listOf(Protocol.HTTP_1_1))
            .build()

        fun encode(value: String): String =
            URLEncoder.encode(value, "UTF-8").replace("+", "%20")

        /** Cookie 里的值是百分号编码；只解 %XX，不把 `+` 当空格。 */
        fun percentDecode(value: String): String = runCatching {
            URLDecoder.decode(value.replace("+", "%2B"), "UTF-8")
        }.getOrDefault(value)

        fun parseSetCookies(lines: List<String>): Map<String, String> {
            val jar = LinkedHashMap<String, String>()
            for (line in lines) {
                // 一条 header 里可能塞了多个 cookie（逗号后紧跟 name=）
                val parts = line.split(Regex(",(?=\\s*[^;=]+=)"))
                for (part in parts) {
                    val pair = part.substringBefore(';').trim()
                    val index = pair.indexOf('=')
                    if (index <= 0) continue
                    val name = pair.substring(0, index).trim()
                    val value = pair.substring(index + 1).trim()
                    if (name.isNotEmpty() && !jar.containsKey(name)) jar[name] = value
                }
            }
            return jar
        }

        fun signature(query: String, timestamp: String, nonce: String): String {
            val raw = query + timestamp + MarvisConfig.ACCESS_KEY + nonce
            return MessageDigest.getInstance("MD5")
                .digest(raw.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
        }

        fun expiresAtOf(info: Map<String, String>, type: LoginType, now: Long = System.currentTimeMillis()): Long {
            val abs = info["access_token_expire_time"]?.toLongOrNull() ?: 0L
            if (abs > 0) return if (abs > 1_000_000_000_000L) abs else abs * 1000
            val relative = info["expires_in"]?.toLongOrNull() ?: 0L
            if (relative > 0) return now + relative * 1000
            return now + fallbackTtl(type)
        }

        fun expiresAtOfJson(info: JsonObject?, type: LoginType, now: Long = System.currentTimeMillis()): Long {
            val abs = info?.string("access_token_expire_time")?.toLongOrNull() ?: 0L
            if (abs > 0) return if (abs > 1_000_000_000_000L) abs else abs * 1000
            val relative = info?.string("expires_in")?.toLongOrNull() ?: 0L
            if (relative > 0) return now + relative * 1000
            return now + fallbackTtl(type)
        }

        fun fallbackTtl(type: LoginType): Long =
            if (type == LoginType.WECHAT) 2 * 60 * 60 * 1000L else 30L * 24 * 60 * 60 * 1000

        /** 从粘贴内容里抠授权码：完整回调地址 / `code=xxx` / 裸 code / JSON。 */
        fun extractCode(input: String?): String? {
            val text = input?.trim().orEmpty()
            if (text.isEmpty()) return null
            runCatching {
                val url = java.net.URL(text)
                url.query?.split('&')?.forEach { pair ->
                    val key = pair.substringBefore('=')
                    if (key == "code") {
                        val value = pair.substringAfter('=', "")
                        if (value.isNotBlank()) return percentDecode(value)
                    }
                }
            }
            Regex("(?:^|[?&])code=([^&\\s]+)").find(text)?.let { return percentDecode(it.groupValues[1]) }
            if (text.startsWith("{")) {
                runCatching {
                    val root = Json.parseToJsonElement(text).jsonObject
                    val code = root.string("code") ?: root.childAt("user_info")?.string("code")
                    if (!code.isNullOrBlank() && code.length > 4) return code
                }
            }
            if (Regex("^[A-Za-z0-9_-]{8,}$").matches(text)) return text
            return null
        }

        fun stateOf(url: String?): String? {
            val text = url.orEmpty()
            Regex("[?&]state=([^&\\s#]+)").find(text)?.let { return percentDecode(it.groupValues[1]) }
            return null
        }

        private fun loginError(code: Int, msg: String): String = when (code) {
            -109 -> "登录失败（-109）：请求参数未通过校验，通常是设备标识缺失。请重试。"
            -107 -> "登录失败（-107）：授权码无效、已过期或已被使用。请重新登录。"
            else -> "登录失败（code=$code）：$msg"
        }
    }
}

internal fun JsonObject.string(key: String): String? =
    runCatching { this[key]?.jsonPrimitive?.contentOrNull }.getOrNull()

/** 取子对象；`user_info: null` / `data: null` 这种响应不能直接 `jsonObject`，否则会抛类型异常。 */
internal fun JsonObject?.childAt(key: String): JsonObject? = this?.get(key) as? JsonObject
