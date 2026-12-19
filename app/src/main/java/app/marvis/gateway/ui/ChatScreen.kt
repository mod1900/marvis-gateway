package app.marvis.gateway.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Menu
import androidx.compose.material.icons.rounded.Send
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberDrawerState
import androidx.compose.material3.DrawerValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.marvis.gateway.data.ChatMessage
import app.marvis.gateway.data.ChatUiState
import app.marvis.gateway.data.Role
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatScreen(
    state: ChatUiState,
    model: String,
    onSend: (String) -> Unit,
    onStop: () -> Unit,
    onNew: () -> Unit,
    onSelect: (String) -> Unit,
    onDelete: (String) -> Unit,
    onOpenSettings: () -> Unit,
    onClearError: () -> Unit,
    gatewayHint: String? = null,
    onOpenProxy: () -> Unit = {},
    embedded: Boolean = false,
) {
    val drawerState = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }

    LaunchedEffect(state.error) {
        state.error?.let {
            snackbar.showSnackbar(it)
            onClearError()
        }
    }

    ModalNavigationDrawer(
        drawerState = drawerState,
        drawerContent = {
            ConversationDrawer(
                state = state,
                onNew = {
                    onNew()
                    scope.launch { drawerState.close() }
                },
                onSelect = {
                    onSelect(it)
                    scope.launch { drawerState.close() }
                },
                onDelete = onDelete,
            )
        },
    ) {
        Scaffold(
            contentWindowInsets = WindowInsets(0, 0, 0, 0),
            snackbarHost = { SnackbarHost(snackbar) },
            topBar = {
                TopAppBar(
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
                    navigationIcon = {
                        IconButton(onClick = { scope.launch { drawerState.open() } }) {
                            Icon(Icons.Rounded.Menu, contentDescription = "会话列表")
                        }
                    },
                    title = {
                        Column {
                            Text(state.active?.title ?: "Marvis", maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(
                                model,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                modifier = Modifier.clickable(onClick = onOpenSettings),
                            )
                        }
                    },
                    actions = {
                        IconButton(onClick = onOpenSettings) {
                            Icon(Icons.Rounded.Settings, contentDescription = "设置")
                        }
                    },
                )
            },
            bottomBar = {
                ChatComposer(
                    isGenerating = state.isGenerating,
                    onSend = onSend,
                    onStop = onStop,
                    navigationBarPadding = !embedded,
                )
            },
            containerColor = MaterialTheme.colorScheme.background,
        ) { padding ->
            Column(Modifier.fillMaxSize().padding(padding)) {
                gatewayHint?.let { hint ->
                    Surface(
                        color = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                hint,
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(onClick = onOpenProxy) { Text("去处理") }
                        }
                    }
                }
                val active = state.active
                if (active == null || active.messages.isEmpty()) {
                    EmptyState(
                        modifier = Modifier.weight(1f),
                        onSuggestion = onSend,
                    )
                } else {
                    MessageList(
                        messages = active.messages,
                        isGenerating = state.isGenerating,
                        conversationId = active.id,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
private fun ConversationDrawer(
    state: ChatUiState,
    onNew: () -> Unit,
    onSelect: (String) -> Unit,
    onDelete: (String) -> Unit,
) {
    ModalDrawerSheet(modifier = Modifier.width(304.dp)) {
        Column(Modifier.padding(20.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                MarvisLogo(size = 42.dp)
                Spacer(Modifier.width(12.dp))
                Column {
                    Text("Marvis", style = MaterialTheme.typography.titleLarge)
                    Text("PRIVATE AI CLIENT", style = MaterialTheme.typography.labelSmall, letterSpacing = 1.5.sp)
                }
            }
            Spacer(Modifier.height(24.dp))
            FilledTonalButton(onClick = onNew, modifier = Modifier.fillMaxWidth()) {
                Icon(Icons.Rounded.Add, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text("新的对话")
            }
            Spacer(Modifier.height(20.dp))
            Text("最近对话", style = MaterialTheme.typography.labelLarge)
        }
        HorizontalDivider(modifier = Modifier.padding(horizontal = 20.dp))
        LazyColumn(
            modifier = Modifier.weight(1f),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            items(state.conversations, key = { it.id }) { conversation ->
                val selected = conversation.id == state.activeId
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = if (selected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().clickable { onSelect(conversation.id) }.padding(start = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            conversation.title,
                            modifier = Modifier.weight(1f).padding(vertical = 14.dp),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                        )
                        IconButton(onClick = { onDelete(conversation.id) }) {
                            Icon(Icons.Rounded.Delete, contentDescription = "删除会话", modifier = Modifier.size(18.dp))
                        }
                    }
                }
            }
        }
        Text(
            "对话与密钥仅保存在本机",
            modifier = Modifier.padding(20.dp),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun EmptyState(modifier: Modifier = Modifier, onSuggestion: (String) -> Unit) {
    Column(
        modifier = modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        MarvisLogo(size = 76.dp)
        Spacer(Modifier.height(24.dp))
        Text("今天想做点什么？", style = MaterialTheme.typography.headlineSmall)
        Spacer(Modifier.height(8.dp))
        Text(
            "由你的 Marvis 服务驱动，回答直接、私密、流式呈现。",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(32.dp))
        listOf(
            "解释一个概念" to "用简单的例子解释什么是大语言模型上下文窗口",
            "优化一段代码" to "帮我审查并优化代码，重点关注性能和可读性",
            "制定一份计划" to "帮我制定一个清晰、可执行的七天学习计划",
        ).forEach { (title, prompt) ->
            Card(
                modifier = Modifier.fillMaxWidth().padding(vertical = 5.dp).clickable { onSuggestion(prompt) },
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
            ) {
                Text(title, modifier = Modifier.padding(16.dp), style = MaterialTheme.typography.titleMedium)
            }
        }
    }
}

@Composable
private fun MessageList(
    messages: List<ChatMessage>,
    isGenerating: Boolean,
    conversationId: String,
    modifier: Modifier = Modifier,
) {
    val listState = rememberLazyListState()
    val last = messages.lastOrNull()
    LaunchedEffect(conversationId, messages.size) {
        if (messages.isNotEmpty()) listState.scrollToItem(messages.lastIndex)
    }
    LaunchedEffect(last?.content?.length, last?.reasoning?.length) {
        if (isGenerating && messages.isNotEmpty()) listState.scrollToItem(messages.lastIndex)
    }
    LazyColumn(
        state = listState,
        modifier = modifier.fillMaxSize(),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 16.dp, vertical = 20.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        items(messages, key = { it.id }) { message ->
            MessageItem(
                message = message,
                loading = isGenerating && message.id == last?.id && message.role == Role.ASSISTANT && message.content.isEmpty(),
            )
        }
    }
}

@Composable
private fun MessageItem(message: ChatMessage, loading: Boolean) {
    if (message.role == Role.USER) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            Surface(
                modifier = Modifier.widthIn(max = 620.dp).fillMaxWidth(0.88f),
                shape = RoundedCornerShape(22.dp, 22.dp, 6.dp, 22.dp),
                color = MaterialTheme.colorScheme.primary,
            ) {
                SelectionContainer {
                    Text(
                        message.content,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                        color = MaterialTheme.colorScheme.onPrimary,
                        style = MaterialTheme.typography.bodyLarge,
                    )
                }
            }
        }
        return
    }

    val clipboard = LocalClipboardManager.current
    var showReasoning by remember(message.id) { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        MarvisLogo(size = 30.dp)
        Column(Modifier.weight(1f)) {
            Text(
                "Marvis",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(6.dp))
            if (loading) {
                LinearProgressIndicator(modifier = Modifier.width(56.dp).padding(vertical = 10.dp))
            } else {
                SelectionContainer {
                    Text(
                        message.content,
                        color = if (message.isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onBackground,
                        style = MaterialTheme.typography.bodyLarge,
                    )
                }
                if (message.reasoning.isNotBlank()) {
                    TextButton(onClick = { showReasoning = !showReasoning }) {
                        Text(if (showReasoning) "收起思考过程" else "查看思考过程")
                        Icon(
                            if (showReasoning) Icons.Rounded.KeyboardArrowUp else Icons.Rounded.KeyboardArrowDown,
                            contentDescription = null,
                        )
                    }
                    AnimatedVisibility(showReasoning) {
                        Surface(color = MaterialTheme.colorScheme.surfaceVariant, shape = RoundedCornerShape(14.dp)) {
                            Text(
                                message.reasoning,
                                modifier = Modifier.padding(12.dp),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                if (!message.isError && message.content.isNotBlank()) {
                    TextButton(onClick = { clipboard.setText(AnnotatedString(message.content)) }) {
                        Text("复制")
                    }
                }
            }
        }
    }
}

@Composable
private fun ChatComposer(
    isGenerating: Boolean,
    onSend: (String) -> Unit,
    onStop: () -> Unit,
    navigationBarPadding: Boolean,
) {
    var text by remember { mutableStateOf("") }
    fun submit() {
        if (text.isNotBlank() && !isGenerating) {
            onSend(text)
            text = ""
        }
    }
    Surface(color = MaterialTheme.colorScheme.background) {
        Column(
            Modifier
                .then(if (navigationBarPadding) Modifier.navigationBarsPadding() else Modifier)
                .imePadding()
                .padding(horizontal = 14.dp, vertical = 10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                TextField(
                    value = text,
                    onValueChange = { text = it },
                    modifier = Modifier.weight(1f),
                    placeholder = { Text("给 Marvis 发消息") },
                    minLines = 1,
                    maxLines = 5,
                    shape = RoundedCornerShape(26.dp),
                    colors = TextFieldDefaults.colors(
                        focusedContainerColor = MaterialTheme.colorScheme.surfaceVariant,
                        unfocusedContainerColor = MaterialTheme.colorScheme.surfaceVariant,
                        focusedIndicatorColor = Color.Transparent,
                        unfocusedIndicatorColor = Color.Transparent,
                    ),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = { submit() }),
                )
                Surface(
                    modifier = Modifier.size(52.dp),
                    shape = CircleShape,
                    color = if (text.isNotBlank() || isGenerating) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant,
                    onClick = { if (isGenerating) onStop() else submit() },
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            if (isGenerating) Icons.Rounded.Close else Icons.Rounded.Send,
                            contentDescription = if (isGenerating) "停止生成" else "发送",
                            tint = if (text.isNotBlank() || isGenerating) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            Text(
                "内容由 AI 生成，请注意核实",
                modifier = Modifier.align(Alignment.CenterHorizontally).padding(top = 5.dp),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
