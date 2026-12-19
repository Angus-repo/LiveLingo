package app.livelingo.app

import app.livelingo.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel

/**
 * WebRTC already owns the mic. A single bounded, memory-only feed can recover the start of a
 * conversation when BOTH native transcripts are missing. Normal sessions never open this socket.
 * All decisions run on the controller dispatcher. Camera OCR stays independent of speech.
 */
internal suspend fun withVideoSpeechBackup(
    transport: TranslationTransport,
    connection: FoundryConnection, key: String, settings: SessionSettings,
    callbacks: VideoCallbacks,
    live: suspend (VideoCallbacks) -> Unit,
) = coroutineScope {
    if (!settings.autoTranscribe || !connection.canRecoverSpeech()) {
        live(callbacks)
        return@coroutineScope
    }
    val detector = MissingSpeechDetector()
    val recent = ArrayDeque<ByteArray>()
    // 100 ms per callback, eight seconds of pre-roll and a bounded queue during connection setup.
    val audio = Channel<ByteArray>(180)
    var skippedMs = 0L
    var native = false
    var blocked = false
    var backupWon = false
    var worker: Job? = null
    var failed = false
    var stopping = false
    fun discard() {
        recent.clear()
        audio.cancel()
        worker?.cancel()
    }
    fun launchBackup() {
        if (blocked || native || worker != null || failed) return
        callbacks.backupStatus("即時服務沒有字幕，正在用 GPT Live Transcribe 補回語音…")
        recent.forEach { audio.trySend(it).getOrThrow() }
        recent.clear()
        worker = launch {
            try {
                transport.setUsageListener { sample ->
                    callbacks.usage(sample.copy(id = "asr-${sample.id}",
                        kind = if (sample.kind == UsageKind.VOICE) UsageKind.SOURCE else sample.kind))
                }
                transport.run(connection.asTranscriber(), key,
                    settings.copy(speechModel = SpeechModel.LIVE_TRANSCRIBE, autoTranscribe = false),
                    audio, onReady = {}, onTranscript = { delta ->
                        if (!native && !blocked && delta.text.isNotBlank()) {
                            if (!backupWon) callbacks.backupStatus("語音已改用 GPT Live Transcribe，影像分享維持原設定。")
                            backupWon = true
                            callbacks.transcript(delta.copy(startMs = delta.startMs + skippedMs, endMs = delta.endMs + skippedMs))
                        }
                    }, onNotice = { notice ->
                        if (notice.diagnostic.code == "CONTENT_FILTER") {
                            blocked = true
                            callbacks.notice(notice.message)
                            audio.cancel()
                        }
                    })
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (e: Exception) {
                failed = true
                // Do not replay or change providers after a content filter.
                if ((e as? TranslationFailure)?.diagnostic?.code == "CONTENT_FILTER") {
                    blocked = true
                    callbacks.notice("有片段受到內容篩選，已停止補轉錄。")
                } else callbacks.backupStatus("補轉錄失敗，請檢查模型權限與配額。仍在接收即時字幕。")
            } finally {
                audio.cancel()
            }
        }
    }
    val guarded = callbacks.copy(
        pcm = { chunk ->
            if (!native && !blocked && !failed && !stopping) {
                if (worker == null) {
                    if (recent.size == 80) skippedMs += recent.removeFirst().size / 48L
                    recent.addLast(chunk)
                    if (detector.feed(chunk)) launchBackup()
                } else if (audio.trySend(chunk).isFailure) {
                    failed = true
                    discard()
                    callbacks.backupStatus("補轉錄暫時跟不上收音，已停止補轉錄。")
                }
            }
        },
        transcript = { delta ->
            if (!backupWon || failed || blocked) {
                if (!native && delta.text.isNotBlank()) {
                    native = true
                    discard()
                    callbacks.backupStatus(null)
                }
                callbacks.transcript(delta)
            }
        },
        notice = { message ->
            blocked = true
            discard()
            callbacks.notice(message)
        },
    )
    try {
        live(guarded)
        stopping = true
        // After a normal user stop let the final partial utterance complete. Never start a backup
        // after Android revokes capture, a filter, a connection error or a cancelled session.
        if (detector.substantial) launchBackup()
        audio.close()
        withTimeoutOrNull(12_000) { worker?.join() }
    } finally {
        discard()
        withContext(NonCancellable) { worker?.join() }
    }
}
