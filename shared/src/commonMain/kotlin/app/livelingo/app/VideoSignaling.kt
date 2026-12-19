package app.livelingo.app

import app.livelingo.core.*
import io.ktor.client.HttpClient
import io.ktor.client.plugins.expectSuccess
import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.*
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*

private const val VIDEO_SIGNALING_STAGE = "WebRTC 影像連線"
private const val MAX_SDP_BYTES = 256 * 1024
private val h264Mapping = Regex("""a=rtpmap:(\d+)\s+H264/90000""", RegexOption.IGNORE_CASE)

private fun videoFailure(code: String, message: String, status: Int? = null) =
    TranslationFailure(message, FoundryDiagnostic(VIDEO_SIGNALING_STAGE, code, status))

/** Check the negotiated media before opening a camera or screen. WebRTC parses the full SDP. */
private fun validateVideoSdp(sdp: String, answer: Boolean) {
    fun invalid(): Nothing = throw if (answer)
        videoFailure("INVALID_ANSWER", "服務未接受 WebRTC 語音、H.264 影像或資料通道，請確認使用 GPT-Live 1.2。")
    else videoFailure("INVALID_OFFER", "無法建立 WebRTC 影像連線，請確認裝置支援 H.264 編碼。")
    if (sdp.length > MAX_SDP_BYTES || '\u0000' in sdp) invalid()
    val sections = sdp.replace("\r\n", "\n").split("\nm=")
    val session = sections.first().lines()
    if (session.first() != "v=0") invalid()
    val bundled = session.filter { it.startsWith("a=group:BUNDLE ") }.flatMap { it.split(' ').drop(1) }.toSet()
    val forbiddenDirection = if (answer) "a=sendonly" else "a=recvonly"
    var audio = false
    var video = false
    var data = false
    for (section in sections.drop(1)) {
        val lines = section.lines()
        val media = lines.first().split(' ')
        if (media.size < 4) continue
        val port = media[1].toIntOrNull() ?: continue
        // Zero means rejected except for a=bundle-only sections in a BUNDLE group.
        if (port !in 1..65535 && !(port == 0 && "a=bundle-only" in lines &&
                lines.any { it.startsWith("a=mid:") && it.removePrefix("a=mid:") in bundled })) continue
        if ("a=inactive" in lines) continue
        when (media.first()) {
            "audio" -> if (forbiddenDirection !in lines) audio = true
            "video" -> {
                val formats = media.drop(3)
                if (forbiddenDirection !in lines && lines.any { line ->
                    val mapping = h264Mapping.matchEntire(line.trimEnd())
                    mapping != null && mapping.groupValues[1] in formats
                }) video = true
            }
            "application" -> if (media[2].endsWith("/SCTP", ignoreCase = true)) data = true
        }
    }
    if (!audio || !video || !data) invalid()
}

internal fun videoOfferPayload(connection: FoundryConnection, instructions: String, offer: String): String {
    if (connection.validationError() != null || connection.speechModel != SpeechModel.GPT_LIVE)
        throw videoFailure("INVALID_CONNECTION", "請確認 GPT-Live 部署名稱與服務端點。")
    validateVideoSdp(offer, answer = false)
    return buildJsonObject {
        putJsonObject("session") {
            put("model", connection.deployment.trim())
            put("instructions", instructions)
            putJsonObject("audio") { putJsonObject("output") { put("voice", "marin") } }
            putJsonObject("delegation") { put("type", "client") }
        }
        putJsonObject("transport") { put("type", "webrtc"); put("sdp", offer) }
    }.toString()
}

private suspend fun readVideoAnswer(channel: ByteReadChannel): String {
    val buffer = ByteArray(MAX_SDP_BYTES * 2 + 1)
    var length = 0
    while (length < buffer.size) {
        val count = channel.readAvailable(buffer, length)
        if (count < 0) break
        length += count
    }
    fun malformed(): Nothing = throw videoFailure("INVALID_RESPONSE", "服務未回傳有效的 WebRTC 連線資料。")
    if (length == buffer.size) malformed()
    val root = try {
        WireJson.parseToJsonElement(buffer.decodeToString(0, length)) as? JsonObject
    } catch (_: IllegalArgumentException) { null }
    val transport = root?.get("transport") as? JsonObject ?: malformed()
    if ((transport["type"] as? JsonPrimitive)?.content != "webrtc") malformed()
    val sdp = (transport["sdp"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: malformed()
    validateVideoSdp(sdp, answer = true)
    return sdp
}

/** Uses the caller's non-redirecting native client. SDP, credentials and error bodies never enter diagnostics. */
internal suspend fun exchangeVideoOffer(client: HttpClient, connection: FoundryConnection, apiKey: String,
    instructions: String, offer: String): String {
    val payload = videoOfferPayload(connection, instructions, offer)
    if (apiKey.isBlank() || apiKey.any { it.code !in 33..126 })
        throw videoFailure("INVALID_KEY", "請檢查此服務的 API key。")
    val endpoint = connection.apiBaseUrl() + "live/sessions"
    suspend fun post(azureKeyHeader: Boolean): String? = client.preparePost(endpoint) {
        expectSuccess = false
        contentType(ContentType.Application.Json)
        if (azureKeyHeader) header("api-key", apiKey) else header(HttpHeaders.Authorization, "Bearer $apiKey")
        setBody(payload)
    }.execute { response ->
        val status = response.status.value
        when {
            status in 200..299 -> readVideoAnswer(response.bodyAsChannel())
            // The Foundry WebRTC example uses Bearer. Some Azure resources require the api-key header.
            status == 401 && connection.provider == ModelProvider.FOUNDRY && !azureKeyHeader -> null
            else -> {
                val reason = when (status) {
                    in 300..399 -> "為保護金鑰，已停止重新導向。請檢查連線端點。"
                    401, 403 -> "請檢查 API key 與模型權限。"
                    400, 404 -> "請確認模型或部署支援 GPT-Live 1.2 影像。"
                    429 -> "請檢查服務配額或稍後再試。"
                    else -> "請稍後再試。"
                }
                throw videoFailure("HTTP_$status", "WebRTC 連線失敗（HTTP $status）。$reason", status)
            }
        }
    }
    return try {
        withTimeoutOrNull(25_000) { post(false) ?: post(true) }
            ?: throw videoFailure("TIMEOUT", "WebRTC 連線逾時，請檢查網路後重試。")
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: TranslationFailure) {
        throw failure
    } catch (_: Exception) {
        throw videoFailure("NETWORK", "無法建立 WebRTC 連線，請檢查網路與服務端點。")
    }
}
