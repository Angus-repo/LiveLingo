package app.livelingo.app

import android.content.Context
import android.media.AudioFormat
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import app.livelingo.core.MAX_FOUNDRY_FRAME_BYTES
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.sqrt
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.Logging
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpSender
import org.webrtc.RtpTransceiver
import org.webrtc.RtpTransceiver.RtpTransceiverDirection
import org.webrtc.RtpTransceiver.RtpTransceiverInit
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.audio.JavaAudioDeviceModule

/** One user-started session. All methods run on Main. Detach local video before closing. */
internal class LiveRtcPeer(
    context: Context,
    private val onMicLevel: (Float) -> Unit = {},
    private val onPcm: ((ByteArray) -> Unit)? = null,
    private val pcmConsent: kotlinx.coroutines.flow.StateFlow<Boolean>? = null,
    private val onAudioStats: (AudioRtpSnapshot) -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    private val messages = Channel<String>(128)
    val events: ReceiveChannel<String> get() = messages
    private val gathered = CompletableDeferred<Unit>()
    private val opened = CompletableDeferred<Unit>()
    private val terminated = CompletableDeferred<TranslationFailure>()
    private var closed = false
    private var inputMuted = false
    // Independent handler so mute can immediately discard any queued audio without
    // interfering with the data channel's final transcript and usage events.
    private val pcmHandler = onPcm?.let { Handler(Looper.getMainLooper()) }
    private val pcmTap = onPcm?.let { consume ->
        AndroidRtcPcm { chunk ->
            pcmHandler?.post { if (!closed && !inputMuted) consume(chunk) }
        }
    }
    private var root: EglBase? = null
    private var audioDevice: JavaAudioDeviceModule? = null
    private var ownedFactory: PeerConnectionFactory? = null
    private var microphone: AudioSource? = null
    private var input: AudioTrack? = null
    private var connection: PeerConnection? = null
    private var audio: RtpTransceiver? = null
    private var video: RtpTransceiver? = null
    private var data: DataChannel? = null

    val factory: PeerConnectionFactory get() = checkNotNull(ownedFactory)
    val egl: EglBase.Context get() = checkNotNull(root).eglBaseContext
    val videoSender: RtpSender get() = checkNotNull(video).sender

    private val disconnect = Runnable { fail("影像連線已中斷，請確認網路後重新開始。") }

    // The mic continues after video sharing is paused. Only mute or transport teardown
    // ends polling. Never pass a full RTCStatsReport (which can contain addresses) to Main.
    private val audioPoll = object : Runnable {
        override fun run() {
            if (closed || inputMuted) return
            val peer = connection ?: return
            try {
                val sender = audio?.sender ?: return
                peer.getStats(sender) { report ->
                    val sample = AudioRtpSnapshot()
                    report.statsMap.values.forEach { sample.add(it.type, it.members) }
                    main.post { if (!closed && !inputMuted) onAudioStats(sample) }
                }
            } catch (_: RuntimeException) {
                // Diagnostics are optional. An unavailable report must not interrupt captions.
            }
            main.postDelayed(this, 2_000)
        }
    }

    // Never tear down native resources on a WebRTC observer thread. In particular, a
    // resumed coroutine may close the whole session immediately after receiving an error.
    private fun fail(message: String) {
        if (closed || terminated.isCompleted) return
        val error = TranslationFailure(message)
        muteInput()
        terminated.complete(error)
        messages.close(error)
    }

    // The WebRTC device chooses its own sample rate. Match the regular microphone
    // meter's peak scale, but use elapsed time rather than a fixed 24 kHz window.
    private val micMeter = object : JavaAudioDeviceModule.SamplesReadyCallback {
        private var peak = 0
        private var lastUpdate = SystemClock.elapsedRealtime()

        override fun onWebRtcAudioRecordSamplesReady(samples: JavaAudioDeviceModule.AudioSamples) {
            if (samples.audioFormat != AudioFormat.ENCODING_PCM_16BIT) return
            val pcm = samples.data
            // In manual-only mode start resampling at capture time, never from a backlog
            // of buffers on the main thread that predates the user's tap.
            if (pcmConsent?.value != false) pcmTap?.accept(pcm, samples.sampleRate, samples.channelCount)
            for (i in 1 until pcm.size step 2) {
                val sample = (pcm[i].toInt() shl 8) or (pcm[i - 1].toInt() and 0xff)
                peak = maxOf(peak, abs(sample))
            }
            val now = SystemClock.elapsedRealtime()
            if (now - lastUpdate < 250) return
            lastUpdate = now
            val level = sqrt(peak / 32768f)
            peak = 0
            main.post { if (!closed && !inputMuted) onMicLevel(level) }
        }
    }

    private val audioErrors = object : JavaAudioDeviceModule.AudioRecordErrorCallback {
        private fun failed() {
            main.post { fail("無法使用麥克風，請確認錄音權限及其他通話是否占用音源。") }
        }
        override fun onWebRtcAudioRecordInitError(errorMessage: String) = failed()
        override fun onWebRtcAudioRecordStartError(
            errorCode: JavaAudioDeviceModule.AudioRecordStartErrorCode, errorMessage: String,
        ) = failed()
        override fun onWebRtcAudioRecordError(errorMessage: String) = failed()
    }

    private val observer = object : PeerConnection.Observer {
        override fun onSignalingChange(newState: PeerConnection.SignalingState) = Unit
        override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
        override fun onIceCandidate(candidate: IceCandidate) = Unit
        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) = Unit
        override fun onAddStream(stream: MediaStream) = Unit
        override fun onRemoveStream(stream: MediaStream) = Unit
        override fun onRenegotiationNeeded() = Unit
        override fun onDataChannel(channel: DataChannel) {
            // The only supported channel is the local, ordered oai-events channel.
            main.post { channel.close(); channel.dispose() }
        }
        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {
            if (state == PeerConnection.IceGatheringState.COMPLETE) main.post { gathered.complete(Unit) }
        }
        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) {
            if (state == PeerConnection.IceConnectionState.FAILED)
                main.post { fail("無法連上影像服務，請確認網路允許 WebRTC 連線。") }
        }
        override fun onConnectionChange(state: PeerConnection.PeerConnectionState) {
            main.post {
                if (closed) return@post
                when (state) {
                    PeerConnection.PeerConnectionState.DISCONNECTED -> main.postDelayed(disconnect, 8_000)
                    PeerConnection.PeerConnectionState.CONNECTED -> main.removeCallbacks(disconnect)
                    PeerConnection.PeerConnectionState.CLOSED, PeerConnection.PeerConnectionState.FAILED ->
                        fail("影像連線已結束，請確認網路後重新開始。")
                    else -> Unit
                }
            }
        }
    }

    private val dataObserver = object : DataChannel.Observer {
        override fun onBufferedAmountChange(previousAmount: Long) = Unit
        override fun onStateChange() {
            main.post {
                if (closed) return@post
                when (data?.state()) {
                    DataChannel.State.OPEN -> opened.complete(Unit)
                    DataChannel.State.CLOSED -> fail("影像字幕通道已中斷，請重新開始翻譯。")
                    else -> Unit
                }
            }
        }
        override fun onMessage(buffer: DataChannel.Buffer) {
            // WebRTC frees the native buffer as soon as this callback returns.
            val source = buffer.data.slice()
            if (source.remaining() > MAX_FOUNDRY_FRAME_BYTES) {
                main.post { fail("影像服務回傳的字幕事件過大。") }
                return
            }
            val bytes = ByteArray(source.remaining())
            source.get(bytes)
            val result = messages.trySend(bytes.decodeToString())
            if (result.isFailure && !result.isClosed)
                main.post { fail("字幕接收速度超過裝置處理能力，請重新開始翻譯。") }
        }
    }

    init {
        try {
            val app = context.applicationContext
            initialize(app)
            root = EglBase.create()
            // Match the speech-only recorder. Caption mode never plays the remote voice,
            // so avoid the device's call-specific echo and noise processing on the mic.
            val device = JavaAudioDeviceModule.builder(app)
                .setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
                .setUseHardwareAcousticEchoCanceler(false)
                .setUseHardwareNoiseSuppressor(false)
                .setAudioRecordErrorCallback(audioErrors)
                .setSamplesReadyCallback(micMeter)
                .createAudioDeviceModule()
            audioDevice = device
            device.setSpeakerMute(true)
            ownedFactory = PeerConnectionFactory.builder()
                .setAudioDeviceModule(device)
                .setVideoEncoderFactory(DefaultVideoEncoderFactory(egl, false, true))
                .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl))
                .createPeerConnectionFactory()
            val configuration = PeerConnection.RTCConfiguration(emptyList()).apply {
                sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            }
            val peer = factory.createPeerConnection(configuration, observer)
                ?: throw TranslationFailure("無法建立 WebRTC 影像連線。")
            connection = peer
            peer.setAudioPlayout(false)
            val source = factory.createAudioSource(MediaConstraints())
            microphone = source
            val track = factory.createAudioTrack("livelingo-mic", source)
            input = track
            audio = peer.addTransceiver(track, RtpTransceiverInit(RtpTransceiverDirection.SEND_RECV))
            val type = MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO
            val transceiver = peer.addTransceiver(type, RtpTransceiverInit(RtpTransceiverDirection.SEND_ONLY))
            video = transceiver
            val h264 = factory.getRtpSenderCapabilities(type).codecs.filter { it.name.equals("H264", true) }
            if (h264.isEmpty() || !transceiver.setCodecPreferences(h264).isSuccess)
                throw TranslationFailure("裝置無法使用 H.264 影像編碼，請改用純語音翻譯。")
            data = peer.createDataChannel("oai-events", DataChannel.Init().apply { ordered = true })
                ?: throw TranslationFailure("無法建立影像字幕通道。")
            data?.registerObserver(dataObserver)
        } catch (failure: Throwable) {
            close()
            when (failure) {
                is TranslationFailure -> throw failure
                is LinkageError, is Exception -> throw TranslationFailure("裝置無法啟動 WebRTC，請改用純語音翻譯。")
                else -> throw failure
            }
        }
    }

    private suspend fun awaitStep(done: CompletableDeferred<Unit>, timeout: Long, message: String) {
        withTimeoutOrNull(timeout) {
            select<Unit> {
                terminated.onAwait { throw it }
                done.onAwait { Unit }
            }
        } ?: throw TranslationFailure(message)
    }

    private suspend fun describe(operation: (SdpObserver) -> Unit) {
        val done = CompletableDeferred<Unit>()
        operation(object : SdpObserver {
            override fun onSetSuccess() { main.post { done.complete(Unit) } }
            override fun onCreateSuccess(description: SessionDescription) = Unit
            override fun onCreateFailure(error: String) = onSetFailure(error)
            override fun onSetFailure(error: String) {
                main.post { fail("WebRTC 影音協商失敗，請確認所選模型及部署支援即時影像。") }
            }
        })
        awaitStep(done, 10_000, "WebRTC 影音協商逾時。")
    }

    suspend fun offer(): String {
        val peer = checkNotNull(connection)
        // On a new peer, setLocalDescription without SDP creates and applies an offer.
        describe { peer.setLocalDescription(it) }
        awaitStep(gathered, 10_000, "WebRTC 網路設定逾時，請確認網路後重試。")
        return peer.localDescription?.description?.takeIf { it.isNotBlank() }
            ?: throw TranslationFailure("無法產生 WebRTC 影音連線設定。")
    }

    suspend fun accept(answer: String) {
        val peer = checkNotNull(connection)
        describe { peer.setRemoteDescription(it, SessionDescription(SessionDescription.Type.ANSWER, answer)) }
        val direction = audio?.currentDirection
        if (direction != RtpTransceiverDirection.SEND_RECV && direction != RtpTransceiverDirection.SEND_ONLY)
            throw TranslationFailure("影像連線未允許傳送麥克風音訊，請重新連線或改用純語音翻譯。")
        // Only H.264 was offered. A rejected or inactive m-section is not a successful video call.
        if (video?.currentDirection != RtpTransceiverDirection.SEND_ONLY)
            throw TranslationFailure("服務未接受 H.264 影像，請確認已選用 GPT-Live 1.2 及支援影像的部署。")
        awaitStep(opened, 20_000, "WebRTC 字幕通道連線逾時，請確認網路允許 WebRTC 連線。")
        if (!closed && !inputMuted) main.postDelayed(audioPoll, 1_000)
    }

    fun send(event: String): Boolean {
        val channel = data ?: return false
        if (closed || terminated.isCompleted || channel.state() != DataChannel.State.OPEN) return false
        return channel.send(DataChannel.Buffer(ByteBuffer.wrap(event.encodeToByteArray()), false))
    }

    // The local preview alone does not prove that the hardware encoder is producing RTP.
    fun checkVideoOutput(onNoPackets: () -> Unit) {
        if (closed || terminated.isCompleted) return
        connection?.getStats(videoSender) { report ->
            val sent = report.statsMap.values.filter { it.type == "outbound-rtp" }
                .mapNotNull { (it.members["bytesSent"] as? Number)?.toLong() }
            if (sent.isNotEmpty() && sent.all { it == 0L }) main.post { if (!closed) onNoPackets() }
        }
    }

    fun muteInput() {
        inputMuted = true
        main.removeCallbacks(audioPoll)
        pcmTap?.close()
        pcmHandler?.removeCallbacksAndMessages(null)
        runCatching { audioDevice?.setMicrophoneMute(true) }
        runCatching { input?.setEnabled(false) }
        runCatching { connection?.setAudioRecording(false) }
    }

    fun closeTransport() {
        if (closed) return
        closed = true
        main.removeCallbacks(disconnect)
        muteInput()
        terminated.complete(TranslationFailure("影像連線已停止。"))
        messages.close()
        runCatching { data?.unregisterObserver() }
        runCatching { data?.close() }
        runCatching { data?.dispose() }
        data = null
        // PeerConnection disposes its transceivers and senders. The application owns
        // the original microphone track, source, audio module, factory and EGL root.
        audio = null
        video = null
        runCatching { connection?.dispose() }
        connection = null
        runCatching { input?.dispose() }
        input = null
        runCatching { microphone?.dispose() }
        microphone = null
        runCatching { audioDevice?.release() }
        audioDevice = null
    }

    fun close() {
        closeTransport()
        runCatching { ownedFactory?.dispose() }
        ownedFactory = null
        runCatching { root?.release() }
        root = null
    }

    private companion object {
        private var initialized = false

        @Synchronized
        fun initialize(app: Context) {
            if (initialized) return
            PeerConnectionFactory.initialize(
                PeerConnectionFactory.InitializationOptions.builder(app)
                    // Transport diagnostics can include local network/device identifiers.
                    .setInjectableLogger({ _, _, _ -> }, Logging.Severity.LS_NONE)
                    .createInitializationOptions()
            )
            initialized = true
        }
    }
}
