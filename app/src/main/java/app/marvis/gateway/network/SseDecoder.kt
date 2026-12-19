package app.marvis.gateway.network

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

data class ChatDelta(
    val content: String = "",
    val reasoning: String = "",
    val finished: Boolean = false,
)

object SseDecoder {
    private val json = Json { ignoreUnknownKeys = true }

    fun decode(payload: String): ChatDelta? {
        val data = payload.trim()
        if (data.isEmpty()) return null
        if (data == "[DONE]") return ChatDelta(finished = true)
        val root = runCatching { json.parseToJsonElement(data).jsonObject }.getOrElse {
            throw IllegalStateException("服务返回了无法解析的数据")
        }
        root["error"]?.let { error ->
            val message = if (error is JsonObject) {
                error["message"]?.jsonPrimitive?.content
            } else error.jsonPrimitive.content
            throw IllegalStateException(message ?: "上游服务错误")
        }
        val choice = root["choices"]?.jsonArray?.firstOrNull()?.jsonObject ?: return null
        choice["finish_reason"]?.jsonPrimitive?.content?.let { reason ->
            if (reason != "null" && reason.isNotEmpty()) return ChatDelta(finished = true)
        }
        val delta = choice["delta"]?.jsonObject ?: choice["message"]?.jsonObject ?: return null
        return ChatDelta(
            content = delta["content"]?.jsonPrimitive?.content.orEmpty(),
            reasoning = (
                delta["reasoning_content"]?.jsonPrimitive?.content
                    ?: delta["reasoning"]?.jsonPrimitive?.content
                ).orEmpty(),
        )
    }

    fun decodeComplete(payload: String): ChatDelta {
        val root = json.parseToJsonElement(payload).jsonObject
        root["error"]?.jsonObject?.get("message")?.jsonPrimitive?.content?.let {
            throw IllegalStateException(it)
        }
        val message = root["choices"]?.jsonArray?.firstOrNull()
            ?.jsonObject?.get("message")?.jsonObject
            ?: throw IllegalStateException("响应中没有 message")
        return ChatDelta(
            content = message["content"]?.jsonPrimitive?.content.orEmpty(),
            reasoning = message["reasoning_content"]?.jsonPrimitive?.content.orEmpty(),
            finished = true,
        )
    }
}
