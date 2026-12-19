package app.marvis.gateway.ui

import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Clear
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.marvis.gateway.proxy.ProxyLog
import app.marvis.gateway.proxy.ProxyLogEntry
import app.marvis.gateway.proxy.ProxyPhase
import app.marvis.gateway.proxy.ProxyStatus
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private enum class LogFilter(val label: String) {
    ALL("全部"),
    REQUEST("请求"),
    WARN("警告"),
    ERROR("错误"),
}

/**
 * 独立的运行日志页。
 *
 * 为什么要单独一页：日志之前塞在「反代」页里只显示 5 行，出问题时用户既找不到、
 * 也没法把现场发出来；这里做成一整页可筛选、可搜索、可展开正文、可导出的列表，
 * 并且日志会落盘，App 被杀或重启后历史仍在。
 */
@Composable
fun LogScreen(
    status: ProxyStatus,
    logBodies: Boolean,
    onSetLogBodies: (Boolean) -> Unit,
    onClear: () -> Unit,
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    var refresh by rememberSaveable { mutableStateOf(true) }
    val live by ProxyLog.entries.collectAsStateWithLifecycle()
    var frozen by remember { mutableStateOf<List<ProxyLogEntry>>(emptyList()) }
    val entries = if (refresh) live else frozen

    var filter by rememberSaveable { mutableStateOf(LogFilter.ALL.name) }
    var query by rememberSaveable { mutableStateOf("") }
    var confirmClear by remember { mutableStateOf(false) }
    val expanded = remember { mutableStateMapOf<Long, Boolean>() }
    val listState = rememberLazyListState()

    val activeFilter = LogFilter.valueOf(filter)
    val shown = remember(entries, activeFilter, query) {
        val keyword = query.trim()
        entries.filter { entry ->
            val byLevel = when (activeFilter) {
                LogFilter.ALL -> true
                LogFilter.REQUEST -> entry.tag == "请求" || entry.tag == "流结束" || entry.tag == "流式"
                LogFilter.WARN -> entry.level == ProxyLogEntry.Level.WARN
                LogFilter.ERROR -> entry.level == ProxyLogEntry.Level.ERROR
            }
            val byQuery = keyword.isEmpty() ||
                entry.message.contains(keyword, ignoreCase = true) ||
                entry.tag.contains(keyword, ignoreCase = true) ||
                entry.detail.contains(keyword, ignoreCase = true)
            byLevel && byQuery
        }
    }
    val errors = remember(entries) { entries.count { it.level == ProxyLogEntry.Level.ERROR } }

    Column(Modifier.fillMaxSize()) {
        Column(Modifier.padding(horizontal = 20.dp)) {
            Spacer(Modifier.height(16.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("运行日志", style = MaterialTheme.typography.headlineSmall)
                    Text(
                        buildString {
                            append(if (status.phase == ProxyPhase.RUNNING) "服务运行中 · 端口 ${status.port}" else "服务未运行")
                            append(" · ${entries.size} 条")
                            if (errors > 0) append(" · $errors 条错误")
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = if (errors > 0) MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                TextButton(onClick = {
                    clipboard.setText(AnnotatedString(ProxyLog.snapshot().ifBlank { "（暂无日志）" }))
                    Toast.makeText(context, "日志已复制", Toast.LENGTH_SHORT).show()
                }) { Text("复制") }
                IconButton(onClick = { shareLogs(context) }) {
                    Icon(Icons.Rounded.Share, contentDescription = "导出日志")
                }
                IconButton(onClick = { if (entries.isNotEmpty()) confirmClear = true }) {
                    Icon(Icons.Rounded.Clear, contentDescription = "清空日志")
                }
            }
            Spacer(Modifier.height(10.dp))
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                placeholder = { Text("搜索模型、状态码或正文", style = MaterialTheme.typography.bodySmall) },
                leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                textStyle = MaterialTheme.typography.bodySmall,
            )
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                LogFilter.entries.forEach { item ->
                    FilterChip(
                        selected = activeFilter == item,
                        onClick = { filter = item.name },
                        label = { Text(item.label, style = MaterialTheme.typography.labelSmall) },
                    )
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("实时刷新", style = MaterialTheme.typography.labelMedium, modifier = Modifier.weight(1f))
                Switch(
                    checked = refresh,
                    onCheckedChange = { enabled ->
                        if (!enabled) frozen = live
                        refresh = enabled
                    },
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("记录请求正文", style = MaterialTheme.typography.labelMedium)
                    Text(
                        "只存本机、截断 1.5KB，用来排查乱码 / 参数错误",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = logBodies,
                    onCheckedChange = onSetLogBodies,
                )
            }
        }

        if (shown.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    if (entries.isEmpty()) {
                        "还没有日志。\n第三方客户端发一条消息，或到「反代」页点「发送自检请求」。"
                    } else {
                        "没有匹配的日志"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            return@Column
        }

        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            items(shown, key = { it.id }) { entry ->
                LogRow(
                    entry = entry,
                    expanded = expanded[entry.id] == true,
                    onToggle = { expanded[entry.id] = expanded[entry.id] != true },
                )
            }
        }
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("清空日志？") },
            text = { Text("会同时删掉已落盘的历史日志，操作不可恢复。") },
            confirmButton = {
                TextButton(onClick = {
                    confirmClear = false
                    onClear()
                }) { Text("清空") }
            },
            dismissButton = {
                TextButton(onClick = { confirmClear = false }) { Text("取消") }
            },
        )
    }
}

@Composable
private fun LogRow(entry: ProxyLogEntry, expanded: Boolean, onToggle: () -> Unit) {
    val color = when (entry.level) {
        ProxyLogEntry.Level.OK -> Color(0xFF22A06B)
        ProxyLogEntry.Level.WARN -> Color(0xFFE0A22E)
        ProxyLogEntry.Level.ERROR -> MaterialTheme.colorScheme.error
        ProxyLogEntry.Level.INFO -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Card(shape = RoundedCornerShape(12.dp)) {
        Column(
            Modifier
                .fillMaxWidth()
                .clickable(enabled = entry.detail.isNotBlank(), onClick = onToggle)
                .padding(horizontal = 12.dp, vertical = 9.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .size(7.dp)
                        .background(color, CircleShape),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    entry.clock,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.width(8.dp))
                if (entry.status > 0) {
                    Text(
                        entry.status.toString(),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        color = color,
                    )
                    Spacer(Modifier.width(6.dp))
                }
                if (entry.elapsedMs > 0) {
                    Text(
                        "${entry.elapsedMs}ms",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.weight(1f))
                if (entry.detail.isNotBlank()) {
                    Text(
                        if (expanded) "收起" else "详情",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
            Spacer(Modifier.height(3.dp))
            Text(
                if (entry.tag.isBlank()) entry.message else "${entry.tag} · ${entry.message}",
                style = MaterialTheme.typography.bodySmall,
                color = color,
            )
            if (expanded && entry.detail.isNotBlank()) {
                Spacer(Modifier.height(8.dp))
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant,
                ) {
                    Text(
                        entry.detail,
                        modifier = Modifier.padding(10.dp),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        lineHeight = 15.sp,
                    )
                }
            }
        }
    }
}

/** 把日志导出成 txt 并走系统分享。 */
fun shareLogs(context: android.content.Context) {
    runCatching {
        val dir = File(context.cacheDir, "logs").apply { mkdirs() }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val file = File(dir, "marvis-log-$stamp.txt")
        file.writeText(ProxyLog.exportText())
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.logs", file)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "Marvis 反代日志")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, "导出日志"))
    }.onFailure {
        Toast.makeText(context, "导出失败：${it.message}", Toast.LENGTH_SHORT).show()
    }
}