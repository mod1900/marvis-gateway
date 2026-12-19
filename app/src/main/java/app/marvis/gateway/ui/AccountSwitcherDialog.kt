package app.marvis.gateway.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import app.marvis.gateway.marvis.LoginType
import app.marvis.gateway.marvis.SavedAccount

/**
 * 多账号切换弹窗：列出所有已保存账号，点一下切换当前账号，也可以在这里添加或移除账号。
 */
@Composable
fun AccountSwitcherDialog(
    accounts: List<SavedAccount>,
    onDismiss: () -> Unit,
    onSwitch: (String) -> Unit,
    onRemove: (String) -> Unit,
    onLogin: (LoginType) -> Unit,
) {
    var pendingRemove by remember { mutableStateOf<SavedAccount?>(null) }

    Dialog(onDismissRequest = onDismiss) {
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.surface,
        ) {
            Column(Modifier.padding(horizontal = 20.dp, vertical = 16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("账号", style = MaterialTheme.typography.titleLarge)
                        Text(
                            "每个账号有独立的设备标识（guid），互不顶号；同一时间只有一个当前账号，切换后新请求立即生效，不用重启服务",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    TextButton(onClick = onDismiss) { Text("关闭") }
                }
                Spacer(Modifier.height(8.dp))
                Column(
                    Modifier
                        .heightIn(max = 320.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    accounts.forEach { saved ->
                        AccountRow(
                            saved = saved,
                            onSwitch = {
                                onSwitch(saved.openid)
                                onDismiss()
                            },
                            onRemove = { pendingRemove = saved },
                            onRelogin = {
                                onDismiss()
                                onLogin(saved.account.loginType)
                            },
                        )
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.5f))
                Spacer(Modifier.height(12.dp))
                Text(
                    "添加账号",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedButton(
                        onClick = {
                            onDismiss()
                            onLogin(LoginType.QQ)
                        },
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(vertical = 10.dp),
                    ) { Text("添加 QQ 账号") }
                    OutlinedButton(
                        onClick = {
                            onDismiss()
                            onLogin(LoginType.WECHAT)
                        },
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(vertical = 10.dp),
                    ) { Text("添加微信账号") }
                }
            }
        }
    }

    pendingRemove?.let { target ->
        val name = target.account.nickname ?: "${target.account.loginType.label} 账号"
        AlertDialog(
            onDismissRequest = { pendingRemove = null },
            title = { Text("移除账号？") },
            text = {
                Text(
                    if (target.active) {
                        "将退出 $name（${target.account.maskedOpenid()}）。如果还有其它已保存的账号，会自动切换到下一个；该账号的登录态会从本机删除。"
                    } else {
                        "将从本机删除 $name（${target.account.maskedOpenid()}）的登录态，之后需要重新登录。"
                    },
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    pendingRemove = null
                    onRemove(target.openid)
                }) { Text("移除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { pendingRemove = null }) { Text("取消") }
            },
        )
    }
}

@Composable
private fun AccountRow(
    saved: SavedAccount,
    onSwitch: () -> Unit,
    onRemove: () -> Unit,
    onRelogin: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(enabled = !saved.active, onClick = onSwitch)
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(38.dp)
                .background(
                    if (saved.active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant,
                    CircleShape,
                ),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                (saved.account.nickname ?: saved.account.loginType.label).take(1),
                color = if (saved.active) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold,
            )
        }
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(
                saved.account.nickname ?: "${saved.account.loginType.label} 账号",
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (saved.active) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = 1,
            )
            Text(
                "${saved.account.loginType.label} · ${saved.account.maskedOpenid()}" + when {
                    saved.invalid -> " · 登录已失效，需要重新登录"
                    saved.expiresAt > 0 && saved.expiresAt < System.currentTimeMillis() -> " · 登录态已过期（请求时自动续期）"
                    else -> ""
                },
                style = MaterialTheme.typography.labelSmall,
                color = if (saved.invalid) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        when {
            saved.invalid -> {
                TextButton(
                    onClick = onRelogin,
                    contentPadding = PaddingValues(horizontal = 8.dp),
                ) {
                    Text(
                        "重新登录",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
            saved.active -> {
                Text(
                    "当前",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            else -> {
                Text(
                    "切换",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
        TextButton(
            onClick = onRemove,
            contentPadding = PaddingValues(horizontal = 8.dp),
        ) {
            Text(
                "移除",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}