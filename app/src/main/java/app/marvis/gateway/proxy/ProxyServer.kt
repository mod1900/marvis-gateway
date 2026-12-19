package app.marvis.gateway.proxy

import app.marvis.gateway.marvis.MarvisAccount
import app.marvis.gateway.marvis.MarvisAccountManager
import app.marvis.gateway.marvis.MarvisAuth
import app.marvis.gateway.marvis.BeaconTicket
import app.marvis.gateway.marvis.MarvisAuthException
import app.marvis.gateway.BuildConfig
import app.marvis.gateway.marvis.MarvisCatalog
import app.marvis.gateway.marvis.MarvisConfig
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response as UpstreamResponse
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.charset.Charset
import java.security.MessageDigest
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue as BlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.Collections
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

data class ProxyOptions(
    val model: String = MarvisCatalog.defaultModel.id,
    val firstLineMode: FirstLineMode = FirstLineMode.BLOCKED,
    val firstLine: String = "",
)

enum class FirstLineMode { OFF, BLOCKED, ALWAYS }

/**
 * 本机 OpenAI 兼容网关。
 *
 * 上游本身就是 OpenAI Chat Completions，所以这里是**透明转发**：
 * 只换鉴权头（Ual-Access-* + 按本次请求现签的 uskey），补模型槽位与 tool schema，
 * 流式响应按字节转发，不做二次编解码。
 */
class ProxyServer(
    hostname: String,
    port: Int,
    private val apiKeyProvider: () -> String,
    private val accountProvider: () -> MarvisAccount?,
    private val accessTokenProvider: suspend () -> String,
    private val onAuthRejected: () -> Unit,
    private val optionsProvider: () -> ProxyOptions,
    private val onRequest: () -> Unit,
    private val onError: (String) -> Unit,
    private val logBodiesProvider: () -> Boolean = { true },
    private val isRiskBlocked: (String) -> Boolean = { false },
    private val onRiskBlocked: (String) -> Unit = {},
    private val switchToNextHealthy: (String) -> Boolean = { false },
    private val auth: MarvisAuth = MarvisAuth(),
) : NanoHTTPD(hostname, port) {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        // 与 magpie（Node fetch）保持一致走 HTTP/1.1、不跟随重定向。
        // 上游会看连接特征：Android 默认的 h2 协商更容易被风控当成非官方客户端。
        .protocols(listOf(Protocol.HTTP_1_1))
        .followRedirects(false)
        .followSslRedirects(false)
        .dispatcher(
            okhttp3.Dispatcher().apply {
                // 默认 maxRequestsPerHost = 5：多个客户端同时对话时会把请求排成队。
                maxRequests = 32
                maxRequestsPerHost = 16
            },
        )
        .build()

    init {
        // NanoHTTPD 默认单线程排队，一个流式请求会堵住整个网关；这里换成小线程池。
        asyncRunner = PooledRunner(16)
    }

    fun shutdown() {
        scope.cancel()
        stop()
    }

    override fun serve(session: IHTTPSession): Response {
        if (session.method == Method.OPTIONS) {
            return cors(newFixedLengthResponse(Response.Status.NO_CONTENT, MIME_PLAINTEXT, ""))
        }
        val path = session.uri.trimEnd('/')
        if (session.method == Method.GET && (path == "/health" || path == "/v1/health")) {
            return cors(health())
        }
        if (!authorized(session)) {
            return cors(error(Response.Status.UNAUTHORIZED, "本地 API Key 不正确", "invalid_api_key"))
        }
        return try {
            when {
                session.method == Method.GET && (path == "/v1/models" || path == "/models") ->
                    cors(models())
                session.method == Method.POST &&
                    (path == "/v1/chat/completions" || path == "/chat/completions") ->
                    cors(chat(session))
                path == "/v1/messages" || path == "/v1/responses" ->
                    cors(
                        error(
                            Response.Status.BAD_REQUEST,
                            "本网关只提供 OpenAI Chat Completions 接口：/v1/chat/completions",
                            "unsupported_endpoint",
                        ),
                    )
                else -> cors(error(Response.Status.NOT_FOUND, "不支持的接口：${session.uri}", "not_found"))
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: ProxyFailure) {
            cors(error(failure.status, failure.message, failure.type))
        } catch (exception: Exception) {
            onError(exception.message ?: "代理异常")
            cors(
                error(
                    Response.Status.INTERNAL_ERROR,
                    exception.message ?: "反代请求失败",
                    "proxy_error",
                ),
            )
        }
    }

    private fun health(): Response {
        val account = accountProvider()
        val body = buildJsonObject {
            put("status", "ok")
            put("service", "marvis-gateway")
            put("signed_in", account != null)
            put("model", MarvisCatalog.displayName(optionsProvider().model))
        }
        return newFixedLengthResponse(Response.Status.OK, "application/json", body.toString())
    }

    private fun models(): Response {
        val body = buildJsonObject {
            put("object", "list")
            put("data", buildJsonArray {
                MarvisCatalog.models.forEach { model ->
                    add(buildJsonObject {
                        put("id", model.id)
                        put("object", "model")
                        put("owned_by", "tencent")
                        put("context_length", model.context)
                        put("max_output_tokens", model.output)
                    })
                }
            })
        }
        return newFixedLengthResponse(Response.Status.OK, "application/json", body.toString())
    }

    private fun chat(session: IHTTPSession): Response {
        val raw = readBody(session) ?: throw ProxyFailure(
            Response.Status.PAYLOAD_TOO_LARGE,
            "请求体过大（上限 32 MB）",
            "payload_too_large",
        )
        val root = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull()
            ?: throw ProxyFailure(Response.Status.BAD_REQUEST, "请求体不是合法 JSON", "invalid_request_error")
        val stream = root["stream"]?.jsonPrimitive?.booleanOrNull == true
        val options = optionsProvider()
        val firstLine = when (options.firstLineMode) {
            FirstLineMode.ALWAYS -> options.firstLine.ifBlank { MarvisConfig.FALLBACK_FIRST_LINE }
            else -> null
        }
        val prepared = RequestNormalizer.prepare(root, options.model, firstLine)
        onRequest()
        val started = System.nanoTime()
        val model = prepared.model
        val kind = if (stream) "流式" else "非流式"
        val logBodies = runCatching { logBodiesProvider() }.getOrDefault(false)
        ProxyLog.info(
            "请求",
            "$model · $kind · ${raw.length / 1024.0f.roundToInt()}KB · ${session.remoteIpAddress}",
            detail = if (logBodies) "客户端原文：\n${raw.take(1500)}" else "",
        )

        if (stream) {
            val outcome = try {
                runBlocking { open(prepared, options, true) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                ProxyLog.error(kind, "$model 请求异常：${error.message ?: error::class.java.simpleName}")
                throw error
            }
            val success = outcome as? Outcome.Success
            if (success == null) {
                val failure = (outcome as Outcome.Failure).toFailure()
                ProxyLog.warn(
                    kind,
                    "$model · ${failure.message.take(160)}",
                    failure.status.requestStatus,
                    elapsed(started),
                    detail = "type=${failure.type}\n${failure.message}",
                )
                throw failure
            }
            ProxyLog.ok("流式", "$model 已建立", status = 200, elapsedMs = elapsed(started))
            return streamResponse(success, model, started)
        }

        val outcome = try {
            runBlocking { withTimeout(NON_STREAM_TIMEOUT_MS) { open(prepared, options, false) } }
        } catch (timeout: TimeoutCancellationException) {
            // 以前这里会把 CancellationException 直接抛给 NanoHTTPD，客户端只看到连接被断开；
            // 现在给出一个明确的 504，日志里也能看到是哪一次请求超时。
            ProxyLog.error(kind, "$model 上游 ${NON_STREAM_TIMEOUT_MS / 1000}s 没有返回，已中止", elapsedMs = elapsed(started))
            throw ProxyFailure(
                Response.Status.REQUEST_TIMEOUT,
                "上游 ${NON_STREAM_TIMEOUT_MS / 1000} 秒没有返回，已中止本次请求。",
                "upstream_timeout",
            )
        }
        return when (outcome) {
            is Outcome.Failure -> {
                val failure = outcome.toFailure()
                ProxyLog.warn(
                    kind,
                    "$model · ${failure.message.take(160)}",
                    failure.status.requestStatus,
                    elapsed(started),
                    detail = "type=${failure.type}\n${failure.message}",
                )
                throw failure
            }
            is Outcome.Success -> outcome.response.use { response ->
                val text = response.body?.string().orEmpty()
                ProxyLog.ok(
                    kind,
                    "$model 完成 · ${text.length / 1024.0f.roundToInt()}KB",
                    status = 200,
                    elapsedMs = elapsed(started),
                    detail = if (logBodies) "上游返回：\n${text.take(1200)}" else "",
                )
                newFixedLengthResponse(Response.Status.OK, "application/json", text)
            }
        }
    }

    private fun elapsed(started: Long): Long = (System.nanoTime() - started) / 1_000_000

    private fun streamResponse(success: Outcome.Success, model: String, started: Long): Response {
        val input = QueueInputStream()
        var call: Call? = success.call
        var bytes = 0L
        val job: Job = scope.launch {
            try {
                val stream = success.response.body?.byteStream()
                    ?: throw IOException("上游没有返回响应体")
                val buffer = ByteArray(16 * 1024)
                stream.use {
                    while (true) {
                        val read = it.read(buffer)
                        if (read < 0) break
                        if (read == 0) continue
                        bytes += read
                        input.offer(buffer.copyOf(read))
                    }
                }
                ProxyLog.ok("流结束", "$model · ${bytes / 1024}KB", elapsedMs = elapsed(started))
            } catch (cancelled: CancellationException) {
                call?.cancel()
            } catch (error: Exception) {
                if (input.isOpen) input.offer(sseError(error.message ?: "上游连接中断"))
                ProxyLog.error(
                    "流中断",
                    error.message ?: "上游连接中断",
                    elapsedMs = elapsed(started),
                    detail = error.stackTraceToString().take(1200),
                )
            } finally {
                success.response.close()
                call = null
                input.finish()
            }
        }
        input.onClose = {
            call?.cancel()
            job.cancel()
        }
        return newChunkedResponse(Response.Status.OK, "text/event-stream; charset=utf-8", input).apply {
            addHeader("Cache-Control", "no-cache, no-transform")
            addHeader("X-Accel-Buffering", "no")
        }
    }

    /** 带重试的上游请求：登录过期刷新一次、内容过滤换首行一次、风控换 uskey 一次。 */
    private suspend fun open(
        prepared: RequestNormalizer.Prepared,
        options: ProxyOptions,
        stream: Boolean,
    ): Outcome {
        var body = prepared.body
        var firstLineApplied = prepared.firstLineApplied
        var refreshed = false
        var connectionRetried = false
        var transientRetried = false
        var riskSwitches = 0

        while (true) {
            val account = accountProvider()
                ?: return Outcome.Failure(401, "请先在 App 内登录 Marvis 账号", "sign_in_required")
            // 《供应商修复说明》：刚触发风控时连续发请求会加重拦截。
            // 冷却期内不再打上游：有其它可用账号就自动切过去，否则直接告诉客户端稍后再试。
            if (isRiskBlocked(account.openid)) {
                if (riskSwitches < MAX_RISK_SWITCHES && switchToNextHealthy(account.openid)) {
                    riskSwitches++
                    refreshed = false
                    transientRetried = false
                    connectionRetried = false
                    ProxyLog.info("风控", "当前账号冷却中，自动切换到下一个账号")
                    continue
                }
                return Outcome.Failure(
                    503,
                    riskCooldownMessage(account),
                    "risk_cooldown",
                )
            }
            val token = try {
                accessTokenProvider()
            } catch (error: MarvisAuthException) {
                ProxyLog.warn("登录态", error.message ?: "登录已失效")
                return Outcome.Failure(401, error.message ?: "登录已失效，请重新登录", "sign_in_expired")
            } catch (error: Exception) {
                ProxyLog.error("登录态", error.message ?: error::class.java.simpleName)
                return Outcome.Failure(401, "读取登录态失败：${error.message ?: "未知错误"}", "sign_in_expired")
            }
            val payload = body.toString()
            // 每次尝试都重新出票：票据与本次请求的 bus_info 绑定，不能复用。
            val request = try {
                auth.chatRequest(account, token, payload)
            } catch (error: MarvisAuthException) {
                return Outcome.Failure(
                    503,
                    error.message ?: "设备指纹签发失败，无法请求上游",
                    "fingerprint_unavailable",
                )
            } catch (error: Exception) {
                return Outcome.Failure(
                    503,
                    "设备指纹签发失败：${error.message ?: error::class.java.simpleName}",
                    "fingerprint_unavailable",
                )
            }
            val call = client.newCall(request)
            // 流式连接要一直挂着，非流式必须自己兜底，避免上游卡死把线程占满。
            call.timeout().timeout(if (stream) 0L else 300L, TimeUnit.SECONDS)
            val response = try {
                withContext(Dispatchers.IO) { call.execute() }
            } catch (error: IOException) {
                if (!connectionRetried) {
                    connectionRetried = true
                    continue
                }
                return Outcome.Failure(
                    503,
                    "连不上 Marvis 网关：${error.message}",
                    "upstream_unreachable",
                    detail = error.stackTraceToString().take(1200),
                )
            }

            if (response.isSuccessful) return Outcome.Success(call, response)

            val text = runCatching { response.body?.string().orEmpty() }.getOrDefault("")
            val code = response.code
            response.close()

            if (!refreshed && (code == 401 || AUTH_EXPIRED.containsMatchIn(text))) {
                refreshed = true
                ProxyLog.info("续期", "登录态过期，刷新后重试一次")
                onAuthRejected()
                continue
            }
            if (RISK_BLOCK.containsMatchIn(text)) {
                // 标记这个账号进入风控冷却，避免后续请求继续触发 4100404。
                onRiskBlocked(account.openid)
                ProxyLog.warn(
                    "风控",
                    "账号 ${account.nickname ?: account.maskedOpenid()} 返回 4100404，暂停 ${MarvisAccountManager.RISK_COOLDOWN_MS / 1000} 秒",
                    code,
                    detail = "上游原话：\n${text.take(1200)}",
                )
                // 多账号时自动切到下一个可用账号重试一次（此时还没开始向客户端写任何响应，重试安全）。
                if (riskSwitches < MAX_RISK_SWITCHES && switchToNextHealthy(account.openid)) {
                    riskSwitches++
                    refreshed = false
                    transientRetried = false
                    connectionRetried = false
                    ProxyLog.info("风控", "已自动切换到下一个账号重试本次请求")
                    continue
                }
                // 4100404 是上游按账号/设备/出口做的拦截，同一账号换 uskey、重发同一请求都不会解除。
                return Outcome.Failure(503, riskMessage(options, account), "risk_blocked", "上游原话：\n${text.take(1200)}")
            }
            if (!transientRetried && text.contains("3000101")) {
                // 新版 magpie 实测：3000101 可能是上游瞬时抖动，同报文重发有机会成功。
                transientRetried = true
                ProxyLog.info("重试", "上游 3000101 瞬时错误，同报文重发一次")
                continue
            }
            if (CONTENT_FILTER.containsMatchIn(text) &&
                options.firstLineMode == FirstLineMode.BLOCKED && !firstLineApplied
            ) {
                // 4100406「非法请求」实测最常见成因是 system 首行里的身份词；换一句再发一次。
                val line = options.firstLine.ifBlank { MarvisConfig.FALLBACK_FIRST_LINE }
                val next = RequestNormalizer.rewriteFirstLine(body, line)
                if (next != null) {
                    body = next
                    firstLineApplied = true
                    ProxyLog.info("首行改写", "上游内容过滤拦截，换中性首行重试")
                    continue
                }
            }
            return Outcome.Failure(
                code,
                describe(code, text),
                errorType(code, text),
                "上游原话：\n${text.take(1200)}",
            )
        }
    }

    private fun riskCooldownMessage(account: MarvisAccount): String {
        val seconds = (MarvisAccountManager.RISK_COOLDOWN_MS / 1000).toInt()
        val name = account.nickname ?: account.loginType.label + " 账号"
        return "当前账号（$name）刚触发上游风控（4100404），已暂停 ${seconds} 秒，避免继续请求加重拦截。\n" +
            "有其它已保存账号会自动切换；没有的话请等待约 ${seconds} 秒，或在「反代」页添加 / 切换到其它账号后再试。"
    }

    /** 4100404 不给“重试”建议：上游没有公开成因，重试只会继续吃风控。 */
    private fun riskMessage(options: ProxyOptions, account: MarvisAccount): String {
        val guid = if (account.guid.isNotBlank()) "已携带" else "缺失"
        return "上游风控拦截（4100404）：腾讯网关拒绝了这次请求。\n" +
            "本机已用官方 SDK 按本次请求现签票据（qimei36 + uskey，${BeaconTicket.status()}），" +
            "场景 agent_chat、agentTag main。" +
            "槽位 ${MarvisCatalog.canonical(options.model)}、设备标识$guid、登录方式 ${account.loginType.label}。\n" +
            "仍被拦多半是账号或当前出口网络的风险判定：① 用官方 Marvis 客户端在同一网络确认该账号能正常对话；" +
            "② 切换 Wi-Fi 与移动数据对比；③ 隔一段时间或换备用账号（可添加多个账号，被拦时自动切换）。\n" +
            "连续重试不会解除拦截；已为该账号设置 ${MarvisAccountManager.RISK_COOLDOWN_MS / 1000} 秒冷却，期间不再发送请求。\n" +
            "（App ${BuildConfig.VERSION_NAME}）"
    }

    private fun describe(code: Int, text: String): String = when {
        CONTENT_FILTER.containsMatchIn(text) ->
            "上游内容过滤拦下了系统提示词首句（不是密钥或登录问题）。" +
                "请在「反代」页把首行改写设为「被拦时改写」或「总是改写」，换一句不含 agent 产品名的系统提示词首行。"
        MODEL_ISSUE.containsMatchIn(text) || code == 404 ->
            "该模型当前账号不可用，请换用 deepseek-v4-1-flash-261017-antidowngrade 或 hy4：${text.take(300)}"
        text.contains("3000101") ->
            "上游临时参数错误（3000101），已重试一次仍未成功，请稍后再发。"
        text.isBlank() -> "上游返回 HTTP $code"
        else -> "上游返回 HTTP $code：${text.take(500)}"
    }

    private fun errorType(code: Int, text: String): String = when {
        CONTENT_FILTER.containsMatchIn(text) -> "content_filtered"
        RISK_BLOCK.containsMatchIn(text) -> "risk_blocked"
        MODEL_ISSUE.containsMatchIn(text) || code == 404 -> "model_unavailable"
        text.contains("3000101") -> "upstream_transient_invalid_parameter"
        code == 401 -> "sign_in_expired"
        else -> "upstream_error"
    }

    /**
     * 读取请求体并按 UTF-8（或 Content-Type 里声明的编码）解码。
     *
     * 不能用 NanoHTTPD 的 `session.parseBody`：它的 `ContentType.getEncoding()` 在
     * `Content-Type` 没带 `charset=` 时回退到 **US-ASCII**，`new String(bytes, "US-ASCII")`
     * 会把中文等非 ASCII 字符全部变成 `?`；而多数第三方客户端（Node fetch / DSH 等）
     * 默认只发 `Content-Type: application/json`，结果上游模型收到的就是乱码。
     *
     * 同时补上 NanoHTTPD 不支持的 `Transfer-Encoding: chunked` 请求体。
     */
    private fun readBody(session: IHTTPSession): String? {
        val headers = session.headers
        val input = session.inputStream
        val chunked = headers["transfer-encoding"]?.lowercase()?.contains("chunked") == true
        val length = headers["content-length"]?.trim()?.toLongOrNull()
        val bytes: ByteArray = when {
            chunked -> readChunked(input) ?: return null
            length != null && length > 0 -> {
                if (length > MAX_BODY_BYTES) return null
                readExactly(input, length.toInt()) ?: return null
            }
            else -> ByteArray(0)
        }
        if (bytes.size > MAX_BODY_BYTES) return null
        return String(bytes, charsetOf(headers["content-type"]))
    }

    private fun charsetOf(contentType: String?): Charset {
        val name = contentType
            ?.let { CHARSET_PARAM.find(it)?.groupValues?.get(1) }
            ?.takeIf { it.isNotBlank() }
            ?: return Charsets.UTF_8
        return runCatching { Charset.forName(name) }.getOrDefault(Charsets.UTF_8)
    }

    /** 读满 [size] 个字节；流提前结束返回 null。 */
    private fun readExactly(input: InputStream, size: Int): ByteArray? {
        val out = ByteArray(size)
        var offset = 0
        while (offset < size) {
            val read = try {
                input.read(out, offset, size - offset)
            } catch (error: IOException) {
                return null
            }
            if (read < 0) return null
            if (read == 0) continue
            offset += read
        }
        return out
    }

    /** 解析 `Transfer-Encoding: chunked` 的请求体（NanoHTTPD 原生不支持）。 */
    private fun readChunked(input: InputStream): ByteArray? {
        val out = ByteArrayOutputStream()
        while (true) {
            val line = readLine(input) ?: return null
            val size = line.substringBefore(';').trim().toIntOrNull(16) ?: return null
            if (size == 0) {
                // 末尾 trailer（如果有）读到空行为止
                while (true) {
                    val trailer = readLine(input) ?: break
                    if (trailer.isEmpty()) break
                }
                break
            }
            if (size < 0 || out.size() + size > MAX_BODY_BYTES) return null
            val chunk = readExactly(input, size) ?: return null
            out.write(chunk)
            readLine(input) // 块尾 CRLF
        }
        return out.toByteArray()
    }

    /** 按字节读一行（到 LF），去掉行尾 CR；EOF 前没有任何内容时返回 null。 */
    private fun readLine(input: InputStream): String? {
        val line = ByteArrayOutputStream()
        while (true) {
            val b = try {
                input.read()
            } catch (error: IOException) {
                return null
            }
            if (b < 0) return if (line.size() == 0) null else String(line.toByteArray(), Charsets.ISO_8859_1)
            if (b == '\n'.code) break
            if (line.size() > 8192) return null
            line.write(b)
        }
        return String(line.toByteArray(), Charsets.ISO_8859_1).removeSuffix("\r")
    }

    private fun authorized(session: IHTTPSession): Boolean {
        val expected = apiKeyProvider()
        if (expected.isBlank()) return true
        val bearer = session.headers["authorization"]
            ?.removePrefix("Bearer ")
            ?.removePrefix("bearer ")
            ?.trim()
        val provided = bearer?.takeIf { it.isNotBlank() } ?: session.headers["x-api-key"]?.trim()
        return provided != null && MessageDigest.isEqual(
            provided.toByteArray(),
            expected.toByteArray(),
        )
    }

    private fun error(status: Response.Status, message: String, type: String): Response {
        val body = buildJsonObject {
            put("error", buildJsonObject {
                put("message", message)
                put("type", type)
                put("code", status.requestStatus)
            })
        }
        return newFixedLengthResponse(status, "application/json", body.toString())
    }

    private fun cors(response: Response): Response {
        response.addHeader("Access-Control-Allow-Origin", "*")
        response.addHeader("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
        response.addHeader("Access-Control-Allow-Headers", "*")
        return response
    }

    private fun sseError(message: String): ByteArray {
        val payload = buildJsonObject {
            put("error", buildJsonObject {
                put("message", message)
                put("type", "upstream_error")
            })
        }
        return "data: $payload\n\ndata: [DONE]\n\n".toByteArray(Charsets.UTF_8)
    }

    private sealed interface Outcome {
        data class Success(val call: Call, val response: UpstreamResponse) : Outcome
        data class Failure(
            val status: Int,
            val message: String,
            val type: String = "upstream_error",
            val detail: String = "",
        ) : Outcome {
            fun toFailure(): ProxyFailure = ProxyFailure(
                Response.Status.values().firstOrNull { it.requestStatus == status }
                    ?: Response.Status.INTERNAL_ERROR,
                message,
                type,
            )
        }
    }

    private class ProxyFailure(
        val status: Response.Status,
        override val message: String,
        val type: String,
    ) : IOException(message)

    private class QueueInputStream : InputStream() {
        private val queue = BlockingQueue<ByteArray>(512)
        private var buffer = ByteArray(0)
        private var offset = 0

        @Volatile
        var isOpen = true
            private set

        var onClose: (() -> Unit)? = null

        fun offer(bytes: ByteArray) {
            if (isOpen) queue.put(bytes)
        }

        fun finish() {
            if (isOpen) queue.put(END)
        }

        override fun read(): Int {
            val one = ByteArray(1)
            val read = read(one, 0, 1)
            return if (read < 0) -1 else one[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            while (offset >= buffer.size) {
                val next = queue.take()
                if (next === END) {
                    isOpen = false
                    return -1
                }
                buffer = next
                offset = 0
            }
            val count = minOf(len, buffer.size - offset)
            System.arraycopy(buffer, offset, b, off, count)
            offset += count
            return count
        }

        override fun available(): Int = buffer.size - offset

        override fun close() {
            if (!isOpen) return
            isOpen = false
            queue.clear()
            queue.put(END)
            onClose?.invoke()
        }

        companion object {
            private val END = ByteArray(0)
        }
    }

    /** 固定大小线程池：流式请求各自占一个线程，不会被 NanoHTTPD 默认单线程串行化。 */
    private class PooledRunner(size: Int) : NanoHTTPD.AsyncRunner {
        private val pool = ThreadPoolExecutor(
            size,
            size,
            30L,
            TimeUnit.SECONDS,
            LinkedBlockingQueue(),
        ) { runnable ->
            Thread(runnable, "marvis-http").apply { isDaemon = true }
        }
        private val running = Collections.newSetFromMap(
            ConcurrentHashMap<NanoHTTPD.ClientHandler, Boolean>(),
        )

        override fun exec(code: NanoHTTPD.ClientHandler) {
            running.add(code)
            pool.execute {
                try {
                    code.run()
                } finally {
                    running.remove(code)
                }
            }
        }

        override fun closed(handler: NanoHTTPD.ClientHandler) {
            running.remove(handler)
        }

        override fun closeAll() {
            running.forEach { runCatching { it.close() } }
            running.clear()
            pool.shutdownNow()
        }
    }

    companion object {
        private const val MAX_BODY_BYTES = 32L * 1024 * 1024

        /** 非流式请求的上游等待上限，超时返回 504 而不是把连接直接掐掉。 */
        private const val NON_STREAM_TIMEOUT_MS = 300_000L

        private val CHARSET_PARAM = Regex("charset\\s*=\\s*\"?([A-Za-z0-9._-]+)", RegexOption.IGNORE_CASE)

        private val AUTH_EXPIRED = Regex("4100403|登录态过期|未登录")
        private val RISK_BLOCK = Regex("4100404|风控拦截")

        /** 单次请求最多因风控自动切换几个账号，避免多账号时无限循环。 */
        private const val MAX_RISK_SWITCHES = 3
        private val MODEL_ISSUE = Regex(
            "model.*not (found|exist|allowed|available)|no such model|不支持.*模型|模型.*(不存在|未开通|不可用)|无效模型\\s*id|4130001|4100402",
            RegexOption.IGNORE_CASE,
        )
        private val CONTENT_FILTER = Regex("非法请求|permission_error|4100406", RegexOption.IGNORE_CASE)
    }
}