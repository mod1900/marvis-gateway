package app.marvis.gateway

import app.marvis.gateway.marvis.LoginType
import app.marvis.gateway.marvis.MarvisAuth
import app.marvis.gateway.marvis.MarvisCatalog
import app.marvis.gateway.marvis.MarvisConfig
import app.marvis.gateway.proxy.IdentityRewriter
import app.marvis.gateway.proxy.RequestNormalizer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest

class MarvisLogicTest {

    private val json = Json { isLenient = true }

    @Test
    fun `signature is md5 of query plus timestamp plus access key plus nonce`() {
        val query = """{"userInfo":{"openId":"abc"}}"""
        val timestamp = "1712345678901"
        val nonce = "4321"
        val expected = MessageDigest.getInstance("MD5")
            .digest((query + timestamp + MarvisConfig.ACCESS_KEY + nonce).toByteArray())
            .joinToString("") { "%02x".format(it) }
        assertEquals(expected, MarvisAuth.signature(query, timestamp, nonce))
        assertEquals(32, MarvisAuth.signature(query, timestamp, nonce).length)
    }

    @Test
    fun `set-cookie parsing keeps first value and ignores attributes`() {
        val cookies = MarvisAuth.parseSetCookies(
            listOf(
                "openid=ABC123; Path=/; Domain=.qq.com; HttpOnly",
                "accesstoken=token%2Bvalue; Path=/",
                "nickname=%E9%A9%AC%E7%BB%B4%E6%96%AF; Path=/",
                "accesstoken=ignored; Path=/",
            ),
        )
        assertEquals("ABC123", cookies["openid"])
        assertEquals("token%2Bvalue", cookies["accesstoken"])
        assertEquals("马维斯", MarvisAuth.percentDecode(cookies["nickname"]!!))
    }

    @Test
    fun `set-cookie parsing splits combined header`() {
        val cookies = MarvisAuth.parseSetCookies(
            listOf("openid=a; Path=/, refreshtoken=b%20c; Path=/, logintype=1; Path=/"),
        )
        assertEquals("a", cookies["openid"])
        assertEquals("b%20c", cookies["refreshtoken"])
        assertEquals("1", cookies["logintype"])
    }

    @Test
    fun `extract code from callback url encoded code and raw code`() {
        val url = "https://yybadaccess.3g.qq.com/marvis_client_login/marvis_oauth" +
            "?login_type=QC&code=1A2B3C4D5E&state=12.5"
        assertEquals("1A2B3C4D5E", MarvisAuth.extractCode(url))
        assertEquals("CODE-123456", MarvisAuth.extractCode("code=CODE-123456&state=1"))
        assertEquals("abcdefgh12345678", MarvisAuth.extractCode("abcdefgh12345678"))
        assertNull(MarvisAuth.extractCode("short"))
        assertNull(MarvisAuth.extractCode(""))
        assertEquals("12.5", MarvisAuth.stateOf(url))
    }

    @Test
    fun `expiry honours absolute seconds milliseconds and fallback ttl`() {
        val now = 1_700_000_000_000L
        val seconds = MarvisAuth.expiresAtOf(mapOf("access_token_expire_time" to "1700003600"), LoginType.QQ, now)
        assertEquals(1_700_003_600_000L, seconds)
        val millis = MarvisAuth.expiresAtOf(mapOf("access_token_expire_time" to "1700003600000"), LoginType.QQ, now)
        assertEquals(1_700_003_600_000L, millis)
        val relative = MarvisAuth.expiresAtOf(mapOf("expires_in" to "7200"), LoginType.WECHAT, now)
        assertEquals(now + 7_200_000L, relative)
        val fallback = MarvisAuth.expiresAtOf(emptyMap(), LoginType.WECHAT, now)
        assertEquals(now + 2 * 60 * 60 * 1000L, fallback)
    }

    @Test
    fun `percent decode keeps plus sign`() {
        assertEquals("a+b", MarvisAuth.percentDecode("a%2Bb"))
        assertEquals("a+b", MarvisAuth.percentDecode("a+b"))
        assertEquals("中文 空格", MarvisAuth.percentDecode("%E4%B8%AD%E6%96%87%20%E7%A9%BA%E6%A0%BC"))
    }

    @Test
    fun `guid is 32 lowercase hex chars`() {
        val guid = MarvisAuth().newGuid()
        assertTrue(Regex("^[0-9a-f]{32}$").matches(guid))
        assertFalse(guid == MarvisAuth().newGuid())
    }

    @Test
    fun `catalog maps display name and real model back to slot`() {
        assertEquals("deepseek-v4-pro-external", MarvisCatalog.canonical("deepseek-v4-1-flash-261017"))
        assertEquals("deepseek-v4-pro-external", MarvisCatalog.canonical("main-auto"))
        assertEquals("hy4", MarvisCatalog.canonical("marvis/hy4"))
        assertEquals("something-unknown", MarvisCatalog.canonical("something-unknown"))
        assertNotNull(MarvisCatalog.find("gpt-5.4"))
        assertEquals("deepseek-v4-1-flash-261017-antidowngrade", MarvisCatalog.defaultModel.id)
        assertEquals("deepseek-v4-pro-external", MarvisCatalog.defaultModel.slot)
    }

    @Test
    fun `normalizer rewrites model and fills nested schema object types`() {
        val request = json.parseToJsonElement(
            """
            {
              "model": "deepseek-v4-1-flash-261017",
              "messages": [{"role":"user","content":"hi"}],
              "tools": [{"type":"function","function":{"name":"f","parameters":{
                 "properties":{"a":{"type":"string"},"b":{"properties":{"c":{"type":"number"}}}}
              }}}]
            }
            """.trimIndent(),
        ).jsonObject
        val prepared = RequestNormalizer.prepare(request, MarvisCatalog.DEFAULT_SLOT, null)
        val body = prepared.body
        assertEquals("deepseek-v4-pro-external", body["model"]!!.jsonPrimitive.content)

        val params = body["tools"]!!.jsonArray[0].jsonObject["function"]!!
            .jsonObject["parameters"]!!.jsonObject
        assertEquals("object", params["type"]!!.jsonPrimitive.content)
        val nested = params["properties"]!!.jsonObject["b"]!!.jsonObject
        assertEquals("object", nested["type"]!!.jsonPrimitive.content)
    }

    @Test
    fun `normalizer replaces only first line of system prompt`() {
        val request = json.parseToJsonElement(
            """
            {
              "model": "main-auto",
              "messages": [
                {"role":"system","content":"You are MiniMax Agent.\nKeep answers short."},
                {"role":"user","content":"hi"}
              ]
            }
            """.trimIndent(),
        ).jsonObject
        val prepared = RequestNormalizer.prepare(request, "main-auto", MarvisConfig.FALLBACK_FIRST_LINE)
        assertTrue(prepared.firstLineApplied)
        val content = prepared.body["messages"]!!.jsonArray[0].jsonObject["content"]!!
            .jsonPrimitive.content
        assertEquals(MarvisConfig.FALLBACK_FIRST_LINE + "\nKeep answers short.", content)

        val retried = RequestNormalizer.rewriteFirstLine(request, "Safe line")
        val retriedContent = retried!!["messages"]!!.jsonArray[0].jsonObject["content"]!!
            .jsonPrimitive.content
        assertEquals("Safe line\nKeep answers short.", retriedContent)
    }

    @Test
    fun `normalizer leaves request without system prompt untouched`() {
        val request = json.parseToJsonElement(
            """{"model":"main-auto","messages":[{"role":"user","content":"hi"}]}""",
        ).jsonObject
        val prepared = RequestNormalizer.prepare(request, "main-auto", "Safe line")
        assertFalse(prepared.firstLineApplied)
        assertEquals(MarvisCatalog.DEFAULT_SLOT, prepared.body["model"]!!.jsonPrimitive.content)
        assertEquals(request["messages"], prepared.body["messages"])
        assertNull(RequestNormalizer.rewriteFirstLine(request, "Safe line"))
    }

    @Test
    fun `normalizer removes empty tools and accepts magpie model prefix`() {
        val request = json.parseToJsonElement(
            """{"model":"marvis/hy4","messages":[{"role":"user","content":"hi"}],"tools":[]}""",
        ).jsonObject
        val prepared = RequestNormalizer.prepare(request, MarvisCatalog.DEFAULT_SLOT, null)
        assertNull(prepared.body["tools"])
        assertEquals("hy4", prepared.body["model"]!!.jsonPrimitive.content)
    }

    @Test
    fun `first line extraction picks first system message`() {
        val request = json.parseToJsonElement(
            """
            {"messages":[
              {"role":"system","content":"First line\nsecond"},
              {"role":"system","content":"Other"}
            ]}
            """.trimIndent(),
        ).jsonObject
        assertEquals("First line", RequestNormalizer.firstLine(request))
        assertEquals("", RequestNormalizer.firstLine(JsonObject(emptyMap())))
        val primitive = JsonObject(mapOf("messages" to JsonPrimitive("x")))
        assertEquals("", RequestNormalizer.firstLine(primitive))
    }

    @Test
    fun `identity rewrite keeps apposition and trailing constraints`() {
        val request = json.parseToJsonElement(
            """
            {"model":"main-auto","messages":[
              {"role":"system","content":"You are Claude Code, Anthropic's official CLI for Claude. Never run git push."},
              {"role":"user","content":"You are Claude Code, do something"}
            ]}
            """.trimIndent(),
        ).jsonObject
        val prepared = RequestNormalizer.prepare(request, MarvisCatalog.DEFAULT_SLOT, null)
        val messages = prepared.body["messages"]!!.jsonArray
        val system = messages[0].jsonObject["content"]!!.jsonPrimitive.content
        assertTrue(system.startsWith(IdentityRewriter.NEUTRAL_IDENTITY))
        assertTrue(system.contains("Anthropic's official CLI for Claude."))
        assertTrue(system.contains("Never run git push."))
        // user 角色一个字都不动
        assertEquals(
            "You are Claude Code, do something",
            messages[1].jsonObject["content"]!!.jsonPrimitive.content,
        )
    }

    @Test
    fun `identity rewrite covers block content and leaves unknown sentences alone`() {
        val request = json.parseToJsonElement(
            """
            {"messages":[
              {"role":"developer","content":[{"type":"text","text":"You are an AI coding assistant."}]},
              {"role":"system","content":"You are an AI agent for coding work."}
            ]}
            """.trimIndent(),
        ).jsonObject
        val prepared = RequestNormalizer.prepare(request, MarvisCatalog.DEFAULT_SLOT, null)
        val messages = prepared.body["messages"]!!.jsonArray
        val block = messages[0].jsonObject["content"]!!.jsonArray[0].jsonObject["text"]!!
            .jsonPrimitive.content
        // 只换身份本体，原句的句末标点留在原位
        assertEquals(IdentityRewriter.NEUTRAL_IDENTITY + ".", block)
        // 放行句不在名单里，幂等不动
        assertEquals(
            "You are an AI agent for coding work.",
            messages[1].jsonObject["content"]!!.jsonPrimitive.content,
        )
    }
}