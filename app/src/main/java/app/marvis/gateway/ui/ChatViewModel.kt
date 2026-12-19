package app.marvis.gateway.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.marvis.gateway.marvis.MarvisAccountManager
import app.marvis.gateway.marvis.AccountState
import app.marvis.gateway.data.AppSettings
import app.marvis.gateway.data.ChatMessage
import app.marvis.gateway.data.ChatUiState
import app.marvis.gateway.data.Conversation
import app.marvis.gateway.data.ConversationRepository
import app.marvis.gateway.data.Role
import app.marvis.gateway.data.SettingsRepository
import app.marvis.gateway.network.MarvisChatApi
import app.marvis.gateway.network.ModelCatalogApi
import app.marvis.gateway.network.RemoteModel
import app.marvis.gateway.proxy.ProxyController
import app.marvis.gateway.proxy.ProxyPhase
import app.marvis.gateway.proxy.ProxyService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import java.util.UUID

class ChatViewModel(application: Application) : AndroidViewModel(application) {
    private val settingsRepository = SettingsRepository(application)
    private val conversationRepository = ConversationRepository(application)
    private val api = MarvisChatApi()
    private val modelCatalog = ModelCatalogApi()
    private val remoteModelCache = java.util.concurrent.ConcurrentHashMap<String, List<RemoteModel>>()
    private val proxy = ProxyController.get(application)
    private val accounts = MarvisAccountManager.get(application)

    private val _settings = MutableStateFlow(settingsRepository.load())
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    private val _state = MutableStateFlow(ChatUiState())
    val state: StateFlow<ChatUiState> = _state.asStateFlow()

    private var generationJob: Job? = null

    init {
        viewModelScope.launch {
            settingsRepository.observe().collect { _settings.value = it }
        }
        viewModelScope.launch {
            val saved = conversationRepository.load()
            _state.update { it.copy(conversations = saved, activeId = saved.firstOrNull()?.id) }
        }
    }

    fun saveSettings(settings: AppSettings) {
        settingsRepository.save(settings)
        _settings.value = settings
    }

    fun newConversation() {
        val conversation = Conversation(id = uuid(), title = "新的对话")
        _state.update {
            it.copy(
                conversations = listOf(conversation) + it.conversations,
                activeId = conversation.id,
                error = null,
            )
        }
        persist()
    }

    fun selectConversation(id: String) {
        if (_state.value.isGenerating && id != _state.value.activeId) stopGenerating()
        _state.update { it.copy(activeId = id, error = null) }
    }

    fun deleteConversation(id: String) {
        if (_state.value.activeId == id) stopGenerating()
        _state.update {
            val remaining = it.conversations.filterNot { conversation -> conversation.id == id }
            it.copy(
                conversations = remaining,
                activeId = if (it.activeId == id) remaining.firstOrNull()?.id else it.activeId,
            )
        }
        persist()
    }

    fun send(rawText: String) {
        val text = rawText.trim()
        if (text.isEmpty() || _state.value.isGenerating) return
        val settings = effectiveSettings()
        if (settings.baseUrl.isBlank()) {
            _state.update { it.copy(error = "请先到「反代」页登录并启动本机服务，或在设置中填写外部地址") }
            return
        }

        val active = _state.value.active ?: Conversation(id = uuid(), title = "新的对话")
        val user = ChatMessage(id = uuid(), role = Role.USER, content = text)
        val assistant = ChatMessage(id = uuid(), role = Role.ASSISTANT, content = "")
        val history = active.messages + user
        val conversation = active.copy(
            title = if (active.messages.isEmpty()) text.lineSequence().first().take(28) else active.title,
            messages = history + assistant,
            updatedAt = System.currentTimeMillis(),
        )
        _state.update {
            it.copy(
                conversations = (listOf(conversation) + it.conversations.filterNot { item -> item.id == active.id })
                    .sortedByDescending { item -> item.updatedAt },
                activeId = active.id,
                isGenerating = true,
                error = null,
            )
        }

        generationJob = viewModelScope.launch {
            val content = StringBuilder()
            val reasoning = StringBuilder()
            var lastFrame = 0L
            try {
                val localReady = ensureLocalGateway(settings)
                val resolved = resolveExternalModel(localReady)
                api.chat(resolved, history).collect { delta ->
                    val before = content.length + reasoning.length
                    content.append(delta.content)
                    reasoning.append(delta.reasoning)
                    if (content.length + reasoning.length == before && !delta.finished) return@collect
                    val now = System.currentTimeMillis()
                    if (now - lastFrame >= 40 || delta.finished) {
                        updateAssistant(assistant.id, content.toString(), reasoning.toString(), false)
                        lastFrame = now
                    }
                }
                updateAssistant(
                    assistant.id,
                    content.toString().ifEmpty { "未收到文本内容" },
                    reasoning.toString(),
                    false,
                    finished = true,
                )
            } catch (cancelled: CancellationException) {
                if (content.isNotEmpty() || reasoning.isNotEmpty()) {
                    updateAssistant(assistant.id, content.toString(), reasoning.toString(), false, finished = true)
                } else {
                    removeMessage(assistant.id)
                }
                throw cancelled
            } catch (error: Exception) {
                val message = error.message ?: "生成失败，请稍后重试"
                if (content.isEmpty()) {
                    updateAssistant(assistant.id, message, reasoning.toString(), true, finished = true)
                } else {
                    updateAssistant(assistant.id, content.toString(), reasoning.toString(), false, finished = true)
                    _state.update { it.copy(error = "回复中断：$message") }
                }
            } finally {
                _state.update { it.copy(isGenerating = false) }
                persist()
            }
        }
    }

    fun stopGenerating() {
        generationJob?.cancel()
        generationJob = null
        _state.update { it.copy(isGenerating = false) }
    }

    fun clearError() = _state.update { it.copy(error = null) }

    fun reloadSettings() {
        _settings.value = settingsRepository.load()
    }


    /** 设置页手动刷新模型列表。 */
    suspend fun fetchModels(baseUrl: String, apiKey: String): List<RemoteModel> =
        withContext(kotlinx.coroutines.Dispatchers.IO) {
            modelCatalog.fetch(baseUrl, apiKey).also { models ->
                remoteModelCache[cacheKey(baseUrl, apiKey)] = models
            }
        }

    /**
     * 外部服务先读一次 `/models`。magpie 的模型 ID 带 `marvis/` 前缀，直接沿用本机
     * 默认模型会被判无效；匹配成功就保存解析后的 ID，后续请求不再重复拉目录。
     */
    private suspend fun resolveExternalModel(settings: AppSettings): AppSettings {
        val base = settings.baseUrl.trim()
        if (base.isBlank() || base.startsWith("http://127.0.0.1:") ||
            base.startsWith("http://localhost:")
        ) return settings
        val key = cacheKey(base, settings.apiKey)
        val models = remoteModelCache[key] ?: runCatching {
            fetchModels(base, settings.apiKey)
        }.getOrNull() ?: return settings
        val resolved = ModelCatalogApi.resolveModel(settings.model, models)
        if (resolved == settings.model) return settings
        return settings.copy(model = resolved).also {
            settingsRepository.save(it)
            _settings.value = it
        }
    }

    private fun cacheKey(baseUrl: String, apiKey: String): String =
        baseUrl.trim().trimEnd('/') + "\n" + apiKey.trim()

    /**
     * 本机模式的对话依赖前台服务里的 NanoHTTPD。
     * 之前只靠「反代」页手动启动，冷启动直接发消息就会拿到
     * `Failed to connect to /127.0.0.1:8787`。这里在发送前自动拉起并等端口就绪。
     */
    private suspend fun ensureLocalGateway(settings: AppSettings): AppSettings {
        val base = settings.baseUrl.trim()
        val local = base.isBlank() ||
            base.startsWith("http://127.0.0.1:") ||
            base.startsWith("http://localhost:")
        if (!local) return settings
        if (accounts.state.value !is AccountState.SignedIn) {
            throw IllegalStateException("还没有登录 Marvis 账号：请到「反代」页登录，或到「设置」改用外部接口。")
        }
        if (!proxy.isRunning()) {
            ProxyService.start(getApplication())
            var waited = 0
            while (!proxy.isRunning() && waited < 40) {
                delay(100)
                waited++
            }
        }
        val status = proxy.status.value
        if (status.phase == ProxyPhase.ERROR) {
            throw IllegalStateException(status.message ?: "本地服务启动失败，请到「反代」页重试")
        }
        if (!proxy.isRunning()) {
            throw IllegalStateException("本地服务启动超时，请到「反代」页点「启动服务」后再试")
        }
        val address = "http://127.0.0.1:${status.port}/v1"
        val updated = settings.copy(
            baseUrl = address,
            apiKey = status.apiKey,
            model = status.model,
        )
        if (updated != settings) {
            settingsRepository.save(updated)
            _settings.value = updated
        }
        return updated
    }

    private fun effectiveSettings(): AppSettings {
        val current = _settings.value
        val status = proxy.status.value
        val signedIn = accounts.state.value is AccountState.SignedIn
        val local = current.baseUrl.startsWith("http://127.0.0.1:") ||
            current.baseUrl.startsWith("http://localhost:")
        if (status.phase != ProxyPhase.RUNNING || !signedIn) return current
        if (current.baseUrl.isNotBlank() && !local) return current
        return current.copy(
            baseUrl = "http://127.0.0.1:${status.port}/v1",
            apiKey = status.apiKey,
            model = status.model,
        )
    }

    /**
     * 流式更新末尾那条助手消息。
     *
     * 旧实现每一帧都 `map` 整份会话列表和全部消息：一轮长回答（20 帧/秒 × 几十条历史）
     * 会在主线程产生大量临时对象，长会话下能明显看到掉帧。助手消息恒为最后一条，
     * 所以这里只替换末尾元素，其余引用原样复用；内容没变化时直接返回，不触发重组。
     */
    private fun updateAssistant(
        id: String,
        content: String,
        reasoning: String,
        isError: Boolean,
        finished: Boolean = false,
    ) {
        _state.update { state ->
            val index = state.conversations.indexOfFirst { it.id == state.activeId }
            if (index < 0) return@update state
            val conversation = state.conversations[index]
            val messages = conversation.messages
            val lastIndex = messages.lastIndex
            if (lastIndex < 0 || messages[lastIndex].id != id) return@update state
            val current = messages[lastIndex]
            if (!finished && current.content == content && current.reasoning == reasoning) {
                return@update state
            }
            val updatedMessages = ArrayList<ChatMessage>(messages.size)
            updatedMessages.addAll(messages)
            updatedMessages[lastIndex] = current.copy(
                content = content,
                reasoning = reasoning,
                isError = isError,
            )
            val updatedConversations = ArrayList<Conversation>(state.conversations.size)
            updatedConversations.addAll(state.conversations)
            updatedConversations[index] = conversation.copy(
                messages = updatedMessages,
                // 只有收尾时才改时间，避免每帧都动排序字段
                updatedAt = if (finished) System.currentTimeMillis() else conversation.updatedAt,
            )
            state.copy(conversations = updatedConversations)
        }
    }

    private fun removeMessage(id: String) {
        _state.update { state ->
            state.copy(conversations = state.conversations.map { conversation ->
                if (conversation.id == state.activeId) {
                    conversation.copy(messages = conversation.messages.filterNot { it.id == id })
                } else conversation
            })
        }
    }

    private fun persist() {
        val snapshot = _state.value.conversations
        viewModelScope.launch { conversationRepository.save(snapshot) }
    }

    private fun uuid(): String = UUID.randomUUID().toString()
}
