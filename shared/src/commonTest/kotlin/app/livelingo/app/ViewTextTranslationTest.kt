package app.livelingo.app

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class ViewTextTranslationTest {
    private class View(automatic: Boolean = false, source: LiveVideoSource = LiveVideoSource.CAMERA) {
        var frame = "Open daily"
        var read: suspend () -> String = { frame }
        var translate: suspend (String) -> String = { "每天營業" }
        val stats = VideoCaptionStats()
        val requests = mutableListOf<String>()
        val captions = mutableListOf<String>()
        val statuses = mutableListOf<Pair<Boolean, String>>()
        val reader = ViewTextTranslation(
            LiveVideoRequest(source, automatic), stats,
            read = { read() },
            translate = { requests += it; translate(it) },
            publish = { captions += it },
            status = { busy, message -> statuses += busy to message },
        )
    }

    private fun TestScope.elapse(ms: Long) {
        advanceTimeBy(ms)
        runCurrent()
    }

    @Test fun manualTapReadsOneFreshFrameWithoutSpeechOrAutoMode() = runTest {
        val view = View()
        backgroundScope.launch { view.reader.run() }
        elapse(30_000)
        assertEquals(0, view.stats.reads)
        view.frame = "  Open daily  "
        view.reader.requestNow()
        runCurrent()
        assertEquals(listOf("Open daily"), view.requests)
        assertEquals(listOf("每天營業"), view.captions)
        assertTrue(view.statuses.first().first)
        assertFalse(view.statuses.last().first)
        elapse(30_000)
        assertEquals(1, view.stats.reads)
        assertEquals(1, view.stats.translated)
        assertFalse("Open daily" in view.stats.fields())
        assertFalse("每天營業" in view.stats.fields())
    }

    @Test fun autoWaitsForStableTextAndPacesNewFramesWithoutRetranslatingWhitespaceChanges() = runTest {
        val view = View(automatic = true)
        backgroundScope.launch { view.reader.run() }
        elapse(650)
        assertEquals(1, view.stats.reads)
        assertTrue(view.requests.isEmpty())
        view.frame = "Open today"
        elapse(750)
        assertTrue(view.requests.isEmpty())
        view.frame = "Open\ntoday"
        elapse(750)
        assertEquals(listOf("Open\ntoday"), view.requests)
        elapse(3_999)
        assertEquals(3, view.stats.reads)
        view.frame = "Open   today"
        elapse(1)
        assertEquals(4, view.stats.reads)
        assertEquals(1, view.requests.size)
        view.frame = "Closed"
        elapse(1_600)
        assertEquals(1, view.requests.size)
        elapse(750)
        assertEquals(listOf("Open\ntoday", "Closed"), view.requests)
        assertEquals(2, view.stats.translated)
    }

    @Test fun stoppingWhileTranslatingDiscardsLateResultsWithoutReportingErrors() = runTest {
        val view = View()
        val reply = CompletableDeferred<String>()
        view.translate = { reply.await() }
        val job = backgroundScope.launch { view.reader.run() }
        view.reader.requestNow()
        runCurrent()
        assertEquals(1, view.requests.size)
        job.cancelAndJoin()
        reply.complete("過期譯文")
        runCurrent()
        assertTrue(view.captions.isEmpty())
        assertEquals(0, view.stats.translated)
        assertEquals(0, view.stats.failed)
    }

    @Test fun blankFramesAndReaderFailuresNeverSendRequestsAndCanBeRetried() = runTest {
        val view = View()
        backgroundScope.launch { view.reader.run() }
        for (blank in listOf("  ", "。…！")) {
            view.frame = blank
            view.reader.requestNow()
            runCurrent()
            assertFalse(view.statuses.last().first)
        }
        view.read = { throw AudioCaptureFailure("secret screenshot metadata") }
        view.reader.requestNow()
        runCurrent()
        assertEquals(1, view.stats.failed)
        assertFalse(view.statuses.last().first)
        assertFalse(view.statuses.any { "secret" in it.second })
        assertEquals(0, view.stats.recognized)
        assertTrue(view.requests.isEmpty() && view.captions.isEmpty())
        view.read = { "Open daily" }
        view.reader.requestNow()
        runCurrent()
        assertEquals(listOf("每天營業"), view.captions)
    }

    @Test fun failingTranslationPausesAutomaticRequestsUntilSuccessfulManualRetry() = runTest {
        val view = View(automatic = true)
        view.translate = { error("private provider details") }
        backgroundScope.launch { view.reader.run() }
        elapse(60_000)
        assertEquals(1, view.requests.size)
        assertEquals(1, view.stats.failed)
        assertTrue(view.captions.isEmpty())
        assertFalse(view.statuses.last().first)
        assertFalse(view.statuses.any { "private" in it.second })
        view.translate = { "每天營業" }
        view.reader.requestNow()
        runCurrent()
        assertEquals(listOf("每天營業"), view.captions)
        val before = view.stats.reads
        elapse(4_000)
        assertEquals(before + 1, view.stats.reads)
        assertEquals(2, view.requests.size)
    }

    @Test fun screenShareRejectsTheAppsOwnControlsAndCaptionsEvenOnExplicitRequests() = runTest {
        val view = View(automatic = true, source = LiveVideoSource.SCREEN)
        backgroundScope.launch { view.reader.run() }
        for (own in listOf("停止 分享\n翻譯畫面\nPrevious caption", "LiveLingo\n停止並 儲存\nPrevious caption")) {
            view.frame = own
            view.reader.requestNow()
            elapse(4_000)
            assertTrue(view.requests.isEmpty())
            assertFalse(view.statuses.last().first)
        }
        view.frame = "External document"
        view.reader.requestNow()
        runCurrent()
        assertEquals(listOf("External document"), view.requests)
    }
}
