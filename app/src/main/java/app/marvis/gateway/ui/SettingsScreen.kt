package app.marvis.gateway.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import app.marvis.gateway.data.AppSettings
import app.marvis.gateway.data.ThemeMode
import app.marvis.gateway.network.ModelCatalogApi
import app.marvis.gateway.network.RemoteModel
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    initial: AppSettings,
    canGoBack: Boolean,
    onBack: () -> Unit,
    onSave: (AppSettings) -> Unit,
    onFetchModels: suspend (String, String) -> List<RemoteModel>,
    embedded: Boolean = false,
) {
    var baseUrl by remember(initial) { mutableStateOf(initial.baseUrl) }
    var apiKey by remember(initial) { mutableStateOf(initial.apiKey) }
    var model by remember(initial) { mutableStateOf(initial.model) }
    var systemPrompt by remember(initial) { mutableStateOf(initial.systemPrompt) }
    var temperature by remember(initial) { mutableStateOf(initial.temperature) }
    var streaming by remember(initial) { mutableStateOf(initial.streaming) }
    var theme by remember(initial) { mutableStateOf(initial.theme) }
    var error by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var modelOptions by remember { mutableStateOf<List<RemoteModel>>(emptyList()) }
    var modelsLoading by remember { mutableStateOf(false) }
    var modelMenu by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            TopAppBar(
                title = { Text("连接与外观") },
                navigationIcon = {
                    if (canGoBack) IconButton(onClick = onBack) {
                        Icon(Icons.Rounded.ArrowBack, contentDescription = "返回")
                    }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .then(if (embedded) Modifier else Modifier.navigationBarsPadding())
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(
                "连接你的 Marvis 反代",
                style = MaterialTheme.typography.headlineSmall,
            )
            Text(
                "这里填写外部反代地址；如果使用 App 内置反代，可留空，登录后在「反代」页启动即可。" +
                    "地址支持服务根地址、/v1 或完整 /v1/chat/completions 路径。",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedTextField(
                value = baseUrl,
                onValueChange = { baseUrl = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("外部反代地址（可选）") },
                placeholder = { Text("https://your-server.example.com/v1") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            )
            OutlinedTextField(
                value = apiKey,
                onValueChange = { apiKey = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("API Key（可选）") },
                placeholder = { Text("sk-…") },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
            )
            Box(Modifier.fillMaxWidth()) {
                OutlinedTextField(
                    value = model,
                    onValueChange = { model = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("模型") },
                    placeholder = { Text("例如 marvis/hy4") },
                    singleLine = true,
                    trailingIcon = {
                        if (modelOptions.isNotEmpty()) {
                            TextButton(onClick = { modelMenu = true }) { Text("选择") }
                        }
                    },
                )
                DropdownMenu(expanded = modelMenu, onDismissRequest = { modelMenu = false }) {
                    modelOptions.forEach { option ->
                        DropdownMenuItem(
                            text = {
                                Column {
                                    Text(option.displayName)
                                    if (option.displayName != option.id) {
                                        Text(
                                            option.id,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            },
                            onClick = {
                                model = option.id
                                modelMenu = false
                                notice = "已选择 ${option.id}"
                            },
                        )
                    }
                }
            }
            Text(
                "magpie 接口的模型名通常带 marvis/ 前缀。填好地址和 Key 后，可自动获取并匹配模型。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedButton(
                onClick = {
                    if (baseUrl.isBlank()) {
                        error = "请先填写外部反代地址；本机反代请在「反代」页选择模型"
                    } else {
                        error = null
                        notice = null
                        modelsLoading = true
                        scope.launch {
                            runCatching { onFetchModels(baseUrl.trim(), apiKey.trim()) }
                                .onSuccess { fetched ->
                                    modelOptions = fetched
                                    model = ModelCatalogApi.resolveModel(model, fetched)
                                    notice = "连接成功，已匹配模型：$model"
                                }
                                .onFailure { error = it.message ?: "获取模型失败" }
                            modelsLoading = false
                        }
                    }
                },
                enabled = !modelsLoading,
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (modelsLoading) {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.size(8.dp))
                }
                Text(if (modelsLoading) "正在连接…" else "测试连接并获取模型")
            }
            notice?.let {
                Text(it, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodySmall)
            }
            OutlinedTextField(
                value = systemPrompt,
                onValueChange = { systemPrompt = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("系统提示词") },
                minLines = 3,
                maxLines = 6,
            )

            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("流式输出", style = MaterialTheme.typography.titleMedium)
                            Text("逐字显示回复，降低等待感", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Switch(checked = streaming, onCheckedChange = { streaming = it })
                    }
                    Spacer(Modifier.height(2.dp))
                    Text("温度 ${"%.1f".format(temperature)}")
                    Slider(value = temperature, onValueChange = { temperature = it }, valueRange = 0f..2f)
                }
            }

            Text("外观", style = MaterialTheme.typography.titleMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(ThemeMode.SYSTEM to "跟随系统", ThemeMode.LIGHT to "浅色", ThemeMode.DARK to "深色")
                    .forEach { (mode, label) ->
                        FilterChip(selected = theme == mode, onClick = { theme = mode }, label = { Text(label) })
                    }
            }

            Text(
                "密钥由 Android Keystore 加密保存；聊天内容仅存储在本机。局域网 HTTP 服务可用，但公共网络请优先使用 HTTPS。",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            UpdateSection()
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            Button(
                onClick = {
                    when {
                        baseUrl.isNotBlank() &&
                            !baseUrl.trim().startsWith("http://") &&
                            !baseUrl.trim().startsWith("https://") ->
                            error = "服务地址必须以 http:// 或 https:// 开头"
                        model.isBlank() -> error = "请填写模型名称"
                        else -> onSave(
                            AppSettings(
                                baseUrl = baseUrl.trim().trimEnd('/'),
                                apiKey = apiKey.trim(),
                                model = model.trim(),
                                systemPrompt = systemPrompt,
                                temperature = temperature,
                                streaming = streaming,
                                theme = theme,
                            ),
                        )
                    }
                },
                modifier = Modifier.fillMaxWidth().height(52.dp),
            ) { Text("保存") }
            Spacer(Modifier.height(24.dp))
        }
    }
}
