package app.livelingo.app

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import app.livelingo.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.lang.ref.WeakReference
import java.util.UUID

/** Main-thread owner of one explicitly initiated video call. No screenshot, raw audio or SDP is stored. */
internal class AndroidLiveVideo(private val context: Context, private val mic: AndroidMicrophone) : LiveVideo {
    private val state = MutableStateFlow(LiveVideoStatus())
    override val status = state.asStateFlow()
    private var activity = WeakReference<ComponentActivity>(null)
    private var call: Call? = null
    private val preview = MutableStateFlow<AndroidVideoCapture?>(null)

    fun attach(host: ComponentActivity) {
        activity = WeakReference(host)
        host.lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStop(owner: LifecycleOwner) {
                if (activity.get() === host && state.value.source == LiveVideoSource.CAMERA) {
                    call?.pause("已離開 App，相機已關閉。麥克風仍在翻譯。")
                }
            }
        })
    }

    @Composable override fun Preview(modifier: Modifier) {
        val capture by preview.collectAsState()
        capture?.Preview(modifier)
    }

    override fun switchCamera() { call?.switch() }
    override fun resumeSharing() { call?.resume() }
    override fun pauseSharing() { call?.pause("已停止傳送影像，麥克風仍在翻譯。") }
    override fun translateView() { call?.translate() }
    override fun stop() { call?.stop() }

    override suspend fun run(request: LiveVideoRequest, connection: FoundryConnection, key: String,
                             settings: SessionSettings, callbacks: VideoCallbacks): Unit = coroutineScope {
        check(call == null && connection.supportsVideo() && settings.audioSource == AudioSource.MICROPHONE)
        val session = Call(request, this, callbacks)
        call = session
        state.value = LiveVideoStatus(SharePhase.CONNECTING, request.source)
        try {
            val consent = mic.prepareVideo(request.source)
            ensureActive()
            val consentForPcm = callbacks.manualBackup?.takeUnless { settings.autoTranscribe }
            val tap = callbacks.pcm?.let { consume ->
                { chunk: ByteArray ->
                    if (consentForPcm != null && callbacks.stats.backupChunks == 0)
                        callbacks.stats.manualOffsetMs = (session.clock.elapsedMs() - chunk.size / 48L).coerceAtLeast(0L)
                    consume(chunk)
                }
            }
            val peer = LiveRtcPeer(context, callbacks.level, tap, consentForPcm) { it.publishTo(callbacks.stats) }
            session.peer = peer
            val offer = withTimeout(18_000) { peer.offer() }
            val client = createAndroidFoundryHttpClient()
            val answer = try {
                exchangeVideoOffer(client, connection, key, translationInstructions(settings, video = true), offer)
            } finally { client.close() }
            peer.accept(answer)
            receiveLiveVideo(peer.events, session.stopped, session.clock, callbacks,
                startSharing = { session.begin(consent) }, sendClose = { peer.send(FOUNDRY_CLOSE_PAYLOAD) })
            session.interruption?.let { throw AudioCaptureFailure(it) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: TranslationFailure) {
            throw error
        } catch (error: AudioCaptureFailure) {
            throw error
        } catch (error: Exception) {
            throw TranslationFailure("無法啟動影像翻譯。請確認網路可使用 WebRTC、裝置支援 H.264，且已取得影音權限。",
                FoundryDiagnostic("WebRTC 影像連線", "CLIENT_CONFIGURATION"), error)
        } catch (error: LinkageError) {
            throw TranslationFailure("此裝置無法載入 WebRTC 元件，請改用純語音翻譯。")
        } finally {
            session.stop()
            try {
                withContext(NonCancellable) { session.release() }
            } finally {
                call = null
                state.value = LiveVideoStatus()
            }
        }
    }

    private inner class Call(val request: LiveVideoRequest, val scope: CoroutineScope, val callbacks: VideoCallbacks) {
        var interruption: String? = null
        var peer: LiveRtcPeer? = null
        val stopped = CompletableDeferred<Unit>()
        val clock = VideoClock { SystemClock.elapsedRealtime() }
        private var capture: AndroidVideoCapture? = null
        private var retiring: AndroidVideoCapture? = null
        private var pending: Job? = null
        private var outputCheck: Job? = null
        private var reader: ViewTextTranslation? = null
        private var readerJob: Job? = null
        private val camera get() = request.source == LiveVideoSource.CAMERA

        private fun instruction(text: String): Boolean =
            peer?.send(videoInstruction(UUID.randomUUID().toString(), text)) == true

        fun begin(consent: Intent?) {
            if (stopped.isCompleted) return
            val rtc = checkNotNull(peer)
            if (camera && activity.get()?.lifecycle?.currentState?.isAtLeast(Lifecycle.State.STARTED) != true) {
                state.value = state.value.copy(phase = SharePhase.PAUSED, notice = "相機已關閉。請回到 App 再開啟。")
                return
            }
            state.value = state.value.copy(phase = SharePhase.STARTING, notice = null)
            lateinit var next: AndroidVideoCapture
            next = AndroidVideoCapture(context, rtc.factory, rtc.egl, rtc.videoSender,
                onEnded = { message ->
                    if (capture === next) {
                        if (camera) pause("$message 麥克風仍在翻譯。")
                        else interruptScreen(message)
                    }
                },
                onFacing = { front ->
                    if (capture === next) state.value = state.value.copy(front = front)
                },
                onFirstFrame = {
                    if (capture === next && state.value.phase == SharePhase.STARTING) {
                        clock.show()
                        outputCheck = scope.launch {
                            delay(8_000)
                            if (capture === next) rtc.checkVideoOutput {
                                if (capture === next) pause("尚未送出影像，請重新分享或確認裝置編碼支援。麥克風仍在翻譯。")
                            }
                        }
                        callbacks.stats.shares++
                        val translate = callbacks.translateView
                        // With an explicit text path Live only uses video for speech context.
                        // This avoids translating a view twice, or waiting for a spoken reply.
                        val synced = instruction(liveViewInstruction(request.translateVisibleText && translate == null))
                        state.value = state.value.copy(phase = SharePhase.SHARING, notice = when {
                            !synced -> "影像指令傳送失敗，請確認連線。"
                            !request.translateVisibleText -> "翻譯畫面上的文字，請按「翻譯畫面」。"
                            translate == null -> "使用即時模型嘗試辨識，若沒有譯文請設定文字模型。"
                            else -> "正在尋找畫面文字…"
                        })
                        if (translate != null) {
                            val worker = ViewTextTranslation(request, callbacks.stats, next::readVisibleText, translate,
                                publish = { text ->
                                    if (capture === next && !stopped.isCompleted) {
                                        val at = clock.elapsedMs()
                                        callbacks.viewCaption(TranscriptDelta(TranscriptChannel.OUTPUT, "\n$text\n", at, at + 1))
                                    }
                                },
                                status = { busy, message ->
                                    if (capture === next) state.value = state.value.copy(readingText = busy, notice = message)
                                })
                            reader = worker
                            readerJob = scope.launch { worker.run() }
                        }
                    }
                })
            capture = next
            try {
                next.start(request.source, consent, state.value.front)
                if (camera && capture === next) preview.value = next
            } catch (failure: Exception) {
                val message = (failure as? AudioCaptureFailure)?.message.orEmpty().ifBlank { "無法開啟影像。" }
                if (camera) pause("$message 麥克風仍在翻譯。") else interruptScreen(message)
            }
        }

        // A revoked or unusable projection can leave the caller in another app. End the
        // entire call so the microphone can never continue unnoticed after Android stops sharing.
        private fun interruptScreen(message: String) {
            interruption = "$message 已停止收音。"
            callbacks.stopping()
            stop()
        }

        fun switch() {
            if (!camera || state.value.phase != SharePhase.SHARING) return
            try { capture?.switchCamera() }
            catch (_: Exception) { state.value = state.value.copy(notice = "無法切換鏡頭。") }
        }

        fun translate() {
            if (state.value.phase != SharePhase.SHARING || state.value.readingText) return
            callbacks.stats.manual++
            reader?.let { it.requestNow(); return }
            state.value = state.value.copy(notice = if (instruction(TRANSLATE_VIEW))
                "已請即時模型辨識畫面。若沒有譯文，請在設定選擇文字模型後再試。" else "暫時無法送出指令，請稍後再試。")
        }

        fun pause(message: String) {
            if (stopped.isCompleted || state.value.phase !in setOf(SharePhase.STARTING, SharePhase.SHARING)) return
            pending?.cancel()
            val wasSharing = state.value.phase == SharePhase.SHARING
            detach()
            if (wasSharing) instruction(VIEW_OFF)
            state.value = state.value.copy(phase = SharePhase.PAUSED, readingText = false, notice = message)
        }

        fun resume() {
            if (state.value.phase != SharePhase.PAUSED || stopped.isCompleted || pending?.isActive == true) return
            state.value = state.value.copy(phase = SharePhase.STARTING, notice = null)
            pending = scope.launch {
                try {
                    if (withTimeoutOrNull(4_000) { retiring?.awaitClosed(); true } != true) {
                        pause("上一個影像來源仍在關閉，請稍後再試。麥克風仍在翻譯。")
                        return@launch
                    }
                    retiring = null
                    val consent = if (camera) null else mic.renewScreenConsent()
                    ensureActive()
                    begin(consent)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    pause("未重新開啟影像。麥克風仍在翻譯。")
                }
            }
        }

        private fun detach() {
            outputCheck?.cancel()
            readerJob?.cancel()
            readerJob = null
            reader = null
            preview.value = null
            clock.hide()
            val old = capture ?: return
            capture = null
            retiring = old
            old.close()
        }

        fun stop() {
            if (stopped.isCompleted) return
            pending?.cancel()
            peer?.muteInput()
            detach()
            clock.stop()
            state.value = LiveVideoStatus()
            stopped.complete(Unit)
        }

        suspend fun release() {
            val rtc = peer ?: return
            peer = null
            rtc.closeTransport()
            pending?.cancelAndJoin()
            val old = retiring
            // Some camera drivers stall while closing an interrupted open. Bound the wait
            // for the UI but keep native graphics resources alive until the camera lets go.
            if (old != null && withTimeoutOrNull(3_000) { old.awaitClosed(); true } != true) {
                CoroutineScope(Dispatchers.Main).launch {
                    try { old.awaitClosed() } finally { rtc.close() }
                }
            } else rtc.close()
        }
    }
}
