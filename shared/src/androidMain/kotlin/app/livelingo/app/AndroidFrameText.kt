package app.livelingo.app

import android.os.Handler
import android.os.Looper
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import org.webrtc.VideoFrame
import org.webrtc.VideoSink

// I420 planes can have independent row padding. ML Kit expects packed Y followed by V,U pairs.
internal fun packFrameNv21(
    width: Int, height: Int, y: ByteBuffer, strideY: Int,
    u: ByteBuffer, strideU: Int, v: ByteBuffer, strideV: Int,
): ByteArray {
    require(width >= 2 && height >= 2 && width % 2 == 0 && height % 2 == 0)
    require(width.toLong() * height <= 4096L * 2160)
    require(strideY >= width && strideU >= width / 2 && strideV >= width / 2)
    val size = width * height
    val bytes = ByteArray(size + size / 2)
    fun copyRows(plane: ByteBuffer, stride: Int, rowWidth: Int, rows: Int, consume: (Int, ByteBuffer) -> Unit) {
        val copy = plane.duplicate()
        for (row in 0 until rows) {
            copy.position(row * stride)
            require(copy.remaining() >= rowWidth)
            consume(row, copy)
        }
    }
    copyRows(y, strideY, width, height) { row, plane -> plane.get(bytes, row * width, width) }
    fun chroma(plane: ByteBuffer, stride: Int, offset: Int) {
        val values = ByteArray(width / 2)
        copyRows(plane, stride, width / 2, height / 2) { row, data ->
            data.get(values)
            var index = size + row * width + offset
            for (value in values) {
                bytes[index] = value
                index += 2
            }
        }
    }
    chroma(v, strideV, 0)
    chroma(u, strideU, 1)
    return bytes
}

/** A request consumes a single frame. Only an active read can copy pixels out of the video pipeline. */
internal class AndroidFrameText : VideoSink {
    private val main = Handler(Looper.getMainLooper())
    private val waiting = AtomicReference<CompletableDeferred<String>?>(null)
    private var active: CompletableDeferred<String>? = null
    private var recognizer: TextRecognizer? = null

    // The caller owns the capture and serializes reads and close on Main.
    suspend fun read(refresh: () -> Unit): String {
        if (active != null) throw AudioCaptureFailure("正在辨識畫面，請稍候。")
        val request = CompletableDeferred<String>()
        active = request
        waiting.set(request)
        try {
            refresh()
            return withTimeoutOrNull(6_000) { request.await() }
                ?: throw AudioCaptureFailure("辨識畫面逾時，請保持畫面穩定後再試。")
        } finally {
            waiting.compareAndSet(request, null)
            if (active === request) {
                active = null
                if (!request.isCompleted) {
                    request.cancel()
                    releaseRecognizer()
                }
            }
        }
    }

    // Called on the capturer thread. Never retain the texture or hand WebRTC buffers to ML Kit.
    override fun onFrame(frame: VideoFrame) {
        val request = waiting.get() ?: return
        if (!waiting.compareAndSet(request, null)) return
        try {
            val source = checkNotNull(frame.buffer.toI420())
            val width = source.width and -2
            val height = source.height and -2
            val rotation = frame.rotation
            val bytes = try {
                packFrameNv21(width, height, source.dataY, source.strideY,
                    source.dataU, source.strideU, source.dataV, source.strideV)
            } finally {
                source.release()
            }
            // The front lens is mirrored only by SurfaceViewRenderer. Keep the transmitted
            // pixels unmirrored and supply their clockwise rotation to ML Kit.
            main.post {
                if (active === request) recognize(request, bytes, width, height, rotation)
            }
        } catch (_: Exception) {
            request.completeExceptionally(AudioCaptureFailure("無法讀取影像，請稍後再試。"))
        }
    }

    private fun recognize(request: CompletableDeferred<String>, bytes: ByteArray, width: Int, height: Int, rotation: Int) {
        fun failed() = request.completeExceptionally(AudioCaptureFailure("無法辨識畫面文字，請稍後再試。"))
        try {
            val client = recognizer ?: TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
                .also { recognizer = it }
            val image = InputImage.fromByteArray(bytes, width, height, rotation, InputImage.IMAGE_FORMAT_NV21)
            client.process(image).addOnCompleteListener { task ->
                if (active === request) {
                    if (task.isSuccessful) request.complete(task.result.text.trim()) else failed()
                }
            }
        } catch (_: Exception) {
            failed()
        }
    }

    private fun releaseRecognizer() {
        runCatching { recognizer?.close() }
        recognizer = null
    }

    fun close() {
        waiting.set(null)
        val request = active
        active = null
        releaseRecognizer()
        request?.completeExceptionally(AudioCaptureFailure("畫面分享已停止。"))
    }
}
