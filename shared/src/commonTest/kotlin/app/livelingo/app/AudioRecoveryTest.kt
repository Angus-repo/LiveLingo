@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package app.livelingo.app

import app.livelingo.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.*

class AudioRecoveryTest {
    private val connection = FoundryConnection("https://example.openai.azure.com")
    private val settings = SessionSettings()
    private val live12 = FoundryConnection("https://api.openai.com", GPT_LIVE_12_ID, ModelProvider.OPENAI,
        textDeployment = "gpt-6-luna")
    private val automatic = SessionSettings(provider = ModelProvider.OPENAI, autoTranscribe = true)

    @Test fun interruptedManualDrainAllowsANewTapWithoutRepeatingTheFirstOne() = runTest {
        val journal = AudioJournal(RecoveryStorage(), "retry", live12, StandardTestDispatcher(testScheduler))
        val capture = Channel<ByteArray>(Channel.UNLIMITED)
        capture.send(byteArrayOf(1, 0))
        val request = MutableStateFlow(false)
        var attempts = 0
        var interruptions = 0
        var switches = 0
        val transport = ScriptTransport { audio, ready, transcript, _ ->
            ready()
            attempts++
            if (attempts <= 2) {
                assertFalse(request.value)
                assertEquals(1, audio.receive().first().toInt())
                request.value = true
                for (extra in audio) fail("Unexpected frame during drain")
                if (attempts == 1)
                    throw TranslationFailure("disconnected", FoundryDiagnostic(FoundryStages.STOP, "CONNECTION_CLOSED"))
                capture.close()
            } else {
                assertEquals(1, audio.receive().first().toInt())
                for (extra in audio) fail("Unexpected additional audio")
                transcript(TranscriptDelta(TranscriptChannel.INPUT, "recovered", 0, 100))
            }
        }
        withTimeout(2_000) {
            RecoveringTranslationSession(journal, transport, retryDelayMillis = 1).run("key",
                automatic.copy(autoTranscribe = false), capture, {}, { _, _, _, _, _ -> }, {},
                { _, _ -> assertFalse(request.value) }, {}, { true }, { "id" }, { capture.close() },
                onSpeechBackup = { switches++ }, manualBackup = request, onManualInterrupted = { interruptions++ })
        }
        assertEquals(1, interruptions)
        assertEquals(1, switches)
        assertEquals(3, attempts)
        assertEquals(0L, journal.state.pendingChunks)
    }

    @Test fun manualBackupDrainsWhileCaptureIsIdleAndOnlyReplaysUnconfirmedAudio() = runTest {
        val journal = AudioJournal(RecoveryStorage(), "manual", live12, StandardTestDispatcher(testScheduler))
        val request = MutableStateFlow(false)
        val capture = Channel<ByteArray>(Channel.UNLIMITED)
        fun frame(index: Int) = ByteArray(4800) { index.toByte() }
        for (i in 1..3) capture.send(frame(i))
        val received = mutableListOf<List<Int>>()
        val usage = mutableListOf<UsageKind>()
        var switches = 0
        var offset = -1L
        val transport = ScriptTransport { audio, ready, transcript, _ ->
            ready()
            val frames = mutableListOf<Int>()
            received.add(frames)
            for (chunk in audio) {
                frames += chunk[0].toInt()
                if (received.size == 2) request.value = true
            }
            when (received.size) {
                1 -> assertEquals(listOf(1, 2), frames) // Quiet first window was already confirmed.
                2 -> {
                    assertEquals(0, switches) // Wait for the full native drain before switching.
                    capture.send(frame(4))
                    capture.close()
                }
                3 -> transcript(TranscriptDelta(TranscriptChannel.OUTPUT, "補回", 0, 100))
                else -> fail("Unexpected extra switch")
            }
        }
        withTimeout(2_000) {
            RecoveringTranslationSession(journal, transport, windowBytes = 9600).run("key",
                automatic.copy(autoTranscribe = false), capture, {},
                { _, _, events, checkpoint, _ ->
                    if (checkpoint != null && events.isNotEmpty()) offset = events.single().startMs
                }, {}, { _, _ -> fail("Unexpected retry") }, { usage += it.kind }, { false },
                { "attempt-${received.size}" }, { capture.close() },
                onSpeechBackup = { switches++ }, manualBackup = request)
        }
        assertEquals(1, switches)
        assertEquals(listOf(listOf(1, 2), listOf(3), listOf(3, 4)), received)
        assertEquals(listOf(UsageKind.VOICE, UsageKind.VOICE, UsageKind.SOURCE), usage)
        assertEquals(200L, offset)
        assertEquals(0L, journal.state.pendingChunks)
        assertEquals(live12, journal.state.connection)
    }

    @Test fun finalCaptionOrFilterCancelsManualSwitchWithoutAffectingSubsequentAudio() = runTest {
        for (filtered in listOf(false, true)) {
            val journal = AudioJournal(RecoveryStorage(), "race", live12, StandardTestDispatcher(testScheduler))
            val capture = Channel<ByteArray>(Channel.UNLIMITED)
            capture.send(byteArrayOf(1, 0))
            val request = MutableStateFlow(false)
            val received = mutableListOf<List<Int>>()
            val transport = ScriptTransport { audio, ready, transcript, notice ->
                ready()
                val frames = mutableListOf<Int>()
                received.add(frames)
                for (chunk in audio) {
                    frames += chunk.first().toInt()
                    request.value = true
                }
                if (received.size == 1) {
                    if (filtered) notice(TranslationNotice("filtered", FoundryDiagnostic(FoundryStages.STOP, "CONTENT_FILTER")))
                    else transcript(TranscriptDelta(TranscriptChannel.INPUT, "late text", 1, 100))
                    capture.send(byteArrayOf(2, 0))
                    capture.send(byteArrayOf(3, 0))
                    capture.close()
                }
            }
            withTimeout(2_000) {
                RecoveringTranslationSession(journal, transport).run("key", automatic.copy(autoTranscribe = false),
                    capture, {}, { _, _, _, _, _ -> }, {}, { _, _ -> fail() }, {}, { true }, { "id" }, { capture.close() },
                    onSpeechBackup = { fail("Late native event must disarm manual recovery") }, manualBackup = request)
            }
            assertEquals(listOf(listOf(1), listOf(2, 3)), received)
            assertEquals(filtered, journal.state.blocked)
        }
    }

    @Test fun normalStopWithoutConsentAndIneligibleSessionsNeverUseManualBackup() = runTest {
        for (scenario in listOf("off", "foundry", "old", "missing-text", "recovery")) {
            val target = when (scenario) {
                "foundry" -> live12.copy(endpoint = connection.endpoint, provider = ModelProvider.FOUNDRY)
                "old" -> live12.copy(deployment = "gpt-live-1.1")
                "missing-text" -> live12.copy(textDeployment = "")
                else -> live12
            }
            val journal = AudioJournal(RecoveryStorage(), "manual", target, StandardTestDispatcher(testScheduler))
            val capture = Channel<ByteArray>(Channel.UNLIMITED)
            capture.send(byteArrayOf(1, 0))
            capture.send(byteArrayOf(2, 0))
            capture.close()
            var calls = 0
            val transport = ScriptTransport { audio, ready, _, _ ->
                calls++
                ready()
                for (ignored in audio) Unit
            }
            RecoveringTranslationSession(journal, transport).run("key",
                SessionSettings(provider = target.provider, autoTranscribe = false), capture, {},
                { _, _, _, _, _ -> }, {}, { _, _ -> fail() }, {}, { false }, { "id" }, {},
                recoverDeferred = scenario == "recovery", onSpeechBackup = { fail(scenario) },
                manualBackup = MutableStateFlow(scenario != "off"))
            assertEquals(1, calls, scenario)
            assertEquals(0L, journal.state.pendingChunks)
        }
    }

    @Test fun speechBackupReplaysOnlyMissingAudioAfterStopAndKeepsTheNewModelForFollowingWindows() = runTest {
        val journal = AudioJournal(RecoveryStorage(), "no-text", live12, StandardTestDispatcher(testScheduler))
        val capture = Channel<ByteArray>(Channel.UNLIMITED)
        repeat(3) { index -> capture.trySend(ByteArray(4800) { index.toByte() }) }
        capture.close()
        val inputs = mutableListOf<Int>()
        val usage = mutableListOf<UsageSample>()
        val starts = mutableListOf<Long>()
        var switches = 0
        var sequence = 0
        val delegate = ScriptTransport { audio, ready, send, _ ->
            ready()
            val bytes = audio.receive()
            inputs += bytes[0].toInt()
            for (unused in audio) fail("unexpected second frame")
            if (inputs.size == 2)
                throw TranslationFailure("no text", FoundryDiagnostic(FoundryStages.STOP, "NO_TRANSCRIPT"))
            send(TranscriptDelta(TranscriptChannel.OUTPUT, "字幕", 0, 100))
        }
        val transport = object : TranslationTransport by delegate {
            override suspend fun run(connection: FoundryConnection, apiKey: String, settings: SessionSettings,
                audio: ReceiveChannel<ByteArray>, onReady: suspend () -> Unit, onTranscript: suspend (TranscriptDelta) -> Unit,
                onNotice: suspend (TranslationNotice) -> Unit) {
                val expected = if (inputs.size < 2) live12 else live12.asTranscriber()
                assertEquals(expected, connection)
                assertEquals(expected.speechModel, settings.speechModel)
                assertEquals(inputs.size < 2, settings.autoTranscribe)
                delegate.run(connection, apiKey, settings, audio, onReady, onTranscript, onNotice)
            }
        }
        RecoveringTranslationSession(journal, transport, windowBytes = 4800).run("key", automatic, capture, {},
            { _, _, events, checkpoint, _ -> if (checkpoint != null) starts += events.single().startMs },
            {}, { _, _ -> fail("unexpected retry") }, { usage += it }, { false }, { "${sequence++}" }, {},
            onSpeechBackup = { switches++ })
        assertEquals(1, switches)
        assertEquals(listOf(0, 1, 1, 2), inputs)
        assertEquals(listOf(0L, 100L, 200L), starts)
        assertEquals(listOf(UsageKind.VOICE, UsageKind.VOICE, UsageKind.SOURCE, UsageKind.SOURCE), usage.map { it.kind })
        assertEquals(4, usage.map { it.id }.distinct().size)
        assertEquals(0L, journal.state.pendingChunks)
        assertEquals(live12, journal.state.connection)
    }

    @Test fun emptyOrOfflineBackupNeverRetriesAndLeavesUnacknowledgedAudioAvailable() = runTest {
        for (offline in listOf(false, true)) {
            val storage = RecoveryStorage()
            val journal = AudioJournal(storage, "no-text", live12, StandardTestDispatcher(testScheduler))
            val chunk = byteArrayOf(1, 2)
            val capture = Channel<ByteArray>(1).also { it.trySend(chunk); it.close() }
            var calls = 0
            val transport = ScriptTransport { audio, ready, _, _ ->
                ready()
                assertContentEquals(chunk, audio.receive())
                if (++calls == 1)
                    throw TranslationFailure("no text", FoundryDiagnostic(FoundryStages.STREAM, "NO_TRANSCRIPT"))
                if (offline) throw TranslationFailure("offline", FoundryDiagnostic(FoundryStages.HANDSHAKE, "CONNECT"))
                for (unused in audio) fail("unexpected frame")
            }
            val problem = assertFailsWith<TranslationFailure> {
                RecoveringTranslationSession(journal, transport).run("key", automatic, capture,
                    {}, { _, _, _, _, _ -> fail("unsuccessful backup must not acknowledge PCM") },
                    {}, { _, _ -> fail("unexpected retry") }, {}, { true }, { "try-$calls" }, {})
            }
            assertEquals(if (offline) "CONNECT" else "NO_TRANSCRIPT", problem.diagnostic?.code)
            assertEquals(2, calls)
            val saved = AudioJournal(storage, "no-text", live12, StandardTestDispatcher(testScheduler))
            assertEquals(1L, saved.state.pendingChunks)
            assertContentEquals(chunk, saved.read(0))
        }
    }

    @Test fun missingTextCannotReplayFilteredOrOptedOutSpeech() = runTest {
        for (filtered in listOf(false, true)) {
            val journal = AudioJournal(RecoveryStorage(), "filtered", live12, StandardTestDispatcher(testScheduler))
            val capture = Channel<ByteArray>(1).also { it.trySend(byteArrayOf(1, 2)); it.close() }
            var attempts = 0
            val transport = ScriptTransport { audio, ready, _, notice ->
                attempts++
                ready()
                audio.receive()
                if (filtered) notice(TranslationNotice("filtered", FoundryDiagnostic(FoundryStages.STREAM, "CONTENT_FILTER")))
                throw TranslationFailure("no text", FoundryDiagnostic(FoundryStages.STREAM, "NO_TRANSCRIPT"))
            }
            assertFailsWith<TranslationFailure> {
                RecoveringTranslationSession(journal, transport).run("key", automatic.copy(autoTranscribe = filtered),
                    capture, {}, { _, _, _, _, _ -> }, {}, { _, _ -> fail() }, {}, { true }, { "id" }, {},
                    onSpeechBackup = { fail("backup must not start") })
            }
            assertEquals(1, attempts)
            assertEquals(filtered, journal.state.blocked)
        }
    }

    @Test fun timeoutReplaysSentAndUnsentAudioAndRetainsCaptureDuringBackoff() = runTest {
        val storage = RecoveryStorage()
        val journal = AudioJournal(storage, "meeting", connection, StandardTestDispatcher(testScheduler))
        val capture = Channel<ByteArray>(Channel.UNLIMITED)
        val received = mutableListOf<List<Byte>>()
        val snapshots = mutableListOf<Pair<Boolean, String>>()
        var attempts = 0
        var stopped = false
        val transport = ScriptTransport { audio, ready, transcript, _ ->
            val attempt = attempts++
            ready()
            if (attempt == 0) {
                val chunk = audio.receive()
                assertTrue(storage.values.keys.any { it.startsWith("pcm_") }, "persist before send")
                received += chunk.toList()
                transcript(TranscriptDelta(TranscriptChannel.INPUT, "partial", 0, 100))
                throw TranslationFailure("timeout", FoundryDiagnostic(FoundryStages.STREAM, "TIMEOUT"))
            }
            val bytes = mutableListOf<Byte>()
            for (chunk in audio) bytes += chunk.toList()
            received += bytes
            transcript(TranscriptDelta(TranscriptChannel.INPUT, "complete", 0, 300))
        }
        capture.send(byteArrayOf(1, 2))
        RecoveringTranslationSession(journal, transport, retryDelayMillis = 10).run("key", settings, capture,
            {}, { _, _, events, _, publish -> snapshots += publish to events.joinToString("") { it.text } }, {},
            { count, _ ->
                assertEquals(1, count)
                capture.send(byteArrayOf(3, 4)) // Recording continues while no socket exists.
                capture.send(byteArrayOf(5, 6))
                capture.close()
            }, {}, { true }, { "attempt-$attempts" }, { stopped = true; capture.close() })
        assertEquals(listOf<Byte>(1, 2, 3, 4, 5, 6), received.last())
        assertTrue(snapshots.contains(false to "complete")) // Incomplete retry does not erase old captions.
        assertEquals(true to "complete", snapshots.last())
        assertEquals(journal.state.next, journal.state.committed)
        assertFalse(storage.values.keys.any { it.startsWith("pcm_") })
        assertTrue(stopped)
    }

    @Test fun successfulWindowsAdvanceOffsetsAndDoNotReplayEarlierAudio() = runTest {
        val storage = RecoveryStorage()
        val journal = AudioJournal(storage, "windows", connection, StandardTestDispatcher(testScheduler))
        val capture = Channel<ByteArray>(Channel.UNLIMITED)
        repeat(3) { capture.send(ByteArray(4800) { it.toByte() }) }
        capture.close()
        val segments = mutableListOf<Long>()
        val starts = mutableListOf<Long>()
        val sent = mutableListOf<Int>()
        val usage = mutableListOf<UsageSample>()
        val transport = ScriptTransport { audio, ready, transcript, _ ->
            ready()
            var size = 0
            for (bytes in audio) size += bytes.size
            sent += size
            transcript(TranscriptDelta(TranscriptChannel.INPUT, "word", 0, 100))
        }
        var seq = 0
        RecoveringTranslationSession(journal, transport, windowBytes = 4800).run("key", settings, capture,
            {}, { segment, _, events, complete, _ -> if (complete != null) { segments += segment; starts += events.single().startMs } }, {},
            { _, _ -> fail("Healthy rollover should not back off") }, { usage += it }, { true }, { "${seq++}" }, {})
        assertEquals(listOf(4800, 4800, 4800), sent)
        assertEquals(listOf(0L, 1L, 2L), segments)
        assertEquals(listOf(0L, 100L, 200L), starts)
        assertEquals(3, usage.map { it.id }.distinct().size)
    }

    @Test fun healthyRolloverShowsNewAudioWhileCatchingUpBeforeItsCheckpoint() = runTest {
        val journal = AudioJournal(RecoveryStorage(), "backlog", connection, StandardTestDispatcher(testScheduler))
        val capture = Channel<ByteArray>(Channel.UNLIMITED)
        repeat(8) { capture.trySend(ByteArray(48_000)) }
        capture.close()
        var windows = 0
        val visible = mutableListOf<Long>()
        val drafts = mutableListOf<Long>()
        val transport = ScriptTransport { audio, ready, transcript, _ ->
            ready()
            for (chunk in audio) {
                val line = TranscriptDelta(TranscriptChannel.OUTPUT, "現在", 0, 100)
                transcript(line.copy(voiceSlot = 0, previewOnly = true))
                transcript(line.copy(voiceSlot = 0))
                if (windows == 1) {
                    assertEquals(1000L, drafts.last())
                    assertEquals(1000L, visible.last())
                }
            }
        }
        RecoveringTranslationSession(journal, transport, windowBytes = 48_000).run("key", settings, capture,
            {}, { _, _, events, checkpoint, publish ->
                if (checkpoint != null) windows++ else if (publish) visible += events.last().startMs
            }, {}, { _, _ -> fail("Healthy rollover") }, {}, { true }, { "attempt" }, {},
            onVoicePreview = { drafts += it.startMs })
        assertEquals(8, windows)
        assertEquals(8, drafts.size)
    }

    @Test fun liveGptMeetingCrossesSlowRolloversWithoutBurstRejectionsOrGrowingLag() = runTest {
        val journal = AudioJournal(RecoveryStorage(), "live", connection, StandardTestDispatcher(testScheduler))
        val capture = Channel<ByteArray>(Channel.UNLIMITED)
        val captureStarted = CompletableDeferred<Unit>()
        val frames = 3_850 // 6 minutes 25 seconds, crossing the reported four-minute failure point.
        launch {
            captureStarted.await()
            repeat(frames) { index ->
                delay(100)
                val pcm = ByteArray(4800)
                pcm[0] = index.toByte()
                pcm[1] = (index ushr 8).toByte()
                capture.send(pcm)
            }
            capture.close()
        }
        var packetCount = 0
        var windowCount = 0
        val checkpointSizes = mutableListOf<Long>()
        val visibleCaptions = mutableSetOf<Long>()
        val transport = KtorFoundryTransport(FoundrySocketFactory { _, _ ->
            val window = ++windowCount
            if (window > 1) delay(if (window == 3) 4_400 else 2_000)
            object : FoundrySocket {
                var previousAppend = -1L
                val replies = Channel<String>(Channel.UNLIMITED)
                override suspend fun send(payload: String) {
                    when {
                        "session.start" in payload -> replies.send("""{"type":"session.started","session":{"id":"live"}}""")
                        "session.close" in payload -> {
                            // More than five seconds of new PCM accumulates during the first drain.
                            delay(if (window == 1) 5_300 else 1_100)
                            replies.send("""{"type":"session.closed","reason":"close_requested"}""")
                        }
                        else -> {
                            if (packetCount == 1350) delay(800) // Temporary socket backpressure.
                            val now = testScheduler.currentTime
                            if (previousAppend >= 0 && now - previousAppend < 90) {
                                replies.send("""{"type":"error","error":{"type":"invalid_request_error","param":"audio"}}""")
                                return
                            }
                            previousAppend = now
                            val data = WireJson.parseToJsonElement(payload).jsonObject.getValue("audio").jsonPrimitive.content
                            val pcm = kotlin.io.encoding.Base64.decode(data)
                            assertEquals(packetCount, (pcm[0].toInt() and 255) + ((pcm[1].toInt() and 255) shl 8))
                            if (packetCount++ % 1200 == 0) {
                                replies.send("""{"type":"session.output_transcript.delta","delta":"字幕","start_ms":0,"end_ms":100}""")
                            }
                        }
                    }
                }
                override suspend fun receive() = replies.receive()
                override suspend fun close() = Unit
                override fun cancel() { replies.cancel() }
            }
        }, sendClock = testScheduler.timeSource)
        RecoveringTranslationSession(journal, transport).run("test", settings, capture,
            onReady = { captureStarted.complete(Unit) }, onSnapshot = { segment, _, events, checkpoint, publish ->
                if (checkpoint != null) checkpointSizes += checkpoint.end - segment
                else if (publish && events.isNotEmpty()) visibleCaptions += segment
            }, onNotice = {}, onRetry = { _, _ -> fail("Provider rejected a burst of audio") },
            onUsage = {}, allowRetry = { true }, attemptId = { "window-$windowCount" }, stopCapture = { capture.close() })
        assertEquals(4, windowCount)
        assertEquals(listOf(1200L, 1200L, 1200L, 250L), checkpointSizes)
        assertEquals(setOf(0L, 1200L, 2400L, 3600L), visibleCaptions)
        assertEquals(frames, packetCount)
        assertTrue(testScheduler.currentTime <= frames * 100L + 8_000, "Rollover lag accumulated")
        assertEquals(0L, journal.state.pendingChunks)
    }

    @Test fun rejectedWindowWithoutEarlierCaptionsPublishesDuringItsRetry() = runTest {
        val journal = AudioJournal(RecoveryStorage(), "empty-retry", connection, StandardTestDispatcher(testScheduler))
        val capture = Channel<ByteArray>(1).also { it.trySend(ByteArray(4800)); it.close() }
        var attempts = 0
        var preview = false
        var partial = false
        val transport = ScriptTransport { audio, ready, transcript, _ ->
            ready()
            for (chunk in audio) Unit
            if (++attempts == 1) throw TranslationFailure("rejected", FoundryDiagnostic(FoundryStages.STOP,
                "PROVIDER_ERROR", 101, providerType = "invalid_request_error", providerParam = "audio"))
            val line = TranscriptDelta(TranscriptChannel.OUTPUT, "繼續翻譯", 0, 100)
            transcript(line.copy(voiceSlot = 0, previewOnly = true))
            transcript(line)
            assertTrue(preview && partial, "Subtitle should be visible before the checkpoint")
        }
        RecoveringTranslationSession(journal, transport).run("test", settings, capture,
            {}, { _, _, _, checkpoint, publish -> if (checkpoint == null) partial = publish }, {}, { _, _ -> }, {},
            { true }, { "retry" }, {}, onVoicePreview = { preview = true })
        assertEquals(2, attempts)
        assertEquals(0L, journal.state.pendingChunks)
    }

    @Test fun overlappingSourceAndTranslationAfterRolloverPublishDurablePrefixesInOrder() = runTest {
        val storage = RecoveryStorage()
        val journal = AudioJournal(storage, "overlap", connection, StandardTestDispatcher(testScheduler))
        val capture = Channel<ByteArray>(Channel.UNLIMITED)
        repeat(3) { capture.trySend(ByteArray(4800)) }
        capture.close()
        val firstPublishing = CompletableDeferred<Unit>()
        val releasePublish = CompletableDeferred<Unit>()
        val partials = mutableListOf<List<TranscriptDelta>>()
        val windows = mutableListOf<AudioWindowCheckpoint>()
        val input = TranscriptDelta(TranscriptChannel.INPUT, "source", 1, 90)
        val output = TranscriptDelta(TranscriptChannel.OUTPUT, "translation", 2, 91)
        var attempts = 0
        val transport = ScriptTransport { audio, ready, transcript, _ ->
            ready()
            for (chunk in audio) assertEquals(4800, chunk.size)
            if (++attempts == 3) coroutineScope {
                // Both producers enter before the first draft's IO dispatcher gets to run.
                launch(start = CoroutineStart.UNDISPATCHED) { transcript(input) }
                launch(start = CoroutineStart.UNDISPATCHED) { transcript(output) }
            }
        }
        val session = launch {
            RecoveringTranslationSession(journal, transport, windowBytes = 4800).run("key", settings, capture,
                onReady = {}, onSnapshot = { _, _, events, checkpoint, _ ->
                    if (checkpoint == null) {
                        if (firstPublishing.complete(Unit)) releasePublish.await()
                        partials += events
                    } else {
                        windows += checkpoint
                        if (windows.size == 3) assertEquals(partials.last(), events)
                    }
                }, onNotice = {}, onRetry = { _, _ -> fail("Local caption writes should not reconnect") },
                onUsage = {}, allowRetry = { true }, attemptId = { "attempt" }, stopCapture = {})
        }
        firstPublishing.await()
        runCurrent()
        // Capture the durable state before unblocking the first UI/record write.
        val draft = WireJson.decodeFromString<List<TranscriptDelta>>(storage.values.getValue("audio_draft_overlap"))
        val earlyPublications = partials.size
        val previouslyCommitted = journal.state.committed
        releasePublish.complete(Unit)
        session.join()
        val shiftedInput = input.copy(startMs = 201, endMs = 290)
        val shiftedOutput = output.copy(startMs = 202, endMs = 291)
        assertEquals(listOf(shiftedInput), draft)
        assertEquals(0, earlyPublications)
        assertEquals(2L, previouslyCommitted)
        assertEquals(listOf(listOf(shiftedInput), listOf(shiftedInput, shiftedOutput)), partials)
        assertEquals(listOf(1L, 2L, 3L), windows.map { it.end })
        assertEquals(3L, journal.state.committed)
    }

    @Test fun cancellingDuringBackoffKeepsFinalMicrophoneFrameForRestart() = runTest {
        val storage = RecoveryStorage()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val journal = AudioJournal(storage, "restart", connection, dispatcher)
        val capture = Channel<ByteArray>(Channel.UNLIMITED)
        val retrying = CompletableDeferred<Unit>()
        val transport = ScriptTransport { audio, ready, _, _ ->
            ready(); audio.receive()
            throw TranslationFailure("timeout", FoundryDiagnostic(FoundryStages.STREAM, "TIMEOUT"))
        }
        capture.send(byteArrayOf(1, 2))
        val job = launch {
            RecoveringTranslationSession(journal, transport).run("key", settings, capture, {}, { _, _, _, _, _ -> }, {},
                { _, _ -> retrying.complete(Unit) }, {}, { true }, { "a" }, {
                    capture.trySend(byteArrayOf(3, 4)) // The native stop callback may deliver one final frame.
                    capture.close()
                })
        }
        retrying.await()
        job.cancelAndJoin()
        val restored = AudioJournal(storage, "restart", connection, dispatcher)
        assertEquals(0L, restored.state.committed)
        assertEquals(2L, restored.state.next)
        assertContentEquals(byteArrayOf(1, 2), restored.read(0))
        assertContentEquals(byteArrayOf(3, 4), restored.read(1))
        assertFalse(storage.values.values.any { "key" == it })
    }

    @Test fun failedTranscriptCommitNeverDeletesCapturedAudio() = runTest {
        val storage = RecoveryStorage()
        val journal = AudioJournal(storage, "disk", connection, StandardTestDispatcher(testScheduler))
        val capture = Channel<ByteArray>(Channel.UNLIMITED).also { it.trySend(byteArrayOf(1, 2)); it.close() }
        val transport = ScriptTransport { audio, ready, transcript, _ ->
            ready(); for (bytes in audio) Unit
            transcript(TranscriptDelta(TranscriptChannel.INPUT, "saved draft", 0, 100))
        }
        assertFailsWith<TranslationFailure> {
            RecoveringTranslationSession(journal, transport).run("key", settings, capture, {},
                { _, _, _, complete, _ -> if (complete != null) throw TranslationFailure("disk full") }, {}, { _, _ -> fail("No network retry") }, {}, { true }, { "a" }, {})
        }
        assertEquals(0L, journal.state.committed)
        assertContentEquals(byteArrayOf(1, 2), journal.read(0))
        assertTrue(storage.values["audio_draft_disk"].orEmpty().contains("saved draft"))
    }

    @Test fun contentFilteringNeverReplaysBlockedAudioEvenAfterRestart() = runTest {
        val storage = RecoveryStorage()
        val journal = AudioJournal(storage, "filter", connection, StandardTestDispatcher(testScheduler))
        val capture = Channel<ByteArray>(Channel.UNLIMITED).also { it.trySend(byteArrayOf(1, 2)); it.close() }
        var starts = 0
        val transport = ScriptTransport { audio, ready, _, notice ->
            starts++; ready(); audio.receive()
            notice(TranslationNotice("filter", FoundryDiagnostic(FoundryStages.STREAM, "CONTENT_FILTER")))
            throw TranslationFailure("timeout", FoundryDiagnostic(FoundryStages.STREAM, "TIMEOUT"))
        }
        assertFailsWith<TranslationFailure> {
            RecoveringTranslationSession(journal, transport).run("key", settings, capture, {}, { _, _, _, _, _ -> }, {},
                { _, _ -> fail("Filtered audio must not be retried") }, {}, { true }, { "a" }, {})
        }
        assertEquals(1, starts)
        assertTrue(AudioJournal.readState(storage, "filter")!!.blocked)
        assertEquals(0L, journal.state.committed)
    }

    @Test fun recoversPcmWrittenJustBeforeAnInterruptedIndexUpdate() = runTest {
        val storage = RecoveryStorage()
        AudioJournal(storage, "orphan", connection, StandardTestDispatcher(testScheduler))
        storage.write("pcm_orphan_0", kotlin.io.encoding.Base64.encode(byteArrayOf(9, 10)))
        val restored = AudioJournal(storage, "orphan", connection, StandardTestDispatcher(testScheduler))
        assertEquals(1L, restored.state.next)
        assertContentEquals(byteArrayOf(9, 10), restored.read(0))
        assertEquals(2L, AudioJournal.readState(storage, "orphan")!!.bytes)
    }

    @Test fun resumedLongBacklogUsesBoundedWindows() = runTest {
        val storage = RecoveryStorage()
        val journal = AudioJournal(storage, "backlog", connection, StandardTestDispatcher(testScheduler))
        repeat(65) { journal.append(ByteArray(48_000)) }
        val capture = Channel<ByteArray>(0).also { it.close() }
        val durations = mutableListOf<Int>()
        val transport = ScriptTransport { audio, ready, _, _ ->
            ready()
            var bytes = 0
            for (chunk in audio) bytes += chunk.size
            durations += bytes / 48_000
        }
        RecoveringTranslationSession(journal, transport).run("key", settings, capture, {}, { _, _, _, _, _ -> }, {},
            { _, _ -> fail("No retry") }, {}, { true }, { "a" }, {})
        assertEquals(listOf(30, 30, 5), durations)
    }

    @Test fun confirmedContextKeepsOriginalKnowledgeAndOnlyAppliesToSupportedModel() {
        val original = BackgroundKnowledge("bank", "Banking", "x".repeat(11_900))
        val settings = SessionSettings(knowledge = original)
        val updated = settings.withRecoveryContext("previous conversation".repeat(500))
        assertTrue(updated.knowledge!!.content.startsWith(original.content))
        assertTrue(updated.knowledge!!.content.length <= 12_000)
        assertNull(updated.validationError())
        assertEquals(settings.copy(speechModel = SpeechModel.REALTIME_TRANSLATE),
            settings.copy(speechModel = SpeechModel.REALTIME_TRANSLATE).withRecoveryContext("private reference"))
    }

    @Test fun receivedReplayDraftIsReadableAfterRestartEvenBeforeTranscriptReplacement() {
        val storage = RecoveryStorage()
        val repository = AppRepository(storage)
        repository.saveTranscript(TranscriptRecord("draft", "Meeting", 1, settings,
            fragments = listOf(TranscriptFragment("old", TranscriptChannel.INPUT, 0, 100, "old text"))))
        storage.write("audio_draft_draft", WireJson.encodeToString(listOf(TranscriptDelta(TranscriptChannel.INPUT, "new text", 0, 200))))
        val record = repository.history().single()
        assertEquals("old text", record.fragments.single().text)
        assertEquals("new text", record.recoveredText.single().text)
        repository.saveTranscript(record)
        assertEquals(1, repository.history().single().recoveredText.size)
    }

    @Test fun restartAcknowledgesATranscriptAlreadySavedBeforeAudioCleanup() = runTest {
        val storage = RecoveryStorage()
        val journal = AudioJournal(storage, "checkpoint", connection, StandardTestDispatcher(testScheduler))
        journal.append(byteArrayOf(1, 2))
        journal.append(byteArrayOf(3, 4))
        val reopened = AudioJournal(storage, "checkpoint", connection, StandardTestDispatcher(testScheduler))
        val cursor = AudioWindowCheckpoint(0, 1, 2)
        reopened.acknowledgeSaved(cursor)
        reopened.acknowledgeSaved(cursor)
        assertEquals(1L, reopened.state.committed)
        assertContentEquals(byteArrayOf(3, 4), reopened.read(1))
    }

    @Test fun repeatedAudioRejectionKeepsPcmAndContinuesWithLaterSpeechThenRepairsOnlyTheGap() = runTest {
        val storage = RecoveryStorage()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val journal = AudioJournal(storage, "meeting", connection, dispatcher)
        val capture = Channel<ByteArray>(Channel.UNLIMITED)
        fun frame(value: Int) = ByteArray(4800) { value.toByte() }
        capture.send(frame(1))
        val attempts = mutableListOf<Int>()
        val snapshots = mutableListOf<Pair<Long, Long>>()
        val transport = ScriptTransport { audio, ready, transcript, _ ->
            ready()
            val first = audio.receive().first().toInt()
            attempts += first
            if (first == 1) {
                // Both provider events point at audio, even when the retry reaches its final drain.
                val stage = if (attempts.size == 1) FoundryStages.STREAM else FoundryStages.STOP
                throw TranslationFailure("rejected", FoundryDiagnostic(stage, "PROVIDER_ERROR", 101,
                    providerType = "invalid_request_error", providerParam = "audio"))
            }
            for (bytes in audio) fail("Unexpected additional PCM")
            transcript(TranscriptDelta(TranscriptChannel.OUTPUT, "later", 0, 100))
        }
        RecoveringTranslationSession(journal, transport, windowBytes = 4800).run("key", settings, capture,
            {}, { segment, _, events, checkpoint, _ ->
                if (checkpoint != null) snapshots += segment to events.single().startMs
            }, {}, { _, _ -> capture.send(frame(2)) }, {}, { true }, { "id" }, { capture.close() },
            onDeferred = { capture.close() })
        assertEquals(listOf(1, 1, 2), attempts)
        assertEquals(listOf(1L to 100L), snapshots)
        assertEquals(4800L, journal.state.confirmedBytes)
        assertEquals(1L, journal.state.pendingChunks)
        assertContentEquals(frame(1), journal.read(0))
        assertNull(storage.read("pcm_meeting_1"))

        val reopened = AudioJournal(storage, "meeting", connection, dispatcher)
        val recovered = mutableListOf<Byte>()
        val recovery = ScriptTransport { audio, ready, transcript, _ ->
            ready()
            for (chunk in audio) recovered += chunk.first()
            transcript(TranscriptDelta(TranscriptChannel.OUTPUT, "earlier", 0, 100))
        }
        RecoveringTranslationSession(reopened, recovery).run("key", settings, Channel<ByteArray>(0).also { it.close() },
            {}, { segment, _, events, checkpoint, _ ->
                if (checkpoint != null) snapshots += segment to events.single().startMs
            }, {}, { _, _ -> fail() }, {}, { true }, { "repair" }, {}, recoverDeferred = true)
        assertEquals(listOf<Byte>(1), recovered)
        assertEquals(listOf(1L to 100L, 0L to 0L), snapshots)
        assertEquals(0L, reopened.state.pendingChunks)
        assertEquals(9600L, reopened.state.confirmedBytes)
        assertNull(storage.read("pcm_meeting_0"))
    }

    @Test fun providerAcceptsPacedReplayOfTheSameAudioWithoutDeferringIt() = runTest {
        val journal = AudioJournal(RecoveryStorage(), "pace", connection, StandardTestDispatcher(testScheduler))
        repeat(2) { journal.append(ByteArray(4800)) }
        var calls = 0
        val replayTimes = mutableListOf<Long>()
        val transport = ScriptTransport { audio, ready, _, _ ->
            ready()
            for (chunk in audio) if (calls > 0) replayTimes += testScheduler.currentTime
            if (++calls == 1) throw TranslationFailure("rejected", FoundryDiagnostic(FoundryStages.STOP,
                "PROVIDER_ERROR", 101, providerType = "invalid_request_error", providerParam = "audio"))
        }
        RecoveringTranslationSession(journal, transport).run("key", settings, Channel<ByteArray>(0).also { it.close() },
            {}, { _, _, _, _, _ -> }, {}, { _, _ -> }, {}, { true }, { "id" }, {}, recoverDeferred = true)
        assertEquals(2, calls)
        assertEquals(100L, replayTimes.last() - replayTimes.first())
        assertEquals(0L, journal.state.pendingChunks)
        assertTrue(journal.state.deferred.isEmpty())
    }

    @Test fun failedManualRepairDoesNotLoopOrBlockOtherDeferredRangesAndCrashAcknowledgementIsIdempotent() = runTest {
        val store = RecoveryStorage()
        val journal = AudioJournal(store, "gaps", connection, StandardTestDispatcher(testScheduler))
        repeat(3) { journal.append(byteArrayOf(it.toByte(), 0)) }
        journal.defer(DeferredAudio(0, 0, 1, 2))
        journal.defer(DeferredAudio(1, 2, 2, 4))
        journal.commit(AudioWindowCheckpoint(2, 3, 6))
        val attempted = mutableListOf<Int>()
        val transport = ScriptTransport { audio, ready, _, _ ->
            ready()
            val value = audio.receive().first().toInt()
            attempted += value
            if (value == 0) throw TranslationFailure("bad audio", FoundryDiagnostic(FoundryStages.STREAM, "PROVIDER_ERROR",
                providerType = "invalid_request_error", providerParam = "audio"))
            for (unused in audio) fail()
        }
        RecoveringTranslationSession(journal, transport).run("key", settings, Channel<ByteArray>(0).also { it.close() },
            {}, { _, _, _, _, _ -> }, {}, { _, _ -> }, {}, { true }, { "id" }, {}, recoverDeferred = true)
        assertEquals(listOf(0, 0, 1), attempted)
        assertEquals(1L, journal.state.pendingChunks)
        val checkpoint = AudioWindowCheckpoint(0, 1, 2)
        journal.acknowledgeSaved(checkpoint)
        journal.acknowledgeSaved(checkpoint)
        assertEquals(0L, journal.state.pendingChunks)
        assertEquals(3L, journal.state.committed)
        assertFalse(store.values.keys.any { it.startsWith("pcm_") })
    }

    @Test fun onlyAnEstablishedMeetingGetsOneRetryForAnUnspecifiedRejection() = runTest {
        for ((wasReady, expectedCalls) in listOf(false to 1, true to 2)) {
            val journal = AudioJournal(RecoveryStorage(), "rejected", connection, StandardTestDispatcher(testScheduler))
            val capture = Channel<ByteArray>(1).also { it.trySend(byteArrayOf(1, 2)); it.close() }
            var calls = 0
            val transport = ScriptTransport { audio, ready, _, _ ->
                calls++
                if (wasReady && calls == 1) { ready(); audio.receive() }
                throw TranslationFailure("request rejected", FoundryDiagnostic(
                    if (calls == 1 && wasReady) FoundryStages.STREAM else FoundryStages.START,
                    "PROVIDER_ERROR", providerType = "invalid_request_error"))
            }
            assertFailsWith<TranslationFailure> {
                RecoveringTranslationSession(journal, transport, retryDelayMillis = 1).run("key", settings, capture,
                    {}, { _, _, _, _, _ -> }, {}, { _, _ -> }, {}, { true }, { "id" }, {})
            }
            assertEquals(expectedCalls, calls)
            assertEquals(0, journal.state.committed)
            assertContentEquals(byteArrayOf(1, 2), journal.read(0))
        }
    }

    @Test fun retryPolicySeparatesTemporaryFailuresFromCredentialsQuotaAndProtocolErrors() {
        for (code in listOf("TIMEOUT", "DNS", "CONNECT", "CONNECTION_CLOSED", "SESSION_EXPIRED"))
            assertTrue(retryableTranslationFailure(TranslationFailure("test", FoundryDiagnostic(FoundryStages.STREAM, code))))
        for (code in listOf("TLS", "PROTOCOL", "HTTP_401", "HTTP_403", "CONTENT_FILTER", "DISCONNECTED_AFTER_FILTER", "PROVIDER_ERROR"))
            assertFalse(retryableTranslationFailure(TranslationFailure("test", FoundryDiagnostic(FoundryStages.STREAM, code))))
        assertTrue(retryableTranslationFailure(TranslationFailure("test", FoundryDiagnostic(FoundryStages.STREAM, "HTTP_503", 503))))
        assertFalse(retryableTranslationFailure(TranslationFailure("test", FoundryDiagnostic(FoundryStages.STREAM, "HTTP_429", 429, providerCode = "insufficient_quota"))))
        assertFalse(retryableTranslationFailure(TranslationFailure("disk failure")))
    }
}

private class RecoveryStorage : LocalStorage {
    val values = mutableMapOf<String, String>()
    override fun read(key: String) = values[key]
    override fun write(key: String, value: String) { values[key] = value }
    override fun delete(key: String) { values.remove(key) }
    override fun readSecret(key: String): String? = null
    override fun writeSecret(key: String, value: String) {}
}

internal class ScriptTransport(private val script: suspend (ReceiveChannel<ByteArray>, suspend () -> Unit,
    suspend (TranscriptDelta) -> Unit, suspend (TranslationNotice) -> Unit) -> Unit) : TranslationTransport {
    private var usage: suspend (UsageSample) -> Unit = {}
    override fun setUsageListener(listener: suspend (UsageSample) -> Unit) { usage = listener }
    override suspend fun run(connection: FoundryConnection, apiKey: String, settings: SessionSettings, audio: ReceiveChannel<ByteArray>,
        onReady: suspend () -> Unit, onTranscript: suspend (TranscriptDelta) -> Unit, onNotice: suspend (TranslationNotice) -> Unit) {
        usage(UsageSample("voice", UsageKind.VOICE, seconds = 1.0))
        script(audio, onReady, onTranscript, onNotice)
    }
    override fun close() {}
}
