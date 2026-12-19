package app.marvis.gateway.proxy

import app.marvis.gateway.marvis.MarvisCatalog
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * 请求体适配（对齐 magpie 的 `sanitizeChatBody`，发送前恒定执行）：
 *  - 客户端传真实模型名 → 换成上游槽位名
 *  - 补齐 tools[].function.parameters 的 `type: "object"`（Marvis 校验很严，缺一个就 400）
 *  - 空 `tools` 整键删除
 *  - system / developer 里的英文身份句换成中性中文句（上游内容过滤会拦）
 *  - system 首行改写（可选）：上游内容过滤只拦 system 第一行里的身份词
 */
object RequestNormalizer {
    data class Prepared(
        val body: JsonObject,
        /** 实际发给上游的槽位名（日志里用它，别用客户端传进来的名字）。 */
        val model: String,
        val firstLineApplied: Boolean,
    )

    fun prepare(root: JsonObject, model: String?, firstLineToApply: String?): Prepared {
        var body = root
        val requested = body["model"]?.jsonPrimitive?.contentOrNull
        val slot = MarvisCatalog.canonical(if (requested.isNullOrBlank()) model else requested)
        if (requested != slot) body = JsonObject(body + ("model" to JsonPrimitive(slot)))

        val tools = body["tools"]
        if (tools is JsonArray) {
            if (tools.isEmpty()) {
                // 上游把 tools: [] 当成「有函数能力但没有定义」，会把调用写进正文；整键删掉。
                body = JsonObject(body - "tools")
            } else {
                val normalized = normalizeTools(tools)
                if (normalized != tools) body = JsonObject(body + ("tools" to normalized))
            }
        }

        // 身份句改写恒定执行：上游 4100406 拦的是「这句话本身」，等被拦再改就多打一次。
        IdentityRewriter.rewriteMessages(body)?.let { (next, _) -> body = next }

        var applied = false
        if (!firstLineToApply.isNullOrBlank()) {
            val next = withFirstLine(body, firstLineToApply)
            if (next != null) {
                body = next
                applied = true
            }
        }
        return Prepared(body, slot, applied)
    }

    fun rewriteFirstLine(root: JsonObject, text: String): JsonObject? = withFirstLine(root, text)

    fun firstLine(root: JsonObject): String {
        val messages = root["messages"] as? JsonArray ?: return ""
        for (element in messages) {
            val message = element as? JsonObject ?: continue
            if (message["role"]?.jsonPrimitive?.contentOrNull != "system") continue
            val content = message["content"] as? JsonPrimitive ?: continue
            val text = content.contentOrNull ?: continue
            if (text.isBlank()) return ""
            return text.substringBefore('\n').trim()
        }
        return ""
    }

    private fun withFirstLine(root: JsonObject, text: String): JsonObject? {
        val messages = root["messages"] as? JsonArray ?: return null
        var changed = false
        val updated = messages.map { element ->
            if (changed) return@map element
            val message = element as? JsonObject ?: return@map element
            if (message["role"]?.jsonPrimitive?.contentOrNull != "system") return@map element
            val primitive = message["content"] as? JsonPrimitive ?: return@map element
            val content = primitive.contentOrNull ?: return@map element
            if (content.isBlank()) return@map element
            changed = true
            val cut = content.indexOf('\n')
            val rest = if (cut < 0) "" else content.substring(cut)
            JsonObject(message + ("content" to JsonPrimitive(text + rest)))
        }
        if (!changed) return null
        return JsonObject(root + ("messages" to JsonArray(updated)))
    }

    private fun normalizeTools(tools: JsonArray): JsonArray {
        var changed = false
        val out = tools.map { element ->
            val tool = element as? JsonObject ?: return@map element
            val function = tool["function"] as? JsonObject ?: return@map element
            val parameters = function["parameters"] ?: return@map element
            val filled = withObjectType(parameters)
            if (filled === parameters) return@map element
            changed = true
            JsonObject(tool + ("function" to JsonObject(function + ("parameters" to filled))))
        }
        return if (changed) JsonArray(out) else tools
    }

    /** 递归补齐对象 schema 的 `type: "object"`，只补缺失的，不动其他字段。 */
    private fun withObjectType(element: JsonElement): JsonElement = when (element) {
        is JsonArray -> {
            var changed = false
            val items = element.map {
                val next = withObjectType(it)
                if (next !== it) changed = true
                next
            }
            if (changed) JsonArray(items) else element
        }
        is JsonObject -> {
            var changed = false
            val out = LinkedHashMap<String, JsonElement>()
            for ((key, value) in element) {
                val next = withObjectType(value)
                if (next !== value) changed = true
                out[key] = next
            }
            if (out.containsKey("properties") && !out.containsKey("type")) {
                out["type"] = JsonPrimitive("object")
                changed = true
            }
            if (changed) JsonObject(out) else element
        }
        else -> element
    }
}