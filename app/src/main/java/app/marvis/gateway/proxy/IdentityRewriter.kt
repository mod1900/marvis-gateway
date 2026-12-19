package app.marvis.gateway.proxy

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * 身份句改写（对齐 magpie-providers-hub@0.13.27 的 `rewriteIdentityMessages`）。
 *
 * 上游内容过滤（4100406 非法请求）实测会拦 `messages[]` 里 system / developer 角色的
 * 英文身份句。这里**只换身份本体**，同位语与后续约束原样保留：
 *
 *   `You are Claude Code, Anthropic's official CLI for Claude.`
 *   → `你是运行在开发者终端里的编程助手, Anthropic's official CLI for Claude.`
 *
 * 只认明确点名厂商/产品的身份句；认不出的一律不动 —— 静默改写别人的系统提示
 * 比被拦更难查。用户自己写的 user / assistant 内容一个字都不碰。
 */
object IdentityRewriter {

    /** 替换成的中性身份句（等价语义：终端里的编程助手），不带句末标点。 */
    const val NEUTRAL_IDENTITY = "你是运行在开发者终端里的编程助手"

    /**
     * 身份句骨架：`You are …` / `I'm …` / `This is …`。
     * 末尾用不消费字符的前瞻限定边界，同位语（`, …`）与句末标点留在原位；
     * 否定前瞻挡住 `Claude Code's …` 这类所有格。
     */
    private val IDENTITY_SENTENCE = Regex(
        """(?:You\s+are|You['’]re|I\s+am|I['’]m|This\s+is)\s+""" +
            """(?!Claude\s+Code['’]s)([^,.;!?。！？；\n]{1,120})(?!['’]s)""" +
            """(?=\s*(?:,|[.:;!?。！？；]|$))""",
        RegexOption.IGNORE_CASE,
    )

    /** 命中这些词才算身份句（含上游实测 403 的两族无厂商名短语）。 */
    private val IDENTITY_MARK = Regex(
        """claude|codex|anthropic|openai|chatgpt|gpt-\d|gemini|copilot|cursor|windsurf""" +
            """|deepseek\s+harness|ai\s+coding\s+assistant""",
        RegexOption.IGNORE_CASE,
    )

    private val REWRITE_ROLES = setOf("system", "developer")

    /** 文本里有没有需要改写的身份句（用于判断是否值得重发）。 */
    fun hasIdentity(text: String): Boolean = rewriteText(text) != null

    /** 改写一段纯文本；没有命中返回 null（调用方据此判断有没有变化）。 */
    fun rewriteText(text: String): String? {
        if (text.isEmpty()) return null
        var changed = false
        val out = IDENTITY_SENTENCE.replace(text) { match ->
            val head = match.groupValues.getOrNull(1).orEmpty()
            if (!IDENTITY_MARK.containsMatchIn(head)) return@replace match.value
            changed = true
            NEUTRAL_IDENTITY
        }
        return if (changed) out else null
    }

    /**
     * 改写 `messages[]` 里 system / developer 角色的身份句。
     *
     * @return 有改动时返回新 body 与改写条数；没有命中返回 null。
     */
    fun rewriteMessages(root: JsonObject): Pair<JsonObject, Int>? {
        val messages = root["messages"] as? JsonArray ?: return null
        var rewritten = 0
        val updated = messages.map { element ->
            val message = element as? JsonObject ?: return@map element
            val role = message["role"]?.jsonPrimitive?.contentOrNull
            if (role == null || role !in REWRITE_ROLES) return@map element
            val content = message["content"] ?: return@map element
            val next = rewriteContent(content) ?: return@map element
            rewritten += 1
            JsonObject(message + ("content" to next))
        }
        if (rewritten == 0) return null
        return JsonObject(root + ("messages" to JsonArray(updated))) to rewritten
    }

    /** content 可能是字符串，也可能是 `[{type:'text',text}]` 块数组，两种都要走。 */
    private fun rewriteContent(content: JsonElement): JsonElement? = when (content) {
        is JsonPrimitive -> {
            val text = content.contentOrNull ?: return null
            rewriteText(text)?.let(::JsonPrimitive)
        }
        is JsonArray -> {
            var changed = false
            val parts = content.map { part ->
                val obj = part as? JsonObject ?: return@map part
                val text = obj["text"] as? JsonPrimitive ?: return@map part
                val next = rewriteText(text.contentOrNull.orEmpty()) ?: return@map part
                changed = true
                JsonObject(obj + ("text" to JsonPrimitive(next)))
            }
            if (changed) JsonArray(parts) else null
        }
        else -> null
    }
}
