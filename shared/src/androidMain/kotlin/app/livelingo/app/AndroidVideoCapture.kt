package app.livelingo.app

import android.content.Context
import android.content.Intent
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.webrtc.Camera1Enumerator
import org.webrtc.Camera2Enumerator
import org.webrtc.CameraEnumerator
import org.webrtc.CameraVideoCapturer
import org.webrtc.CapturerObserver
import org.webrtc.EglBase
import org.webrtc.PeerConnectionFactory
import org.webrtc.RendererCommon
import org.webrtc.RtpSender
import org.webrtc.ScreenCapturerAndroid
import org.webrtc.SurfaceTextureHelper
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoCapturer
import org.webrtc.VideoFrame
import org.webrtc.VideoSink
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import kotlin.math.roundToInt

private const val SCREEN_FPS = 5
private const val CAMERA_FPS = 15

/** Keep the shared window's aspect ratio and even dimensions for H.264. */
internal fun liveScreenSize(width: Int, height: Int): Pair<Int, Int> {
    require(width > 0 && height > 0)
    val scale = minOf(1.0, 1280.0 / maxOf(width, height))
    fun even(length: Int) = ((length * scale / 2).roundToInt() * 2).coerceAtLeast(2)
    return even(width) to even(height)
}

/** One user-approved share. Only the session owns the sender, factory and parent EGL context. */
internal class AndroidVideoCapture(
    context: Context,
    private val factory: PeerConnectionFactory,
    private val egl: EglBase.Context,
    private val sender: RtpSender,
    private val onEnded: (String) -> Unit,
    private val onFacing: (Boolean) -> Unit,
    private val onFirstFrame: () -> Unit,
) {
    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val released = CompletableDeferred<Unit>()
    private val displays = app.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
    private val previews = mutableSetOf<SurfaceViewRenderer>()
    private var helper: SurfaceTextureHelper? = null
    private var video: VideoSource? = null
    private var track: VideoTrack? = null
    private var capturer: VideoCapturer? = null
    private var attached = false
    private var closed = false
    private var facingFront = false
    private var frontName: String? = null
    private var backName: String? = null
    private var switching = false
    private var screenSize: Pair<Int, Int>? = null
    private val firstFrame = AtomicBoolean()
    private val frameText = AndroidFrameText()
    private val firstFrameTimeout = Runnable {
        if (!closed && !firstFrame.get()) end("未收到影像，請確認鏡頭可用或重新授權分享畫面。")
    }
    private val firstFrameSink = VideoSink {
        if (firstFrame.compareAndSet(false, true)) post {
            main.removeCallbacks(firstFrameTimeout)
            removeFirstFrameSink()
            onFirstFrame()
        }
    }

    private fun removeFirstFrameSink() { track?.removeSink(firstFrameSink) }

    suspend fun readVisibleText(): String {
        if (closed || !firstFrame.get() || switching) throw AudioCaptureFailure("請等影像穩定後再翻譯。")
        return frameText.read {
            // A static app may never invalidate its surface again. Ask the active projection
            // to deliver its current texture once, without caching or retaining screenshots.
            if (screenSize != null) try {
                checkNotNull(helper).forceFrame()
            } catch (_: RuntimeException) {
                throw AudioCaptureFailure("無法取得分享畫面，請重新分享。")
            }
        }
    }

    // The projection, camera and video-sink callbacks can all arrive on different WebRTC threads.
    private fun post(block: () -> Unit) { main.post { if (!closed) block() } }

    private fun end(message: String) {
        if (closed) return
        close()
        onEnded(message)
    }

    private val cameraEvents = object : CameraVideoCapturer.CameraEventsHandler {
        override fun onCameraError(errorDescription: String) = post { end("攝影機無法啟動，請確認權限及其他 App 是否正在使用鏡頭。") }
        override fun onCameraDisconnected() = post { end("攝影機已中斷連線。") }
        override fun onCameraFreezed(errorDescription: String) = post { end("攝影機畫面已停滯，請重新開啟鏡頭。") }
        override fun onCameraOpening(cameraName: String) = Unit
        override fun onFirstFrameAvailable() = Unit
        override fun onCameraClosed() = Unit // Also invoked when switching cameras.
    }

    private fun createCamera(front: Boolean): CameraVideoCapturer {
        val cameras: CameraEnumerator = if (Camera2Enumerator.isSupported(app)) Camera2Enumerator(app)
            else Camera1Enumerator(true)
        val names = cameras.deviceNames
        frontName = names.firstOrNull(cameras::isFrontFacing)
        backName = names.firstOrNull(cameras::isBackFacing)
        val preferred = if (front) frontName else backName
        val name = preferred ?: names.firstOrNull() ?: throw AudioCaptureFailure("找不到可用的攝影機。")
        facingFront = cameras.isFrontFacing(name)
        return cameras.createCapturer(name, cameraEvents)
            ?: throw AudioCaptureFailure("無法開啟攝影機，請確認相機權限。")
    }

    fun switchCamera() {
        val camera = capturer as? CameraVideoCapturer ?: return
        if (closed || switching) return
        val target = if (facingFront) backName else frontName
        if (target == null) {
            Toast.makeText(app, "找不到可切換的鏡頭。", Toast.LENGTH_SHORT).show()
            return
        }
        switching = true
        frameText.close()
        try {
            camera.switchCamera(object : CameraVideoCapturer.CameraSwitchHandler {
                override fun onCameraSwitchDone(isFrontCamera: Boolean) = post {
                    switching = false
                    facingFront = isFrontCamera
                    previews.forEach { it.setMirror(isFrontCamera) }
                    onFacing(isFrontCamera)
                }
                override fun onCameraSwitchError(errorDescription: String) = post { end("鏡頭切換失敗，已停止分享影像。") }
            }, target)
        } catch (_: RuntimeException) { end("鏡頭切換失敗，已停止分享影像。") }
    }

    private val projectionEvents = object : MediaProjection.Callback() {
        override fun onStop() = post { end("系統已停止畫面分享。") }
        override fun onCapturedContentResize(width: Int, height: Int) = post {
            if (width > 0 && height > 0) resize(liveScreenSize(width, height))
        }
    }

    @Suppress("DEPRECATION")
    private fun displaySize(): Pair<Int, Int> {
        val size = Point()
        displays.getDisplay(Display.DEFAULT_DISPLAY)?.getRealSize(size)
        return liveScreenSize(size.x, size.y)
    }

    // Android 14+ supplies the selected app's actual bounds through onCapturedContentResize.
    private val rotation = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (!closed && displayId == Display.DEFAULT_DISPLAY) {
                runCatching { displaySize() }.onSuccess(::resize)
            }
        }
    }

    private fun resize(size: Pair<Int, Int>) {
        if (closed || size == screenSize) return
        val screen = capturer as? ScreenCapturerAndroid ?: return
        try {
            screenSize = size
            video?.adaptOutputFormat(size.first, size.second, SCREEN_FPS)
            screen.changeCaptureFormat(size.first, size.second, SCREEN_FPS)
        } catch (_: RuntimeException) { end("分享畫面尺寸已變更，請重新分享。") }
    }

    fun start(source: LiveVideoSource, projectionIntent: Intent?, front: Boolean) {
        check(!closed && capturer == null)
        val screen = source == LiveVideoSource.SCREEN
        try {
            val capture = if (screen) {
                val consent = projectionIntent ?: throw AudioCaptureFailure("請重新授權分享畫面。")
                ScreenCapturerAndroid(consent, projectionEvents)
            } else {
                require(source == LiveVideoSource.CAMERA)
                createCamera(front)
            }
            capturer = capture
            val texture = SurfaceTextureHelper.create("LiveLingoCapture", egl)
                ?: throw AudioCaptureFailure("無法建立影像擷取器。")
            helper = texture
            val sourceTrack = factory.createVideoSource(screen)
            video = sourceTrack
            val (width, height) = if (screen) displaySize().also { screenSize = it } else 1280 to 720
            val fps = if (screen) SCREEN_FPS else CAMERA_FPS
            // ScreenCapturerAndroid ignores its fps argument. Limit outgoing frames at the source.
            sourceTrack.adaptOutputFormat(width, height, fps)
            val observer = sourceTrack.capturerObserver
            // For a static screen the forced copy can have the same timestamp and be dropped
            // by the video fps limiter. Read at the projection source in that case.
            val delivery = if (screen) object : CapturerObserver by observer {
                override fun onFrameCaptured(frame: VideoFrame) {
                    observer.onFrameCaptured(frame)
                    frameText.onFrame(frame)
                }
            } else observer
            capture.initialize(texture, app, delivery)
            val local = factory.createVideoTrack("livelingo-video", sourceTrack)
            track = local
            local.addSink(firstFrameSink)
            if (!screen) local.addSink(frameText)
            if (!sender.setTrack(local, false)) throw AudioCaptureFailure("服務未接受影像軌，請確認部署支援 GPT-Live 1.2。")
            attached = true
            capture.startCapture(width, height, fps)
            if (screen && Build.VERSION.SDK_INT < 34) displays.registerDisplayListener(rotation, main)
            if (!screen) post { onFacing(facingFront) }
            main.postDelayed(firstFrameTimeout, 12_000)
        } catch (failure: Exception) {
            close()
            if (failure is AudioCaptureFailure) throw failure
            throw AudioCaptureFailure(
                if (screen) "畫面分享無法啟動，請重新授權。" else "攝影機無法啟動，請確認相機權限。"
            )
        }
    }

    @Composable
    fun Preview(modifier: Modifier) {
        if (closed || capturer !is CameraVideoCapturer) return
        // A fresh capture has a fresh EGL lifetime, even when the same screen stays in composition.
        key(this) {
            AndroidView(
                modifier = modifier,
                factory = { viewContext ->
                    SurfaceViewRenderer(viewContext).also { renderer ->
                        if (!closed) try {
                            previews.add(renderer)
                            renderer.init(egl, null)
                            renderer.setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT)
                            renderer.setMirror(facingFront)
                            track?.addSink(renderer)
                        } catch (_: RuntimeException) {
                            releasePreview(renderer)
                            post { end("無法顯示鏡頭預覽，已停止分享影像。") }
                        }
                    }
                },
                onReset = null,
                onRelease = { releasePreview(it) },
            )
        }
    }

    private fun releasePreview(renderer: SurfaceViewRenderer) {
        if (!previews.remove(renderer)) return
        runCatching { track?.removeSink(renderer) }
        runCatching { renderer.release() }
    }

    /** Immediately stop sending. Camera teardown may wait for a pending open, so never join on UI. */
    fun close() {
        if (closed) return
        closed = true
        main.removeCallbacksAndMessages(null)
        frameText.close()
        if (screenSize == null) runCatching { track?.removeSink(frameText) }
        if (screenSize != null && Build.VERSION.SDK_INT < 34) runCatching { displays.unregisterDisplayListener(rotation) }
        runCatching { track?.setEnabled(false) }
        if (attached) runCatching { sender.setTrack(null, false) }
        previews.toList().forEach(::releasePreview)
        runCatching { removeFirstFrameSink() }
        val capture = capturer.also { capturer = null }
        val output = track.also { track = null }
        val source = video.also { video = null }
        val texture = helper.also { helper = null }
        CoroutineScope(Dispatchers.IO).launch {
            try {
                runCatching { capture?.stopCapture() }
                runCatching { capture?.dispose() }
                if (capture is CameraVideoCapturer && texture != null) runCatching {
                    // CameraCapturer queues CameraSession.stop() on the texture thread. Let it run
                    // before SurfaceTextureHelper.dispose() can quit that looper from the front.
                    val drained = CountDownLatch(1)
                    if (texture.handler.post { drained.countDown() }) drained.await(2, TimeUnit.SECONDS)
                }
                runCatching { output?.dispose() }
                runCatching { source?.dispose() }
                runCatching { texture?.dispose() }
            } finally { released.complete(Unit) }
        }
    }

    suspend fun awaitClosed() { released.await() }
}
