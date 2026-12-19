package app.livelingo.core

import kotlinx.serialization.encodeToString
import kotlin.test.*

class LiveVideoCostsTest {
    private fun connection(provider: ModelProvider) = FoundryConnection(
        if (provider == ModelProvider.OPENAI) "https://api.openai.com" else "https://demo.openai.azure.com",
        GPT_LIVE_12_ID, provider)

    private fun voice(seconds: Double) = UsageSample("voice", UsageKind.VOICE, seconds)
    private fun video(seconds: Double) = UsageSample("video", UsageKind.VIDEO, seconds, estimated = true)

    @Test fun onlySharingTimeAddsToTheWholeSessionVoiceCost() {
        for (provider in ModelProvider.entries) {
            val c = connection(provider)
            val rates = c.defaultCostRates()
            assertEquals(0.05, rates.voicePerMinute)
            assertEquals(0.02, rates.videoPerMinute)
            assertTrue("0.07" in c.speechModel.price(provider, c.deployment).label)
            val session = MeetingUsage("live", "test", 0, provider, c.deployment, "", rates, endedAtMs = 120_000)
            val first = session.update(voice(60.0)).update(video(60.0))
            assertEquals(0.07, first.total().usd, 1e-12)
            val paused = first.update(voice(120.0))
            assertEquals(0.12, paused.total().usd, 1e-12)
            val final = paused.update(video(75.5)).update(video(75.5).copy(final = true)).update(video(80.0))
            assertEquals(2, final.samples.size)
            assertEquals(0.10 + 75.5 * 0.02 / 60, final.total().usd, 1e-12)
            assertFalse(final.total().incomplete)
            assertEquals(final, WireJson.decodeFromString<MeetingUsage>(WireJson.encodeToString(final)))
        }
    }

    @Test fun oldAndCustomRatesLeaveVideoUnpricedUntilSet() {
        val old = WireJson.decodeFromString<CostRates>("""{"voicePerMinute":0.05}""")
        assertNull(old.videoPerMinute)
        assertEquals(0.05, voice(60.0).cost(old).usd, 1e-12)
        assertFalse(video(0.0).cost(old).incomplete)
        assertEquals(1, video(60.0).cost(old).unpriced)
        val custom = connection(ModelProvider.FOUNDRY).copy(deployment = "team-live").defaultCostRates()
        assertNull(custom.voicePerMinute)
        assertNull(custom.videoPerMinute)
        assertNull(connection(ModelProvider.OPENAI).copy(deployment = "gpt-live-1.1").defaultCostRates().videoPerMinute)
        val repriced = custom.copy(voicePerMinute = 0.04, videoPerMinute = 0.03)
        assertTrue(repriced.valid())
        assertEquals(0.055, (voice(60.0).cost(repriced) + video(30.0).cost(repriced)).usd, 1e-12)
        for (invalid in listOf(-0.01, Double.NaN, Double.POSITIVE_INFINITY, 1_000_001.0)) {
            assertFalse(old.copy(videoPerMinute = invalid).valid())
        }
    }
}
