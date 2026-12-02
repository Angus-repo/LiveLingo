package app.livelingo.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

val WireJson: Json = Json {
    classDiscriminator = "type"
    ignoreUnknownKeys = true
    encodeDefaults = true
    isLenient = false
}

@Serializable
data class TranscriptDelta(val channel: TranscriptChannel, val text: String, val startMs: Long, val endMs: Long,
    val translationPending: Boolean = false, val voiceOrigin: VoiceOrigin = VoiceOrigin.STANDARD,
    @kotlinx.serialization.Transient val voiceSlot: Int = -1, @kotlinx.serialization.Transient val previewOnly: Boolean = false)

@Serializable
enum class VoiceOrigin { STANDARD, NATIVE_PREVIEW, FROM_SOURCE, PREFIX_PREVIEW, PREFIX_PART, PREFIX_END }

/** Keep the original indices: they are used for durable fragment identities during replay. */
fun List<TranscriptDelta>.visibleVoiceEvents(): List<IndexedValue<TranscriptDelta>> {
    val prefixDone = any { it.voiceOrigin == VoiceOrigin.PREFIX_END }
    val useSource = prefixDone || any { !it.previewOnly && (it.voiceOrigin == VoiceOrigin.FROM_SOURCE || it.voiceOrigin == VoiceOrigin.PREFIX_PREVIEW) }
    return withIndex().filter { (_, event) -> !event.previewOnly && when (event.voiceOrigin) {
        VoiceOrigin.NATIVE_PREVIEW -> !useSource
        VoiceOrigin.PREFIX_PREVIEW -> !prefixDone
        VoiceOrigin.PREFIX_PART -> prefixDone
        else -> true
    } }
}

sealed interface FoundryEvent {
    data class Ready(val sessionId: String) : FoundryEvent
    data class Transcript(val delta: TranscriptDelta) : FoundryEvent
    data class Closed(val reason: String?) : FoundryEvent
    /** Moderation may interrupt output without closing a running GPT-Live session. */
    data object ContentFiltered : FoundryEvent
    data object Ignored : FoundryEvent
}

/** Messages are curated locally; provider message bodies are never exposed. */
class FoundryProtocolException(message: String, val isProviderError: Boolean = false) : Exception(message)
const val MAX_FOUNDRY_FRAME_BYTES = 1_048_576
const val FOUNDRY_CLOSE_PAYLOAD = "{\"type\":\"session.close\"}"

fun foundryStartPayload(connection: FoundryConnection, settings: SessionSettings): String {
    require(connection.validationError() == null) { connection.validationError().orEmpty() }
    return buildJsonObject {
        put("type", "session.start")
        putJsonObject("session") {
            put("model", connection.deployment.trim())
            put("instructions", translationInstructions(settings))
            putJsonObject("audio") {
                putJsonObject("format") { put("type", "audio/pcm"); put("rate", 24_000) }
                putJsonObject("output") { put("voice", "marin") }
            }
            putJsonObject("delegation") { put("type", "client") }
        }
    }.toString()
}

/** Isolate model access from optional interpreter settings; never sends audio or background data. */
fun foundryProbePayload(connection: FoundryConnection): String {
    require(connection.validationError() == null) { connection.validationError().orEmpty() }
    return buildJsonObject {
        put("type", "session.start")
        putJsonObject("session") { put("model", connection.deployment.trim()) }
    }.toString()
}

@OptIn(ExperimentalEncodingApi::class)
fun foundryAudioPayload(pcm16: ByteArray): String {
    if (pcm16.isEmpty() || pcm16.size > 48_000 || pcm16.size % 2 != 0)
        throw FoundryProtocolException("音訊須為 24 kHz 單聲道 PCM16，且每段最多一秒。")
    if (pcm16.size >= 12 && pcm16.copyOfRange(0, 4).decodeToString() == "RIFF" && pcm16.copyOfRange(8, 12).decodeToString() == "WAVE")
        throw FoundryProtocolException("音訊不可包含 WAV 檔頭。")
    return buildJsonObject { put("type", "session.input_audio.append"); put("audio", Base64.encode(pcm16)) }.toString()
}

fun isContentFilterCode(code: String?): Boolean = code?.lowercase() in setOf("content_filter", "responsibleaipolicyviolation")

fun foundryProviderError(code: String?): String = when (code?.lowercase()) {
    "content_filter", "responsibleaipolicyviolation" -> "Foundry 的內容安全篩選已阻擋部分內容，該片段可能沒有完整譯文。此錯誤不表示 API key 或部署權限有誤。"
    "rate_limit_exceeded", "quota_exceeded", "insufficient_quota" -> "Foundry 使用量或速率達上限，請稍後重試並檢查配額。"
    "invalid_api_key", "unauthorized", "authentication_error" -> "Foundry 認證失敗，請檢查 API key 與資源端點。"
    "model_not_found", "deployment_not_found", "deploymentnotfound" -> "找不到 GPT-Live 部署，請檢查部署名稱、資源端點與區域。"
    "invalid_request_error", "invalid_request", "badrequest" ->
        "Foundry 拒絕工作階段請求。此類型不足以判定是參數或存取限制，請查看診斷中的服務錯誤摘要。"
    "unknown_parameter", "missing_required_parameter", "invalid_value", "invalid_parameter" ->
        "Foundry 拒絕工作階段參數，請查看診斷中的相關參數與服務錯誤摘要。"
    "permission_denied", "access_denied", "forbidden" -> "Foundry 拒絕存取，請確認 API key 的部署使用權限。"
    "unsupported_model", "model_not_supported", "operationnotsupported" -> "所選部署不支援此語音介面，請確認語音模型類型與部署名稱。"
    "server_error", "internal_error", "service_unavailable" -> "Foundry 服務暫時無法使用，請稍後重試。"
    else -> "Foundry 無法完成翻譯，請檢查部署、權限或服務狀態。"
}

fun foundryCloseError(reason: String?, requestedByClient: Boolean): String? = when {
    reason == "expired" -> "Foundry 工作階段已到期，已保留收到的逐字稿；請重新開始翻譯。"
    reason == "content" -> "Foundry 因內容安全篩選結束本次翻譯。已收到的字幕會保留，被阻擋的片段可能不完整；App 無法恢復服務已阻擋的內容。若一般對話反覆發生，請提供診斷給資源管理者確認。"
    reason == "connection_lost" || reason == "remote_hangup" -> "Foundry 連線已中斷，最後字幕可能不完整。"
    requestedByClient && (reason == null || reason == "close_requested") -> null
    else -> "Foundry 提前結束翻譯，已保留收到的逐字稿。"
}

fun parseFoundryEvent(text: String): FoundryEvent = parseFoundryEvent(parseFoundryEnvelope(text))

fun parseFoundryEnvelope(text: String): JsonObject {
    if (text.length > MAX_FOUNDRY_FRAME_BYTES) throw FoundryProtocolException("Foundry 回傳的事件超過大小限制。")
    return try { WireJson.parseToJsonElement(text).jsonObject } catch (_: Exception) {
        throw FoundryProtocolException("Foundry 回傳無法辨識的事件格式。")
    }
}

fun parseFoundryEvent(event: JsonObject): FoundryEvent {
    fun str(key: String): String? = (event[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
    return when (val type = str("type") ?: throw FoundryProtocolException("Foundry 事件缺少類型。")) {
        "session.started" -> {
            val id = ((event["session"] as? JsonObject)?.get("id") as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            if (id.isNullOrBlank() || id.length > 512) throw FoundryProtocolException("Foundry 未回傳有效的工作階段識別碼。")
            FoundryEvent.Ready(id)
        }
        "session.input_transcript.delta", "session.output_transcript.delta" -> {
            val delta = str("delta") ?: throw FoundryProtocolException("Foundry 字幕片段缺少文字。")
            val start = (event["start_ms"] as? JsonPrimitive)?.longOrNull
            val end = (event["end_ms"] as? JsonPrimitive)?.longOrNull
            if (start == null || end == null || start < 0 || end <= start || delta.length > 32_000)
                throw FoundryProtocolException("Foundry 字幕時間戳或片段長度不正確。")
            FoundryEvent.Transcript(TranscriptDelta(
                if (type == "session.input_transcript.delta") TranscriptChannel.INPUT else TranscriptChannel.OUTPUT,
                delta, start, end,
            ))
        }
        "session.closed" -> FoundryEvent.Closed(str("reason"))
        "error" -> {
            val error = event["error"] as? JsonObject
            val code = (error?.get("code") as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            val inner = error?.get("innererror") as? JsonObject
            val innerCode = (inner?.get("code") as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            if (isContentFilterCode(code) || isContentFilterCode(innerCode)) FoundryEvent.ContentFiltered
            else throw FoundryProtocolException(foundryProviderError(code), isProviderError = true)
        }
        // Output audio is generated/billed but this app only displays subtitles.
        else -> FoundryEvent.Ignored
    }
}
