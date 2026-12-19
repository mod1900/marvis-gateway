package app.marvis.gateway.marvis

import android.content.Context
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * qimei36 —— uskey 现签必须带的设备指纹。
 *
 * 上游要求 uskey 与设备绑定（TLV 里两处写入 qimei36），所以每次签 uskey 都要先有一块
 * 真实的 qimei36。这里向 snowflake 申请：同一个 openid 派生出固定 MAC，
 * 因此拿到的设备指纹跨请求、跨重启都稳定。
 */
fun interface QimeiProvider {
    /** 阻塞式申请；失败抛异常。 */
    fun obtain(openid: String): String
}

/**
 * qimei36 缓存：按 openid 存，同一个账号默认是同一台「设备」。
 *
 * `epoch` 是「设备代号」：被上游风控后可以 +1 换一台新设备（换 MAC → 换 guid → 申请新 qimei36），
 * 对应参考实现里的「自动换设备码」。
 */
interface QimeiCache {
    fun get(openid: String): String?
    fun put(openid: String, qimei36: String)
    fun remove(openid: String) {}
    fun epoch(openid: String): Int = 0
    fun setEpoch(openid: String, epoch: Int) {}
}

class MemoryQimeiCache : QimeiCache {
    private val values = ConcurrentHashMap<String, String>()
    private val epochs = ConcurrentHashMap<String, Int>()
    override fun get(openid: String): String? = values[openid]
    override fun put(openid: String, qimei36: String) {
        values[openid] = qimei36
    }
    override fun remove(openid: String) {
        values.remove(openid)
    }
    override fun epoch(openid: String): Int = epochs[openid] ?: 0
    override fun setEpoch(openid: String, epoch: Int) {
        epochs[openid] = epoch
    }
}

/**
 * 进程内缓存 + 磁盘落盘。
 *
 * 没落盘也能用（每次冷启动重新申请一次，约 0.5 秒），落盘只是为了省掉这次往返、
 * 并保证重启前后是同一块指纹。
 */
object QimeiStore : QimeiCache {
    private const val PREFS = "marvis-qimei"
    private const val EPOCH_PREFIX = "epoch:"
    private val memory = ConcurrentHashMap<String, String>()
    private val epochs = ConcurrentHashMap<String, Int>()

    @Volatile
    private var prefs: android.content.SharedPreferences? = null

    fun install(context: Context) {
        if (prefs != null) return
        val store = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs = store
        for ((key, value) in store.all) {
            if (value !is String) continue
            if (key.startsWith(EPOCH_PREFIX)) {
                value.toIntOrNull()?.let { epochs[key.removePrefix(EPOCH_PREFIX)] = it }
            } else if (QIMEI_PATTERN.matches(value)) {
                memory[key] = value
            }
        }
    }

    override fun get(openid: String): String? = memory[openid]

    override fun put(openid: String, qimei36: String) {
        if (!QIMEI_PATTERN.matches(qimei36)) return
        memory[openid] = qimei36
        runCatching { prefs?.edit()?.putString(openid, qimei36)?.apply() }
    }

    override fun remove(openid: String) {
        memory.remove(openid)
        runCatching { prefs?.edit()?.remove(openid)?.apply() }
    }

    override fun epoch(openid: String): Int = epochs[openid] ?: 0

    override fun setEpoch(openid: String, epoch: Int) {
        epochs[openid] = epoch
        runCatching { prefs?.edit()?.putInt(EPOCH_PREFIX + openid, epoch)?.apply() }
    }
}

internal val QIMEI_PATTERN = Regex("^[0-9A-Fa-f]{24}3000[0-9A-Fa-f]{8}$")

/**
 * 向 snowflake 申请 qimei36 的默认实现。
 *
 * 配置与社区参考实现（`qimei-default.json`）一致，不含任何账号凭据。
 */
class SnowflakeQimeiProvider(
    private val client: OkHttpClient = defaultClient(),
    private val config: QimeiConfig = QimeiConfig(),
    private val epoch: (String) -> Int = { 0 },
) : QimeiProvider {

    override fun obtain(openid: String): String {
        val mac = macForOpenid(openid, epoch(openid))
        val guid = md5Hex("qimei-experimental-mac-v1:$mac").uppercase()
        // 时钟精度必须到 100ns 量级：只用毫秒的话签名里的 fraction_us 恒为整千，
        // 上游会当成异常设备，只回一个占位响应。
        val nowNs = System.currentTimeMillis() * 1_000_000L + Math.floorMod(System.nanoTime(), 1_000_000L)
        val timestampMs = nowNs / 1_000_000L
        val ticks100ns = nowNs / 100L

        val header = buildHeader(guid, timestampMs)
        val device = buildDevice(mac, guid)
        val innerKey = hex(config.innerKeyHex)
        val key = randomBytes(16)
        val iv = randomBytes(16)
        val nonce = randomBytes(8)
        val padding = randomNonZero(221)

        val inner = QimeiCodec.encodeInnerFrame(
            header = QimeiCodec.encodeHeader(header),
            body = QimeiCodec.encodeDevicePayload(device),
            version = config.innerVersion,
            key = innerKey,
        )
        val body = QimeiCodec.encodePacket(
            inner,
            QimeiCodec.PacketOptions(
                appKey = config.appKey,
                rsaPublicKeyPem = config.rsaPublicKeyPem,
                key = key,
                iv = iv,
                nonce = nonce,
                timestampMs = timestampMs,
                ticks100ns = ticks100ns,
                signingVersion = config.signingVersion,
                seed8 = hex(config.seed8Hex),
                tail4 = hex(config.tail4Hex),
                signingEnabled = config.signingEnabled,
                rsaPadding = padding,
            ),
        )

        val builder = Request.Builder()
            .url(config.endpoint)
            .post(body.toRequestBody(JSON))
            .header("Accept-Encoding", "identity")
        config.headers.forEach { (name, value) -> builder.header(name, value) }
        client.newCall(builder.build()).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw IllegalStateException("QIMEI 上游 HTTP ${response.code}：${text.take(160)}")
            }
            return QimeiCodec.decodeResponse(text, key, iv)
        }
    }

    private fun buildHeader(guid: String, timestampMs: Long): Map<Int, Any> {
        val header = LinkedHashMap<Int, Any>()
        for (number in 1..13) header[number] = ByteArray(0)
        for ((key, value) in config.header) header[key.toInt()] = value.toByteArray(Charsets.UTF_8)
        header[1] = 1
        header[2] = "$timestampMs${randomBytes(8).toHex()}".toByteArray(Charsets.US_ASCII)
        header[3] = 3
        header[4] = config.appKey.toByteArray(Charsets.US_ASCII)
        header[5] = "5.1.4.2".toByteArray(Charsets.US_ASCII)
        header[6] = config.appVersion.toByteArray(Charsets.US_ASCII)
        header[8] = guid.toByteArray(Charsets.US_ASCII)
        header[9] = ByteArray(0)
        header[13] = 1
        return header
    }

    private fun buildDevice(mac: String, guid: String): Map<Int, Any> {
        val device = LinkedHashMap<Int, Any>()
        for ((key, value) in config.device) {
            val number = key.toInt()
            device[number] = if (number == 49 || number == 53) value.toInt() else value.toByteArray(Charsets.UTF_8)
        }
        device[20] = mac.toByteArray(Charsets.US_ASCII)
        device[32] = guid.toByteArray(Charsets.US_ASCII)
        device[42] = "Synthetic Ethernet Adapter,6,$mac;".toByteArray(Charsets.US_ASCII)
        return device
    }

    companion object {
        private val JSON = "application/json; charset=utf-8".toMediaType()
        private val random = SecureRandom()

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .writeTimeout(8, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .protocols(listOf(Protocol.HTTP_1_1))
            .build()

        /** 按 openid 派生固定的本机管理 MAC：同一个账号永远是同一台虚拟设备。 */
        internal fun macForOpenid(openid: String, epoch: Int = 0): String {
            // epoch 0 保持历史算法不变，已缓存过指纹的账号升级后不会被动换设备
            val seed = if (epoch == 0) "marvis-local-mac:$openid" else "marvis-local-mac:v$epoch:$openid"
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(seed.toByteArray(Charsets.UTF_8))
            val mac = digest.copyOfRange(0, 6)
            mac[0] = ((mac[0].toInt() and 0xfe) or 0x02).toByte()
            return mac.toHex()
        }

        private fun md5Hex(text: String): String =
            MessageDigest.getInstance("MD5").digest(text.toByteArray(Charsets.US_ASCII)).toHex()

        private fun randomBytes(size: Int): ByteArray = ByteArray(size).also { random.nextBytes(it) }

        private fun randomNonZero(size: Int): ByteArray {
            val out = ByteArray(size)
            for (index in 0 until size) {
                var byte = 0
                while (byte == 0) byte = random.nextInt(256)
                out[index] = byte.toByte()
            }
            return out
        }
    }
}

/** snowflake 申请配置（与 `qimei-default.json` 一致）。 */
data class QimeiConfig(
    val appKey: String = "0WIN06Y06DKV1IUQ",
    val appVersion: String = "1.60.3400.35",
    val endpoint: String = "https://snowflake.qq.com/ola/v2",
    val headers: Map<String, String> = mapOf(
        "Content-Type" to "application/json",
        "User-Agent" to "Mozilla/5.0 (Windows NT 6.1; Win64; x64; rv:89.0) Gecko/20100101 Firefox/89.0",
        "Connection" to "close",
    ),
    val header: Map<String, String> = mapOf(
        "7" to "Windows 11 Enterprise,level 22631",
        "10" to "00000000000000000000000000000000",
        "11" to "Marvis.exe",
        "12" to "net_0",
    ),
    val device: Map<String, String> = mapOf(
        "24" to "Intel(R) Core(TM) i7-9700 CPU @ 3.00GHz",
        "25" to "BFEBFBFF000906ED",
        "49" to "0",
        "53" to "0",
        "54" to "{\"C:\":\"0_1234abcd_0\"}",
        "55" to "{\"0\":\"Synthetic SSD\"}",
        "56" to "{0123456789abcdef0123456789a}",
        "57" to "C:#{0123456789abcdef0123456789a}#0",
    ),
    val innerVersion: Int = 1,
    val innerKeyHex: String = "FF802003F67F55BE8B535A97B01B459D",
    val signingVersion: Int = 0,
    val seed8Hex: String = "0000000000000000",
    val tail4Hex: String = "00000000",
    val signingEnabled: Boolean = true,
    val rsaPublicKeyPem: String =
        "-----BEGIN PUBLIC KEY-----\n" +
            "MIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEApLEpcsiHA/PE4MKl7WS7\n" +
            "r11RijhytmEQH8jaY3nKhvq/KC29yEpJVAu+/asRp9mpoxCAiaTxJynVZMw5amwe\n" +
            "24ff0Eau/MLCcfG9jFq8fp0LJwXmKtJuwha2hVr6zhW1+Q1h8f3T9hu+QMZTRxqQ\n" +
            "nIY1mjqDY1/ARAK2hMzS+uoB+COosppWgFxOcQhzkjcM7Oa0RO+rSaatWsgBrKsp\n" +
            "VEXFMYfHS+awD8qGXZyyOVaiDNvXgLfPecJerKCOFdujwR3isgtEEe8yyRryUm1F\n" +
            "ZgdIi8e+t23Lp0XDDB6LCox7DWLKmRjQ5K/5R7+HmSwNLANkw6yTUuLtYcoMY2nO\n" +
            "UwIDAQAB\n" +
            "-----END PUBLIC KEY-----",
)
