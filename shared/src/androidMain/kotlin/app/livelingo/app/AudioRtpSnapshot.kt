package app.livelingo.app

/** One getStats(microphoneSender) result. Keep only aggregate outbound counters. */
internal class AudioRtpSnapshot {
    private var packets = -1L
    private var bytes = -1L

    fun add(type: String, members: Map<String, *>) {
        if (type != "outbound-rtp") return
        // Older sender-scoped reports can omit kind or use mediaType.
        val kind = members["kind"] ?: members["mediaType"]
        if (kind != null && kind != "audio") return
        packets = addCounter(packets, members["packetsSent"])
        bytes = addCounter(bytes, members["bytesSent"])
    }

    private fun addCounter(total: Long, value: Any?): Long {
        val count = (value as? Number)?.toLong() ?: return total
        return if (count < 0) total else total.coerceAtLeast(0) + count
    }

    // Main thread only. Values are cumulative within a report, so replace previous
    // counters. Missing data must never be reported as a confirmed zero.
    fun publishTo(stats: VideoCaptionStats) {
        if (packets < 0 && bytes < 0) return
        stats.audioReports++
        if (packets >= 0) stats.audioPackets = packets
        if (bytes >= 0) stats.audioBytes = bytes
    }
}
