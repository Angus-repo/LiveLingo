package app.livelingo.app

import app.livelingo.core.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class VideoSpeechTest {
    private class Session(val feed: suspend (VideoCallbacks) -> Unit) : LiveVideo {
        override val status = MutableStateFlow(LiveVideoStatus())
        override suspend fun run(request: LiveVideoRequest, connection: FoundryConnection, key: String,
                                 settings: SessionSettings, callbacks: VideoCallbacks) = feed(callbacks)
        override fun stop() = Unit
        override fun pauseSharing() = Unit
        override fun resumeSharing() = Unit
        override fun switchCamera() = Unit
        override fun translateView() = Unit
        @androidx.compose.runtime.Composable override fun Preview(modifier: androidx.compose.ui.Modifier) = Unit
    }
    private val request = LiveVideoRequest(LiveVideoSource.CAMERA, false)
    private val connection = FoundryConnection("https://demo.openai.azure.com", GPT_LIVE_12_ID, textDeployment = "translator")
    private val input = TranscriptDelta(TranscriptChannel.INPUT, "Wait.", 10, 220)
    private val native = TranscriptDelta(TranscriptChannel.OUTPUT, "請稍候。", 520, 960)

    @Test fun speechRepairDuringCameraDoesNotSuppressIndependentViewResults() = runTest {
        val results = mutableListOf<TranscriptDelta>()
        val calls = mutableListOf<String>()
        val listener = VideoCallbacks({}, { results += it }, {}, {})
        val video = Session { live ->
            live.transcript(input)
            live.viewCaption(native.copy(text = live.translateView!!.invoke("Exit"), startMs = 420))
            advanceTimeBy(2_501)
            runCurrent()
            assertEquals(listOf("出口", "請稍候。"), results.filter { it.channel == TranscriptChannel.OUTPUT }.map { it.text })
            live.transcript(native)
            live.viewCaption(native.copy(text = "入口"))
        }
        video.runCaptioned(request, connection, "test", SessionSettings(), listener) {
            TextTranslator { _, _, _, text, _ -> calls += text; if (text == "Exit") "出口" else "請稍候。" }
        }
        assertEquals(listOf("Exit", "Wait."), calls)
        assertEquals(listOf("出口", "請稍候。", "入口"), results.filter { it.channel == TranscriptChannel.OUTPUT }.map { it.text })
        assertEquals(1, listener.stats.repaired)
        assertEquals(1, listener.stats.nativeInput)
        assertEquals(1, listener.stats.nativeOutput)
    }

    @Test fun nativeVideoSpeechStaysLiveWhenTextModelIsAbsentOrNotNeeded() = runTest {
        for (name in listOf("", "translator")) {
            val results = mutableListOf<TranscriptDelta>()
            val video = Session { live ->
                assertEquals(name.isBlank(), live.translateView == null)
                live.transcript(input)
                live.transcript(native)
                advanceTimeBy(3_000)
                live.transcript(input.copy(text = "你好"))
                live.transcript(native.copy(text = "你好"))
            }
            video.runCaptioned(request, connection.copy(textDeployment = name), "test", SessionSettings(),
                VideoCallbacks({}, { results += it }, {}, {})) { error("native speech should not open a text connection") }
            assertEquals(listOf("請稍候。", "你好"), results.filter { it.channel == TranscriptChannel.OUTPUT }.map { it.text })
            assertEquals(2, results.count { it.channel == TranscriptChannel.INPUT })
        }
    }

    @Test fun alreadyChineseCameraInputIsDisplayedLocallyWhenVoiceIsSilent() = runTest {
        val results = mutableListOf<TranscriptDelta>()
        val video = Session { live ->
            live.transcript(input.copy(text = "台湾。"))
            advanceTimeBy(2_501)
            runCurrent()
            assertTrue(results.any { it.channel == TranscriptChannel.OUTPUT && it.text == "台灣。" && !it.previewOnly })
        }
        video.runCaptioned(request, connection, "test", SessionSettings(), VideoCallbacks({}, { results += it }, {}, {})) {
            error("same-language conversion should stay local")
        }
    }
}
