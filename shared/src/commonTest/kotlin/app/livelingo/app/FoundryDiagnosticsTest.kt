package app.livelingo.app

import io.ktor.client.plugins.websocket.WebSocketException
import kotlinx.serialization.json.*
import kotlin.test.*

private class TestHttpFailure(
    override val statusCode: Int,
    override val providerCode: String? = null,
    override val requestId: String? = null,
) : Exception("secret-response-body private-key"), FoundryHttpFailure
private class UnknownHostException : Exception("private-key in private-url")
private class SSLHandshakeException : Exception("private-certificate-content")
private class SocketTimeoutException : Exception("private-key")
private class ProtocolException(message: String) : Exception(message)

class FoundryDiagnosticsTest {
    private fun errorBody(message: String): String = buildJsonObject {
        put("type", "error")
        putJsonObject("error") { put("type", "invalid_request_error"); put("message", message) }
    }.toString()

    @Test fun startupErrorSummaryKeepsActionableSchemaAndAccessReasons() {
        val schema = "Unknown parameter: 'session.voice'. Use 'session.audio.output.voice'."
        assertEquals(schema, startupErrorSummary(errorBody(schema), "private-key"))
        for (model in listOf("gpt-live-1.1", "gpt-live-1.2")) {
            val access = "Your project does not have access to model `$model`."
            assertEquals(access, startupErrorSummary(errorBody(access), "private-key"))
        }
        assertNull(startupErrorSummary("not JSON", "private-key"))
        assertNull(startupErrorSummary("{}", "private-key"))
        assertNull(startupErrorSummary(errorBody("x".repeat(16_385)), "private-key"))
    }

    @Test fun startupErrorSummaryOmitsEchoedSecretsAndKnownContext() {
        for (message in listOf("Invalid key PRIVATE-KEY private transcript", "Invalid instructions: confidential line")) {
            val summary = assertNotNull(startupErrorSummary(errorBody(message), "private-key", listOf("first line\nconfidential line")))
            assertTrue(summary.contains("已省略"))
            assertFalse(summary.contains("private", ignoreCase = true))
            assertFalse(summary.contains("confidential"))
        }
        val escaped = JsonPrimitive("line one\nline two").toString().drop(1).dropLast(1)
        assertTrue(startupErrorSummary(errorBody("Invalid: $escaped"), "key", listOf("line one\nline two")).orEmpty().contains("已省略"))
    }

    @Test fun startupErrorSummaryMasksQuotedDataIdentifiersAndControls() {
        val raw = "Unsupported 'private value' for 'session.instructions'; sk-othersecret org-123 proj-456 https://private.test/a someone@example.test Bearer abcdef\n\u202e" + "a".repeat(80)
        val summary = assertNotNull(startupErrorSummary(errorBody(raw), "different-key"))
        assertTrue(summary.contains("session.instructions"))
        for (sensitive in listOf("private value", "othersecret", "org-123", "proj-456", "private.test", "someone@", "abcdef", "a".repeat(80)))
            assertFalse(summary.contains(sensitive))
        assertFalse(summary.contains('\n'))
        assertFalse(summary.contains('\u202e'))
        assertEquals(600, startupErrorSummary(errorBody("normal reason. ".repeat(100)), "key")?.length)
    }

    @Test fun keepsErrorTypeAndSchemaParameterWhenProviderCodeIsNullOrUnknown() {
        for (code in listOf("null", "\"private-key\"")) {
            val fields = safeJsonErrorFields("""{"type":"error","error":{"type":"invalid_request_error","code":$code,"param":"session.audio.format","message":"private-key private transcript"}}""", "private-key")
            assertNull(fields.providerCode)
            assertEquals("invalid_request_error", fields.providerType)
            assertEquals("session.audio.format", fields.providerParam)
            assertFalse(fields.toString().contains("private"))
        }
        val unknown = safeJsonErrorFields("""{"type":"error","error":{"type":"private-key","param":"session.private-key","message":"private-key"}}""", "private-key")
        assertEquals(SafeFoundryErrorFields(), unknown)
        assertNull(safeJsonErrorFields("""{"error":{"type":"server_error","param":"model"}}""", "model").providerParam)
        assertEquals("unknown_parameter", safeJsonErrorFields("""{"error":{"code":"unknown_parameter"}}""").providerCode)
    }

    @Test fun httpContentFilterIsNotMisclassifiedAsAuthenticationOrEndpointFailure() {
        val fields = safeJsonErrorFields("""{"error":{"code":"BadRequest","message":"private transcript","innererror":{"code":"ResponsibleAIPolicyViolation"}}}""")
        assertEquals("content_filter", fields.providerCode)
        val failure = httpTranslationFailure(400, FoundryStages.HANDSHAKE, fields.providerCode)
        assertEquals("CONTENT_FILTER", failure.diagnostic?.code)
        assertEquals(400, failure.diagnostic?.httpStatus)
        assertTrue(failure.message.orEmpty().contains("內容安全篩選"))
        assertFalse(failure.message.orEmpty().contains("private"))
    }

    @Test fun classifiesHttpStatusesWithoutExposingResponseText() {
        for (status in listOf(302, 400, 401, 403, 404, 408, 409, 429, 500, 503, 504)) {
            val failure = classifyFoundryFailure(TestHttpFailure(status, "DeploymentNotFound", "12345678-1234-1234-1234-123456789abc"), FoundryStages.HANDSHAKE)
            assertEquals(status, failure.diagnostic?.httpStatus)
            assertEquals("HTTP_$status", failure.diagnostic?.code)
            assertEquals("DeploymentNotFound", failure.diagnostic?.providerCode)
            assertEquals("12345678-1234-1234-1234-123456789abc", failure.diagnostic?.requestId)
            assertTrue(failure.message.orEmpty().contains("HTTP $status"))
            assertFalse(failure.toString().contains("private-key"))
            assertFalse(failure.toString().contains("secret-response-body"))
        }
    }

    @Test fun extractsOnlyKnownCodesAndBoundedRequestIds() {
        val fields = safeJsonErrorFields("""{"error":{"code":"DeploymentNotFound","message":"private-key"},"request_id":"12345678-1234-1234-1234-123456789abc"}""", "private-key")
        assertEquals("DeploymentNotFound", fields.providerCode)
        assertEquals("12345678-1234-1234-1234-123456789abc", fields.requestId)
        assertEquals(SafeFoundryErrorFields(), safeJsonErrorFields("""{"error":{"code":"private-key","message":"private-key"},"request_id":"req_private-key"}""", "private-key"))
        assertEquals(SafeFoundryErrorFields(), safeJsonErrorFields("x".repeat(16_385)))
        assertEquals(SafeFoundryErrorFields(), safeJsonErrorFields("<html>private-key</html>"))
        for (value in listOf("Bearer private-key", "https://evil.test/?key=private-key", "id\r\nHeader: secret", "req_" + "x".repeat(65)))
            assertNull(safeRequestId(value))
        val key = "abcdef0123456789abcdef0123456789"
        assertNull(safeRequestId(key.uppercase(), key))
    }

    @Test fun classifiesCauseTypesWithoutPublishingMessages() {
        for ((cause, category) in listOf(UnknownHostException() to "DNS", SSLHandshakeException() to "TLS", SocketTimeoutException() to "TIMEOUT")) {
            val failure = classifyFoundryFailure(Exception("private-wrapper", cause), FoundryStages.STREAM)
            assertEquals(category, failure.diagnostic?.code)
            assertEquals(FoundryStages.STREAM, failure.diagnostic?.stage)
            assertNull(failure.diagnostic?.httpStatus)
            assertFalse(failure.message.orEmpty().contains("private"))
        }
    }

    @Test fun recognizesOnlyAdapterGeneratedHandshakeStatusPatterns() {
        assertEquals(403, classifyFoundryFailure(ProtocolException("Expected HTTP 101 response but was '403 Forbidden'"), FoundryStages.HANDSHAKE).diagnostic?.httpStatus)
        assertEquals(401, classifyFoundryFailure(WebSocketException("Handshake exception, expected status code 101 but was 401"), FoundryStages.HANDSHAKE).diagnostic?.httpStatus)
        assertNull(classifyFoundryFailure(Exception("HTTP 401 private-key"), FoundryStages.HANDSHAKE).diagnostic?.httpStatus)
        val failure = classifyFoundryFailure(WebSocketException("Max frame size switch is not supported in OkHttp engine."), FoundryStages.HANDSHAKE)
        assertEquals("CLIENT_CONFIGURATION", failure.diagnostic?.code)
    }

    @Test fun unknownNativeFailureRemainsHonestAndSafe() {
        val failure = classifyFoundryFailure(Exception("https://resource.openai.azure.com/?api-key=private-key private transcript"), FoundryStages.START)
        assertEquals("NETWORK_UNKNOWN", failure.diagnostic?.code)
        assertNull(failure.diagnostic?.httpStatus)
        assertFalse(failure.message.orEmpty().contains("private"))
        assertFalse(failure.message.orEmpty().contains("https"))
    }
}
