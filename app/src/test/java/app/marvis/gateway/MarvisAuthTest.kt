package app.marvis.gateway

import app.marvis.gateway.marvis.LoginType
import app.marvis.gateway.marvis.MarvisAccount
import app.marvis.gateway.marvis.MarvisAuth
import app.marvis.gateway.marvis.MarvisAuthException
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

class MarvisAuthTest {

    private lateinit var upstream: MockWebServer
    private lateinit var auth: MarvisAuth
    private val guid = "0123456789abcdef0123456789abcdef"

    @Before
    fun setUp() {
        upstream = MockWebServer()
        upstream.start()
        auth = MarvisAuth(baseUrl = upstream.url("/").toString().trimEnd('/'))
    }

    @After
    fun tearDown() {
        upstream.shutdown()
    }

    @Test
    fun `exchange reads login cookies from a 302`() {
        upstream.enqueue(
            MockResponse().setResponseCode(302)
                .addHeader("Set-Cookie", "openid=OPENID123; Path=/; HttpOnly")
                .addHeader("Set-Cookie", "accesstoken=ACCESS456; Path=/")
                .addHeader("Set-Cookie", "refreshtoken=REFRESH789; Path=/")
                .addHeader("Set-Cookie", "logintype=1; Path=/")
                .addHeader("Set-Cookie", "nickname=%E9%A9%AC%E7%BB%B4%E6%96%AF; Path=/")
                .addHeader("Set-Cookie", "access_token_expire_time=1796545945; Path=/")
                .addHeader("Location", "/landing"),
        )

        val tokens = auth.exchange("code-123", "12.5", LoginType.QQ, guid)
        assertEquals("OPENID123", tokens.openid)
        assertEquals("ACCESS456", tokens.accessToken)
        assertEquals("REFRESH789", tokens.refreshToken)
        assertEquals(LoginType.QQ, tokens.loginType)
        assertEquals("马维斯", tokens.nickname)
        assertEquals(guid, tokens.guid)
        assertEquals(1_796_545_945_000L, tokens.expiresAt)

        val recorded = upstream.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("GET", recorded.method)
        assertTrue(recorded.path!!.contains("login_type=QC"))
        assertTrue(recorded.path!!.contains("code=code-123"))
        assertTrue(recorded.path!!.contains("state=12.5"))
        assertEquals(guid, recorded.getHeader("Ual-Access-Guid"))
        assertTrue(recorded.getHeader("User-Agent")!!.contains("Marvis/"))
        // 登录兑换要带齐设备头，且 guid 必须是本次登录专属的那一枚（多账号各自独立，避免顶号）
        assertEquals(guid, recorded.getHeader("X-Device-GUID"))
        assertEquals("6", recorded.getHeader("Ual-Access-Login-Type"))
        assertEquals("1000", recorded.getHeader("Marvis-Protocol-Version"))
        assertNotNull(recorded.getHeader("Ual-Access-Requestid"))
        val ext = recorded.getHeader("Ual-Access-MarvisExt")!!
        assertTrue(ext.contains("\"guid\":\"$guid\""))
        assertTrue(ext.contains("\"clientVersion\""))
        assertTrue(ext.contains("\"uskey\""))
        assertTrue(!ext.contains(" "))
    }

    @Test
    fun `newGuid returns a fresh 32 hex client instance id each time`() {
        val first = auth.newGuid()
        val second = auth.newGuid()
        assertEquals(32, first.length)
        assertTrue(first.matches(Regex("[0-9a-f]{32}")))
        assertTrue(first != second)
    }

    @Test
    fun `exchange surfaces business error code`() {
        upstream.enqueue(
            MockResponse().setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"code":-107,"msg":"RC_NO_AUTH_ERR","user_info":null}"""),
        )
        try {
            auth.exchange("bad-code", null, LoginType.QQ, guid)
            fail("expected MarvisAuthException")
        } catch (error: MarvisAuthException) {
            assertEquals(-107, error.code)
            assertTrue(error.message!!.contains("-107"))
        }
    }

    @Test
    fun `refresh keeps old refresh token when server returns blank`() {
        upstream.enqueue(
            MockResponse().setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """{"code":0,"msg":"success","user_info":{"access_token":"NEW-ACCESS","refresh_token":"","expires_in":"7200"}}""",
                ),
        )
        val account = MarvisAccount("OPENID123", guid, LoginType.WECHAT)
        val before = System.currentTimeMillis()
        val result = auth.refresh(account, "OLD-ACCESS", "OLD-REFRESH")
        assertEquals("NEW-ACCESS", result.accessToken)
        assertEquals("OLD-REFRESH", result.refreshToken)
        assertTrue(result.expiresAt >= before + 7_200_000L)
        val recorded = upstream.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("/marvis_client_login/marvis_refresh_token", recorded.path)
        assertNotNull(recorded.getHeader("Ual-Access-Signature"))
        assertTrue(recorded.body.readUtf8().contains("\"loginType\":\"Marvis\""))
    }

    @Test
    fun `refresh marks -107 as fatal`() {
        upstream.enqueue(
            MockResponse().setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"code":-107,"msg":"RC_NO_AUTH_ERR"}"""),
        )
        try {
            auth.refresh(MarvisAccount("id", guid, LoginType.QQ), "a", "r")
            fail("expected MarvisAuthException")
        } catch (error: MarvisAuthException) {
            assertEquals(-107, error.code)
            assertTrue(error.fatal)
        }
    }

    @Test
    fun `wallet reads token counts`() {
        upstream.enqueue(
            MockResponse().setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """{"code":0,"msg":"success","data":{"total_tokens":10000000,"used_tokens":2500000,"avail_tokens":7500000,"frozen_tokens":0}}""",
                ),
        )
        val wallet = auth.wallet(MarvisAccount("id", guid, LoginType.QQ), "token")
        assertEquals(10_000_000L, wallet.total)
        assertEquals(2_500_000L, wallet.used)
        assertEquals(7_500_000L, wallet.available)
        assertEquals(0.25f, wallet.ratio, 0.001f)
    }

    @Test
    fun `wallet business error is not swallowed`() {
        upstream.enqueue(
            MockResponse().setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"code":-107,"msg":"RC_NO_AUTH_ERR","data":null}"""),
        )
        try {
            auth.wallet(MarvisAccount("id", guid, LoginType.QQ), "token")
            fail("expected MarvisAuthException")
        } catch (error: MarvisAuthException) {
            assertEquals(-107, error.code)
            assertTrue(error.fatal)
        }
    }

    @Test
    fun `profile returns nickname and avatar`() {
        upstream.enqueue(
            MockResponse().setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """{"ret":0,"nick_name":"%E5%B0%8F%E9%A9%AC","head_img_url":"https://example.com/a.png"}""",
                ),
        )
        val profile = auth.fetchProfile(
            MarvisAccount("id", guid, LoginType.QQ),
            "token",
            "refresh",
        )
        assertEquals("小马", profile!!.first)
        assertEquals("https://example.com/a.png", profile.second)
    }
}