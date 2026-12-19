package app.marvis.gateway.proxy

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ClipboardManager
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import app.marvis.gateway.marvis.AccountState
import app.marvis.gateway.marvis.LoginType
import app.marvis.gateway.marvis.MarvisCatalog
import app.marvis.gateway.marvis.MarvisModel
import app.marvis.gateway.marvis.MarvisWallet
import app.marvis.gateway.marvis.SavedAccount
import app.marvis.gateway.ui.AccountSwitcherDialog
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val CardShape = RoundedCornerShape(20.dp)
private val InnerShape = RoundedCornerShape(14.dp)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProxyScreen(
    state: ProxyUiState,
    onLogin: (LoginType) -> Unit,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onRefreshCredentials: () -> Unit,
    onRefreshWallet: () -> Unit,
    onSetModel: (String) -> Unit,
    onSetLan: (Boolean) -> Unit,
    onRegenerateKey: () -> Unit,
    onSignOut: () -> Unit,
    onSwitchAccount: (String) -> Unit,
    onRemoveAccount: (String) -> Unit,
    onApplyLocalChat: () -> Unit,
    onSetFirstLineMode: (FirstLineMode) -> Unit,
    onSetFirstLine: (String) -> Unit,
    onSelfCheck: () -> Unit,
    onRotateDevice: () -> Unit,
    onClearNotice: () -> Unit,
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val snackbar = remember { SnackbarHostState() }
    val notice = state.error ?: state.message

    LaunchedEffect(notice) {
        notice?.let {
            snackbar.showSnackbar(it)
            onClearNotice()
        }
    }

    val notificationPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { onStart() }

    fun startProxy() {
        val needsPermission = Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        if (needsPermission) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            onStart()
        }
    }

    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("Marvis 反代")
                        Text(
                            "本机 OpenAI 兼容网关",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                actions = {
                    if (state.account is AccountState.SignedIn) {
                        IconButton(onClick = onRefreshWallet) {
                            if (state.walletLoading) {
                                CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                            } else {
                                Icon(Icons.Rounded.Refresh, contentDescription = "刷新额度")
                            }
                        }
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 18.dp),
            contentPadding = PaddingValues(top = 6.dp, bottom = 26.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                ServiceCard(
                    status = state.status,
                    busy = state.busy,
                    signedIn = state.account is AccountState.SignedIn,
                    onStart = { startProxy() },
                    onStop = onStop,
                    clipboard = clipboard,
                )
            }
            item {
                AccountCard(
                    state = state,
                    onLogin = onLogin,
                    onRefreshCredentials = onRefreshCredentials,
                    onSwitchAccount = onSwitchAccount,
                    onRemoveAccount = onRemoveAccount,
                )
            }
            item { SectionLabel("连接") }
            item {
                ConnectionCard(
                    status = state.status,
                    models = state.models,
                    onSetModel = onSetModel,
                    onSetLan = onSetLan,
                    onRegenerateKey = onRegenerateKey,
                    clipboard = clipboard,
                )
            }
            item {
                AdvancedCard(
                    state = state,
                    onSelfCheck = onSelfCheck,
                    onRotateDevice = onRotateDevice,
                    onSetFirstLineMode = onSetFirstLineMode,
                    onSetFirstLine = onSetFirstLine,
                    onApplyLocalChat = onApplyLocalChat,
                )
            }
            item {
                Text(
                    "服务默认只监听 127.0.0.1，开启局域网后同一 Wi-Fi 的设备也能访问；凭证由 Android Keystore 加密保存。" +
                        "Marvis 未授权把额度用于第三方客户端，存在风控或封号风险，建议使用专用账号。",
                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun SectionLabel(text: String) {
    Text(
        text,
        modifier = Modifier.padding(start = 6.dp, top = 2.dp),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        fontWeight = FontWeight.SemiBold,
    )
}

/** 全页统一样式：白底、1dp 描边、20dp 圆角。 */
@Composable
private fun SurfaceCard(
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    OutlinedCard(
        modifier = modifier,
        shape = CardShape,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.55f)),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) { content() }
}

@Composable
private fun ServiceCard(
    status: ProxyStatus,
    busy: Boolean,
    signedIn: Boolean,
    onStart: () -> Unit,
    onStop: () -> Unit,
    clipboard: ClipboardManager,
) {
    val running = status.phase == ProxyPhase.RUNNING
    val dotColor = when (status.phase) {
        ProxyPhase.RUNNING -> Color(0xFF22A06B)
        ProxyPhase.STARTING -> Color(0xFFE0A22E)
        ProxyPhase.ERROR -> MaterialTheme.colorScheme.error
        ProxyPhase.STOPPED -> MaterialTheme.colorScheme.outline
    }
    val copyTarget = if (status.lan) ProxyNetwork.lanUrl(status.port) ?: status.address else status.address

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
        shape = CardShape,
    ) {
        Column(Modifier.padding(18.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(8.dp).background(dotColor, CircleShape))
                Spacer(Modifier.width(8.dp))
                Text(
                    when (status.phase) {
                        ProxyPhase.RUNNING -> "运行中"
                        ProxyPhase.STARTING -> "正在启动"
                        ProxyPhase.ERROR -> "启动失败"
                        ProxyPhase.STOPPED -> "未启动"
                    },
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                )
                Spacer(Modifier.weight(1f))
                if (status.requestCount > 0) {
                    Text(
                        "本次 ${status.requestCount} 次请求",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.7f),
                    )
                }
            }
            Spacer(Modifier.height(10.dp))
            SelectionContainer {
                Text(
                    status.address,
                    style = MaterialTheme.typography.titleLarge,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                )
            }
            Spacer(Modifier.height(2.dp))
            Text(
                when {
                    status.lan && ProxyNetwork.lanUrl(status.port) != null -> "局域网：${ProxyNetwork.lanUrl(status.port)}"
                    status.lan -> "局域网已开启"
                    else -> "仅本机可访问"
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.7f),
            )
            status.message?.let {
                Spacer(Modifier.height(6.dp))
                Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
            Spacer(Modifier.height(14.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Button(
                    onClick = if (running) onStop else onStart,
                    enabled = if (running) !busy else (!busy && signedIn),
                    modifier = Modifier.weight(1f).height(46.dp),
                    shape = RoundedCornerShape(14.dp),
                    colors = if (running) {
                        ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.surface,
                            contentColor = MaterialTheme.colorScheme.error,
                        )
                    } else {
                        ButtonDefaults.buttonColors()
                    },
                ) {
                    if (busy) {
                        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(8.dp))
                    }
                    Text(
                        when {
                            running -> "停止服务"
                            !signedIn -> "登录后启动"
                            else -> "启动服务"
                        },
                    )
                }
                Spacer(Modifier.width(4.dp))
                TextButton(
                    onClick = { clipboard.setText(AnnotatedString(copyTarget)) },
                    colors = ButtonDefaults.textButtonColors(
                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    ),
                ) { Text("复制地址") }
            }
        }
    }
}

@Composable
private fun AccountCard(
    state: ProxyUiState,
    onLogin: (LoginType) -> Unit,
    onRefreshCredentials: () -> Unit,
    onSwitchAccount: (String) -> Unit,
    onRemoveAccount: (String) -> Unit,
) {
    val account = state.account
    var showSwitcher by rememberSaveable { mutableStateOf(false) }
    if (showSwitcher) {
        AccountSwitcherDialog(
            accounts = state.accounts,
            onDismiss = { showSwitcher = false },
            onSwitch = onSwitchAccount,
            onRemove = onRemoveAccount,
            onLogin = onLogin,
        )
    }
    SurfaceCard {
        Column(Modifier.padding(18.dp)) {
            if (account is AccountState.SignedIn) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        Modifier
                            .size(42.dp)
                            .background(MaterialTheme.colorScheme.primary, CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            (account.account.nickname ?: account.account.loginType.label).take(1),
                            color = MaterialTheme.colorScheme.onPrimary,
                            fontSize = 18.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            account.account.nickname ?: "${account.account.loginType.label} 账号",
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                        )
                        val activeInvalid = state.accounts.any { it.active && it.invalid }
                        Text(
                            "${account.account.loginType.label} · ${account.account.maskedOpenid()}" + when {
                                activeInvalid -> " · 登录已失效，请点右上角重新登录"
                                state.accounts.size > 1 -> " · 共 ${state.accounts.size} 个账号"
                                else -> ""
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = if (activeInvalid) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    TextButton(onClick = { showSwitcher = true }) {
                        Text(if (state.accounts.size > 1) "切换账号" else "账号")
                    }
                }
                Spacer(Modifier.height(14.dp))
                WalletBlock(state.wallet, state.walletLoading)
                Spacer(Modifier.height(6.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "有效期至 ${formatTime(account.expiresAt)}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = onRefreshCredentials, enabled = !state.busy) {
                        Text("刷新登录态", style = MaterialTheme.typography.labelSmall)
                    }
                }
            } else {
                Text("登录你自己的 Marvis 账号", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(4.dp))
                Text(
                    "用 QQ 或微信授权，登录态只留在本机，把额度变成 OpenAI 兼容接口。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (account is AccountState.Error) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        account.message,
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                Spacer(Modifier.height(14.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(
                        onClick = { onLogin(LoginType.QQ) },
                        modifier = Modifier.weight(1f).height(44.dp),
                        shape = RoundedCornerShape(14.dp),
                    ) { Text("QQ 登录") }
                    OutlinedButton(
                        onClick = { onLogin(LoginType.WECHAT) },
                        modifier = Modifier.weight(1f).height(44.dp),
                        shape = RoundedCornerShape(14.dp),
                    ) { Text("微信登录") }
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    "微信只支持扫码：可在登录页截图后用微信「扫一扫」从相册识别。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun ConnectionCard(
    status: ProxyStatus,
    models: List<MarvisModel>,
    onSetModel: (String) -> Unit,
    onSetLan: (Boolean) -> Unit,
    onRegenerateKey: () -> Unit,
    clipboard: ClipboardManager,
) {
    var modelExpanded by rememberSaveable { mutableStateOf(false) }
    var keyVisible by rememberSaveable { mutableStateOf(false) }

    SurfaceCard {
        Column(
            Modifier
                .padding(horizontal = 18.dp, vertical = 6.dp)
                .animateContentSize(),
        ) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .clickable { modelExpanded = !modelExpanded }
                    .padding(vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("默认模型", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                Text(
                    MarvisCatalog.displayName(status.model),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    if (modelExpanded) "收起" else "更换",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            AnimatedVisibility(visible = modelExpanded) {
                Column {
                    models.forEach { model ->
                        val active = MarvisCatalog.canonical(status.model) == model.slot
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clickable {
                                    onSetModel(model.id)
                                    modelExpanded = false
                                }
                                .padding(vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    model.id,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                                )
                                Text(
                                    "槽位 ${model.slot} · 上下文 ${formatTokens(model.context.toLong())}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            if (active) {
                                Text(
                                    "当前",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            }
                        }
                    }
                    Spacer(Modifier.height(4.dp))
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.5f))

            Column(Modifier.padding(vertical = 12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("本地 API Key", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                    TextButton(
                        onClick = { keyVisible = !keyVisible },
                        contentPadding = PaddingValues(horizontal = 6.dp),
                    ) { Text(if (keyVisible) "隐藏" else "显示", style = MaterialTheme.typography.labelSmall) }
                    TextButton(
                        onClick = { clipboard.setText(AnnotatedString(status.apiKey)) },
                        contentPadding = PaddingValues(horizontal = 6.dp),
                    ) { Text("复制", style = MaterialTheme.typography.labelSmall) }
                    TextButton(
                        onClick = onRegenerateKey,
                        contentPadding = PaddingValues(horizontal = 6.dp),
                    ) { Text("重新生成", style = MaterialTheme.typography.labelSmall) }
                }
                Surface(
                    shape = InnerShape,
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        if (keyVisible) status.apiKey else "mv-" + "•".repeat(20),
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                    )
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.5f))

            Row(
                Modifier.fillMaxWidth().padding(vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("允许局域网访问", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        if (status.lan) "同一 Wi-Fi 的设备可用手机 IP 访问" else "只监听 127.0.0.1",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(checked = status.lan, onCheckedChange = onSetLan)
            }
        }
    }
}

@Composable
private fun AdvancedCard(
    state: ProxyUiState,
    onSelfCheck: () -> Unit,
    onRotateDevice: () -> Unit,
    onSetFirstLineMode: (FirstLineMode) -> Unit,
    onSetFirstLine: (String) -> Unit,
    onApplyLocalChat: () -> Unit,
) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val signedIn = state.account is AccountState.SignedIn

    SurfaceCard {
        Column(Modifier.padding(horizontal = 18.dp, vertical = 6.dp)) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .clickable { expanded = !expanded }
                    .padding(vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("高级工具", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        "上游自检 · 提示词首行 · App 内对话",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(
                    if (expanded) "收起" else "展开",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            AnimatedVisibility(visible = expanded) {
                Column {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.5f))
                    SelfCheckBlock(
                        report = state.probe,
                        loading = state.probeLoading,
                        signedIn = signedIn,
                        onCheck = onSelfCheck,
                        onRotateDevice = onRotateDevice,
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.5f))
                    FirstLineBlock(
                        mode = state.firstLineMode,
                        text = state.firstLine,
                        onSetMode = onSetFirstLineMode,
                        onSetText = onSetFirstLine,
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.5f))
                    Row(
                        Modifier.fillMaxWidth().padding(vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("App 内对话", style = MaterialTheme.typography.bodyMedium)
                            Text(
                                if (state.localChatApplied) "已指向本机反代" else "把对话页切到本机反代",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        TextButton(
                            onClick = onApplyLocalChat,
                            enabled = state.status.phase == ProxyPhase.RUNNING,
                        ) { Text(if (state.localChatApplied) "重新应用" else "应用") }
                    }
                }
            }
        }
    }
}

@Composable
private fun SelfCheckBlock(
    report: String?,
    loading: Boolean,
    signedIn: Boolean,
    onCheck: () -> Unit,
    onRotateDevice: () -> Unit,
) {
    Column(Modifier.padding(vertical = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("上游自检", style = MaterialTheme.typography.bodyMedium)
                Text(
                    "绕过网关直连上游，分辨是网关还是账号被拦",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            TextButton(onClick = onCheck, enabled = signedIn && !loading) {
                if (loading) {
                    CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(6.dp))
                }
                Text(if (signedIn) "自检" else "未登录")
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "被 4100404 拦住时换一台设备",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onRotateDevice, enabled = signedIn && !loading) {
                Text("更换设备指纹")
            }
        }
        report?.let {
            Spacer(Modifier.height(6.dp))
            Surface(shape = InnerShape, color = MaterialTheme.colorScheme.surfaceVariant) {
                SelectionContainer {
                    Text(
                        it,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        style = MaterialTheme.typography.labelSmall,
                        lineHeight = 17.sp,
                    )
                }
            }
        }
    }
}

@Composable
private fun FirstLineBlock(
    mode: FirstLineMode,
    text: String,
    onSetMode: (FirstLineMode) -> Unit,
    onSetText: (String) -> Unit,
) {
    var draft by remember(text) { mutableStateOf(text) }
    Column(Modifier.padding(vertical = 10.dp)) {
        Text("系统提示词首行", style = MaterialTheme.typography.bodyMedium)
        Text(
            "上游会拦 system 首行里的身份句（403），可换成一句安全的话再发",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            FilterChip(
                selected = mode == FirstLineMode.OFF,
                onClick = { onSetMode(FirstLineMode.OFF) },
                label = { Text("不改写", style = MaterialTheme.typography.labelSmall) },
            )
            FilterChip(
                selected = mode == FirstLineMode.BLOCKED,
                onClick = { onSetMode(FirstLineMode.BLOCKED) },
                label = { Text("被拦时", style = MaterialTheme.typography.labelSmall) },
            )
            FilterChip(
                selected = mode == FirstLineMode.ALWAYS,
                onClick = { onSetMode(FirstLineMode.ALWAYS) },
                label = { Text("总是", style = MaterialTheme.typography.labelSmall) },
            )
        }
        if (mode != FirstLineMode.OFF) {
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = draft,
                onValueChange = { draft = it },
                modifier = Modifier.fillMaxWidth(),
                minLines = 1,
                maxLines = 3,
                label = { Text("替换成（留空用内置安全句）", style = MaterialTheme.typography.labelSmall) },
                textStyle = MaterialTheme.typography.bodySmall,
                shape = InnerShape,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = { onSetText(draft) }) {
                    Text("保存", style = MaterialTheme.typography.labelSmall)
                }
                TextButton(onClick = {
                    draft = ""
                    onSetText("")
                }) { Text("恢复默认", style = MaterialTheme.typography.labelSmall) }
            }
        }
    }
}

@Composable
private fun WalletBlock(wallet: MarvisWallet?, loading: Boolean) {
    if (wallet == null) {
        Text(
            if (loading) "正在读取今日额度…" else "额度暂未读取",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        return
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            "今日额度",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.weight(1f))
        Text(
            "${formatTokens(wallet.available)} / ${formatTokens(wallet.total)}",
            style = MaterialTheme.typography.labelSmall,
        )
    }
    Spacer(Modifier.height(6.dp))
    LinearProgressIndicator(
        progress = { wallet.ratio },
        modifier = Modifier.fillMaxWidth().height(5.dp),
        strokeCap = androidx.compose.ui.graphics.StrokeCap.Round,
    )
}

private fun formatTokens(value: Long): String = when {
    value >= 100_000_000 -> String.format(Locale.US, "%.2f 亿", value / 100_000_000.0)
    value >= 10_000 -> String.format(Locale.US, "%.1f 万", value / 10_000.0)
    else -> value.toString()
}

private fun formatTime(millis: Long): String {
    if (millis <= 0) return "未知"
    return SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(millis))
}