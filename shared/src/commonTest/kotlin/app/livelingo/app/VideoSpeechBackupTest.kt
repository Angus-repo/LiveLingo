package app.livelingo.app

import app.livelingo.core.*
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.flow.MutableStateFlow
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

    private inner class Secondary(private val filter: Boolean = false) : TranslationTransport {
        var starts = 0
        var chunks = 0
        var firstChunk: ByteArray? = null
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
                    firstChunk = chunk
                    if (filter) {
                        onNotice(TranslationNotice("filtered", FoundryDiagnostic("stream", "CONTENT_FILTER")))
                        return
                    }
                    onTranscript(raw)
                    onTranscript(translated)
                }
            }
            usage(UsageSample("voice", UsageKind.VOICE, seconds = chunks * 0.1))
        }
        override fun close() = Unit
    }

    @Test fun manualOnlyNeverReplaysEarlierAudioAndKeepsTheOriginalTimeline() = runTest {
        val off = settings.copy(autoTranscribe = false)
        val request = MutableStateFlow(false)
        val transport = Secondary()
        val captions = mutableListOf<TranscriptDelta>()
        val cb = VideoCallbacks({}, { captions += it }, {}, {}, manualBackup = request)
        val fresh = ByteArray(4_800)
        withVideoSpeechBackup(transport, connection, "test", off, cb) { live ->
            repeat(385) { live.pcm!!.invoke(voice) }
            testScheduler.runCurrent()
            assertEquals(0, transport.starts)
            assertEquals("manual", cb.stats.backupState)
            assertFalse(cb.stats.backupRequested)
            request.value = true
            live.pcm!!.invoke(fresh)
            testScheduler.runCurrent()
            repeat(5) { live.pcm!!.invoke(voice) }
        }
        assertSame(fresh, transport.firstChunk)
        assertEquals(6, transport.chunks)
        assertEquals(1, transport.starts)
        assertEquals(listOf(38_500L, 39_500L), captions.map { it.startMs })
        assertEquals(391, cb.stats.backupChunks)
        assertTrue(cb.stats.backupRequested)
        assertEquals("text", cb.stats.backupState)
        assertFalse(off.autoTranscribe)
    }

    @Test fun manualOnlyNeverLaunchesAtStopOrForAnUnsupportedConnection() = runTest {
        val off = settings.copy(autoTranscribe = false)
        for (target in listOf(connection, connection.copy(textDeployment = ""),
                connection.copy(provider = ModelProvider.FOUNDRY, endpoint = "https://demo.openai.azure.com"))) {
            val transport = Secondary()
            val cb = VideoCallbacks({}, {}, {}, {}, manualBackup = MutableStateFlow(target != connection))
            withVideoSpeechBackup(transport, target, "test", off, cb) { live ->
                if (target == connection) repeat(385) { live.pcm!!.invoke(voice) }
                else assertNull(live.pcm)
            }
            assertFalse(cb.stats.backupRequested)
            assertEquals(0, transport.starts)
        }
    }

    @Test fun manualWithAutoEnabledUsesBoundedPreRollEvenForQuietAudioAndStartsOnlyOnceAtThreshold() = runTest {
        for (quiet in listOf(true, false)) {
            val request = MutableStateFlow(false)
            val transport = Secondary()
            val captions = mutableListOf<TranscriptDelta>()
            val cb = VideoCallbacks({}, { captions += it }, {}, {}, manualBackup = request)
            val pcm = if (quiet) ByteArray(4_800) else voice
            withVideoSpeechBackup(transport, connection, "test", settings, cb) { live ->
                repeat(if (quiet) 99 else 59) { live.pcm!!.invoke(pcm) }
                request.value = true
                live.pcm!!.invoke(pcm)
                testScheduler.runCurrent()
                live.transcript(translated)
                live.viewCaption(translated.copy(text = "出口"))
            }
            assertEquals(1, transport.starts)
            assertEquals(if (quiet) 80 else 60, transport.chunks)
            assertEquals(if (quiet) 2_000L else 0L, captions.first().startMs)
            assertEquals(listOf("Hello.", "你好。", "出口"), captions.map { it.text })
            assertEquals(!quiet, cb.stats.backupEnergetic)
            assertTrue(cb.stats.backupRequested)
        }
    }

    @Test fun nativeCaptionFilterOrRevocationWinsWhileManualStartIsQueued() = runTest {
        for (scenario in listOf("input", "queued", "filter", "revoked")) {
            val request = MutableStateFlow(true)
            val transport = Secondary()
            val cb = VideoCallbacks({}, {}, {}, {}, manualBackup = request)
            withVideoSpeechBackup(transport, connection, "test", settings, cb) { live ->
                live.pcm!!.invoke(voice)
                when (scenario) {
                    "input" -> live.transcript(raw)
                    "queued" -> cb.stats.nativeOutput++
                    "filter" -> live.notice("filtered")
                    "revoked" -> live.stopping()
                }
                testScheduler.runCurrent()
                if (scenario == "queued") live.transcript(translated)
                repeat(70) { live.pcm!!.invoke(voice) }
            }
            assertEquals(0, transport.starts, scenario)
            if (scenario == "filter") assertEquals("blocked", cb.stats.backupState)
            if (scenario == "queued" || scenario == "input") assertEquals("native", cb.stats.backupState)
        }
    }

    @Test fun filteredBackupDoesNotRestartOnContinuedManualRequest() = runTest {
        val transport = Secondary(filter = true)
        val notices = mutableListOf<String>()
        val cb = VideoCallbacks({}, { fail("Unexpected subtitle") }, {}, { notices += it },
            manualBackup = MutableStateFlow(true))
        withVideoSpeechBackup(transport, connection, "test", settings, cb) { live ->
            live.pcm!!.invoke(voice)
            testScheduler.runCurrent()
            repeat(100) { live.pcm!!.invoke(voice) }
        }
        assertEquals(1, transport.starts)
        assertEquals(listOf("filtered"), notices)
        assertEquals("blocked", cb.stats.backupState)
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
