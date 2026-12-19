package app.marvis.gateway.data

import kotlinx.serialization.Serializable

@Serializable
data class AppSettings(
    val baseUrl: String = "",
    val apiKey: String = "",
    val model: String = "deepseek-v4-1-flash-261017-antidowngrade",
    val systemPrompt: String = "You are a helpful and concise assistant.",
    val temperature: Float = 0.7f,
    val streaming: Boolean = true,
    val theme: ThemeMode = ThemeMode.SYSTEM,
)

@Serializable
enum class ThemeMode { SYSTEM, LIGHT, DARK }

@Serializable
enum class Role { USER, ASSISTANT }

@Serializable
data class ChatMessage(
    val id: String,
    val role: Role,
    val content: String,
    val reasoning: String = "",
    val createdAt: Long = System.currentTimeMillis(),
    val isError: Boolean = false,
)

@Serializable
data class Conversation(
    val id: String,
    val title: String,
    val messages: List<ChatMessage> = emptyList(),
    val updatedAt: Long = System.currentTimeMillis(),
)

data class ChatUiState(
    val conversations: List<Conversation> = emptyList(),
    val activeId: String? = null,
    val isGenerating: Boolean = false,
    val error: String? = null,
) {
    val active: Conversation?
        get() = conversations.firstOrNull { it.id == activeId }
}
