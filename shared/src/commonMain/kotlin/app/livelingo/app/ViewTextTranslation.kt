package app.livelingo.app

import app.livelingo.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel

/** Counts only. No recognized text, frames or microphone samples are added to diagnostic logs. */
internal class VideoCaptionStats {
    var shares = 0
    var manual = 0
    var reads = 0
    var recognized = 0
    var translated = 0
    var failed = 0
    var nativeInput = 0
    var nativeOutput = 0
    var repaired = 0
    // A missing stats report is different from a measured zero.
    var audioReports = 0
    var audioPackets = -1L
    var audioBytes = -1L
    var events = 0
    var ignored = 0
    var usageEvents = 0
    var blankDeltas = 0
    var backupState = "off"
    var backupChunks = 0
    var backupRequested = false
    var backupEnergetic = false
    var manualOffsetMs = 0L
    fun transportFields() = "rtp_reports=$audioReports audio_packets=$audioPackets audio_bytes=$audioBytes " +
        "events=$events ignored=$ignored usage_events=$usageEvents blank_deltas=$blankDeltas " +
        "asr=$backupState asr_requested=$backupRequested pcm_chunks=$backupChunks pcm_signal=$backupEnergetic"
    fun fields(): String = "shares=$shares view_manual=$manual view_reads=$reads view_found=$recognized " +
        "view_results=$translated view_errors=$failed live_input=$nativeInput live_output=$nativeOutput speech_repairs=$repaired"
}

/**
 * Each share owns one reader. Manual requests need one fresh frame. Automatic requests must see
 * stable text twice and are paced independently of WebRTC and of the microphone transcript.
 */
internal class ViewTextTranslation(
    private val request: LiveVideoRequest,
    private val stats: VideoCaptionStats,
    private val read: suspend () -> String,
    private val translate: suspend (String) -> String,
    private val publish: suspend (String) -> Unit,
    private val status: (Boolean, String) -> Unit,
) {
    private val trigger = Channel<Unit>(Channel.CONFLATED)
    private var previous = ""
    private var delivered = ""
    private var paused = false

    fun requestNow() { trigger.trySend(Unit) }

    suspend fun run() {
        var wait = 650L
        while (currentCoroutineContext().isActive) {
            val manual = if (request.translateVisibleText && !paused) {
                withTimeoutOrNull(wait) { trigger.receive() } != null
            } else { trigger.receive(); true }
            wait = scan(manual)
        }
    }

    private suspend fun scan(manual: Boolean): Long {
        if (manual) status(true, "正在辨識畫面文字…")
        stats.reads++
        val raw = try { read().trim() }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            stats.failed++
            status(false, "未能讀取畫面，請確認鏡頭或分享範圍後再試。")
            return 3_000L
        }
        currentCoroutineContext().ensureActive()
        val key = raw.filterNot(Char::isWhitespace)
        val stable = previous == key
        previous = key
        if (key.none { it.isLetterOrDigit() }) {
            status(false, "沒有辨識到文字，請放大文字或讓畫面更清晰。")
            return 1_300L
        }
        if (request.source == LiveVideoSource.SCREEN &&
            (("停止分享" in key && "翻譯畫面" in key) || ("LiveLingo" in key && "停止並儲存" in key))) {
            status(false, "請切換到要翻譯的 App，避免重複翻譯自己的字幕。")
            return 1_500L
        }
        stats.recognized++
        if (!manual && key == delivered) return 1_600L
        if (!manual && !stable) {
            status(false, "已看到文字，請保持畫面穩定。")
            return 750L
        }
        if (raw.length > 4_000) {
            status(false, "畫面文字太多，請放大要翻譯的區域。")
            return 2_000L
        }
        status(true, "已辨識文字，正在翻譯…")
        val result = try {
            withTimeoutOrNull(20_000) { translate(raw).trim() }.orEmpty()
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { "" }
        currentCoroutineContext().ensureActive()
        if (result.isBlank()) {
            stats.failed++
            // Do not keep spending on the same failed deployment. A successful manual retry resumes it.
            paused = true
            status(false, "畫面文字翻譯失敗。請檢查文字模型及配額，再按「翻譯畫面」重試。")
            return 3_000L
        }
        publish(result)
        stats.translated++
        delivered = key
        paused = false
        status(false, "畫面譯文已顯示。")
        return 4_000L
    }
}
