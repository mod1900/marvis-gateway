package app.marvis.gateway.network

import app.marvis.gateway.marvis.MarvisCatalog
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit

data class RemoteModel(
    val id: String,
    val displayName: String = id,
)

/** 外部 OpenAI 兼容服务的模型发现；magpie 的 ID 通常是 `marvis/hy4` 这种形式。 */
class ModelCatalogApi(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build(),
) {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    fun fetch(baseUrl: String, apiKey: String): List<RemoteModel> {
        val request = Request.Builder()
            .url(modelsUrl(baseUrl))
            .header("Accept", "application/json")
            .apply { if (apiKey.isNotBlank()) header("Authorization", "Bearer ${apiKey.trim()}") }
            .get()
            .build()
        client.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful) throw IOException(friendlyError(response.code, text))
            val root = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull()
                ?: throw IOException("模型接口返回的不是 JSON")
            val data = root["data"] as? kotlinx.serialization.json.JsonArray
                ?: throw IOException("模型接口缺少 data 列表")
            val models = data.mapNotNull { element ->
                val item = element as? JsonObject ?: return@mapNotNull null
                val id = item["id"]?.jsonPrimitive?.content?.trim().orEmpty()
                if (id.isEmpty()) return@mapNotNull null
                val name = item["display_name"]?.jsonPrimitive?.content?.trim()
                    ?.takeIf { it.isNotEmpty() } ?: id
                RemoteModel(id, name)
            }.distinctBy { it.id }
            if (models.isEmpty()) throw IOException("接口当前没有返回可用模型")
            return models
        }
    }

    companion object {
        fun modelsUrl(baseUrl: String): String {
            val base = baseUrl.trim().trimEnd('/')
            require(base.startsWith("http://") || base.startsWith("https://")) {
                "服务地址必须以 http:// 或 https:// 开头"
            }
            return when {
                base.endsWith("/chat/completions") ->
                    base.removeSuffix("chat/completions") + "models"
                base.endsWith("/v1") -> "$base/models"
                else -> "$base/v1/models"
            }
        }

        /** 优先精确匹配；否则兼容 marvis 前缀、真实模型名和旧槽位，最后才用服务端首项。 */
        fun resolveModel(requested: String, models: List<RemoteModel>): String {
            if (models.isEmpty()) return requested
            val wanted = requested.trim()
            models.firstOrNull { it.id.equals(wanted, true) }?.let { return it.id }
            models.firstOrNull { it.displayName.equals(wanted, true) }?.let { return it.id }

            val bare = MarvisCatalog.withoutProvider(wanted)
            models.firstOrNull { it.id.equals("marvis/$bare", true) }?.let { return it.id }
            models.firstOrNull { MarvisCatalog.withoutProvider(it.id).equals(bare, true) }
                ?.let { return it.id }

            val known = MarvisCatalog.find(wanted)
            if (known != null) {
                val candidates = listOf(known.id, known.slot)
                for (candidate in candidates) {
                    models.firstOrNull {
                        it.id.equals(candidate, true) || it.id.equals("marvis/$candidate", true)
                    }?.let { return it.id }
                }
            }
            return models.first().id
        }

        fun friendlyError(code: Int, text: String): String {
            val root = runCatching { Json.parseToJsonElement(text).jsonObject }.getOrNull()
            val error = root?.get("error") as? JsonObject
            val detail = error?.get("message")?.jsonPrimitive?.content
                ?: root?.get("msg")?.jsonPrimitive?.content
                ?: root?.get("detail")?.jsonPrimitive?.content
                ?: text.take(180)
            val cloudflare = root?.get("error_code")?.jsonPrimitive?.content == "1010" ||
                text.contains("browser_signature_banned")
            return when {
                cloudflare -> "接口的 Cloudflare 拦截了当前客户端，请换网络或联系接口提供方"
                code == 401 || code == 403 -> "接口拒绝访问（HTTP $code）：请检查 API Key。$detail"
                code == 404 -> "没有找到模型接口，请检查地址是否以 /v1 结尾"
                else -> "获取模型失败（HTTP $code）：$detail"
            }
        }
    }
}