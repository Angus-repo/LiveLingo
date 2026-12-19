package app.livelingo.app

import app.livelingo.core.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class LiveVideoStreamTest {
    private val started = """{"type":"session.started","session":{"id":"test-session"}}"""
    private val input = """{"type":"session.input_transcript.delta","delta":"Hello","start_ms":100,"end_ms":500}"""
    private val output = """{"type":"session.output_transcript.delta","delta":"你好","start_ms":550,"end_ms":990}"""
    private val closed = """{"type":"session.closed","reason":"close_requested","usage":{"seconds":2.5}}"""

    private class Stream {
        val events = Channel<String>(Channel.UNLIMITED)
        val stop = CompletableDeferred<Unit>()
        var now = 0L
        val clock = VideoClock { now }
        val calls = mutableListOf<String>()
        val usage = mutableListOf<UsageSample>()
        val notices = mutableListOf<String>()
        val stats = VideoCaptionStats()
        suspend fun receive(onClose: () -> Unit = {}) {
            val callbacks = VideoCallbacks(
                ready = { calls += "ready" },
                transcript = { calls += "${it.channel}:${it.text}" },
                usage = { usage += it },
                notice = { notices += it },
                stats = stats,
            )
            receiveLiveVideo(events, stop, clock, callbacks,
                startSharing = { calls += "share"; clock.show() },
                sendClose = { calls += "close"; onClose() })
        }
    }

    @Test fun emptyAndUnrecognizedEventsAreCountedWithoutTheirContents() = runTest {
        val stream = Stream()
        stream.events.send(started)
        stream.events.send(input.replace("Hello", " "))
        stream.events.send("""{"type":"private-label","data":"private-value"}""")
        val job = launch { stream.receive { stream.events.trySend(closed) } }
        runCurrent()
        stream.stop.complete(Unit)
        job.join()
        val fields = stream.stats.transportFields()
        assertContains(fields, "events=4 ignored=1 usage_events=1 blank_deltas=1")
        assertFalse("private" in fields || "test-session" in fields)
    }

    @Test fun startsSharingOnceAfterReadyAndDrainsLastCaptionAfterStop() = runTest {
        val stream = Stream()
        val job = launch { stream.receive {
            stream.events.trySend(output).getOrThrow()
            stream.events.trySend(closed).getOrThrow()
        } }
        stream.events.send(input)
        runCurrent()
        assertTrue(stream.calls.isEmpty())
        stream.events.send(started)
        stream.events.send(started)
        stream.events.send(input)
        runCurrent()
        assertEquals(listOf("ready", "share", "INPUT:Hello"), stream.calls)
        stream.now = 2_000
        stream.stop.complete(Unit)
        job.join()
        assertEquals(listOf("ready", "share", "INPUT:Hello", "close", "OUTPUT:你好"), stream.calls)
        assertEquals(2.5, stream.usage.single { it.kind == UsageKind.VOICE && it.final && !it.estimated }.seconds)
        assertEquals(2.0, stream.usage.single { it.kind == UsageKind.VIDEO && it.final && it.estimated }.seconds)
    }

    @Test fun lateReadyAfterCancellationNeverStartsCaptureOrSavesCaptions() = runTest {
        val stream = Stream()
        stream.stop.complete(Unit)
        stream.events.send(started)
        stream.events.send(input)
        stream.events.send(closed)
        stream.receive()
        assertTrue(stream.calls.all { it == "close" })
        assertTrue(stream.usage.isEmpty())
    }

    @Test fun stopWithoutServerAcknowledgementDoesNotBillTheDrainWait() = runTest {
        val stream = Stream()
        stream.events.send(started)
        val job = launch { stream.receive { stream.now = 4_000 } }
        runCurrent()
        stream.now = 2_000
        stream.stop.complete(Unit)
        job.join()
        assertEquals(listOf("ready", "share", "close"), stream.calls)
        val finalUsage = stream.usage.filter { it.final }
        assertEquals(setOf(UsageKind.VOICE, UsageKind.VIDEO), finalUsage.map { it.kind }.toSet())
        assertTrue(finalUsage.all { it.estimated && it.seconds == 2.0 })
    }

    @Test fun rejectedOrMalformedStartupCannotStartCaptureOrLeakServerDetails() = runTest {
        val rejected = """{"type":"error","error":{"code":"invalid_request_error","message":"private-key private transcript"}}"""
        for ((message, code) in listOf(rejected to "PROVIDER_ERROR", "private malformed" to "PROTOCOL")) {
            val stream = Stream()
            stream.events.send(message)
            val failure = assertFailsWith<TranslationFailure> { stream.receive() }
            assertEquals(code, failure.diagnostic?.code)
            assertFalse("private" in failure.toString() + failure.diagnostic.toString())
            assertTrue(stream.calls.isEmpty() && stream.notices.isEmpty() && stream.usage.isEmpty())
        }
    }

    @Test fun filteredEventShowsSafeNoticeAndUnexpectedCloseKeepsPriorCaptions() = runTest {
        val stream = Stream()
        stream.events.send(started)
        stream.events.send("""{"type":"error","error":{"code":"content_filter","message":"private transcript"}}""")
        stream.events.send(output)
        stream.events.close()
        val failure = assertFailsWith<TranslationFailure> { stream.receive() }
        assertEquals("CONNECTION_CLOSED", failure.diagnostic?.code)
        assertFalse("private" in stream.notices.single())
        assertEquals(listOf("ready", "share", "OUTPUT:你好"), stream.calls)
    }

    @Test fun videoClockExcludesWaitingAndPausedIntervalsAndFreezesOnStop() {
        var now = 0L
        val clock = VideoClock { now }
        clock.show()
        assertTrue(clock.samples(null, false).isEmpty())
        now = 1_000
        clock.start()
        now = 1_500
        assertEquals(0.5, clock.samples(null, false).single().seconds)
        clock.show()
        now = 2_000
        clock.show()
        now = 3_000
        clock.hide()
        now = 4_000
        clock.hide()
        assertEquals(1.5, clock.samples(null, false).single { it.kind == UsageKind.VIDEO }.seconds)
        clock.show()
        now = 6_250
        clock.stop()
        now = 9_000
        clock.show()
        clock.stop()
        val samples = clock.samples(null, true)
        assertTrue(samples.all { it.estimated && it.final })
        assertEquals(5.25, samples.single { it.id == "voice" }.seconds)
        assertEquals(3.75, samples.single { it.id == "video" }.seconds)
        val reported = UsageSample("voice", UsageKind.VOICE, seconds = 3.0, final = true)
        assertEquals(3.0, clock.samples(reported, true).single { it.kind == UsageKind.VIDEO }.seconds)
    }

    @Test fun videoInstructionsUseSessionWideEventsAndPreserveText() {
        assertNotEquals(liveViewInstruction(true), liveViewInstruction(false))
        for (content in listOf(liveViewInstruction(true), liveViewInstruction(false), VIEW_OFF, TRANSLATE_VIEW, "文字\n\"quoted\"")) {
            val event = WireJson.parseToJsonElement(videoInstruction("evt-123", content)).jsonObject
            assertEquals("session.instructions.append", event.eventString("type"))
            assertEquals("evt-123", event.eventString("event_id"))
            assertEquals(JsonNull, event.getValue("delegation_id"))
            assertEquals(content, event.eventString("content"))
        }
    }

    @Test fun onlyLive12AndExplicitFoundryAliasesOfferVideo() {
        val azure = FoundryConnection("https://demo.openai.azure.com", GPT_LIVE_12_ID)
        val openai = azure.copy(endpoint = "https://api.openai.com", provider = ModelProvider.OPENAI)
        for (connection in listOf(azure, openai)) {
            assertTrue(connection.supportsVideo())
            for (id in listOf("", "gpt-live-1", "gpt-live-1.1", "gpt-realtime-translate", "gpt-live-transcribe"))
                assertFalse(connection.copy(deployment = id).supportsVideo())
            for (kind in SpeechModel.entries.filter { it != SpeechModel.GPT_LIVE })
                assertFalse(connection.copy(speechModel = kind).supportsVideo())
        }
        assertTrue(azure.copy(deployment = "my-live-deployment").supportsVideo())
        assertFalse(openai.copy(deployment = "my-live-deployment").supportsVideo())
    }
}
