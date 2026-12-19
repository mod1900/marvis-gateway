package app.marvis.gateway.ui

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Color as AndroidColor
import android.net.Uri
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.marvis.gateway.marvis.LoginType
import app.marvis.gateway.marvis.MarvisAuth
import app.marvis.gateway.marvis.MarvisTokens
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.util.concurrent.atomic.AtomicBoolean

private const val DESKTOP_UA =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
        "Chrome/131.0.0.0 Safari/537.36"

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun LoginDialog(
    type: LoginType,
    onDismiss: () -> Unit,
    onSuccess: (MarvisTokens) -> Unit,
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    val auth = remember { MarvisAuth() }
    // 每次登录都生成一枚独立的 guid（客户端实例 ID）并随账号保存。
    // 上游把登录态绑在登录时的 guid 上：多个账号共用同一个 guid 登录会互相顶号，
    // 表现就是「登录了另一个账号，原来那个就被退出」。
    val guid = remember(type) { auth.newGuid() }
    val state = remember { auth.newState() }
    val authorizeUrl = remember(type, guid) { auth.authorizeUrl(type, guid, state) }
    val handled = remember { AtomicBoolean(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var pasteOpen by remember { mutableStateOf(false) }
    var pasted by remember { mutableStateOf("") }

    fun handleCallback(url: String) {
        if (!url.contains("/marvis_client_login/marvis_oauth")) return
        val code = MarvisAuth.extractCode(url) ?: return
        if (!handled.compareAndSet(false, true)) return
        busy = true
        error = null
        scope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    auth.exchange(code, MarvisAuth.stateOf(url) ?: state, type, guid)
                }
            }.onSuccess { tokens ->
                busy = false
                onSuccess(tokens)
            }.onFailure { failure ->
                busy = false
                error = failure.message ?: "登录失败"
                handled.set(false)
            }
        }
    }

    fun submitPasted() {
        val code = MarvisAuth.extractCode(pasted)
        if (code.isNullOrBlank()) {
            error = "没有从粘贴内容里找到授权码"
            return
        }
        if (!handled.compareAndSet(false, true)) return
        busy = true
        error = null
        scope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    auth.exchange(code, MarvisAuth.stateOf(pasted), type, guid)
                }
            }.onSuccess { tokens ->
                busy = false
                onSuccess(tokens)
            }.onFailure { failure ->
                busy = false
                error = failure.message ?: "登录失败"
                handled.set(false)
            }
        }
    }

    val webView = remember {
        val view = WebView(context)
        view.setBackgroundColor(AndroidColor.WHITE)
        view.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            useWideViewPort = true
            loadWithOverviewMode = true
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            userAgentString = DESKTOP_UA
        }
        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(view, true)
            // 添加账号时清掉上一次登录残留的 WebView Cookie（QQ / 微信 / Marvis 会话），
            // 否则授权页可能直接沿用上一个账号，或者拿旧会话去换 code。
            removeAllCookies(null)
            flush()
        }
        view.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                webView: WebView?,
                request: WebResourceRequest?,
            ): Boolean {
                val url = request?.url?.toString() ?: return false
                if (url.contains("/marvis_client_login/marvis_oauth")) {
                    handleCallback(url)
                    return true
                }
                return false
            }

            override fun shouldInterceptRequest(
                webView: WebView?,
                request: WebResourceRequest?,
            ): WebResourceResponse? {
                val url = request?.url?.toString() ?: return null
                if (request.isForMainFrame && url.contains("/marvis_client_login/marvis_oauth")) {
                    handleCallback(url)
                    val html = (
                        "<html><body style=\"font-family:sans-serif;padding:24px\">" +
                            "<h3>登录请求已接收</h3><p>请返回 Marvis 反代查看结果。</p>" +
                            "</body></html>"
                        ).toByteArray()
                    return WebResourceResponse("text/html", "utf-8", ByteArrayInputStream(html))
                }
                return null
            }
        }
        view.loadUrl(authorizeUrl)
        view
    }

    DisposableEffect(Unit) {
        onDispose {
            runCatching {
                webView.stopLoading()
                webView.destroy()
            }
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize().imePadding()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 20.dp, end = 8.dp, top = 14.dp, bottom = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("登录 Marvis", style = MaterialTheme.typography.titleLarge)
                        Text(
                            if (type == LoginType.WECHAT) {
                                "微信扫码登录 · 新账号使用独立设备标识，不影响已保存账号"
                            } else {
                                "QQ 登录 · 新账号使用独立设备标识，不影响已保存账号"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Rounded.Close, contentDescription = "关闭")
                    }
                }

                if (type == LoginType.WECHAT) {
                    Text(
                        "微信只提供扫码登录：在本页截图后，用微信「扫一扫」→ 相册识别；也可以复制链接到另一台设备打开。",
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                Box(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                    AndroidView(factory = { webView }, modifier = Modifier.fillMaxSize())
                    if (busy) {
                        Box(
                            Modifier
                                .fillMaxSize()
                                .background(MaterialTheme.colorScheme.background.copy(alpha = 0.82f)),
                            contentAlignment = Alignment.Center,
                        ) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                CircularProgressIndicator(modifier = Modifier.size(28.dp), strokeWidth = 2.5.dp)
                                Spacer(Modifier.height(12.dp))
                                Text("正在换取登录态…", style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                }

                Column(
                    Modifier
                        .fillMaxWidth()
                        .background(MaterialTheme.colorScheme.surface)
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                ) {
                    error?.let {
                        Text(
                            it,
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Spacer(Modifier.height(8.dp))
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = { clipboard.setText(AnnotatedString(authorizeUrl)) },
                            modifier = Modifier.weight(1f),
                        ) { Text("复制链接") }
                        OutlinedButton(
                            onClick = {
                                runCatching {
                                    context.startActivity(
                                        Intent(Intent.ACTION_VIEW, Uri.parse(authorizeUrl))
                                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                                    )
                                }
                            },
                            modifier = Modifier.weight(1f),
                        ) { Text("浏览器打开") }
                        TextButton(
                            onClick = { pasteOpen = !pasteOpen },
                            modifier = Modifier.weight(1f),
                        ) { Text(if (pasteOpen) "收起" else "粘贴回调") }
                    }
                    if (pasteOpen) {
                        Spacer(Modifier.height(8.dp))
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .verticalScroll(rememberScrollState()),
                        ) {
                            OutlinedTextField(
                                value = pasted,
                                onValueChange = { pasted = it },
                                modifier = Modifier.fillMaxWidth(),
                                minLines = 2,
                                maxLines = 4,
                                textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                label = { Text("粘贴回调地址或 code") },
                                placeholder = {
                                    Text("https://yybadaccess.3g.qq.com/marvis_client_login/marvis_oauth?...&code=…")
                                },
                                shape = RoundedCornerShape(14.dp),
                            )
                            Spacer(Modifier.height(8.dp))
                            Button(
                                onClick = ::submitPasted,
                                enabled = !busy,
                                modifier = Modifier.fillMaxWidth(),
                            ) { Text("用这段授权码登录") }
                        }
                    }
                }
            }
        }
    }
}