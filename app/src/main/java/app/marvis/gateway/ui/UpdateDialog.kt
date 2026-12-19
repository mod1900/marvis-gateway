package app.marvis.gateway.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.marvis.gateway.update.AppUpdater
import app.marvis.gateway.update.UpdatePhase

/**
 * 应用内更新弹窗：发现新版本 → 下载（带进度）→ SHA-256 校验 → 交给系统安装器覆盖安装。
 * 由 [AppUpdater.state] 驱动，主界面里常驻即可。
 */
@Composable
fun UpdateDialog() {
    val context = LocalContext.current
    val state by AppUpdater.state.collectAsStateWithLifecycle()
    val manifest = state.manifest ?: return
    if (state.promptDismissed) return
    if (state.phase == UpdatePhase.IDLE || state.phase == UpdatePhase.UP_TO_DATE || state.phase == UpdatePhase.CHECKING) return

    AlertDialog(
        onDismissRequest = {
            if (state.phase != UpdatePhase.INSTALLING) AppUpdater.dismissPrompt()
        },
        title = { Text("发现新版本 v${manifest.versionName}") },
        text = {
            Column {
                if (manifest.notes.isNotBlank()) {
                    Text(manifest.notes, style = MaterialTheme.typography.bodySmall)
                    Spacer(Modifier.height(10.dp))
                }
                Text(
                    "安装包 ${"%.1f".format(manifest.sizeBytes / 1024.0 / 1024.0)} MB · 下载后自动校验 SHA-256 · 覆盖安装保留账号和设置",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(10.dp))
                when (state.phase) {
                    UpdatePhase.DOWNLOADING -> {
                        Text("正在下载 ${state.progress}%", style = MaterialTheme.typography.bodySmall)
                        Spacer(Modifier.height(6.dp))
                        LinearProgressIndicator(
                            progress = { state.progress / 100f },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    UpdatePhase.READY -> {
                        Text(
                            if (state.needsPermission) "安装包已下载并校验通过，还需允许本应用「安装未知应用」" else "安装包已下载并校验通过",
                            style = MaterialTheme.typography.bodySmall,
                            color = if (state.needsPermission) MaterialTheme.colorScheme.error
                            else MaterialTheme.colorScheme.primary,
                        )
                    }
                    UpdatePhase.INSTALLING -> {
                        Text("正在调起系统安装器，请在系统弹窗里点「安装」…", style = MaterialTheme.typography.bodySmall)
                    }
                    UpdatePhase.FAILED -> {
                        Text(
                            state.message ?: "更新失败",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    else -> Unit
                }
            }
        },
        confirmButton = {
            when (state.phase) {
                UpdatePhase.AVAILABLE -> TextButton(onClick = { AppUpdater.download(context) }) {
                    Text("立即更新")
                }
                UpdatePhase.READY -> if (state.needsPermission) {
                    TextButton(onClick = { AppUpdater.openInstallPermissionSettings(context) }) {
                        Text("去允许安装")
                    }
                } else {
                    TextButton(onClick = { AppUpdater.install(context) }) {
                        Text("安装更新")
                    }
                }
                UpdatePhase.FAILED -> TextButton(onClick = { AppUpdater.download(context) }) {
                    Text("重试下载")
                }
                else -> null
            }
        },
        dismissButton = when {
            state.phase == UpdatePhase.READY && state.needsPermission -> {
                { TextButton(onClick = { AppUpdater.install(context) }) { Text("已允许，继续安装") } }
            }
            state.phase == UpdatePhase.INSTALLING -> null
            else -> {
                { TextButton(onClick = { AppUpdater.dismissPrompt() }) { Text("稍后") } }
            }
        },
    )
}

/** 设置页底部的「版本与更新」卡片。 */
@Composable
fun UpdateSection() {
    val context = LocalContext.current
    val state by AppUpdater.state.collectAsStateWithLifecycle()
    val busy = state.phase == UpdatePhase.CHECKING ||
        state.phase == UpdatePhase.DOWNLOADING ||
        state.phase == UpdatePhase.INSTALLING

    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
        Column(Modifier.fillMaxWidth().padding(16.dp)) {
            Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("版本与更新", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "当前版本 v${AppUpdater.currentVersionName}（build ${AppUpdater.currentVersionCode}）",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (busy) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
            }
            Spacer(Modifier.height(8.dp))
            when (state.phase) {
                UpdatePhase.UP_TO_DATE -> Text(
                    state.message ?: "已是最新版本",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
                UpdatePhase.AVAILABLE -> Text(
                    "发现新版本 v${state.manifest?.versionName}（${state.manifest?.versionCode}）",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
                UpdatePhase.DOWNLOADING -> Text(
                    "正在下载 ${state.progress}%",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
                UpdatePhase.READY -> Text(
                    "v${state.manifest?.versionName} 已下载并校验，可安装",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
                UpdatePhase.INSTALLING -> Text(
                    "正在调起系统安装器…",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
                UpdatePhase.FAILED -> Text(
                    state.message ?: "检查更新失败",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
                else -> Text(
                    "从 GitHub 检查新版本，应用内下载并校验安装，覆盖安装保留账号与设置",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = { AppUpdater.check(context, manual = true) },
                    enabled = !busy,
                    modifier = Modifier.weight(1f),
                ) { Text(if (state.phase == UpdatePhase.CHECKING) "正在检查…" else "检查更新") }
                if (state.phase == UpdatePhase.AVAILABLE || state.phase == UpdatePhase.READY || state.phase == UpdatePhase.DOWNLOADING) {
                    OutlinedButton(
                        onClick = { AppUpdater.showPrompt() },
                        enabled = !busy || state.phase == UpdatePhase.DOWNLOADING,
                        modifier = Modifier.weight(1f),
                    ) { Text(if (state.phase == UpdatePhase.AVAILABLE) "查看更新" else "查看进度") }
                }
            }
        }
    }
}
