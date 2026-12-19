package app.marvis.gateway.network

import app.marvis.gateway.data.AppSettings
import app.marvis.gateway.data.ChatMessage
import app.marvis.gateway.data.Role
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.job
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

/** 客户端侧只用 OpenAI Chat Completions —— 指向本机反代或任何兼容服务。 */
class MarvisChatApi(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build(),
) {
    private val json = Json { ignoreUnknownKeys = true }

    fun chat(
        settings: AppSettings,
        history: List<ChatMessage>,
    ): Flow<ChatDelta> = flow {
        require(settings.baseUrl.isNotBlank()) { "请先填写反代服务地址" }
        require(settings.model.isNotBlank()) { "请先填写模型名称" }

        val payload = buildJsonObject {
            put("model", settings.model.trim())
            put("stream", settings.streaming)
            put("temperature", settings.temperature)
            put("messages", buildJsonArray {
                if (settings.systemPrompt.isNotBlank()) {
                    add(buildJsonObject {
                        put("role", "system")
                        put("content", settings.systemPrompt)
                    })
                }
                history.filter { !it.isError && it.content.isNotBlank() }.takeLast(50).forEach { message ->
                    add(buildJsonObject {
                        put("role", if (message.role == Role.USER) "user" else "assistant")
                        put("content", message.content)
                    })
                }
            })
        }
        val requestBuilder = Request.Builder()
            .url(chatUrl(settings.baseUrl))
            .header("Accept", if (settings.streaming) "text/event-stream" else "application/json")
            .header("Content-Type", "application/json")
            .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
        if (settings.apiKey.isNotBlank()) {
            requestBuilder.header("Authorization", "Bearer ${settings.apiKey.trim()}")
        }

        val call = client.newCall(requestBuilder.build())
        currentCoroutineContext().job.invokeOnCompletion { cause ->
            if (cause is CancellationException) call.cancel()
        }
        try {
            call.execute().use { response ->
                val body = response.body ?: throw IOException("服务返回空响应")
                if (!response.isSuccessful) {
                    val detail = runCatching { body.string().take(1200) }.getOrDefault("")
                    throw IOException(friendlyHttpError(response.code, detail))
                }
                if (settings.streaming) {
                    val source = body.source()
                    while (!source.exhausted()) {
                        val line = source.readUtf8Line() ?: break
                        if (!line.startsWith("data:")) continue
                        val delta = SseDecoder.decode(line.removePrefix("data:").trimStart())
                        if (delta != null) {
                            emit(delta)
                            if (delta.finished) break
                        }
                    }
                } else {
                    emit(SseDecoder.decodeComplete(body.string()))
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: IOException) {
            if (currentCoroutineContext().job.isActive.not()) throw CancellationException()
            if (error is java.net.ConnectException ||
                error.message?.contains("Failed to connect", ignoreCase = true) == true
            ) {
                throw IOException("连不上本机反代服务（未启动或端口已变化）。请到「反代」页确认服务运行中，或在「设置」改用外部接口。", error)
            }
            throw IOException(if (error.message.isNullOrBlank()) "网络连接失败" else error.message, error)
        }
    }.flowOn(Dispatchers.IO)

    companion object {
        fun chatUrl(baseUrl: String): String {
            val base = baseUrl.trim().trimEnd('/')
            require(base.startsWith("http://") || base.startsWith("https://")) {
                "服务地址必须以 http:// 或 https:// 开头"
            }
            return when {
                base.endsWith("/v1/chat/completions") -> base
                base.endsWith("/v1") -> "$base/chat/completions"
                else -> "$base/v1/chat/completions"
            }
        }

        private fun friendlyHttpError(code: Int, detail: String): String {
            val root = runCatching { Json.parseToJsonElement(detail).jsonObject }.getOrNull()
            val error = root?.get("error")?.jsonObject
            val message = error?.get("message")?.jsonPrimitive?.content
            val type = error?.get("type")?.jsonPrimitive?.content.orEmpty()
            val suffix = message ?: detail.take(220)
            // 本机网关给出的这几类提示本身已经可读，直接透出，别再套一层 HTTP 前缀。
            if (type in setOf("risk_blocked", "content_filtered", "model_unavailable", "sign_in_required", "sign_in_expired")) {
                return message ?: suffix
            }
            val cloudflare = detail.contains("browser_signature_banned") ||
                detail.contains("\"error_code\":\"1010\"") || detail.contains("Error 1010")
            return when {
                cloudflare -> "接口的 Cloudflare 拦截了当前客户端，请换网络或联系接口提供方"
                code == 400 -> "模型或请求参数无效${if (suffix.isBlank()) "" else "：$suffix"}"
                code == 401 -> "API Key 不正确，或 Marvis 登录态已过期：$suffix"
                code == 403 -> "接口或上游拒绝访问：$suffix"
                code == 404 -> "接口或模型不存在，请在设置中重新获取模型：$suffix"
                code == 429 -> "请求过于频繁或账号额度不足"
                code == 503 -> suffix
                code in 500..599 -> "反代服务暂时不可用（HTTP $code）${if (suffix.isBlank()) "" else "：$suffix"}"
                else -> "请求失败（HTTP $code）${if (suffix.isBlank()) "" else "：$suffix"}"
            }
        }
    }
}
