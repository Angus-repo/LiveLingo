package app.livelingo.app

import app.livelingo.core.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import java.util.concurrent.TimeUnit
import kotlin.test.*

class VideoSignalingHttpTest {
    @Test fun postsOnlyToSelectedLiveEndpointAndNeverFollowsRedirectsOrExposesSdp() = runBlocking {
        val server = MockWebServer()
        server.start()
        val urls = mutableListOf<String>()
        val client = createAndroidFoundryHttpClient {
            addInterceptor { chain ->
                val request = chain.request()
                urls += request.url.toString()
                chain.proceed(request.newBuilder().url(server.url(request.url.encodedPath)).build())
            }
        }
        val openAi = FoundryConnection("https://api.openai.com", "gpt-live-1.2", ModelProvider.OPENAI)
        val foundry = FoundryConnection("https://demo.openai.azure.com/openai/v1/", "custom-live")
        val answer = testVideoOffer.replace("a=sendonly", "a=recvonly")
        fun reply(sdp: String) = MockResponse().setResponseCode(201).setBody(buildJsonObject {
            putJsonObject("session") { put("id", "live_123") }
            putJsonObject("transport") { put("type", "webrtc"); put("sdp", sdp) }
        }.toString())
        suspend fun exchange(connection: FoundryConnection) =
            exchangeVideoOffer(client, connection, "test-secret", "private-instructions", testVideoOffer)
        try {
            server.enqueue(reply(answer))
            assertEquals(answer, exchange(openAi))
            val first = assertNotNull(server.takeRequest(2, TimeUnit.SECONDS))
            assertEquals("POST", first.method)
            assertEquals("Bearer test-secret", first.getHeader("Authorization"))
            assertNull(first.getHeader("api-key"))
            assertEquals("https://api.openai.com/v1/live/sessions", urls.single())

            server.enqueue(MockResponse().setResponseCode(401))
            server.enqueue(reply(answer))
            assertEquals(answer, exchange(foundry))
            val azure = assertNotNull(server.takeRequest(2, TimeUnit.SECONDS))
            val fallback = assertNotNull(server.takeRequest(2, TimeUnit.SECONDS))
            assertEquals("Bearer test-secret", azure.getHeader("Authorization"))
            assertNull(azure.getHeader("api-key"))
            assertEquals("test-secret", fallback.getHeader("api-key"))
            assertNull(fallback.getHeader("Authorization"))
            assertEquals(azure.body.readUtf8(), fallback.body.readUtf8())
            assertEquals(List(2) { "https://demo.openai.azure.com/openai/v1/live/sessions" }, urls.drop(1))

            for ((response, code) in listOf(
                MockResponse().setResponseCode(307).setHeader("Location", "https://example.org/")
                    .setBody("test-secret private-instructions") to "HTTP_307",
                MockResponse().setResponseCode(401) to "HTTP_401",
                MockResponse().setBody("not-json test-secret") to "INVALID_RESPONSE",
                reply(answer.replace("video 9", "video 0")) to "INVALID_ANSWER",
                reply(answer.replace("a=recvonly", "a=sendonly")) to "INVALID_ANSWER",
            )) {
                server.enqueue(response)
                val failure = assertFailsWith<TranslationFailure> { exchange(openAi) }
                val diagnostic = assertNotNull(failure.diagnostic)
                assertEquals(code, diagnostic.code)
                assertTrue(diagnostic.stage.startsWith("WebRTC"))
                val publicText = "$failure $diagnostic"
                assertFalse(listOf("test-secret", "private-instructions", "m=video", "127.0.0.1").any { it in publicText })
            }
            assertEquals(8, server.requestCount)
        } finally {
            client.close()
            server.shutdown()
        }
    }
}
