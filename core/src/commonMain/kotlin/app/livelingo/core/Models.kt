package app.livelingo.core

import kotlinx.serialization.Serializable

@Serializable
enum class Language(val label: String) {
    AUTO("自動偵測"),
    ENGLISH("英文"),
    INDIAN_ENGLISH("印度英文"),
    ZH_TW("繁體中文（台灣）"),
    JAPANESE("日文"),
    KOREAN("韓文"),
}

@Serializable
data class BackgroundKnowledge(val id: String, val name: String, val content: String)

/** Prompt strategy only: GPT-Live does not expose Realtime VAD/temperature knobs. */
@Serializable
enum class TranslationPace(val label: String) {
    FAST("優先即時"), BALANCED("平衡")
}

@Serializable
enum class TranslationQuality(val label: String) {
    FAITHFUL("忠實原文"), NATURAL("自然流暢")
}

@Serializable
enum class AudioSource(val label: String, val description: String) {
    MICROPHONE("麥克風", "透過目前的麥克風收取現場或喇叭播放的聲音。"),
    DEVICE_PLAYBACK("裝置播放音訊", "擷取此裝置上允許錄製的媒體聲音，不混入麥克風。其他 App 同時播放的聲音也可能被收取。"),
    TEAMS_CAPTIONS("Teams 即時字幕", "在手機上讀取框選範圍的原文字幕，再交由文字模型翻譯。"),
    // Decode historical 0.1.7 records without rewriting their original source metadata.
    TEAMS("Microsoft Teams（舊版音源）", "此音源已移除，請重新選擇音源。"),
    ;
    val isPlayback: Boolean get() = this == DEVICE_PLAYBACK || this == TEAMS
    val selectable: Boolean get() = this != TEAMS
}

@Serializable
data class SessionSettings(
    val sourceLanguage: Language = Language.AUTO,
    val targetLanguage: Language = Language.ZH_TW,
    val knowledge: BackgroundKnowledge? = null,
    val pace: TranslationPace = TranslationPace.BALANCED,
    val quality: TranslationQuality = TranslationQuality.FAITHFUL,
    val provider: ModelProvider = ModelProvider.FOUNDRY,
    val audioSource: AudioSource = AudioSource.MICROPHONE,
    val speechModel: SpeechModel = SpeechModel.GPT_LIVE,
    @kotlinx.serialization.Transient val autoTranscribe: Boolean = false,
)

/** Shared by the mobile UI and trusted relay; do not rely on UI-only validation. */
fun SessionSettings.validationError(): String? {
    if (targetLanguage == Language.AUTO) return "請選擇要翻譯成的語言；自動偵測僅適用於來源語言。"
    val profile = knowledge ?: return null
    if (profile.id.isBlank() || profile.id.length > 128) return "背景知識識別碼無效。"
    if (profile.name.isBlank() || profile.name.length > 80) return "背景知識名稱必須為 1 至 80 個字元。"
    if (profile.content.length > 12_000) return "每組背景知識最多 12,000 個字元。"
    if (profile.content.isBlank()) return "請填寫背景知識內容。"
    if (profile.name.any { it.isUnsafeControl() } || profile.content.any { it.isUnsafeControl() }) {
        return "背景知識含有不支援的控制字元。"
    }
    return null
}

@Serializable
enum class TranscriptChannel { INPUT, OUTPUT }

/**
 * A provider-timed delta, not an authoritative utterance or a word alignment.
 * Speaker labels are optional, manually supplied metadata, never model guesses.
 */
@Serializable
data class TranscriptFragment(
    val id: String,
    val channel: TranscriptChannel,
    val startMs: Long,
    val endMs: Long,
    val text: String,
    val speakerLabel: String? = null,
    val recoverySegment: Long? = null,
) {
    init {
        require(startMs >= 0) { "字幕開始時間不可為負數。" }
        require(endMs > startMs) { "字幕結束時間必須晚於開始時間。" }
    }
}

/** Audio cursor associated with a durably saved transcript window. */
@Serializable
data class AudioWindowCheckpoint(val start: Long, val end: Long, val endBytes: Long)

@Serializable
data class TranscriptRecord(
    val id: String,
    val title: String,
    val createdAtMs: Long,
    val settings: SessionSettings,
    val fragments: List<TranscriptFragment> = emptyList(),
    val paragraphLayouts: List<ParagraphLayout> = emptyList(),
    val contentFilterCount: Int = 0,
    val usage: MeetingUsage? = null,
    /** Previous partial text retained when a replay supplies a complete replacement (JSON export). */
    val recoveredText: List<TranscriptFragment> = emptyList(),
    val captionConnection: FoundryConnection? = null,
    /** Text awaiting translation, separate from both published tracks. */
    val pendingTranslations: List<TranscriptFragment> = emptyList(),
    val audioCheckpoint: AudioWindowCheckpoint? = null,
)

/** Breaks are character offsets into an exact source snapshot. No model-rewritten text is stored. */
@Serializable
data class ParagraphLayout(
    val channel: TranscriptChannel,
    val source: String,
    val breakOffsets: List<Int>,
    val replaceExistingBreaks: Boolean = false,
    val originalReference: String? = null,
    val awaitingSourceAlignment: Boolean = false,
    val punctuation: List<PunctuationInsertion> = emptyList(),
    val finalized: Boolean = false,
)

/** Only an allowlisted punctuation mark may be inserted after an existing character. */
@Serializable
data class PunctuationInsertion(val offset: Int, val mark: String)

internal fun Char.isUnsafeControl(): Boolean =
    (code < 0x20 && this != '\n' && this != '\r' && this != '\t') || code == 0x7f
