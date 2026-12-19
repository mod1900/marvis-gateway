package app.marvis.gateway

import app.marvis.gateway.marvis.LoginType
import app.marvis.gateway.marvis.MarvisAccount
import app.marvis.gateway.marvis.MarvisAuth
import app.marvis.gateway.marvis.MemoryQimeiCache
import app.marvis.gateway.proxy.FirstLineMode
import app.marvis.gateway.proxy.ProxyLog
import app.marvis.gateway.proxy.ProxyOptions
import app.marvis.gateway.proxy.ProxyServer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class ProxyUpstreamTest {

    private lateinit var upstream: MockWebServer
    private lateinit var proxy: ProxyServer
    private val client = OkHttpClient.Builder()
        .readTimeout(10, TimeUnit.SECONDS)
        .build()
    private val json = Json { isLenient = true }
    private val account = MarvisAccount(
        openid = "openid-1234567890",
        guid = "0123456789abcdef0123456789abcdef",
        loginType = LoginType.QQ,
    )
    private var accessCounter = 0
    private val refreshed = AtomicInteger()

    @Before
    fun setUp() {
        ProxyLog.clear()
        upstream = MockWebServer()
        upstream.start()
        accessCounter = 0
        refreshed.set(0)
        proxy = ProxyServer(
            hostname = "127.0.0.1",
            port = 0,
            apiKeyProvider = { "mv-test" },
            accountProvider = { account },
            accessTokenProvider = {
                accessCounter += 1
                "token-$accessCounter"
            },
            onAuthRejected = { refreshed.incrementAndGet() },
            optionsProvider = { ProxyOptions(model = "deepseek-v4-1-flash-261017-antidowngrade", firstLineMode = FirstLineMode.BLOCKED) },
            onRequest = {},
            onError = {},
            auth = MarvisAuth(
                baseUrl = upstream.url("/").toString().trimEnd('/'),
                qimeiProvider = { "ae4d11adae8bf584ed1aed8730001911ac06" },
                qimeiCache = MemoryQimeiCache(),
                // 单测里没有真机 SDK，用一个固定长度的假票据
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

    private fun chatUrl() = "http://127.0.0.1:${proxy.listeningPort}/v1/chat/completions"

    private fun post(body: String): Request = Request.Builder()
        .url(chatUrl())
        .header("Authorization", "Bearer mv-test")
        .header("Content-Type", "application/json")
        .post(body.toRequestBody("application/json".toMediaType()))
        .build()

    private fun takeRequest(): RecordedRequest = upstream.takeRequest(5, TimeUnit.SECONDS)!!

    @Test
    fun `non stream passes through model mapping and tool schema`() {
        upstream.enqueue(
            MockResponse().setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """{"id":"x","object":"chat.completion","model":"deepseek-v4-1-flash-261017","choices":[{"index":0,"message":{"role":"assistant","content":"pong"},"finish_reason":"stop"}]}""",
                ),
        )

        val request = post(
            """
            {
              "model": "deepseek-v4-1-flash-261017",
              "messages": [{"role":"user","content":"ping"}],
              "tools": [{"type":"function","function":{"name":"f","parameters":{"properties":{"x":{"type":"string"}}}}}]
            }
            """.trimIndent(),
        )
        client.newCall(request).execute().use { response ->
            assertEquals(200, response.code)
            val body = json.parseToJsonElement(response.body!!.string()).jsonObject
            assertEquals(
                "pong",
                body["choices"]!!.jsonArray[0].jsonObject["message"]!!
                    .jsonObject["content"]!!.jsonPrimitive.content,
            )
        }

        val recorded = takeRequest()
        assertEquals("/v1/chat/completions", recorded.path)
        assertEquals("AsyncOpenAI/Python 2.32.0", recorded.getHeader("User-Agent"))
        assertEquals("token-1", recorded.getHeader("Ual-Access-Access-Token"))
        // 对话链路固定发 6（PC 客户端），和 QQ/WX 授权阶段的 1/2 不是一个维度
        assertEquals("6", recorded.getHeader("Ual-Access-Login-Type"))
        val sent = json.parseToJsonElement(recorded.body.readUtf8()).jsonObject
        assertEquals("deepseek-v4-pro-external", sent["model"]!!.jsonPrimitive.content)
        val params = sent["tools"]!!.jsonArray[0].jsonObject["function"]!!
            .jsonObject["parameters"]!!.jsonObject
        assertEquals("object", params["type"]!!.jsonPrimitive.content)
    }

    @Test
    fun `llm headers carry a freshly signed device fingerprint`() {
        upstream.enqueue(
            MockResponse().setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"choices":[{"message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}]}"""),
        )
        client.newCall(
            post("""{"model":"main-auto","messages":[{"role":"user","content":"hi"}]}"""),
        ).execute().use { response ->
            assertEquals(200, response.code)
        }

        val recorded = takeRequest()
        val ext = recorded.getHeader("Ual-Access-MarvisExt")!!
        assertTrue(ext.startsWith("""{"qimei36":"ae4d11adae8bf584ed1aed8730001911ac06","""))
        val uskey = Regex("\"uskey\":\"([^\"]+)\"").find(ext)!!.groupValues[1]
        assertTrue(uskey.startsWith("T".repeat(332)))
        assertEquals("main", recorded.getHeader("Marvis-AgentTag"))
        assertEquals("agent_chat", recorded.getHeader("Marvis-Scene"))
        assertEquals("6", recorded.getHeader("Ual-Access-Login-Type"))
        assertTrue(recorded.getHeader("Ual-Access-Requestid")!!.isNotEmpty())
        assertTrue(recorded.getHeader("Marvis-Conversation-ID")!!.matches(Regex("^conv_[0-9a-f]{32}$")))
        assertTrue(recorded.getHeader("Marvis-Response-ID")!!.matches(Regex("^resp_[0-9a-f]{32}$")))
        assertTrue(ext.contains("\"clientVersion\":\"1.60.3400.795\""))
        assertTrue(ext.contains("\"osVersion\":\"Windows-10-10.0.19045\""))
        // bus_info 的 model 必须与请求体一字不差
        assertTrue(ext.contains("\"nonce\":"))
        val sent = json.parseToJsonElement(recorded.body.readUtf8()).jsonObject
        assertEquals("deepseek-v4-pro-external", sent["model"]!!.jsonPrimitive.content)
    }

    @Test
    fun `stream forwards bytes as event stream`() {
        val sse = "data: {\"choices\":[{\"delta\":{\"content\":\"你\"}}]}\n\n" +
            "data: {\"choices\":[{\"delta\":{\"content\":\"好\"}}]}\n\n" +
            "data: [DONE]\n\n"
        upstream.enqueue(
            MockResponse().setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody(sse),
        )
        val request = post("""{"model":"main-auto","stream":true,"messages":[{"role":"user","content":"hi"}]}""")
        client.newCall(request).execute().use { response ->
            assertEquals(200, response.code)
            assertTrue(response.header("Content-Type")!!.startsWith("text/event-stream"))
            val text = response.body!!.string()
            assertTrue(text.contains("\"你\""))
            assertTrue(text.contains("\"好\""))
            assertTrue(text.contains("[DONE]"))
        }
        takeRequest()
    }

    @Test
    fun `content filter retries once with safe first line`() {
        upstream.enqueue(
            MockResponse().setResponseCode(403)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"code":403,"msg":"非法请求"}"""),
        )
        upstream.enqueue(
            MockResponse().setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"choices":[{"message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}]}"""),
        )
        val body = """
            {"model":"main-auto","messages":[
              {"role":"system","content":"You are MiniMax Agent.\nBe nice."},
              {"role":"user","content":"hi"}
            ]}
        """.trimIndent()
        client.newCall(post(body)).execute().use { response ->
            assertEquals(200, response.code)
        }
        val first = json.parseToJsonElement(takeRequest().body.readUtf8()).jsonObject
        val second = json.parseToJsonElement(takeRequest().body.readUtf8()).jsonObject
        val firstLine = first["messages"]!!.toString()
        assertTrue(firstLine.contains("You are MiniMax Agent."))
        val secondSystem = second["messages"].toString()
        assertTrue(secondSystem.contains(app.marvis.gateway.marvis.MarvisConfig.FALLBACK_FIRST_LINE))
        assertTrue(secondSystem.contains("Be nice."))
    }

    @Test
    fun `expired login refreshes token and retries`() {
        upstream.enqueue(
            MockResponse().setResponseCode(401)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"code":4100403,"msg":"登录态过期/未登录"}"""),
        )
        upstream.enqueue(
            MockResponse().setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"choices":[{"message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}]}"""),
        )
        client.newCall(
            post("""{"model":"main-auto","messages":[{"role":"user","content":"hi"}]}"""),
        ).execute().use { response ->
            assertEquals(200, response.code)
        }
        val first = takeRequest()
        val second = takeRequest()
        assertEquals("token-1", first.getHeader("Ual-Access-Access-Token"))
        assertEquals("token-2", second.getHeader("Ual-Access-Access-Token"))
        assertEquals(1, refreshed.get())
    }

    @Test
    fun `transient upstream parameter error retries same body once`() {
        upstream.enqueue(
            MockResponse().setResponseCode(500)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"code":3000101,"msg":"参数错误"}"""),
        )
        upstream.enqueue(
            MockResponse().setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"choices":[{"message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}]}"""),
        )
        client.newCall(
            post("""{"model":"marvis/hy4","messages":[{"role":"user","content":"hi"}]}"""),
        ).execute().use { response ->
            assertEquals(200, response.code)
        }
        val first = json.parseToJsonElement(takeRequest().body.readUtf8()).jsonObject
        val second = json.parseToJsonElement(takeRequest().body.readUtf8()).jsonObject
        assertEquals("hy4", first["model"]!!.jsonPrimitive.content)
        assertEquals(first, second)
    }

    @Test
    fun `risk block is reported without hammering upstream again`() {
        upstream.enqueue(
            MockResponse().setResponseCode(403)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"code":4100404,"msg":"风控拦截"}"""),
        )
        client.newCall(
            post("""{"model":"marvis/hy4","messages":[{"role":"user","content":"hi"}]}"""),
        ).execute().use { response ->
            assertEquals(503, response.code)
            val error = json.parseToJsonElement(response.body!!.string()).jsonObject["error"]!!.jsonObject
            assertEquals("risk_blocked", error["type"]!!.jsonPrimitive.content)
            val message = error["message"]!!.jsonPrimitive.content
            assertTrue(message.contains("4100404"))
            assertTrue(message.contains("官方 Marvis 客户端"))
            assertTrue(message.contains("重试不会解除"))
        }
        takeRequest()
        // 4100404 重发不会解除拦截，只会多打一次风控：确认没有第二次请求。
        assertEquals(1, upstream.requestCount)
    }

    @Test
    fun `every request leaves a log entry with status and model`() {
        upstream.enqueue(
            MockResponse().setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"choices":[{"message":{"role":"assistant","content":"ok"}}]}"""),
        )
        client.newCall(
            post("""{"model":"main-auto","messages":[{"role":"user","content":"hi"}]}"""),
        ).execute().close()

        val entry = ProxyLog.entries.value.first()
        assertEquals(200, entry.status)
        assertTrue(entry.line(), entry.message.contains("deepseek-v4-pro-external"))
        assertTrue(entry.elapsedMs >= 0)
    }

    @Test
    fun `chinese request body survives a content type without charset`() {
        upstream.enqueue(
            MockResponse().setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"choices":[{"message":{"role":"assistant","content":"好的"}}]}"""),
        )
        // OkHttp / Node fetch / DSH 默认就是只发 application/json，不带 charset。
        val prompt = "请帮我写一段中文测试：你好，世界！"
        client.newCall(
            post("""{"model":"main-auto","messages":[{"role":"user","content":"$prompt"}]}"""),
        ).execute().use { response ->
            assertEquals(200, response.code)
        }
        val recorded = takeRequest()
        // 之前 NanoHTTPD 会按 US-ASCII 解码请求体，中文全变成 ?，上游模型看到的就是乱码
        assertTrue(recorded.body.readUtf8().contains(prompt))
    }

    @Test
    fun `chunked request body is decoded as utf-8`() {
        upstream.enqueue(
            MockResponse().setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"choices":[{"message":{"role":"assistant","content":"ok"}}]}"""),
        )
        val prompt = "分块传输也要能正常显示中文"
        val payload = """{"model":"main-auto","messages":[{"role":"user","content":"$prompt"}]}""".toByteArray(Charsets.UTF_8)
        val half = payload.size / 2
        val request = java.io.ByteArrayOutputStream().apply {
            write(
                ("POST /v1/chat/completions HTTP/1.1\r\n" +
                    "Host: 127.0.0.1:${proxy.listeningPort}\r\n" +
                    "Authorization: Bearer mv-test\r\n" +
                    "Content-Type: application/json\r\n" +
                    "Transfer-Encoding: chunked\r\n" +
                    "Connection: close\r\n\r\n").toByteArray(Charsets.US_ASCII),
            )
            write("${Integer.toHexString(half)}\r\n".toByteArray(Charsets.US_ASCII))
            write(payload, 0, half)
            write("\r\n".toByteArray(Charsets.US_ASCII))
            write("${Integer.toHexString(payload.size - half)}\r\n".toByteArray(Charsets.US_ASCII))
            write(payload, half, payload.size - half)
            write("\r\n0\r\n\r\n".toByteArray(Charsets.US_ASCII))
        }.toByteArray()

        val text = java.net.Socket("127.0.0.1", proxy.listeningPort).use { socket ->
            socket.soTimeout = 5000
            socket.getOutputStream().write(request)
            socket.getOutputStream().flush()
            val input = socket.getInputStream()
            val buffer = java.io.ByteArrayOutputStream()
            val chunk = ByteArray(4096)
            try {
                while (true) {
                    val read = input.read(chunk)
                    if (read < 0) break
                    buffer.write(chunk, 0, read)
                    if (buffer.toString("UTF-8").contains("\"ok\"")) break
                }
            } catch (_: java.net.SocketTimeoutException) {
            }
            buffer.toString("UTF-8")
        }
        assertTrue(text, text.startsWith("HTTP/1.1 200"))
        val recorded = takeRequest()
        assertTrue(recorded.body.readUtf8().contains(prompt))
    }
}