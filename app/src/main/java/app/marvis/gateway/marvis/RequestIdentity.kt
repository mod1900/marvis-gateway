package app.marvis.gateway.marvis

import java.util.UUID

/**
 * 一次模型网关请求的身份字段。
 *
 * 上游要求 uskey 与「本次请求」的这七个字段一一对应（bus_info），
 * 同时这些值要原样写进 `Marvis-*` 请求头，两边对不上就是 4100404。
 */
data class RequestIdentity(
    val agentTag: String,
    val conversationId: String,
    val responseId: String,
    val scene: String,
    val model: String,
    val nonce: String,
) {
    /** 客户端格式的 bus_info：顺序固定，不要改。 */
    fun busInfo(openid: String): String = listOf(
        "marvisAgentTag=$agentTag",
        "marvisConversationID=$conversationId",
        "marvisResponseID=$responseId",
        "marvisScene=$scene",
        "model=$model",
        "nonce=$nonce",
        "originOpenID=$openid",
    ).joinToString("&")

    companion object {
        /** 每次请求一组新的 id —— 票据是一次性的，重试不能复用旧票。 */
        fun fresh(model: String): RequestIdentity = RequestIdentity(
            agentTag = "main",
            conversationId = "conv_" + UUID.randomUUID().toString().replace("-", ""),
            responseId = "resp_" + UUID.randomUUID().toString().replace("-", ""),
            scene = "agent_chat",
            model = model,
            nonce = UUID.randomUUID().toString(),
        )
    }
}
