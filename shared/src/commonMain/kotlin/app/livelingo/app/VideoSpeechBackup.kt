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
    if ((!settings.autoTranscribe && callbacks.manualBackup == null) || !connection.canRecoverSpeech()) {
        live(callbacks)
        return@coroutineScope
    }
    val stats = callbacks.stats
    stats.backupState = if (settings.autoTranscribe) "armed" else "manual"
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
    // runCaptioned counts raw events before dispatching the original to its asynchronous writer.
    // A raw subtitle already waiting there must win over a simultaneous backup request.
    fun nativePending() = !backupWon && (stats.nativeInput > 0 || stats.nativeOutput > 0)
    fun discard() {
        recent.clear()
        audio.cancel()
        worker?.cancel()
    }
    fun launchBackup(manual: Boolean) {
        if (blocked || native || nativePending() || worker != null || failed || !isActive) return
        stats.backupRequested = manual
        if (!settings.autoTranscribe) skippedMs = maxOf(skippedMs, stats.manualOffsetMs)
        stats.backupState = "starting"
        callbacks.backupStatus(if (settings.autoTranscribe) "即時服務沒有字幕，正在用 GPT Live Transcribe 補回語音…"
            else "正在啟動 GPT Live Transcribe，從現在開始轉錄…")
        recent.forEach { audio.trySend(it).getOrThrow() }
        recent.clear()
        worker = launch(start = CoroutineStart.LAZY) {
            try {
                if (nativePending()) return@launch
                transport.setUsageListener { sample ->
                    callbacks.usage(sample.copy(id = "asr-${sample.id}",
                        kind = if (sample.kind == UsageKind.VOICE) UsageKind.SOURCE else sample.kind))
                }
                transport.run(connection.asTranscriber(), key,
                    settings.copy(speechModel = SpeechModel.LIVE_TRANSCRIBE, autoTranscribe = false),
                    audio, onReady = {
                        if (!native && !blocked && !failed && !backupWon) stats.backupState = "ready"
                    }, onTranscript = { delta ->
                        if (isActive && !native && !nativePending() && !blocked && !failed && delta.text.isNotBlank()) {
                            stats.backupState = "text"
                            if (!backupWon) callbacks.backupStatus("語音已改用 GPT Live Transcribe，影像分享維持原設定。")
                            backupWon = true
                            callbacks.transcript(delta.copy(startMs = delta.startMs + skippedMs, endMs = delta.endMs + skippedMs))
                        }
                    }, onNotice = { notice ->
                        if (!native && !blocked && notice.diagnostic.code == "CONTENT_FILTER") {
                            blocked = true
                            stats.backupState = "blocked"
                            audio.cancel()
                            callbacks.notice(notice.message)
                        }
                    })
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (e: Exception) {
                if (!isActive || native || blocked || failed) return@launch
                failed = true
                // Do not replay or change providers after a content filter.
                if ((e as? TranslationFailure)?.diagnostic?.code == "CONTENT_FILTER") {
                    blocked = true
                    stats.backupState = "blocked"
                    callbacks.notice("有片段受到內容篩選，已停止補轉錄。")
                } else {
                    stats.backupState = "failed"
                    callbacks.backupStatus("補轉錄失敗，請檢查模型權限與配額。仍在接收即時字幕。")
                }
            } finally {
                audio.cancel()
            }
        }
        worker?.start()
    }
    val guarded = callbacks.copy(
        pcm = pcm@{ chunk ->
            if (!native && !nativePending() && !blocked && !failed && !stopping && isActive) {
                stats.backupChunks++
                val manual = callbacks.manualBackup?.value == true
                if (worker == null && !settings.autoTranscribe && !manual) {
                    // Keep just the elapsed time. Manual-only speech starts at the first new
                    // chunk after consent, without saving or replaying earlier audio.
                    skippedMs += chunk.size / 48L
                    return@pcm
                }
                val automatic = if (worker == null || !stats.backupEnergetic) detector.feed(chunk) else false
                stats.backupEnergetic = detector.substantial
                if (worker == null) {
                    if (recent.size == 80) skippedMs += recent.removeFirst().size / 48L
                    recent.addLast(chunk)
                    if (manual || automatic) launchBackup(manual)
                } else if (audio.trySend(chunk).isFailure) {
                    failed = true
                    stats.backupState = "failed"
                    discard()
                    callbacks.backupStatus("補轉錄暫時跟不上收音，已停止補轉錄。")
                }
            }
        },
        transcript = { delta ->
            if (!backupWon || failed || blocked) {
                if (!native && delta.text.isNotBlank()) {
                    native = true
                    if (!blocked) stats.backupState = "native"
                    discard()
                    callbacks.backupStatus(null)
                }
                callbacks.transcript(delta)
            }
        },
        notice = { message ->
            blocked = true
            stats.backupState = "blocked"
            discard()
            callbacks.notice(message)
        },
        stopping = {
            // A revoked screen share stops capture before the platform returns from run().
            stopping = true
            discard()
            callbacks.stopping()
        },
    )
    try {
        live(guarded)
        // After a normal user stop let the final partial utterance complete. Never start a backup
        // after Android revokes capture, a filter, a connection error or a cancelled session.
        if (!stopping && settings.autoTranscribe && detector.substantial) launchBackup(manual = false)
        stopping = true
        audio.close()
        if (withTimeoutOrNull(12_000) { worker?.join(); true } == null) stats.backupState = "failed"
    } finally {
        stopping = true
        discard()
        withContext(NonCancellable) { worker?.join() }
    }
}
