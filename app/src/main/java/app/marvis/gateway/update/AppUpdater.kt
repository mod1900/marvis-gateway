package app.marvis.gateway.update

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import app.marvis.gateway.BuildConfig
import app.marvis.gateway.proxy.ProxyLog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

enum class UpdatePhase { IDLE, CHECKING, UP_TO_DATE, AVAILABLE, DOWNLOADING, READY, INSTALLING, FAILED }

data class UpdateUiState(
    val phase: UpdatePhase = UpdatePhase.IDLE,
    val manifest: UpdateManifest? = null,
    val progress: Int = 0,
    val message: String? = null,
    val needsPermission: Boolean = false,
    val promptDismissed: Boolean = false,
)

/**
 * 应用内更新：
 * 1. 拉取 GitHub 上的静态版本清单，比较 versionCode；
 * 2. 后台下载 APK（支持多个镜像与 .b64 文本镜像），校验大小与 SHA-256；
 * 3. 校验包名、版本、签名后交给系统 PackageInstaller 安装（系统弹窗确认，不静默安装）。
 *
 * 同签名覆盖安装，账号、设置和日志都会保留。
 */
object AppUpdater {
    private const val PREFS = "marvis_update"
    private const val KEY_LAST_CHECK = "last_check"
    private const val AUTO_CHECK_INTERVAL_MS = 24L * 60 * 60 * 1000
    private const val REQUEST_INSTALL = 0x6a71
    private const val MAX_MANIFEST_BYTES = 256L * 1024
    private const val MAX_APK_BYTES = 64L * 1024 * 1024

    private val main = Handler(Looper.getMainLooper())
    private val checking = AtomicBoolean(false)
    private val downloading = AtomicBoolean(false)
    private val installing = AtomicBoolean(false)

    private lateinit var appContext: Context
    private lateinit var actionInstallStatus: String
    private var initialized = false

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    private val _state = MutableStateFlow(UpdateUiState())
    val state: StateFlow<UpdateUiState> = _state.asStateFlow()

    val currentVersionName: String get() = BuildConfig.VERSION_NAME
    val currentVersionCode: Int get() = BuildConfig.VERSION_CODE

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != actionInstallStatus) return
            val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
            if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                val confirmation: Intent? = if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_INTENT)
                }
                if (confirmation == null) {
                    failInstall("系统安装器没有返回确认界面")
                    return
                }
                confirmation.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                val launched = runCatching { appContext.startActivity(confirmation) }.isSuccess
                if (!launched) failInstall("无法打开系统安装器，请重试")
                return
            }
            installing.set(false)
            if (status == PackageInstaller.STATUS_SUCCESS) {
                _state.update {
                    it.copy(phase = UpdatePhase.IDLE, progress = 100, message = "安装成功，重启后生效", needsPermission = false)
                }
                ProxyLog.ok("更新", "已安装 v${_state.value.manifest?.versionName.orEmpty()}")
            } else {
                val raw = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                failInstall(describeInstallError(status, raw))
            }
        }
    }

    fun init(context: Context) {
        if (initialized) return
        appContext = context.applicationContext
        actionInstallStatus = "${appContext.packageName}.UPDATE_INSTALL_STATUS"
        val filter = IntentFilter(actionInstallStatus)
        runCatching {
            if (Build.VERSION.SDK_INT >= 33) {
                appContext.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                appContext.registerReceiver(receiver, filter)
            }
        }
        initialized = true
    }

    // ---------------- 版本信息与自动检查节流 ----------------

    private fun prefs() = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun shouldAutoCheck(): Boolean {
        val last = prefs().getLong(KEY_LAST_CHECK, 0L)
        return System.currentTimeMillis() - last > AUTO_CHECK_INTERVAL_MS
    }

    private fun markChecked() {
        prefs().edit().putLong(KEY_LAST_CHECK, System.currentTimeMillis()).apply()
    }

    /** 启动时静默检查：24 小时内只查一次，发现新版本才弹窗。 */
    fun autoCheckIfDue(context: Context) {
        init(context)
        if (!shouldAutoCheck()) return
        check(context, manual = false)
    }

    // ---------------- 检查更新 ----------------

    fun check(context: Context, manual: Boolean = true) {
        init(context)
        if (!checking.compareAndSet(false, true)) return
        if (manual) {
            _state.update { it.copy(phase = UpdatePhase.CHECKING, message = null, needsPermission = false) }
        }
        Thread({
            var lastError = "无法连接更新服务器"
            var next: UpdateUiState? = null
            for (manifestUrl in UpdateConfig.manifestUrls) {
                try {
                    val raw = String(readUrl(manifestUrl, MAX_MANIFEST_BYTES), Charsets.UTF_8)
                    val manifest = UpdateManifestParser.parse(raw)
                    if (manifest == null) {
                        lastError = "更新清单格式不正确"
                        continue
                    }
                    next = if (manifest.versionCode > currentVersionCode) {
                        UpdateUiState(
                            phase = UpdatePhase.AVAILABLE,
                            manifest = manifest,
                            promptDismissed = false,
                        )
                    } else {
                        UpdateUiState(
                            phase = UpdatePhase.UP_TO_DATE,
                            message = "已是最新版本 v$currentVersionName",
                        )
                    }
                    break
                } catch (error: Exception) {
                    lastError = error.message?.takeIf { it.isNotBlank() } ?: "无法连接更新服务器"
                }
            }
            checking.set(false)
            markChecked()
            val result = next ?: if (manual) {
                UpdateUiState(phase = UpdatePhase.FAILED, message = lastError)
            } else {
                null
            }
            if (result != null) {
                main.post {
                    _state.value = result
                    if (result.phase == UpdatePhase.AVAILABLE) {
                        ProxyLog.info("更新", "发现新版本 v${result.manifest?.versionName}（${result.manifest?.versionCode}）")
                    }
                }
            }
        }, "marvis-update-check").start()
    }

    fun dismissPrompt() {
        _state.update { it.copy(promptDismissed = true) }
    }

    /** 重新打开更新弹窗（设置页里点「查看更新」时用）。 */
    fun showPrompt() {
        if (_state.value.manifest != null) _state.update { it.copy(promptDismissed = false) }
    }

    // ---------------- 下载与校验 ----------------

    fun download(context: Context) {
        init(context)
        val manifest = _state.value.manifest ?: return
        if (!downloading.compareAndSet(false, true)) return
        _state.update {
            it.copy(phase = UpdatePhase.DOWNLOADING, progress = 0, message = null, needsPermission = false)
        }
        Thread({
            val dir = File(appContext.cacheDir, "updates").apply { mkdirs() }
            val target = File(dir, "marvis-gateway-${manifest.versionCode}.apk")
            if (isVerifiedFile(target, manifest)) {
                downloading.set(false)
                main.post { _state.update { it.copy(phase = UpdatePhase.READY, progress = 100) } }
                return@Thread
            }
            var lastError = "下载失败"
            for (url in manifest.apkUrls) {
                val temp = File(dir, "download-${System.currentTimeMillis()}.part")
                try {
                    val expectedRaw = UpdatePayload.expectedRawSize(url, manifest.sizeBytes)
                    val raw = readUrl(url, MAX_APK_BYTES, expectedRaw) { percent ->
                        main.post { _state.update { it.copy(progress = percent) } }
                    }
                    val apkBytes = UpdatePayload.decodeIfNeeded(raw)
                    if (apkBytes.size.toLong() > MAX_APK_BYTES) throw IOException("安装包超过大小上限")
                    if (manifest.sizeBytes > 0 && apkBytes.size.toLong() != manifest.sizeBytes) {
                        throw IOException("安装包大小与清单不一致")
                    }
                    if (sha256Hex(apkBytes) != manifest.sha256) throw IOException("SHA-256 校验不通过")
                    FileOutputStream(temp).use { it.write(apkBytes) }
                    if (target.exists()) target.delete()
                    if (!temp.renameTo(target)) {
                        temp.copyTo(target, overwrite = true)
                        temp.delete()
                    }
                    downloading.set(false)
                    main.post { _state.update { it.copy(phase = UpdatePhase.READY, progress = 100) } }
                    return@Thread
                } catch (error: Exception) {
                    temp.delete()
                    lastError = error.message?.takeIf { it.isNotBlank() } ?: "下载失败"
                }
            }
            downloading.set(false)
            main.post {
                _state.update { it.copy(phase = UpdatePhase.FAILED, progress = 0, message = "下载失败：$lastError") }
            }
        }, "marvis-update-download").start()
    }

    private fun isVerifiedFile(file: File, manifest: UpdateManifest): Boolean {
        if (!file.isFile) return false
        if (manifest.sizeBytes > 0 && file.length() != manifest.sizeBytes) return false
        return runCatching {
            val digest = MessageDigest.getInstance("SHA-256").digest(file.readBytes())
            digest.joinToString("") { "%02x".format(it) } == manifest.sha256
        }.getOrDefault(false)
    }

    // ---------------- 安装 ----------------

    fun canInstall(context: Context): Boolean =
        runCatching { context.packageManager.canRequestPackageInstalls() }.getOrDefault(false)

    /** 跳到系统「安装未知应用」授权页。 */
    fun openInstallPermissionSettings(context: Context) {
        val packageUri = Uri.parse("package:${context.packageName}")
        val direct = runCatching {
            context.startActivity(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, packageUri)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }.isSuccess
        if (!direct) {
            runCatching {
                context.startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
        }
    }

    fun install(context: Context) {
        init(context)
        val manifest = _state.value.manifest ?: return
        if (!canInstall(context)) {
            _state.update { it.copy(needsPermission = true, message = "需要先允许本应用「安装未知应用」") }
            return
        }
        if (!installing.compareAndSet(false, true)) return
        _state.update { it.copy(phase = UpdatePhase.INSTALLING, message = null, needsPermission = false) }
        val file = File(File(appContext.cacheDir, "updates"), "marvis-gateway-${manifest.versionCode}.apk")
        Thread({
            val error = runCatching { doInstall(file) }.getOrElse { error ->
                error.message?.takeIf { it.isNotBlank() } ?: "无法启动系统安装器"
            }
            if (error != null) {
                installing.set(false)
                main.post { failInstall(error) }
            }
        }, "marvis-update-install").start()
    }

    /** 成功提交给系统安装器时返回 null，否则返回错误文案。 */
    private fun doInstall(file: File): String? {
        if (!file.isFile) return "安装包不存在，请重新下载"
        val pm = appContext.packageManager
        if (!pm.canRequestPackageInstalls()) return "需要先允许本应用「安装未知应用」"
        val archive = archiveInfo(file) ?: return "安装包无法解析"
        if (archive.packageName != appContext.packageName) return "安装包包名与当前应用不一致"
        if (versionCodeOf(archive) <= currentVersionCode) return "安装包版本不高于当前版本"
        val currentSigners = signerHashes(currentPackageInfo())
        val archiveSigners = signerHashes(archive)
        if (currentSigners.isNotEmpty() && archiveSigners.isNotEmpty() && currentSigners != archiveSigners) {
            return "安装包签名与当前应用不一致，无法覆盖安装"
        }
        val installer = pm.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(appContext.packageName)
            setSize(file.length())
        }
        val sessionId = installer.createSession(params)
        try {
            installer.openSession(sessionId).use { session ->
                session.openWrite("base.apk", 0, file.length()).use { output ->
                    file.inputStream().use { input -> input.copyTo(output) }
                    session.fsync(output)
                }
                val intent = Intent(actionInstallStatus).setPackage(appContext.packageName)
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                    (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
                val pending = PendingIntent.getBroadcast(appContext, REQUEST_INSTALL, intent, flags)
                session.commit(pending.intentSender)
            }
        } catch (error: Exception) {
            runCatching { installer.abandonSession(sessionId) }
            throw error
        }
        return null
    }

    private fun failInstall(message: String) {
        _state.update { it.copy(phase = UpdatePhase.FAILED, message = message, needsPermission = false) }
    }

    // ---------------- 包信息与签名工具 ----------------

    private fun archiveInfo(file: File): PackageInfo? {
        val pm = appContext.packageManager
        val flags = signatureFlags()
        return if (Build.VERSION.SDK_INT >= 33) {
            pm.getPackageArchiveInfo(file.absolutePath, PackageManager.PackageInfoFlags.of(flags.toLong()))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageArchiveInfo(file.absolutePath, flags)
        }
    }

    private fun currentPackageInfo(): PackageInfo {
        val pm = appContext.packageManager
        val flags = signatureFlags()
        return if (Build.VERSION.SDK_INT >= 33) {
            pm.getPackageInfo(appContext.packageName, PackageManager.PackageInfoFlags.of(flags.toLong()))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(appContext.packageName, flags)
        }
    }

    private fun signatureFlags(): Int =
        if (Build.VERSION.SDK_INT >= 28) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            @Suppress("DEPRECATION")
            PackageManager.GET_SIGNATURES
        }

    private fun signerHashes(info: PackageInfo): Set<String> {
        val signatures: Array<Signature>? = if (Build.VERSION.SDK_INT >= 28) {
            info.signingInfo?.apkContentsSigners
        } else {
            @Suppress("DEPRECATION")
            info.signatures
        }
        return signatures?.map { sha256Hex(it.toByteArray()) }?.toSet().orEmpty()
    }

    private fun versionCodeOf(info: PackageInfo): Long =
        if (Build.VERSION.SDK_INT >= 28) {
            info.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            info.versionCode.toLong()
        }

    private fun describeInstallError(status: Int, rawMessage: String?): String = when (status) {
        PackageInstaller.STATUS_FAILURE_BLOCKED -> "系统阻止了本次安装，请检查安全设置后重试"
        PackageInstaller.STATUS_FAILURE_ABORTED -> "安装已取消"
        PackageInstaller.STATUS_FAILURE_CONFLICT -> "安装包与已安装应用签名冲突，无法覆盖安装"
        PackageInstaller.STATUS_FAILURE_INVALID -> "安装包无效或已损坏"
        PackageInstaller.STATUS_FAILURE_STORAGE -> "存储空间不足"
        PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> "安装包与当前系统不兼容"
        else -> rawMessage?.takeIf { it.isNotBlank() } ?: "安装失败（错误码 $status）"
    }

    // ---------------- 网络工具 ----------------

    private fun readUrl(
        url: String,
        maxBytes: Long,
        expectedBytes: Long = 0L,
        onProgress: ((Int) -> Unit)? = null,
    ): ByteArray {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "MarvisGateway/${BuildConfig.VERSION_NAME}")
            .header("Accept", "*/*")
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("服务器返回 HTTP ${response.code}")
            val body = response.body ?: throw IOException("下载内容为空")
            val length = body.contentLength()
            if (length > maxBytes) throw IOException("文件超过大小上限")
            val total = when {
                expectedBytes > 0L -> expectedBytes
                length > 0L -> length
                else -> 0L
            }
            val out = ByteArrayOutputStream(if (length in 1..(4L * 1024 * 1024)) length.toInt() else 8192)
            body.byteStream().use { input ->
                val buffer = ByteArray(32 * 1024)
                var bytes = 0L
                var lastPercent = -1
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    if (read == 0) continue
                    bytes += read
                    if (bytes > maxBytes) throw IOException("文件超过大小上限")
                    out.write(buffer, 0, read)
                    if (onProgress != null && total > 0L) {
                        val percent = ((bytes * 99) / total).toInt().coerceIn(0, 99)
                        if (percent != lastPercent) {
                            lastPercent = percent
                            onProgress(percent)
                        }
                    }
                }
            }
            onProgress?.invoke(99)
            return out.toByteArray()
        }
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }
}