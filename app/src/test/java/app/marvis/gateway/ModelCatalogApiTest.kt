package app.marvis.gateway

import app.marvis.gateway.data.AppSettings
import app.marvis.gateway.data.ChatMessage
import app.marvis.gateway.data.Role
import app.marvis.gateway.network.MarvisChatApi
import app.marvis.gateway.network.ModelCatalogApi
import app.marvis.gateway.network.RemoteModel
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class ModelCatalogApiTest {
    private val models = listOf(
        RemoteModel("marvis/deepseek-v4-1-flash-261017-antidowngrade"),
        RemoteModel("marvis/hy4", "Hy4"),
    )

    @Test
    fun `model url handles v1 root and completion endpoint`() {
        assertEquals("https://example.com/v1/models", ModelCatalogApi.modelsUrl("https://example.com"))
        assertEquals("https://example.com/v1/models", ModelCatalogApi.modelsUrl("https://example.com/v1/"))
        assertEquals(
            "https://example.com/v1/models",
            ModelCatalogApi.modelsUrl("https://example.com/v1/chat/completions"),
        )
    }

    @Test
    fun `magpie ids resolve from bare slot real model and old default`() {
        assertEquals("marvis/hy4", ModelCatalogApi.resolveModel("hy4", models))
        assertEquals("marvis/hy4", ModelCatalogApi.resolveModel("Hy4", models))
        assertEquals("marvis/hy4", ModelCatalogApi.resolveModel("marvis/hy4", models))
        assertEquals(
            "marvis/deepseek-v4-1-flash-261017-antidowngrade",
            ModelCatalogApi.resolveModel("main-auto", models),
        )
        assertEquals(
            "marvis/deepseek-v4-1-flash-261017-antidowngrade",
            ModelCatalogApi.resolveModel("deepseek-v4-1-flash-261017", models),
        )
    }

    @Test
    fun `fetch parses model list and sends bearer key`() {
        val server = MockWebServer()
        server.enqueue(
            MockResponse().setHeader("Content-Type", "application/json").setBody(
                """{"object":"list","data":[{"id":"marvis/hy4","display_name":"Hy4"},{"id":"marvis/deepseek-v4-1-flash-261017-antidowngrade"}]}""",
            ),
        )
        server.start()
        try {
            val base = server.url("/v1").toString()
            val result = ModelCatalogApi().fetch(base, "secret")
            assertEquals(2, result.size)
            assertEquals("Hy4", result.first().displayName)
            val request = server.takeRequest()
            assertEquals("/v1/models", request.path)
            assertEquals("Bearer secret", request.getHeader("Authorization"))
        } finally {
            server.shutdown()
        }
    }

    /** 可选联网验收：凭据只从环境变量读取，不进入源码、日志或 APK。 */
    @Test
    fun `live magpie catalog and non stream chat when credentials are supplied`() {
        val base = System.getenv("MARVIS_TEST_BASE_URL").orEmpty()
        val key = System.getenv("MARVIS_TEST_API_KEY").orEmpty()
        assumeTrue(base.isNotBlank() && key.isNotBlank())
        val discovered = ModelCatalogApi().fetch(base, key)
        val model = ModelCatalogApi.resolveModel("hy4", discovered)
        val deltas = runBlocking {
            MarvisChatApi().chat(
                AppSettings(baseUrl = base, apiKey = key, model = model, streaming = false),
                listOf(ChatMessage(id = "live", role = Role.USER, content = "Reply with OK only.")),
            ).toList()
        }
        assertTrue(deltas.any { it.content.isNotBlank() })
    }
}