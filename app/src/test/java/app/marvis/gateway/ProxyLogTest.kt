package app.marvis.gateway

import app.marvis.gateway.proxy.ProxyLog
import app.marvis.gateway.proxy.ProxyLogEntry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ProxyLogTest {

    @Before
    fun setUp() = ProxyLog.clear()

    @After
    fun tearDown() = ProxyLog.clear()

    @Test
    fun `ring buffer keeps only the newest entries and stays newest first`() {
        repeat(ProxyLog.LIMIT + 20) { ProxyLog.info("测试", "第 $it 条") }
        val entries = ProxyLog.entries.value
        assertEquals(ProxyLog.LIMIT, entries.size)
        // 新的在前
        assertTrue(entries.first().message.startsWith("第 ${ProxyLog.LIMIT + 19} 条"))
        assertTrue(entries.last().message.startsWith("第 20 条"))
    }

    @Test
    fun `entry line carries status and elapsed time`() {
        ProxyLog.ok("流式", "deepseek-v4-pro-external 完成", status = 200, elapsedMs = 860)
        val line = ProxyLog.entries.value.first().line()
        assertTrue(line, line.contains("200"))
        assertTrue(line, line.contains("860ms"))
        assertTrue(line, line.contains("deepseek-v4-pro-external"))
    }

    @Test
    fun `snapshot is plain text with one line per entry`() {
        ProxyLog.info("服务", "已启动 127.0.0.1:8787")
        ProxyLog.error("网关", "端口被占用")
        val lines = ProxyLog.snapshot().lines()
        assertEquals(2, lines.size)
        assertTrue(lines[0].contains("端口被占用"))
        assertEquals(ProxyLogEntry.Level.ERROR, ProxyLog.entries.value.first().level)
    }
}