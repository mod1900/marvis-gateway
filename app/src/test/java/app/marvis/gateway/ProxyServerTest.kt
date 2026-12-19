package app.marvis.gateway

import app.marvis.gateway.proxy.FirstLineMode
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
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ProxyServerTest {

    private lateinit var server: ProxyServer
    private val client = OkHttpClient()
    private val json = Json { isLenient = true }

    @Before
    fun setUp() {
        server = ProxyServer(
            hostname = "127.0.0.1",
            port = 0,
            apiKeyProvider = { "mv-test-key" },
            accountProvider = { null },
            accessTokenProvider = { error("not signed in") },
            onAuthRejected = {},
            optionsProvider = {
                ProxyOptions(model = "deepseek-v4-1-flash-261017-antidowngrade", firstLineMode = FirstLineMode.BLOCKED)
            },
            onRequest = {},
            onError = {},
        )
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun url(path: String) = "http://127.0.0.1:${server.listeningPort}$path"

    @Test
    fun `health is public and reports signed out`() {
        client.newCall(Request.Builder().url(url("/health")).build()).execute().use { response ->
            assertEquals(200, response.code)
            val body = json.parseToJsonElement(response.body!!.string()).jsonObject
            assertEquals("ok", body["status"]!!.jsonPrimitive.content)
            assertEquals("false", body["signed_in"]!!.jsonPrimitive.content)
        }
    }

    @Test
    fun `models requires local api key`() {
        client.newCall(Request.Builder().url(url("/v1/models")).build()).execute().use { response ->
            assertEquals(401, response.code)
        }
        val request = Request.Builder()
            .url(url("/v1/models"))
            .header("Authorization", "Bearer mv-test-key")
            .build()
        client.newCall(request).execute().use { response ->
            assertEquals(200, response.code)
            val data = json.parseToJsonElement(response.body!!.string()).jsonObject["data"]!!.jsonArray
            assertEquals(3, data.size)
            assertEquals(
                "deepseek-v4-1-flash-261017-antidowngrade",
                data[0].jsonObject["id"]!!.jsonPrimitive.content,
            )
        }
    }

    @Test
    fun `x-api-key is accepted too`() {
        val request = Request.Builder()
            .url(url("/v1/models"))
            .header("x-api-key", "mv-test-key")
            .build()
        client.newCall(request).execute().use { response ->
            assertEquals(200, response.code)
        }
    }

    @Test
    fun `chat without account returns friendly 401 json`() {
        val request = Request.Builder()
            .url(url("/v1/chat/completions"))
            .header("Authorization", "Bearer mv-test-key")
            .post(
                """{"model":"main-auto","messages":[{"role":"user","content":"hi"}]}"""
                    .toRequestBody("application/json".toMediaType()),
            )
            .build()
        client.newCall(request).execute().use { response ->
            assertEquals(401, response.code)
            val error = json.parseToJsonElement(response.body!!.string()).jsonObject["error"]!!.jsonObject
            assertEquals("sign_in_required", error["type"]!!.jsonPrimitive.content)
            assertTrue(error["message"]!!.jsonPrimitive.content.contains("登录"))
        }
    }

    @Test
    fun `unknown path is 404 and options is 204`() {
        client.newCall(Request.Builder().url(url("/v1/unknown")).build()).execute().use { response ->
            assertEquals(401, response.code)
        }
        val authorized = Request.Builder()
            .url(url("/v1/unknown"))
            .header("Authorization", "Bearer mv-test-key")
            .build()
        client.newCall(authorized).execute().use { response ->
            assertEquals(404, response.code)
        }
        val options = Request.Builder().url(url("/v1/chat/completions")).method("OPTIONS", null).build()
        client.newCall(options).execute().use { response ->
            assertEquals(204, response.code)
            assertEquals("*", response.header("Access-Control-Allow-Origin"))
        }
    }

    @Test
    fun `anthropic style endpoint gets clear hint`() {
        val request = Request.Builder()
            .url(url("/v1/messages"))
            .header("Authorization", "Bearer mv-test-key")
            .post("{}".toRequestBody("application/json".toMediaType()))
            .build()
        client.newCall(request).execute().use { response ->
            assertEquals(400, response.code)
            val error = json.parseToJsonElement(response.body!!.string()).jsonObject["error"]!!.jsonObject
            assertEquals("unsupported_endpoint", error["type"]!!.jsonPrimitive.content)
            assertTrue(error["message"]!!.jsonPrimitive.content.contains("/v1/chat/completions"))
        }
    }

    @Test
    fun `invalid json body is rejected`() {
        val request = Request.Builder()
            .url(url("/v1/chat/completions"))
            .header("Authorization", "Bearer mv-test-key")
            .post("not-json".toRequestBody("application/json".toMediaType()))
            .build()
        client.newCall(request).execute().use { response ->
            assertEquals(400, response.code)
        }
    }
}