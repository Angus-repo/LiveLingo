package app.livelingo.app

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

private const val OUTPUT_RATE = 24_000
private const val CHUNK_BYTES = OUTPUT_RATE / 10 * 2
private const val TAPS = 48
private const val PHASES = 240 // Exact fractional positions for standard 44.1, 48, 32, 24, 16 and 8 kHz.

/** Converts WebRTC's interleaved PCM16 to 100 ms mono chunks. Never retains the device's buffer. */
internal class AndroidRtcPcm(private val emit: (ByteArray) -> Unit) {
    private var rate = 0
    private var remainder = 0
    private var cursor = 0
    private val history = IntArray(2 * TAPS)
    private val kernels = arrayOfNulls<FloatArray>(PHASES)
    private var output = ByteArray(CHUNK_BYTES)
    private var offset = 0
    private var closed = false

    // Audio thread only. Synchronization lets mute discard queued chunks after the last post.
    @Synchronized
    fun accept(data: ByteArray, sampleRate: Int, channels: Int) {
        if (closed || channels !in 1..8 || sampleRate !in 8_000..192_000 || data.size % (2 * channels) != 0) return
        if (sampleRate != rate) {
            rate = sampleRate
            remainder = 0
            history.fill(0)
            kernels.fill(null)
        }
        var index = 0
        while (index < data.size) {
            var sum = 0
            repeat(channels) {
                sum += (data[index + 1].toInt() shl 8) or (data[index].toInt() and 0xff)
                index += 2
            }
            val mono = sum / channels
            if (rate == OUTPUT_RATE) write(mono) else resample(mono)
        }
    }

    // Keep a continuous rational clock across callbacks. A delayed windowed-sinc interpolator
    // attenuates frequencies above the lower Nyquist limit before decimation.
    private fun resample(sample: Int) {
        cursor = if (cursor == 0) TAPS - 1 else cursor - 1
        history[cursor] = sample
        history[cursor + TAPS] = sample
        remainder += OUTPUT_RATE
        while (remainder >= rate) {
            remainder -= rate
            val phase = remainder * PHASES / OUTPUT_RATE
            val coeff = kernels[phase] ?: kernel(phase).also { kernels[phase] = it }
            var total = 0f
            for (i in 0 until TAPS) total += history[cursor + i] * coeff[i]
            write(total.roundToInt().coerceIn(-32768, 32767))
        }
    }

    private fun kernel(phase: Int): FloatArray {
        val cutoff = 0.44 * minOf(1.0, OUTPUT_RATE.toDouble() / rate)
        val delay = TAPS / 2 - 1 + phase.toDouble() / PHASES
        val weights = FloatArray(TAPS) { i ->
            val x = PI * (i - delay)
            val sinc = if (x == 0.0) 2 * cutoff else sin(2 * cutoff * x) / x
            (sinc * (0.5 + 0.5 * cos(2 * x / TAPS))).toFloat()
        }
        val gain = weights.sum()
        for (i in weights.indices) weights[i] /= gain
        return weights
    }

    private fun write(value: Int) {
        output[offset++] = value.toByte()
        output[offset++] = (value shr 8).toByte()
        if (offset == output.size) {
            val chunk = output
            output = ByteArray(CHUNK_BYTES)
            offset = 0
            emit(chunk)
        }
    }

    @Synchronized
    fun close() {
        closed = true
        history.fill(0)
        output.fill(0)
        offset = 0
    }
}
