package app.marvis.gateway

import app.marvis.gateway.marvis.LoginType
import app.marvis.gateway.marvis.MarvisAccount
import app.marvis.gateway.marvis.MarvisAuth
import app.marvis.gateway.marvis.MemoryQimeiCache
import app.marvis.gateway.proxy.FirstLineMode
import app.marvis.gateway.proxy.ProxyLog
import app.marvis.gateway.proxy.ProxyOptions
import app.marvis.gateway.proxy.ProxyServer
import app.marvis.gateway.update.UpdateManifestParser
import app.marvis.gateway.update.UpdatePayload
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** 多账号 + 4100404 风控冷却 / 自动切号的网关行为。 */
class RiskFallbackTest {

    private lateinit var upstream: MockWebServer
    private lateinit var proxy: ProxyServer
    private val client = OkHttpClient.Builder().readTimeout(10, TimeUnit.SECONDS).build()

    private val accountA = MarvisAccount("openid-AAAA-1234567890", "guid-a-0123456789abcdef01234567", LoginType.QQ, "甲")
    private val accountB = MarvisAccount("openid-BBBB-1234567890", "guid-b-0123456789abcdef01234567", LoginType.QQ, "乙")
    private val blocked = mutableSetOf<String>()
    private var active: MarvisAccount = accountA
    private val requestsSeen = AtomicInteger()

    @Before
    fun setUp() {
        ProxyLog.clear()
        upstream = MockWebServer()
        upstream.start()
        blocked.clear()
        active = accountA
        requestsSeen.set(0)
        proxy = ProxyServer(
            hostname = "127.0.0.1",
            port = 0,
            apiKeyProvider = { "mv-test" },
            accountProvider = { active },
            accessTokenProvider = { "token-${active.openid}" },
            onAuthRejected = {},
            optionsProvider = { ProxyOptions(model = "deepseek-v4-1-flash-261017-antidowngrade", firstLineMode = FirstLineMode.BLOCKED) },
            onRequest = { requestsSeen.incrementAndGet() },
            onError = {},
            isRiskBlocked = { it in blocked },
            onRiskBlocked = { blocked.add(it) },
            switchToNextHealthy = { current ->
                val next = listOf(accountA, accountB).firstOrNull { it.openid != current && it.openid !in blocked }
                if (next != null) {
                    active = next
                    true
                } else {
                    false
                }
            },
            auth = MarvisAuth(
                baseUrl = upstream.url("/").toString().trimEnd('/'),
                qimeiProvider = { "ae4d11adae8bf584ed1aed8730001911ac06" },
                qimeiCache = MemoryQimeiCache(),
                ticketProvider = { _, _, busInfo -> "T".repeat(332) + busInfo.length },
            ),
        )
        proxy.start()
    }

    @After
    fun tearDown() {
        proxy.shutdown()
        upstream.shutdown()
    }

    private fun post(): Request = Request.Builder()
        .url("http://127.0.0.1:${proxy.listeningPort}/v1/chat/completions")
        .header("Authorization", "Bearer mv-test")
        .header("Content-Type", "application/json")
        .post("""{"model":"main-auto","messages":[{"role":"user","content":"hi"}]}""".toRequestBody("application/json".toMediaType()))
        .build()

    @Test
    fun `risk blocked account falls back to the next saved account`() {
        upstream.enqueue(MockResponse().setResponseCode(403).setBody("""{"code":4100404,"msg":"请求被风控拦截"}"""))
        upstream.enqueue(
            MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json")
                .setBody("""{"choices":[{"message":{"role":"assistant","content":"ok"}}]}"""),
        )
        client.newCall(post()).execute().use { response ->
            assertEquals(200, response.code)
        }
        val first = upstream.takeRequest()
        val second = upstream.takeRequest()
        assertEquals(accountA.openid, first.getHeader("Ual-Access-Openid"))
        assertEquals(accountB.openid, second.getHeader("Ual-Access-Openid"))
        assertTrue(blocked.contains(accountA.openid))
        assertEquals(accountB, active)
    }

    @Test
    fun `cooling down account is rejected without hitting upstream`() {
        blocked.add(accountA.openid)
        blocked.add(accountB.openid)
        client.newCall(post()).execute().use { response ->
            assertEquals(503, response.code)
            assertTrue(response.body!!.string().contains("risk_cooldown"))
        }
        assertEquals(0, upstream.requestCount)
        assertEquals(1, requestsSeen.get())
    }

    @Test
    fun `manifest parser accepts valid payload and rejects bad hash or http url`() {
        val good = """
            {"versionCode":14,"versionName":"0.0.2","apkUrl":"https://example.com/a.apk",
             "apkUrls":["https://cdn.example.com/a.apk.b64"],"sha256":"${"a".repeat(64)}",
             "sizeBytes":123,"notes":"修 bug"}
        """.trimIndent()
        val parsed = UpdateManifestParser.parse(good)
        assertNotNull(parsed)
        assertEquals(14, parsed!!.versionCode)
        assertEquals("0.0.2", parsed.versionName)
        assertEquals(listOf("https://example.com/a.apk", "https://cdn.example.com/a.apk.b64"), parsed.apkUrls)
        assertEquals("修 bug", parsed.notes)

        assertFalse(UpdateManifestParser.parse(good.replace("https://example.com/a.apk", "http://example.com/a.apk")) != null)
        assertFalse(UpdateManifestParser.parse(good.replace("a".repeat(64), "short")) != null)
        assertFalse(UpdateManifestParser.parse("not json") != null)
    }

    @Test
    fun `base64 mirror payload is decoded back to apk bytes`() {
        val raw = byteArrayOf('P'.code.toByte(), 'K'.code.toByte(), 3, 4, 9, 8, 7, 6)
        val encoded = java.util.Base64.getEncoder().encodeToString(raw).toByteArray()
        assertTrue(UpdatePayload.isBase64Url("https://cdn.example.com/a.apk.b64"))
        assertFalse(UpdatePayload.isBase64Url("https://example.com/a.apk"))
        assertTrue(raw.contentEquals(UpdatePayload.decodeIfNeeded(encoded)))
        assertTrue(raw.contentEquals(UpdatePayload.decodeIfNeeded(raw)))
    }
}