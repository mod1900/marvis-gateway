package app.marvis.gateway.marvis

import com.tencent.qimei.codez.jni.X

/**
 * uskey 票据出票。
 *
 * 上游校验的 uskey 必须由腾讯 QIMEI（Beacon）SDK 按本次请求的 bus_info 现算，
 * 自签的字节串一律 `403 / 4100404`。所以这里直接调用随包携带的官方
 * `libqimei.so`（arm64-v8a）里的 `uk(appKey, qimei36, guid, busId, busInfo)`。
 *
 * 票据一次一签：同一张票第 3 次请求起上游就拒，所以不做任何缓存。
 */
fun interface TicketProvider {
    /** 阻塞式出票；失败抛异常。 */
    fun mint(qimei36: String, guid: String, busInfo: String): String
}

/** 调用 SDK 出票的默认实现。 */
object BeaconTicket : TicketProvider {

    const val APP_KEY = "0WIN06Y06DKV1IUQ"
    const val BUS_ID = "marvis"

    /** Android 版 SDK 的票据长度（332 字符 / 248 字节），只用于自检提示。 */
    const val EXPECTED_LENGTH = 332

    @Volatile
    private var loaded = false

    @Volatile
    private var loadError: String? = "尚未加载"

    /** 加载结果说明，给「上游自检」用。 */
    fun status(): String = loadError ?: "SDK 已加载"

    /** 预热：提前加载动态库（在后台线程调用），失败只记状态不抛。 */
    fun warmUp(): Boolean = runCatching { ensureLoaded() }.isSuccess

    @Synchronized
    private fun ensureLoaded() {
        if (loaded) return
        try {
            System.loadLibrary("qimei")
            loaded = true
            loadError = null
        } catch (error: Throwable) {
            loadError = "libqimei.so 加载失败：${error.message ?: error::class.java.simpleName}"
            throw IllegalStateException(loadError)
        }
    }

    override fun mint(qimei36: String, guid: String, busInfo: String): String {
        require(qimei36.length == 36) { "qimei36 必须是 36 个 hex 字符" }
        require(busInfo.isNotEmpty()) { "bus_info 不能为空" }
        ensureLoaded()
        val ticket = try {
            X.uk(APP_KEY, qimei36, guid, BUS_ID, busInfo)
        } catch (error: Throwable) {
            throw IllegalStateException("SDK 出票调用失败：${error.message ?: error::class.java.simpleName}")
        }
        if (ticket.isNullOrEmpty()) throw IllegalStateException("SDK 出票返回空票据")
        if (ticket.length < 200) throw IllegalStateException("SDK 票据长度异常：${ticket.length}")
        return ticket
    }
}
