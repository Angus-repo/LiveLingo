package app.livelingo.app

import app.livelingo.core.*
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlin.test.*

class VideoSpeechBackupTest {
    private val voice = ByteArray(4_800) { when (it % 4) { 1 -> 6; 3 -> -6; else -> 0 }.toByte() }
    private val connection = FoundryConnection("https://api.openai.com", GPT_LIVE_12_ID, ModelProvider.OPENAI,
        textDeployment = "translator")
    private val settings = SessionSettings(provider = ModelProvider.OPENAI, autoTranscribe = true)
    private val raw = TranscriptDelta(TranscriptChannel.INPUT, "Hello.", 0, 800)
    private val translated = TranscriptDelta(TranscriptChannel.OUTPUT, "你好。", 1000, 1800)

    private inner class Secondary : TranslationTransport {
        var starts = 0
        var chunks = 0
        var usage: suspend (UsageSample) -> Unit = {}
        override fun setUsageListener(listener: suspend (UsageSample) -> Unit) { usage = listener }
        override suspend fun run(connection: FoundryConnection, apiKey: String, settings: SessionSettings,
            audio: ReceiveChannel<ByteArray>, onReady: suspend () -> Unit, onTranscript: suspend (TranscriptDelta) -> Unit,
            onNotice: suspend (TranslationNotice) -> Unit) {
            starts++
            assertEquals(ModelProvider.OPENAI, connection.provider)
            assertEquals("gpt-live-transcribe", connection.deployment)
            assertFalse(settings.autoTranscribe)
            onReady()
            for (chunk in audio) {
                chunks++
                if (chunks == 1) {
                    onTranscript(raw)
                    onTranscript(translated)
                }
            }
            usage(UsageSample("voice", UsageKind.VOICE, seconds = chunks * 0.1))
        }
        override fun close() = Unit
    }

    @Test fun thresholdRequiresSustainedChangingSamplesNotJustMicTicks() {
        val d = MissingSpeechDetector()
        repeat(80) { assertFalse(d.feed(ByteArray(4800))) }
        repeat(80) { assertFalse(d.feed(ByteArray(4800) { 72 })) }
        assertFalse(d.substantial)
        repeat(59) { assertFalse(d.feed(voice)) }
        assertTrue(d.feed(voice))
        assertTrue(d.substantial)
        assertFalse("autoTranscribe" in WireJson.encodeToString(settings))
    }

    @Test fun backupGetsEarlySpeechAndOnlyOneTranscriptSurvives() = runTest {
        val transport = Secondary()
        val captions = mutableListOf<TranscriptDelta>()
        val usage = mutableListOf<UsageSample>()
        val cb = VideoCallbacks({}, { captions += it }, { usage += it }, {})
        withVideoSpeechBackup(transport, connection, "test", settings, cb) { live ->
            repeat(59) { live.pcm!!.invoke(voice) }
            testScheduler.runCurrent()
            assertEquals(0, transport.starts)
            live.pcm!!.invoke(voice)
            testScheduler.runCurrent()
            assertEquals(listOf(raw, translated), captions)
            live.transcript(raw)
            live.transcript(translated)
            live.viewCaption(translated.copy(text = "出口"))
            repeat(5) { live.pcm!!.invoke(voice) }
        }
        assertEquals(1, transport.starts)
        assertEquals(65, transport.chunks)
        assertEquals(listOf("Hello.", "你好。", "出口"), captions.map { it.text })
        assertEquals(UsageKind.SOURCE, usage.single().kind)
    }

    @Test fun noBackupForSilenceNativeCaptionsFilterOrAnUnapprovedProvider() = runTest {
        for (scenario in listOf("quiet", "input", "output", "filter", "off", "foundry", "old")) {
            val transport = Secondary()
            val target = when (scenario) {
                "old" -> connection.copy(deployment = "gpt-live-1.1")
                "foundry" -> connection.copy(endpoint = "https://demo.openai.azure.com", provider = ModelProvider.FOUNDRY)
                else -> connection
            }
            val cb = VideoCallbacks({}, {}, {}, {})
            withVideoSpeechBackup(transport, target, "test", settings.copy(autoTranscribe = scenario != "off"), cb) { live ->
                when (scenario) {
                    "input" -> live.transcript(raw)
                    "output" -> live.transcript(translated)
                    "filter" -> live.notice("filtered")
                    "off", "old", "foundry" -> assertNull(live.pcm)
                }
                repeat(140) { live.pcm?.invoke(if (scenario == "quiet") ByteArray(4800) else voice) }
            }
            assertEquals(0, transport.starts, scenario)
        }
    }

    @Test fun briefSessionDrainsAtNormalStopButNotOnRevocation() = runTest {
        val cb = VideoCallbacks({}, {}, {}, {})
        val transport = Secondary()
        assertFailsWith<AudioCaptureFailure> {
            withVideoSpeechBackup(transport, connection, "test", settings, cb) { live ->
                repeat(20) { live.pcm!!.invoke(voice) }
                throw AudioCaptureFailure("stopped")
            }
        }
        assertEquals(0, transport.starts)
        withVideoSpeechBackup(transport, connection, "test", settings, cb) { live ->
            repeat(20) { live.pcm!!.invoke(voice) }
        }
        assertEquals(20, transport.chunks)
    }
}
