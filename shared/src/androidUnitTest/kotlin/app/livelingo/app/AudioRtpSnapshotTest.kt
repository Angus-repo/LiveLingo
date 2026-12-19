package app.livelingo.app

import java.math.BigInteger
import kotlin.test.*

class AudioRtpSnapshotTest {
    @Test fun unavailableStatsAreDistinctFromZeroAndIgnoreOtherTraffic() {
        val stats = VideoCaptionStats()
        AudioRtpSnapshot().apply {
            add("inbound-rtp", mapOf("kind" to "audio", "bytesSent" to 30))
            add("outbound-rtp", mapOf("kind" to "video", "packetsSent" to 18))
            add("outbound-rtp", mapOf("mediaType" to "video", "bytesSent" to 17))
            add("outbound-rtp", mapOf("packetsSent" to -1, "bytesSent" to "unknown"))
        }.publishTo(stats)
        assertEquals(-1L, stats.audioPackets)
        assertEquals(-1L, stats.audioBytes)
        assertEquals(0, stats.audioReports)
        AudioRtpSnapshot().apply {
            add("outbound-rtp", mapOf("packetsSent" to 0, "bytesSent" to BigInteger.ZERO))
        }.publishTo(stats)
        assertEquals(0L, stats.audioPackets)
        assertEquals(0L, stats.audioBytes)
        assertEquals(1, stats.audioReports)
    }

    @Test fun sumsStreamsWithinOneReportAndReplacesOnlyAvailableCountersOnNextReport() {
        val stats = VideoCaptionStats()
        AudioRtpSnapshot().apply {
            add("outbound-rtp", mapOf("kind" to "audio", "packetsSent" to 20L, "bytesSent" to BigInteger("5000000000")))
            add("outbound-rtp", mapOf("mediaType" to "audio", "packetsSent" to 4, "bytesSent" to 37))
        }.publishTo(stats)
        assertEquals(24L, stats.audioPackets)
        assertEquals(5_000_000_037L, stats.audioBytes)
        AudioRtpSnapshot().apply { add("outbound-rtp", mapOf("packetsSent" to 30)) }.publishTo(stats)
        AudioRtpSnapshot().publishTo(stats)
        assertEquals(30L, stats.audioPackets)
        assertEquals(5_000_000_037L, stats.audioBytes)
        assertEquals(2, stats.audioReports)
    }
}
