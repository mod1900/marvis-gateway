package app.marvis.gateway.proxy

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 一条运行日志。
 *
 * [detail] 是可展开的附加信息（请求 / 响应正文片段、上游原话、堆栈），只在用户点开时渲染，
 * 不参与列表行的排版，避免长文本拖慢列表。
 */
data class ProxyLogEntry(
    val id: Long,
    val time: Long,
    val level: Level,
    val tag: String,
    val status: Int = 0,
    val elapsedMs: Long = 0,
    val message: String = "",
    val detail: String = "",
) {
    enum class Level { INFO, OK, WARN, ERROR }

    val clock: String get() = TIME.format(Instant.ofEpochMilli(time).atZone(ZONE))
    val levelLabel: String
        get() = when (level) {
            Level.INFO -> "信息"
            Level.OK -> "成功"
            Level.WARN -> "警告"
            Level.ERROR -> "错误"
        }

    /** `12:31:05  200  860ms  流式 · deepseek-v4-pro-external` */
    fun line(): String = buildString {
        append(clock).append("  ")
        append(if (status > 0) status.toString() else "—").append("  ")
        if (elapsedMs > 0) append(elapsedMs).append("ms  ")
        if (tag.isNotBlank()) append(tag)
        if (message.isNotBlank()) {
            if (tag.isNotBlank()) append(" · ")
            append(message)
        }
        if (detail.isNotBlank()) append("\n    ").append(detail.replace("\n", "\n    "))
    }.trimEnd()

    private companion object {
        val ZONE: ZoneId = ZoneId.systemDefault()
        val TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss")
    }
}

/**
 * 进程内的运行日志。
 *
 * 2.6.0 起做了三件事：
 *  - **落盘**：写入 `files/logs/gateway.log`（超过 512KB 自动轮转），App 被杀 / 重启后历史还在；
 *  - **不拖慢 UI**：UI 每秒最多刷新 5 次，且不再塞进整页的 `ProxyUiState`，日志再多也只重绘日志列表；
 *  - **可读**：正文片段、上游原话、崩溃堆栈都放在可展开的 [ProxyLogEntry.detail] 里。
 *
 * 写日志只在内存里入队，文件写入由单独线程完成，不会阻塞请求线程。
 */
object ProxyLog {
    /** 内存里保留的条数：够覆盖一次排障，又不至于吃内存。 */
    const val LIMIT = 500

    private const val FILE_NAME = "gateway.log"
    private const val FILE_MAX_BYTES = 512L * 1024
    private const val UI_INTERVAL_MS = 200L
    private const val FLUSH_INTERVAL_MS = 1000L

    private val sequence = AtomicLong(0)
    private val buffer = ArrayDeque<ProxyLogEntry>(LIMIT)
    private val _entries = MutableStateFlow<List<ProxyLogEntry>>(emptyList())
    val entries: StateFlow<List<ProxyLogEntry>> = _entries.asStateFlow()

    private val dirty = AtomicBoolean(false)
    private val pending = ConcurrentLinkedQueue<String>()
    private val installed = AtomicBoolean(false)
    private val tick = AtomicLong(0)

    private var scheduler: ScheduledExecutorService? = null
    private var file: File? = null
    private var writer: BufferedWriter? = null

    /**
     * 初始化：接上磁盘日志，并把上次运行的最后一批日志读回内存。
     *
     * 重复调用安全（Activity 与 Service 都会调）。
     */
    fun install(context: Context) {
        if (!installed.compareAndSet(false, true)) return
        val dir = File(context.applicationContext.filesDir, "logs").apply { mkdirs() }
        file = File(dir, FILE_NAME)
        restoreTail()
        val executor = Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "marvis-log").apply { isDaemon = true }
        }
        scheduler = executor
        executor.scheduleWithFixedDelay(::tickUi, UI_INTERVAL_MS, UI_INTERVAL_MS, TimeUnit.MILLISECONDS)
        executor.scheduleWithFixedDelay(::flushToDisk, FLUSH_INTERVAL_MS, FLUSH_INTERVAL_MS, TimeUnit.MILLISECONDS)
        installCrashHandler()
    }

    fun record(
        level: ProxyLogEntry.Level,
        tag: String,
        message: String = "",
        status: Int = 0,
        elapsedMs: Long = 0,
        detail: String = "",
    ) {
        val entry = ProxyLogEntry(
            id = sequence.incrementAndGet(),
            time = System.currentTimeMillis(),
            level = level,
            tag = tag,
            status = status,
            elapsedMs = elapsedMs,
            message = message.replace('\n', ' ').take(400),
            detail = detail.take(4000),
        )
        synchronized(buffer) {
            buffer.addFirst(entry)
            while (buffer.size > LIMIT) buffer.removeLast()
        }
        dirty.set(true)
        // 未 install（单测 / 启动早期）时立即发布，UI 不会看到空列表；
        // install 之后交给 200ms 节流的 tickUi，避免每条日志都触发整页重组。
        if (installed.get()) pending.offer(encode(entry)) else publish()
    }

    fun info(tag: String, message: String = "", status: Int = 0, elapsedMs: Long = 0, detail: String = "") =
        record(ProxyLogEntry.Level.INFO, tag, message, status, elapsedMs, detail)

    fun ok(tag: String, message: String = "", status: Int = 0, elapsedMs: Long = 0, detail: String = "") =
        record(ProxyLogEntry.Level.OK, tag, message, status, elapsedMs, detail)

    fun warn(tag: String, message: String = "", status: Int = 0, elapsedMs: Long = 0, detail: String = "") =
        record(ProxyLogEntry.Level.WARN, tag, message, status, elapsedMs, detail)

    fun error(tag: String, message: String = "", status: Int = 0, elapsedMs: Long = 0, detail: String = "") =
        record(ProxyLogEntry.Level.ERROR, tag, message, status, elapsedMs, detail)

    fun clear() {
        synchronized(buffer) { buffer.clear() }
        _entries.value = emptyList()
        dirty.set(false)
        runCatching {
            file?.let { if (it.exists()) it.delete() }
            file?.let { File(it.path + ".1") }?.let { if (it.exists()) it.delete() }
        }
    }

    /** 复制 / 导出用的纯文本（新的在前）。 */
    fun snapshot(): String = synchronized(buffer) { buffer.toList() }
        .joinToString("\n") { it.line() }

    fun exportText(): String = snapshot().ifBlank { "（暂无日志）" }

    fun errorCount(): Int = synchronized(buffer) { buffer.count { it.level == ProxyLogEntry.Level.ERROR } }

    /** 崩溃前把队列里的日志落盘（可能被主线程调用，限时 800ms）。 */
    fun flushBlocking() {
        runCatching { writePending() }
    }

    private fun publish() {
        _entries.value = synchronized(buffer) { buffer.toList() }
    }

    private fun tickUi() {
        if (!dirty.compareAndSet(true, false)) return
        publish()
    }

    private fun flushToDisk() {
        if (tick.incrementAndGet() % 5L != 0L && pending.isEmpty()) return
        runCatching { writePending() }
    }

    private fun writePending() {
        if (pending.isEmpty()) return
        val target = file ?: run {
            pending.clear()
            return
        }
        val out = writer ?: openWriter(target) ?: run {
            pending.clear()
            return
        }
        var written = 0
        while (true) {
            val line = pending.poll() ?: break
            out.write(line)
            out.write("\n")
            written++
            if (written >= 400) break
        }
        if (written > 0) out.flush()
        if (target.length() > FILE_MAX_BYTES) rotate(target)
    }

    private fun openWriter(target: File): BufferedWriter? = runCatching {
        BufferedWriter(OutputStreamWriter(FileOutputStream(target, true), Charsets.UTF_8))
            .also { writer = it }
    }.getOrNull()

    private fun rotate(target: File) {
        runCatching {
            writer?.close()
            writer = null
            val old = File(target.path + ".1")
            if (old.exists()) old.delete()
            target.renameTo(old)
        }
    }

    private fun restoreTail() {
        val target = file ?: return
        if (!target.exists()) return
        val tail = runCatching { target.readLines().takeLast(80) }.getOrDefault(emptyList())
        if (tail.isEmpty()) return
        val restored = tail.mapNotNull { decode(it) }.sortedByDescending { it.time }
        synchronized(buffer) {
            buffer.clear()
            restored.forEach { buffer.addLast(it) }
            sequence.set(restored.maxOfOrNull { it.id } ?: 0L)
        }
        _entries.value = synchronized(buffer) { buffer.toList() }
    }

    /** 一行一条：`id\ttime\tlevel\tstatus\telapsed\ttag\tmessage\tdetail`，字段内转义。 */
    private fun encode(entry: ProxyLogEntry): String = listOf(
        entry.id.toString(),
        entry.time.toString(),
        entry.level.name,
        entry.status.toString(),
        entry.elapsedMs.toString(),
        escape(entry.tag),
        escape(entry.message),
        escape(entry.detail),
    ).joinToString("\t")

    private fun decode(line: String): ProxyLogEntry? {
        val parts = line.split('\t')
        if (parts.size < 8) return null
        return runCatching {
            ProxyLogEntry(
                id = parts[0].toLong(),
                time = parts[1].toLong(),
                level = ProxyLogEntry.Level.valueOf(parts[2]),
                status = parts[3].toInt(),
                elapsedMs = parts[4].toLong(),
                tag = unescape(parts[5]),
                message = unescape(parts[6]),
                detail = unescape(parts[7]),
            )
        }.getOrNull()
    }

    private fun escape(value: String): String = value
        .replace("\\", "\\\\")
        .replace("\t", "\\t")
        .replace("\n", "\\n")

    private fun unescape(value: String): String {
        val out = StringBuilder(value.length)
        var index = 0
        while (index < value.length) {
            val ch = value[index]
            if (ch == '\\' && index + 1 < value.length) {
                when (value[index + 1]) {
                    'n' -> out.append('\n')
                    't' -> out.append('\t')
                    '\\' -> out.append('\\')
                    else -> out.append(value[index + 1])
                }
                index += 2
            } else {
                out.append(ch)
                index++
            }
        }
        return out.toString()
    }

    /** 崩溃也要留痕：把未捕获异常写进日志再交给系统默认处理。 */
    private fun installCrashHandler() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching {
                val stack = error.stackTraceToString().take(2000)
                record(
                    ProxyLogEntry.Level.ERROR,
                    "崩溃",
                    "${error::class.java.simpleName}: ${error.message ?: ""}",
                    detail = "线程：${thread.name}\n$stack",
                )
                flushBlocking()
            }
            previous?.uncaughtException(thread, error)
        }
    }
}