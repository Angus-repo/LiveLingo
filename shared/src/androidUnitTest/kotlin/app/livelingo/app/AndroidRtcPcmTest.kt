package app.livelingo.app

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.test.*

class AndroidRtcPcmTest {
    private fun pcm(samples: Int, value: (Int) -> Int): ByteArray {
        val buffer = ByteBuffer.allocate(samples * 2).order(ByteOrder.LITTLE_ENDIAN)
        repeat(samples) { buffer.putShort(value(it).toShort()) }
        return buffer.array()
    }

    private fun tone(rate: Int, frequency: Int) =
        pcm(rate / 10) { (12_000 * sin(2 * PI * it * frequency / rate)).roundToInt() }

    private fun peak(chunk: ByteArray): Int {
        val samples = ByteBuffer.wrap(chunk).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        // Skip the short startup transient of the causal filter.
        return (160 until samples.limit()).maxOf { abs(samples[it].toInt()) }
    }

    @Test fun nativeRatePreservesLittleEndianSamplesAndTransfersDistinctOwnedChunks() {
        val chunks = mutableListOf<ByteArray>()
        val tap = AndroidRtcPcm { chunks += it }
        val first = pcm(2400) { if (it % 2 == 0) -32768 else 32767 }
        val second = pcm(2400) { it - 1200 }
        val both = first + second
        tap.accept(both, 24_000, 1)
        both.fill(0)
        tap.close()
        assertEquals(2, chunks.size)
        assertContentEquals(first, chunks[0])
        assertContentEquals(second, chunks[1])
    }

    @Test fun conversionPreservesVoiceAndDurationAcrossFragmentedCallbacks() {
        for (rate in listOf(48_000, 44_100, 24_000, 16_000)) {
            val chunks = mutableListOf<ByteArray>()
            val tap = AndroidRtcPcm { chunks += it }
            val source = tone(rate, 1000)
            repeat(10) {
                for (start in source.indices step 254) {
                    tap.accept(source.copyOfRange(start, minOf(start + 254, source.size)), rate, 1)
                }
            }
            assertEquals(10, chunks.size, "rate=$rate")
            assertTrue(chunks.all { it.size == 4800 && peak(it) in 11_700..12_300 }, "rate=$rate")
        }
    }

    @Test fun resamplingSuppressesHighFrequencyAliasingAndDownmixesStereo() {
        val chunks = mutableListOf<ByteArray>()
        val tap = AndroidRtcPcm { chunks += it }
        tap.accept(tone(48_000, 17_000), 48_000, 1)
        assertTrue(peak(chunks.single()) < 100)
        tap.accept(pcm(4800) { if (it % 2 == 0) -30_000 else 30_000 }, 24_000, 2)
        assertContentEquals(ByteArray(4800), chunks.last())
    }

    @Test fun partialChunksAndLateCallbacksAreDiscardedOnClose() {
        val tap = AndroidRtcPcm { fail("Stale audio delivered") }
        tap.accept(ByteArray(4798), 24_000, 1)
        tap.close()
        tap.close()
        tap.accept(ByteArray(4800), 24_000, 1)
    }
}
