package app.marvis.gateway

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.List
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Send
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.marvis.gateway.marvis.AccountState
import app.marvis.gateway.marvis.MarvisAccountManager
import app.marvis.gateway.marvis.QimeiStore
import app.marvis.gateway.proxy.ProxyLog
import app.marvis.gateway.proxy.ProxyPhase
import app.marvis.gateway.proxy.ProxyScreen
import app.marvis.gateway.proxy.ProxyViewModel
import app.marvis.gateway.ui.ChatScreen
import app.marvis.gateway.ui.ChatViewModel
import app.marvis.gateway.ui.LogScreen
import app.marvis.gateway.ui.LoginDialog
import app.marvis.gateway.ui.MarvisTheme
import app.marvis.gateway.ui.SettingsScreen
import app.marvis.gateway.ui.UpdateDialog
import app.marvis.gateway.update.AppUpdater

class MainActivity : ComponentActivity() {
    private val chatViewModel: ChatViewModel by viewModels()
    private val proxyViewModel: ProxyViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        QimeiStore.install(this)
        ProxyLog.install(this)
        AppUpdater.init(this)
        enableEdgeToEdge()
        setContent {
            val settings by chatViewModel.settings.collectAsStateWithLifecycle()
            val chatState by chatViewModel.state.collectAsStateWithLifecycle()
            val proxyState by proxyViewModel.state.collectAsStateWithLifecycle()
            var tab by rememberSaveable { mutableIntStateOf(1) }
            val logEntries by ProxyLog.entries.collectAsStateWithLifecycle()
            val errorCount = remember(logEntries) {
                logEntries.count { it.level == app.marvis.gateway.proxy.ProxyLogEntry.Level.ERROR }
            }
            val context = LocalContext.current
            val localBase = settings.baseUrl.isBlank() ||
                settings.baseUrl.startsWith("http://127.0.0.1:") ||
                settings.baseUrl.startsWith("http://localhost:")
            val displayModel = if (localBase && proxyState.status.phase == ProxyPhase.RUNNING) {
                proxyState.status.model
            } else {
                settings.model
            }
            val gatewayHint = when {
                !localBase -> null
                proxyState.account !is AccountState.SignedIn ->
                    "未登录 Marvis 账号：本机反代与对话都需要先在「反代」页登录"
                proxyState.status.phase != ProxyPhase.RUNNING ->
                    "本机服务未运行：发送时会自动启动，也可以到「反代」页手动启动"
                else -> null
            }

            MarvisTheme(settings.theme) {
                Scaffold(
                    contentWindowInsets = WindowInsets(0, 0, 0, 0),
                    bottomBar = {
                        NavigationBar {
                            NavigationBarItem(
                                selected = tab == 0,
                                onClick = {
                                    chatViewModel.reloadSettings()
                                    tab = 0
                                },
                                icon = { Icon(Icons.Rounded.Send, contentDescription = "对话") },
                                label = { Text("对话") },
                            )
                            NavigationBarItem(
                                selected = tab == 1,
                                onClick = { tab = 1 },
                                icon = { Icon(Icons.Rounded.Refresh, contentDescription = "反代") },
                                label = { Text("反代") },
                            )
                            NavigationBarItem(
                                selected = tab == 2,
                                onClick = { tab = 2 },
                                icon = {
                                    BadgedBox(
                                        badge = {
                                            if (errorCount > 0) {
                                                Badge { Text(if (errorCount > 99) "99+" else errorCount.toString()) }
                                            }
                                        },
                                    ) { Icon(Icons.Rounded.List, contentDescription = "日志") }
                                },
                                label = { Text("日志") },
                            )
                            NavigationBarItem(
                                selected = tab == 3,
                                onClick = { tab = 3 },
                                icon = { Icon(Icons.Rounded.Settings, contentDescription = "设置") },
                                label = { Text("设置") },
                            )
                        }
                    },
                ) { padding ->
                    Box(Modifier.fillMaxSize().padding(padding)) {
                        when (tab) {
                            0 -> ChatScreen(
                                state = chatState,
                                model = displayModel,
                                onSend = chatViewModel::send,
                                onStop = chatViewModel::stopGenerating,
                                onNew = chatViewModel::newConversation,
                                onSelect = chatViewModel::selectConversation,
                                onDelete = chatViewModel::deleteConversation,
                                onOpenSettings = { tab = 3 },
                                onClearError = chatViewModel::clearError,
                                gatewayHint = gatewayHint,
                                onOpenProxy = { tab = 1 },
                                embedded = true,
                            )
                            1 -> ProxyScreen(
                                state = proxyState,
                                onLogin = proxyViewModel::beginLogin,
                                onStart = proxyViewModel::startProxy,
                                onStop = proxyViewModel::stopProxy,
                                onRefreshCredentials = proxyViewModel::refreshCredentials,
                                onRefreshWallet = proxyViewModel::refreshWallet,
                                onSetModel = proxyViewModel::setModel,
                                onSetLan = proxyViewModel::setLan,
                                onRegenerateKey = proxyViewModel::regenerateKey,
                                onSignOut = proxyViewModel::signOut,
                                onSwitchAccount = proxyViewModel::switchAccount,
                                onRemoveAccount = proxyViewModel::removeAccount,
                                onApplyLocalChat = { proxyViewModel.applyLocalChat() },
                                onSetFirstLineMode = proxyViewModel::setFirstLineMode,
                                onSetFirstLine = proxyViewModel::setFirstLine,
                                onSelfCheck = proxyViewModel::selfCheck,
                                onRotateDevice = proxyViewModel::rotateFingerprint,
                                onClearNotice = proxyViewModel::clearNotice,
                            )
                            2 -> LogScreen(
                                status = proxyState.status,
                                logBodies = proxyState.logBodies,
                                onSetLogBodies = proxyViewModel::setLogBodies,
                                onClear = proxyViewModel::clearLogs,
                            )
                            else -> SettingsScreen(
                                initial = settings,
                                canGoBack = true,
                                onBack = { tab = 0 },
                                onSave = {
                                    chatViewModel.saveSettings(it)
                                    tab = 0
                                },
                                onFetchModels = chatViewModel::fetchModels,
                                embedded = true,
                            )
                        }
                    }
                }

                proxyState.loginType?.let { type ->
                    LoginDialog(
                        type = type,
                        guid = MarvisAccountManager.get(context).guid(),
                        onDismiss = proxyViewModel::cancelLogin,
                        onSuccess = proxyViewModel::completeLogin,
                    )
                }

                UpdateDialog()
                LaunchedEffect(Unit) { AppUpdater.autoCheckIfDue(context) }
            }
        }
    }
}