package app.livelingo.app

import app.livelingo.core.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlin.test.*

class TargetLanguageOutputTest {
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun inputOnlyStartsTextTranslationDuringTheCallAndSuppressesLateDuplicates() = runTest {
        val events = mutableListOf<TranscriptDelta>()
        val calls = mutableListOf<String>()
        completeVoiceCaptions(Language.ZH_TW, { error(it) }, { events += it }, stream = { text, preview ->
            calls += text
            preview("請")
            if (text == "Please wait.") "請稍候。" else "請繼續。"
        }) { accept, _ ->
            accept(TranscriptDelta(TranscriptChannel.INPUT, "Please ", 0, 700))
            advanceTimeBy(1_000)
            accept(TranscriptDelta(TranscriptChannel.INPUT, "wait.", 700, 1_200))
            advanceTimeBy(1_499); runCurrent()
            assertTrue(calls.isEmpty())
            advanceTimeBy(2); runCurrent()
            assertTrue(events.any { it.previewOnly && it.text == "請" })
            assertEquals(listOf("請稍候。"), output(events))
            accept(TranscriptDelta(TranscriptChannel.OUTPUT, "請稍候。", 2_800, 3_500))
            accept(TranscriptDelta(TranscriptChannel.INPUT, "Continue.", 1_300, 1_900))
        }
        assertEquals(listOf("Please wait.", "Continue."), calls)
        assertEquals(listOf("請稍候。", "請繼續。"), output(events))
        assertEquals(3, events.count { it.channel == TranscriptChannel.INPUT })
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun firstNativeOutputOrNoTextDeploymentKeepsVoicePathForEntireWindow() = runTest {
        for (available in listOf(true, false)) {
            val events = mutableListOf<TranscriptDelta>()
            completeVoiceCaptions(Language.ZH_TW, { error("unexpected request: $it") }, { events += it },
                textModelAvailable = available) { accept, _ ->
                accept(TranscriptDelta(TranscriptChannel.INPUT, "Please wait.", 0, 600))
                advanceTimeBy(if (available) 2_499L else 4_000L)
                accept(TranscriptDelta(TranscriptChannel.OUTPUT, "請稍候。", 6_000, 6_800))
                accept(TranscriptDelta(TranscriptChannel.INPUT, "Continue.", 700, 1_500))
                advanceTimeBy(4_000); runCurrent()
                assertEquals(listOf("請稍候。"), output(events))
                accept(TranscriptDelta(TranscriptChannel.OUTPUT, "繼續。", 7_000, 7_500))
            }
            assertEquals(listOf("請稍候。", "繼續。"), output(events))
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun filteredSourceCancelsTheFirstOutputTimerAndDoesNotReplayContent() = runTest {
        val events = mutableListOf<TranscriptDelta>()
        completeVoiceCaptions(Language.ZH_TW, { error("unexpected request: $it") }, { events += it }) { accept, filtered ->
            accept(TranscriptDelta(TranscriptChannel.INPUT, "A sentence.", 0, 700))
            advanceTimeBy(2_400)
            filtered()
            advanceTimeBy(3_000); runCurrent()
            assertTrue(output(events).isEmpty())
            accept(TranscriptDelta(TranscriptChannel.OUTPUT, "後續字幕。", 3_000, 4_000))
        }
        assertEquals(listOf("後續字幕。"), output(events))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun blankSourceDoesNotTriggerAnEarlyFallbackForLaterSpeech() = runTest {
        val events = mutableListOf<TranscriptDelta>()
        completeVoiceCaptions(Language.ZH_TW, { error("unexpected request: $it") }, { events += it }) { accept, _ ->
            accept(TranscriptDelta(TranscriptChannel.INPUT, " ", 0, 50))
            advanceTimeBy(3_000)
            accept(TranscriptDelta(TranscriptChannel.INPUT, "Goodbye.", 3_000, 3_900))
            advanceTimeBy(1_200)
            accept(TranscriptDelta(TranscriptChannel.OUTPUT, "再見。", 4_200, 5_000))
        }
        assertEquals(listOf("再見。"), output(events))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun chineseToJapaneseUsesNativeDeltasAsTheyArriveWithoutASecondRequest() = runTest {
        for (source in listOf(Language.AUTO, Language.ZH_TW)) {
            val events = mutableListOf<TranscriptDelta>()
            completeVoiceCaptions(Language.JAPANESE, { error("unexpected text translation: $it") }, { events += it }, source) { accept, _ ->
                accept(TranscriptDelta(TranscriptChannel.INPUT, "一枚勋章", 0, 600))
                accept(TranscriptDelta(TranscriptChannel.OUTPUT, "一つの", 6000, 6300))
                runCurrent()
                assertEquals(listOf("一つの"), output(events))
                accept(TranscriptDelta(TranscriptChannel.INPUT, "他使用 API。", 600, 1200))
                advanceTimeBy(700)
                accept(TranscriptDelta(TranscriptChannel.OUTPUT, "勲章です。", 6300, 6900))
                advanceTimeBy(2500)
                assertEquals("一つの勲章です。", output(events).joinToString(""))
            }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun missingJapaneseResumesInSourceOrderDuringSpeechAndIgnoresLateNativeDuplicates() = runTest {
        val events = mutableListOf<TranscriptDelta>()
        val requests = mutableListOf<String>()
        val answers = mapOf("一枚勋章。" to "一つの勲章。", "他到了美国。" to "彼はアメリカに着きました。")
        completeVoiceCaptions(Language.JAPANESE, { requests += it; answers.getValue(it) }, { events += it }) { accept, _ ->
            accept(TranscriptDelta(TranscriptChannel.INPUT, "一枚勋章。", 0, 600))
            accept(TranscriptDelta(TranscriptChannel.OUTPUT, "一つの勲章。", 5000, 5500))
            runCurrent()
            accept(TranscriptDelta(TranscriptChannel.INPUT, "他到了美国。", 700, 1500))
            advanceTimeBy(2001); runCurrent()
            assertEquals(answers.values.toList(), output(events))
            accept(TranscriptDelta(TranscriptChannel.OUTPUT, "彼はアメリカに着きました。", 5600, 6400))
        }
        assertEquals(answers.values.toList(), output(events))
        assertEquals(answers.keys, requests.toSet())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun japaneseFallbackStreamsFirstSilentNativeTurnAndNeverReplaysFilteredText() = runTest {
        for (filter in listOf(false, true)) {
            val events = mutableListOf<TranscriptDelta>()
            completeVoiceCaptions(Language.JAPANESE, { error(it) }, { events += it }, stream = { _, preview ->
                preview("次の"); "次の話です。"
            }) { accept, filtered ->
                accept(TranscriptDelta(TranscriptChannel.INPUT, "下一句话。", 0, 600))
                if (filter) filtered()
                advanceTimeBy(2001); runCurrent()
                assertEquals(!filter, events.any { it.previewOnly && it.text == "次の" })
                assertEquals(if (filter) emptyList() else listOf("次の話です。"), output(events))
            }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun sourceWritesDoNotDelayLiveChineseAndDrainInOrderEvenOnDisconnect() = runTest {
        val gate = CompletableDeferred<Unit>()
        val original = mutableListOf<String>()
        val previews = mutableListOf<String>()
        val session = async {
            assertFailsWith<TranslationFailure> {
                completeVoiceCaptions(Language.ZH_TW, { error(it) }, { delta ->
                    if (delta.channel == TranscriptChannel.INPUT) {
                        gate.await()
                        original += delta.text
                    } else if (delta.previewOnly) previews += delta.text
                }) { accept, _ ->
                    accept(TranscriptDelta(TranscriptChannel.INPUT, "请", 1, 50))
                    accept(TranscriptDelta(TranscriptChannel.INPUT, "检查", 50, 100))
                    runCurrent()
                    throw TranslationFailure("disconnected")
                }
            }
        }
        runCurrent()
        try {
            assertEquals("請檢查", previews.last())
            assertTrue(original.isEmpty())
            assertFalse(session.isCompleted)
        } finally { gate.complete(Unit) }
        session.await()
        assertEquals(listOf("请", "检查"), original)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun fastPaceSubmitsCompletedClausesEarlierAndKeepsSplitNumbersTogether() = runTest {
        for (pace in TranslationPace.entries) {
            val calls = mutableListOf<String>()
            completeVoiceCaptions(Language.ZH_TW, { calls += it; "收到。" }, {}, pace = pace) { accept, _ ->
                accept(TranscriptDelta(TranscriptChannel.INPUT, "開始。", 0, 100))
                accept(TranscriptDelta(TranscriptChannel.INPUT, "When ready,", 101, 700))
                advanceTimeBy(226); runCurrent()
                assertEquals(if (pace == TranslationPace.FAST) listOf("When ready,") else emptyList(), calls)
                advanceTimeBy(225); runCurrent()
                accept(TranscriptDelta(TranscriptChannel.INPUT, "we are ready;", 701, 1700))
                runCurrent()
                assertEquals(if (pace == TranslationPace.FAST) 2 else 1, calls.size)
                advanceTimeBy(451); runCurrent()
                accept(TranscriptDelta(TranscriptChannel.INPUT, "The total is 1,", 1701, 2700))
                advanceTimeBy(226); runCurrent()
                assertEquals(2, calls.size)
                accept(TranscriptDelta(TranscriptChannel.INPUT, "000.", 2701, 2800))
            }
            assertEquals(listOf("When ready,", "we are ready;", "The total is 1,000."), calls)
        }
    }

    @Test fun clausesAreCheckedIndependentlyOfNearbyTargetText() {
        for (target in listOf(Language.ZH_TW, Language.JAPANESE, Language.KOREAN))
            assertTrue(needsTargetTranslation("API. Can we call it?", target))
        assertTrue(needsTargetTranslation("好。Please try again. 已完成。", Language.ZH_TW))
        assertTrue(needsTargetTranslation("沒問題，Yeah。", Language.ZH_TW))
        assertFalse(needsTargetTranslation("使用 Spring Boot 呼叫 POST API，編號 D50。", Language.ZH_TW))
        assertFalse(needsTargetTranslation("請查 https://example.org/the/issue", Language.ZH_TW))
        for (target in listOf(Language.ENGLISH, Language.INDIAN_ENGLISH)) {
            assertTrue(needsTargetTranslation("Ready. 請稍候。", target))
            assertFalse(needsTargetTranslation("Can we call the API?", target))
        }
        assertFalse(needsTargetTranslation("API を呼び出します。", Language.JAPANESE))
        assertFalse(needsTargetTranslation("API를 호출합니다.", Language.KOREAN))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun acronymDoesNotHoldFollowingChineseUntilPunctuation() = runTest {
        val events = mutableListOf<TranscriptDelta>()
        completeVoiceCaptions(Language.ZH_TW, { error(it) }, { events += it }) { accept, _ ->
            accept(TranscriptDelta(TranscriptChannel.OUTPUT, "API", 0, 100))
            accept(TranscriptDelta(TranscriptChannel.OUTPUT, "已", 101, 200))
            runCurrent()
            assertEquals(listOf("API已"), output(events))
        }
    }

    @Test fun sourceOnlyForeignSpeechIsTranslatedOnceAndNativeOnlyRemainsAvailable() = runTest {
        for (mode in listOf("missing", "native", "output only", "filtered")) {
            val events = mutableListOf<TranscriptDelta>()
            var calls = 0
            completeVoiceCaptions(Language.ZH_TW, { assertEquals("Call again.", it); calls++; "再打一次。" }, { events += it }) { accept, filtered ->
                if (mode != "output only") {
                    accept(TranscriptDelta(TranscriptChannel.INPUT, "Call ", 0, 500))
                    accept(TranscriptDelta(TranscriptChannel.INPUT, "again.", 500, 900))
                }
                if (mode == "native" || mode == "output only") accept(TranscriptDelta(TranscriptChannel.OUTPUT, "再打一次。", 6000, 6600))
                if (mode == "filtered") filtered()
            }
            assertEquals(if (mode == "missing") 1 else 0, calls)
            assertEquals(if (mode == "filtered") emptyList() else listOf("再打一次。"), output(events))
        }
    }

    private fun output(events: List<TranscriptDelta>) = events.visibleVoiceEvents().map { it.value }
        .filter { it.channel == TranscriptChannel.OUTPUT }.sortedBy { it.startMs }.map { it.text }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun englishThenChineseThenEnglishIsCompleteLiveAndAfterLateNativeOutput() = runTest {
        val events = mutableListOf<TranscriptDelta>()
        val requested = mutableListOf<String>()
        completeVoiceCaptions(Language.ZH_TW, { text ->
            requested += text
            when (text.trim()) { "First." -> "首先。"; "Last." -> "最後。"; else -> error(text) }
        }, { events += it }) { accept, _ ->
            accept(TranscriptDelta(TranscriptChannel.INPUT, "First.", 0, 600))
            accept(TranscriptDelta(TranscriptChannel.OUTPUT, "首先。", 8000, 8600))
            runCurrent()
            assertEquals(listOf("首先。"), output(events))
            accept(TranscriptDelta(TranscriptChannel.INPUT, "请检查", 700, 1200))
            accept(TranscriptDelta(TranscriptChannel.INPUT, "网络", 1200, 1500))
            advanceTimeBy(1501); runCurrent()
            assertEquals(listOf("首先。", "請檢查網路"), output(events))
            accept(TranscriptDelta(TranscriptChannel.OUTPUT, "請檢查網路。", 9000, 9500))
            accept(TranscriptDelta(TranscriptChannel.INPUT, "Last.", 2000, 2600))
        }
        assertEquals(listOf("首先。", "請檢查網路", "最後。"), output(events))
        assertEquals(listOf("First.", "Last."), requested)
        assertEquals(listOf(0L, 700L, 2000L), events.visibleVoiceEvents().map { it.value }.filter { it.channel == TranscriptChannel.OUTPUT }.map { it.startMs }.sorted())
        assertEquals(4, events.visibleVoiceEvents().count { it.value.channel == TranscriptChannel.INPUT })
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun liveCaptionsDoNotQueueBehindEarlierTranslationAndPartialResultsNeverEnterHistory() = runTest {
        val past = CompletableDeferred<Unit>()
        val remote = CompletableDeferred<Unit>()
        val events = mutableListOf<TranscriptDelta>()
        completeVoiceCaptions(Language.ZH_TW, { past.await(); "先前的句子。" }, { events += it }, stream = { _, preview ->
            preview("可以"); remote.await(); "可以繼續。"
        }) { accept, _ ->
            accept(TranscriptDelta(TranscriptChannel.INPUT, "Earlier.", 0, 500))
            accept(TranscriptDelta(TranscriptChannel.OUTPUT, "先前的句子。", 7000, 8000))
            runCurrent()
            accept(TranscriptDelta(TranscriptChannel.INPUT, "现", 501, 800)); runCurrent()
            assertEquals("現", events.last { it.previewOnly }.text)
            accept(TranscriptDelta(TranscriptChannel.INPUT, "在。", 801, 1100)); runCurrent()
            assertEquals(listOf("先前的句子。", "現在。"), output(events))
            accept(TranscriptDelta(TranscriptChannel.INPUT, "Can we continue?", 1200, 1700)); runCurrent()
            assertTrue(events.any { it.previewOnly && it.text == "可以" })
            accept(TranscriptDelta(TranscriptChannel.INPUT, "等一下。", 1701, 2100)); runCurrent()
            assertEquals("等一下。", events.last { it.previewOnly }.text)
            remote.complete(Unit); past.complete(Unit)
        }
        assertEquals(listOf("先前的句子。", "現在。", "可以繼續。", "等一下。"), output(events))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun continuousForeignSpeechStartsTranslationAtAWordBoundaryWithoutWaitingForSilence() = runTest {
        val requested = mutableListOf<String>()
        completeVoiceCaptions(Language.ZH_TW, { requested += it; "譯文。" }, {}) { accept, _ ->
            accept(TranscriptDelta(TranscriptChannel.INPUT, "中文。", 0, 300))
            accept(TranscriptDelta(TranscriptChannel.INPUT, "We need ", 301, 1200))
            accept(TranscriptDelta(TranscriptChannel.INPUT, "more deta", 1201, 2300)); runCurrent()
            assertEquals(listOf("We need more "), requested)
            accept(TranscriptDelta(TranscriptChannel.INPUT, "ils.", 2301, 2600))
        }
        assertEquals(listOf("We need more ", "details."), requested)
    }

    @Test fun targetEnglishReceivesBothLanguagesAndHandlesOneMixedSourceEvent() = runTest {
        val events = mutableListOf<TranscriptDelta>()
        completeVoiceCaptions(Language.ENGLISH, { text ->
            when (text.trim()) { "現在開始。" -> "Starting now."; "Next point." -> "Next point."; else -> error(text) }
        }, { events += it }) { accept, _ ->
            accept(TranscriptDelta(TranscriptChannel.INPUT, "現在開始。 Next point.", 0, 1000))
            accept(TranscriptDelta(TranscriptChannel.OUTPUT, "Starting now.", 0, 1200))
        }
        assertEquals("Starting now. Next point.", output(events).joinToString(""))
    }

    @Test fun repeatedChineseIsKeptForEachUtteranceAndMixedSentenceUsesTranslator() = runTest {
        val events = mutableListOf<TranscriptDelta>()
        completeVoiceCaptions(Language.ZH_TW, { text -> assertEquals("請 check status。", text); "請檢查狀態。" }, { events += it }) { accept, _ ->
            accept(TranscriptDelta(TranscriptChannel.INPUT, "收到。收到。請 check status。", 0, 2000))
            accept(TranscriptDelta(TranscriptChannel.OUTPUT, "收到。", 3000, 3800))
        }
        assertEquals(listOf("收到。", "收到。", "請檢查狀態。"), output(events))
    }

    @Test fun switchWithoutPunctuationAndDecimalSplitAcrossPacketsKeepTheirContents() = runTest {
        val events = mutableListOf<TranscriptDelta>()
        completeVoiceCaptions(Language.ZH_TW, { text ->
            assertEquals("Amount is 3.14", text)
            "金額為 3.14。"
        }, { events += it }) { accept, _ ->
            accept(TranscriptDelta(TranscriptChannel.INPUT, "Amount is 3.", 0, 300))
            accept(TranscriptDelta(TranscriptChannel.INPUT, "14", 300, 600))
            accept(TranscriptDelta(TranscriptChannel.INPUT, "接着说中文", 600, 1000))
        }
        assertEquals("金額為 3.14。接著說中文", output(events).joinToString(""))
    }

    @Test fun voiceRepairCanDeferAnUntranslatedSpanAndDeliverLaterSpeech() = runTest {
        val input = Channel<TranscriptDelta>(2)
        input.send(TranscriptDelta(TranscriptChannel.OUTPUT, "Can we proceed?", 0, 800))
        input.send(TranscriptDelta(TranscriptChannel.OUTPUT, "下一句。", 800, 1600))
        input.close()
        val emitted = mutableListOf<TranscriptDelta>()
        deliverVoiceOutput(input, Language.ZH_TW, {
            throw TranslationFailure("wrong language", FoundryDiagnostic("文字翻譯", "TARGET_LANGUAGE_MISMATCH"))
        }, { emitted += it })
        assertEquals(listOf("下一句。"), emitted.filter { it.channel == TranscriptChannel.OUTPUT }.map { it.text })
        assertEquals("Can we proceed?", emitted.single { it.translationPending }.text)
        assertFalse(needsTargetTranslation("請交給 IT 部門。", Language.ZH_TW))
    }

    @Test fun aSplitWordIsRepairedOnceBeforeDisplayAndUnpunctuatedTailDrains() = runTest {
        val input = Channel<TranscriptDelta>(Channel.UNLIMITED)
        listOf("先確認。", "Ca", "n we call the API", "?", "最後看 API").forEachIndexed { i, text ->
            input.send(TranscriptDelta(TranscriptChannel.OUTPUT, text, i * 100L, (i + 1) * 100L))
        }
        input.close()
        val repaired = mutableListOf<String>()
        val emitted = mutableListOf<TranscriptDelta>()
        deliverVoiceOutput(input, Language.ZH_TW, { repaired += it; "可以呼叫 API 嗎？" }, { emitted += it })
        assertEquals(listOf("Can we call the API?"), repaired)
        assertEquals("先確認。可以呼叫 API 嗎？最後看 API", emitted.joinToString("") { it.text })
        assertEquals(100L, emitted[1].startMs)
        assertEquals(400L, emitted[1].endMs)
    }
}
