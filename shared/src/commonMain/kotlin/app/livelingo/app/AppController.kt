package app.livelingo.app

import app.livelingo.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

enum class ConnectionPhase { IDLE, CONNECTING, LISTENING, RECONNECTING, STOPPING, ERROR }

data class AppState(
    val preferences: AppPreferences = AppPreferences(),
    val knowledge: List<BackgroundKnowledge> = emptyList(),
    val history: List<TranscriptRecord> = emptyList(),
    val meetingCosts: List<MeetingUsage> = emptyList(),
    val current: TranscriptRecord? = null,
    val phase: ConnectionPhase = ConnectionPhase.IDLE,
    val speaker: String = "未標記",
    val hasApiKey: Boolean = false,
    val message: String? = null,
    val storageAvailable: Boolean = true,
    val transcriptSaved: Boolean = true,
    val connectionTesting: Boolean = false,
    val lastConnectionReport: String? = null,
    val lastConnectionReportTitle: String = "Foundry 連線診斷",
    val showReportInMessage: Boolean = false,
    val paragraphStatus: String? = null,
    val pendingInWindow: Int = 0,
    val translationDrafts: Map<Int, TranscriptFragment> = emptyMap(),
    val audioInputStatus: AudioInputStatus = AudioInputStatus(),
    val streamNotice: String? = null,
    val sessionIssue: String? = null,
    val recoveryStatus: String? = null,
    val captionHint: String? = null,
    val pendingAudioIds: Set<String> = emptySet(),
    val replayingSavedAudio: Boolean = false,
    val videoSession: Boolean = false,
    val backupStatus: String? = null,
    val hadSignal: Boolean = false,
    val speechSeen: Boolean = false,
    val manualRequested: Boolean = false,
    val noAudioPackets: Boolean = false,
) {
    val active: Boolean get() = phase in setOf(ConnectionPhase.CONNECTING, ConnectionPhase.LISTENING, ConnectionPhase.RECONNECTING, ConnectionPhase.STOPPING)
    val busy: Boolean get() = active || connectionTesting
    internal val canRequestBackup: Boolean get() =
        phase == ConnectionPhase.LISTENING && !replayingSavedAudio && !speechSeen &&
            hadSignal && !audioInputStatus.silencedBySystem && !manualRequested && backupStatus == null &&
            current?.contentFilterCount == 0 && current.settings.audioSource != AudioSource.TEAMS_CAPTIONS &&
            preferences.connection().canRecoverSpeech()
}

class AppController(
    private val services: PlatformServices,
    private val transport: TranslationTransport = ModelTranslationTransport { services.createHttpClient() },
    dispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private var paragraphFormatter: ParagraphFormatter? = null,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    internal val video = (services as? VideoPlatform)?.liveVideo
    private val repository = AppRepository(services.storage)
    private val diagnostics = SessionDiagnostics(services)
    private val mutable = MutableStateFlow(AppState())
    val state: StateFlow<AppState> = mutable.asStateFlow()
    private var apiKey = ""
    private var audio: Channel<ByteArray>? = null
    private var sessionJob: Job? = null
    private var probeJob: Job? = null
    private var captionStop: CompletableDeferred<Unit>? = null
    private var manualBackup: MutableStateFlow<Boolean>? = null
    private var sessionFailure: String? = null
    private var paragraphJob: Job? = null
    private val transcriptWrites = Mutex()

    init {
        try {
            val storedPreferences = repository.preferences()
            val sourceRemoved = !storedPreferences.audioSource.selectable
            val preferences = if (sourceRemoved) storedPreferences.copy(audioSource = AudioSource.MICROPHONE) else storedPreferences
            val knowledge = repository.knowledge()
            val history = repository.history()
            val costs = (repository.meetingUsage() + history.mapNotNull { it.usage?.copy(title = it.title) })
                .associateBy { it.id }.values.sortedByDescending { it.startedAtMs }
            val connection = preferences.connection()
            var setupMessage: String? = if (sourceRemoved) "Teams 音源已移除，已改選麥克風。請在開始前確認音源；既有逐字稿會保留。" else null
            apiKey = if (connection.validationError() == null) {
                try { repository.apiKey(connection.credentialEndpoint()) }
                catch (_: Exception) {
                    setupMessage = "無法讀取已儲存的 API key。逐字稿與背景知識仍可使用；請到設定移除或重新輸入 API key。"
                    ""
                }
            } else ""
            try {
                if (sourceRemoved) repository.savePreferences(preferences)
                repository.migrateLegacyConnection(preferences)
            }
            catch (_: Exception) {
                if (setupMessage == null) setupMessage = "既有逐字稿與背景知識已保留；舊版連線設定尚未完成清理。請確認儲存空間後重新開啟 App。"
            }
            mutable.value = AppState(
                preferences = preferences,
                knowledge = knowledge,
                history = history,
                meetingCosts = costs,
                pendingAudioIds = history.filter { hasPendingAudio(it.id) }.map { it.id }.toSet(),
                hasApiKey = apiKey.isNotBlank(),
                message = setupMessage,
            )
        } catch (_: Exception) {
            mutable.value = AppState(storageAvailable = false,
                message = "無法讀取本機資料。為避免覆寫既有逐字稿，已暫停編輯與錄音；請重新開啟 App 並確認裝置儲存空間。")
        }
    }

    fun dismissMessage() { mutable.value = mutable.value.copy(message = null, showReportInMessage = false) }
    internal fun inform(message: String) { mutable.value = mutable.value.copy(message = message, showReportInMessage = false) }

    fun setLanguages(source: Language, target: Language) {
        if (mutable.value.active || target == Language.AUTO) return
        changePreferences(mutable.value.preferences.copy(source = source, target = target))
    }

    fun selectKnowledge(id: String?) {
        if (!mutable.value.active) changePreferences(mutable.value.preferences.copy(knowledgeId = id))
    }

    fun setTranslationOptions(pace: TranslationPace, quality: TranslationQuality) {
        if (mutable.value.busy || !mutable.value.storageAvailable) return
        changePreferences(mutable.value.preferences.copy(pace = pace, quality = quality))
    }

    fun availableAudioSources(): List<AudioSource> = services.microphone.availableSources().filter { it.selectable }
    fun selectCaptionRegion() { (services.microphone as? TeamsCaptionInput)?.selectCaptionRegion() }
    fun reportsAudioLevel(): Boolean = services.microphone.reportsAudioLevel()
    fun audioSourceUnavailableReason(): String? = services.microphone.unavailableReason(mutable.value.preferences.audioSource)

    fun selectAudioSource(source: AudioSource) {
        if (mutable.value.busy || !mutable.value.storageAvailable) return
        if (source !in availableAudioSources()) { inform("此平台不支援這個音源。"); return }
        changePreferences(mutable.value.preferences.copy(audioSource = source))
    }

    fun selectProvider(provider: ModelProvider) {
        if (mutable.value.busy || !mutable.value.storageAvailable || provider == mutable.value.preferences.provider) return
        val preferences = mutable.value.preferences.copy(provider = provider)
        try {
            val connection = preferences.connection()
            val key = if (connection.validationError() == null) repository.apiKey(connection.credentialEndpoint()) else ""
            repository.savePreferences(preferences)
            apiKey = key
            mutable.value = mutable.value.copy(preferences = preferences, hasApiKey = key.isNotBlank(),
                lastConnectionReport = null, showReportInMessage = false, message = null)
        } catch (_: Exception) { inform("無法切換服務，請確認儲存空間與安全儲存區。") }
    }

    fun setAiParagraphs(enabled: Boolean) {
        if (!mutable.value.busy) changePreferences(mutable.value.preferences.copy(aiParagraphs = enabled))
    }

    private fun changePreferences(value: AppPreferences) {
        if (!mutable.value.storageAvailable) return
        try { repository.savePreferences(value); mutable.value = mutable.value.copy(preferences = value) }
        catch (_: Exception) { inform("設定無法儲存，請確認裝置儲存空間。") }
    }

    fun saveConnection(endpoint: String, deployment: String, replacementApiKey: String, paragraphModel: String? = null, speechKind: SpeechModel? = null, textKind: TextModel? = null, sourceTranscript: String? = null): Boolean {
        if (mutable.value.busy || !mutable.value.storageAvailable) return false
        if (paragraphModel != null && paragraphModel.isNotBlank() && !Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}").matches(paragraphModel.trim())) {
            inform("請填入有效的 AI 分段文字模型名稱。")
            return false
        }
        val resolved = resolveConnection(endpoint, deployment, replacementApiKey, speechKind, textKind, paragraphModel, sourceTranscript) ?: return false
        val connection = resolved.connection
        val canonicalEndpoint = connection.credentialEndpoint()
        val previous = mutable.value.preferences.connection()
        val previousEndpoint = if (previous.validationError() == null) previous.credentialEndpoint() else null
        val current = mutable.value.preferences
        val preferences = if (connection.provider == ModelProvider.OPENAI)
            current.copy(openaiModel = connection.deployment, openaiTextModel = connection.textDeployment,
                openaiSpeechKind = connection.speechModel, openaiTextKind = connection.textModelKind, openaiSourceTranscript = connection.sourceTranscriptionModel)
        else current.copy(foundryEndpoint = connection.endpoint, deployment = connection.deployment,
            foundryTextModel = connection.textDeployment, foundrySpeechKind = connection.speechModel,
            foundryTextKind = connection.textModelKind, foundrySourceTranscript = connection.sourceTranscriptionModel)
        return try {
            repository.saveApiKey(canonicalEndpoint, resolved.apiKey)
            val withChoices = preferences.copy(savedModelChoices = current.rememberModelChoices(connection))
            repository.savePreferences(withChoices)
            apiKey = resolved.apiKey
            mutable.value = mutable.value.copy(preferences = withChoices, hasApiKey = true, message = "${connection.provider.label} 連線設定已儲存。", showReportInMessage = false)
            true
        } catch (_: Exception) {
            // Reconcile with the encrypted destination binding; never send a newly stored key to an old endpoint.
            apiKey = runCatching { previousEndpoint?.let(repository::apiKey).orEmpty() }.getOrDefault("")
            mutable.value = mutable.value.copy(hasApiKey = apiKey.isNotBlank())
            inform("連線設定未完整儲存。請確認裝置儲存空間，並重新輸入 API key。")
            false
        }
    }

    private data class ResolvedConnection(val connection: FoundryConnection, val apiKey: String)

    private fun resolveConnection(endpoint: String, deployment: String, replacementApiKey: String,
        speechKind: SpeechModel? = null, textKind: TextModel? = null, textDeployment: String? = null, sourceTranscript: String? = null): ResolvedConnection? {
        val saved = mutable.value.preferences.connection()
        val connection = saved.copy(endpoint = endpoint.trim(), deployment = deployment.trim(),
            speechModel = speechKind ?: saved.speechModel, textModelKind = textKind ?: saved.textModelKind,
            textDeployment = textDeployment?.trim() ?: saved.textDeployment,
            sourceTranscriptionModel = sourceTranscript?.trim() ?: saved.sourceTranscriptionModel)
        connection.validationError()?.let { inform(it); return null }
        if (connection.provider == ModelProvider.OPENAI) {
            val namedSpeech = speechModelPresets.firstOrNull { connection.deployment == it.modelId }?.kind
            if (namedSpeech != null && namedSpeech != connection.speechModel) { inform("語音模型 ID 與選擇的模型類型不符，請重新選擇。"); return null }
            val namedText = TextModel.infer(connection.textDeployment)
            if (namedText != TextModel.CUSTOM && connection.textModelKind != TextModel.CUSTOM && namedText != connection.textModelKind) {
                inform("文字模型 ID 與選擇的模型類型不符，請重新選擇。"); return null
            }
        }
        val canonicalEndpoint = connection.credentialEndpoint()
        val previous = mutable.value.preferences.connection()
        val previousEndpoint = if (previous.validationError() == null) previous.credentialEndpoint() else null
        if (canonicalEndpoint != previousEndpoint && replacementApiKey.isEmpty()) {
            inform("新增或變更服務端點時，請重新輸入這個服務的 API key。")
            return null
        }
        if (replacementApiKey.any { it.code < 0x20 || it.code == 0x7f }) {
            inform("API key 不能包含換行或控制字元。")
            return null
        }
        val nextKey = if (replacementApiKey.isEmpty()) apiKey else replacementApiKey.trim()
        if (nextKey.isBlank() || nextKey.any { it.isWhitespace() }) {
            inform("請輸入有效的 ${connection.provider.label} API key，且不要包含空白。")
            return null
        }
        return ResolvedConnection(connection, nextKey)
    }

    fun clearApiKey() {
        if (mutable.value.busy || !mutable.value.storageAvailable) return
        try {
            val provider = mutable.value.preferences.provider
            repository.clearApiKey(provider); apiKey = ""
            mutable.value = mutable.value.copy(hasApiKey = false, message = "已移除 ${provider.label} API key。", showReportInMessage = false)
        } catch (_: Exception) { inform("無法移除 API key，請重試。") }
    }

    /** Tests the displayed form without saving it, recording audio, or selecting any background knowledge. */
    fun testConnection(endpoint: String, deployment: String, replacementApiKey: String, speechKind: SpeechModel? = null, textKind: TextModel? = null, textDeployment: String? = null, sourceTranscript: String? = null) {
        if (mutable.value.busy || !mutable.value.storageAvailable) return
        val resolved = resolveConnection(endpoint, deployment, replacementApiKey, speechKind, textKind, textDeployment, sourceTranscript) ?: return
        mutable.value = mutable.value.copy(connectionTesting = true, message = null,
            lastConnectionReport = null, showReportInMessage = false)
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val result = withTimeout(75_000) { transport.probe(resolved.connection, resolved.apiKey) }
                recordDiagnostic(resolved.connection, resolved.apiKey, result.diagnostic, result.message, success = true)
            } catch (_: TimeoutCancellationException) {
                recordDiagnostic(resolved.connection, resolved.apiKey,
                    FoundryDiagnostic("連線測試", "PROBE_TIMEOUT"), "連線測試逾時，請檢查網路與資源端點後重試。", success = false)
            } catch (_: CancellationException) {
                // User cancellation and disposal must never turn on the microphone or create a transcript.
            } catch (failure: Exception) {
                val safe = failure as? TranslationFailure
                recordDiagnostic(resolved.connection, resolved.apiKey,
                    safe?.diagnostic ?: FoundryDiagnostic("連線測試", "UNKNOWN"),
                    safe?.message ?: "連線測試失敗，請檢查網路或稍後重試。", success = false)
            } finally {
                mutable.value = mutable.value.copy(connectionTesting = false)
                probeJob = null
            }
        }
        probeJob = job
        job.start()
    }

    fun cancelConnectionTest() {
        if (!mutable.value.connectionTesting) return
        inform("已取消連線測試，沒有啟用麥克風。")
        probeJob?.cancel()
    }

    fun showConnectionReport() {
        if (mutable.value.lastConnectionReport == null) return
        mutable.value = mutable.value.copy(message = "可複製或分享以下診斷資訊。", showReportInMessage = true)
    }

    fun downloadDiagnosticLog() {
        try {
            services.exporter.saveDiagnostic("LiveLingo-diagnostic-${services.currentTimeMillis()}.txt", diagnostics.report())
        } catch (_: Exception) { inform("無法開啟診斷紀錄的儲存畫面，請重試。") }
    }

    fun exportConnectionReport() {
        val report = mutable.value.lastConnectionReport ?: return
        try { services.exporter.export("LiveLingo_connection_diagnostic_${services.currentTimeMillis()}.txt", "text/plain", report) }
        catch (_: Exception) { inform("無法分享診斷資訊，請使用複製功能。") }
    }

    private fun recordDiagnostic(connection: FoundryConnection, secret: String, diagnostic: FoundryDiagnostic,
                                 message: String, success: Boolean, showDialog: Boolean = true) {
        if (mutable.value.connectionTesting) {
            diagnostics.event("probe_result", "provider=${connection.provider} speech=${connection.speechModel} " +
                diagnostics.safeFields(null, diagnostic, secret))
        }
        val safeMessage = safeDiagnosticField(message, secret)
        mutable.value = mutable.value.copy(
            message = if (showDialog) safeMessage else null,
            lastConnectionReport = connectionReport(connection, diagnostic, safeMessage, success, services.currentTimeMillis(), secret),
            lastConnectionReportTitle = if (success) "連線測試成功" else "${connection.provider.label} 連線失敗",
            showReportInMessage = showDialog,
        )
    }

    fun saveKnowledge(id: String?, name: String, content: String): Boolean {
        if (mutable.value.active || !mutable.value.storageAvailable) return false
        val entry = BackgroundKnowledge(id ?: services.uniqueId(), name.trim(), content.trim())
        if (entry.name.isBlank() || entry.name.length > 80 || entry.content.isBlank() || entry.content.length > 12_000) {
            inform("請填寫名稱（1–80 字）及背景內容（1–12,000 字）。")
            return false
        }
        val entries = mutable.value.knowledge.filterNot { it.id == entry.id } + entry
        return try {
            repository.saveKnowledge(entries)
            mutable.value = mutable.value.copy(knowledge = entries)
            true
        } catch (_: Exception) { inform("背景知識無法儲存，請確認裝置儲存空間。"); false }
    }

    fun deleteKnowledge(id: String) {
        if (mutable.value.active || !mutable.value.storageAvailable) return
        try {
            val entries = mutable.value.knowledge.filterNot { it.id == id }
            repository.saveKnowledge(entries)
            mutable.value = mutable.value.copy(knowledge = entries)
            if (mutable.value.preferences.knowledgeId == id) selectKnowledge(null)
        } catch (_: Exception) { inform("背景知識無法刪除，請重試。") }
    }

    fun setSpeaker(label: String) { mutable.value = mutable.value.copy(speaker = label.trim().take(80).ifEmpty { "未標記" }) }

    fun setAutoTranscribe(enabled: Boolean) {
        if (!mutable.value.busy) changePreferences(mutable.value.preferences.copy(autoTranscribe = enabled))
    }

    internal fun requestSpeechBackup(recordId: String) {
        val state = mutable.value
        val request = manualBackup ?: return
        if (state.current?.id != recordId || !state.canRequestBackup) return
        mutable.value = state.copy(manualRequested = true)
        diagnostics.event("manual_asr_requested", "meeting_ms=${state.current.createdAtMs} video=${state.videoSession}")
        request.value = true
    }

    fun start() = startSession(null)
    internal fun startVideo(request: LiveVideoRequest) = startSession(request)

    private fun startSession(videoRequest: LiveVideoRequest?) {
        val snapshot = mutable.value
        if (snapshot.busy || sessionJob?.isActive == true || !snapshot.storageAvailable) return
        if (!snapshot.transcriptSaved) { inform("目前逐字稿尚未完整儲存，請先匯出並確認儲存空間，再重新開啟 App。"); return }
        audioSourceUnavailableReason()?.let { inform(it); return }
        val connection = snapshot.preferences.connection()
        connection.validationError()?.let { inform("請先到「設定」完成 ${connection.provider.label} 連線。$it"); return }
        if (apiKey.isBlank()) { inform("請先到「設定」儲存 ${connection.provider.label} API key。"); return }
        if (videoRequest != null && (video == null || !connection.supportsVideo() || snapshot.preferences.audioSource != AudioSource.MICROPHONE)) {
            inform("請選擇 GPT-Live 1.2 和麥克風，再開始影像翻譯。")
            return
        }
        val sessionApiKey = apiKey
        val captions = snapshot.preferences.audioSource == AudioSource.TEAMS_CAPTIONS
        val realtimeAudio = !captions && connection.speechModel == SpeechModel.REALTIME_TRANSLATE
        val settings = SessionSettings(
            if (realtimeAudio) Language.AUTO else snapshot.preferences.source, snapshot.preferences.target,
            if (realtimeAudio) null else snapshot.knowledge.find { it.id == snapshot.preferences.knowledgeId },
            snapshot.preferences.pace, snapshot.preferences.quality,
            snapshot.preferences.provider,
            snapshot.preferences.audioSource,
            connection.speechModel,
            autoTranscribe = snapshot.preferences.autoTranscribe && !captions && connection.canRecoverSpeech(),
        )
        settings.validationError()?.let { inform(it); return }
        if ((captions || connection.speechModel.transcribes) && connection.textDeployment.isBlank()) {
            inform("此轉錄方案需設定文字翻譯模型；請到設定選擇 GPT-6 Luna 或其他文字模型。"); return
        }
        val now = services.currentTimeMillis()
        val id = services.uniqueId()
        val title = (videoRequest?.let { "${it.source.label} · " } ?: "") + "${settings.sourceLanguage.label} → ${settings.targetLanguage.label}"
        val initialRates = snapshot.preferences.costRateOverrides[connection.costRateKey()] ?: connection.defaultCostRates()
        val rates = if (!captions && connection.canRecoverSpeech() && initialRates.sourcePerMinute == null)
            initialRates.copy(sourcePerMinute = connection.asTranscriber().defaultCostRates().voicePerMinute) else initialRates
        val record = TranscriptRecord(id, title, now, settings, usage = MeetingUsage(id, title, now,
            connection.provider, if (captions) "Teams 字幕" else connection.deployment, connection.textDeployment, rates),
            captionConnection = connection.takeIf { captions })
        try { repository.saveTranscript(record) }
        catch (_: Exception) { inform("無法建立逐字稿，尚未開始收音。請確認儲存空間。"); return }
        launchSession(record, connection, sessionApiKey, snapshot.preferences.paragraphModel().takeIf { !captions && snapshot.preferences.aiParagraphs }.orEmpty(),
            videoRequest = videoRequest)
    }

    fun resumeCaptions(id: String) {
        val state = mutable.value
        if (state.busy || !state.storageAvailable || !state.transcriptSaved) return
        val record = state.history.find { it.id == id } ?: return
        val saved = record.captionConnection ?: return
        if (record.pendingCaptions().isEmpty()) return
        val connection = if (saved.textDeployment.isBlank()) {
            val configured = state.preferences.copy(provider = saved.provider).connection()
            if (configured.textDeployment.isBlank()) {
                inform("請先在設定選擇這場會議使用的文字模型，再補譯。")
                return
            }
            saved.copy(textDeployment = configured.textDeployment, textModelKind = configured.textModelKind)
        } else saved
        connection.validationError()?.let { inform(it); return }
        val key = runCatching { repository.apiKey(connection.credentialEndpoint()) }.getOrNull()
        if (key.isNullOrBlank()) { inform("請先設定這場會議原本使用的翻譯服務與 API key，再補譯。"); return }
        launchSession(record, connection, key, "", replayOnly = true, textOnly = true)
    }

    private fun hasPendingAudio(id: String): Boolean = AudioJournal.readState(services.storage, id)?.let {
        !it.blocked && it.pendingChunks > 0
    } ?: false

    fun resumePendingAudio(id: String) {
        val snapshot = mutable.value
        if (snapshot.busy || !snapshot.storageAvailable || !snapshot.transcriptSaved) return
        val record = snapshot.history.find { it.id == id } ?: return
        try {
            val pending = AudioJournal.readState(services.storage, id) ?: return
            if (pending.blocked || pending.pendingChunks == 0L) return
            pending.connection.validationError()?.let { inform(it); return }
            val key = repository.apiKey(pending.connection.credentialEndpoint())
            if (key.isBlank()) { inform("請先設定原錄音所使用服務的 API key，再補回待處理錄音。"); return }
            launchSession(record, pending.connection, key, "", replayOnly = true)
        } catch (failure: Exception) {
            diagnostics.event("recovery_open_failed", diagnostics.safeFields(failure, null, apiKey))
            inform("無法讀取待處理錄音或原服務金鑰，錄音與逐字稿仍保留在裝置。")
        }
    }

    private fun launchSession(record: TranscriptRecord, connection: FoundryConnection, sessionApiKey: String,
                              paragraphModel: String, replayOnly: Boolean = false, textOnly: Boolean = false,
                              videoRequest: LiveVideoRequest? = null) {
        val snapshot = mutable.value
        val settings = record.settings
        val captions = settings.audioSource == AudioSource.TEAMS_CAPTIONS
        val transcriptAttemptId = services.uniqueId()
        val mode = when { videoRequest != null -> "video_${videoRequest.source.name}"; textOnly -> "text_recovery"; replayOnly -> "audio_recovery"; captions -> "captions"; else -> "live" }
        val config = "app=$APP_VERSION meeting_ms=${record.createdAtMs} mode=$mode provider=${connection.provider} " +
            "speech=${connection.speechModel} text=${connection.textModelKind} input=${settings.audioSource} " +
            "source=${settings.sourceLanguage} target=${settings.targetLanguage}"
        val eligible = !replayOnly && !textOnly && !captions && connection.canRecoverSpeech()
        val request = if (eligible) MutableStateFlow(false) else null
        manualBackup = request
        diagnostics.event("session_begin", "$config auto_transcribe=${settings.autoTranscribe} live12=${connection.deployment == GPT_LIVE_12_ID} " +
            "auto_pref=${snapshot.preferences.autoTranscribe} text_configured=${connection.textDeployment.isNotBlank()} asr_eligible=$eligible")
        // This queue absorbs disk scheduling only; network outages use the persistent journal.
        val queue = Channel<ByteArray>(Channel.UNLIMITED)
        if (replayOnly) queue.close()
        audio = queue
        sessionFailure = null
        mutable.value = snapshot.copy(phase = ConnectionPhase.CONNECTING, current = record, transcriptSaved = true,
            history = listOf(record) + snapshot.history.filterNot { it.id == record.id },
            meetingCosts = record.usage?.let { listOf(it) + snapshot.meetingCosts.filterNot { old -> old.id == record.id } } ?: snapshot.meetingCosts,
            message = null, lastConnectionReport = null, showReportInMessage = false,
            captionHint = null,
            paragraphStatus = if (captions) null else if (paragraphModel.isBlank()) "基本分段；AI 語意分段可至設定指定文字模型。" else "AI 語意分段：等待可分段內容",
            audioInputStatus = AudioInputStatus(), streamNotice = null, sessionIssue = null, recoveryStatus = null,
            backupStatus = null, replayingSavedAudio = replayOnly, videoSession = videoRequest != null, pendingInWindow = 0,
            hadSignal = false, speechSeen = false, manualRequested = false, noAudioPackets = false, translationDrafts = emptyMap())
        sessionJob = scope.launch {
            var listeningStarted = false
            val videoStats = VideoCaptionStats()
            var meterTicks = 0
            var signalTicks = 0
            var silencedTicks = 0
            fun updateMeter(status: AudioInputStatus) {
                if (mutable.value.current?.id != record.id ||
                    mutable.value.phase !in setOf(ConnectionPhase.LISTENING, ConnectionPhase.RECONNECTING)) return
                meterTicks++
                if (status.signalPresent) signalTicks++
                if (status.silencedBySystem) silencedTicks++
                mutable.value = mutable.value.copy(audioInputStatus = status, hadSignal = signalTicks > 0,
                    noAudioPackets = videoStats.audioReports >= 3 && videoStats.audioPackets == 0L && videoStats.audioBytes <= 0)
            }
            fun markSpeechSeen() {
                if (!mutable.value.speechSeen && mutable.value.current?.id == record.id)
                    mutable.value = mutable.value.copy(speechSeen = true)
            }
            var stage = "prepare_input"
            var recoveryJournal: AudioJournal? = null
            var attempt = 0
            fun trace(event: String, extra: String = "") {
                val audioState = recoveryJournal?.state
                val counters = if (audioState == null) "" else " audio_saved_ms=${audioState.bytes / 48} " +
                    "audio_committed_ms=${audioState.confirmedBytes / 48} pending_chunks=${audioState.pendingChunks} replay_blocked=${audioState.blocked}"
                diagnostics.event(event, "meeting_ms=${record.createdAtMs} stage=$stage phase=${mutable.value.phase} attempt=$attempt$counters $extra")
            }
            fun startParagraphs() {
                if (paragraphModel.isNotBlank() && paragraphJob == null) paragraphJob = scope.launch {
                    while (isActive && mutable.value.current?.id == record.id && mutable.value.active) {
                        delay(8_000)
                        formatParagraphs(record.id, connection, sessionApiKey, paragraphModel)
                    }
                }
            }
            try {
                if (videoRequest != null) {
                    // WebRTC owns both media tracks. Never run AudioRecord or the replay journal in parallel.
                    stage = "webrtc_connect"
                    val callbacks = VideoCallbacks(
                        stats = videoStats,
                        manualBackup = request,
                        onLiveSpeech = ::markSpeechSeen,
                        backupStatus = { status ->
                            if (status != null) trace("video_speech_backup", videoStats.transportFields())
                            mutable.value = mutable.value.copy(backupStatus = status)
                        },
                        level = { level -> updateMeter(AudioInputStatus(level = level, signalPresent = level > 0.0221f)) },
                        ready = {
                            ensureActive()
                            if (mutable.value.phase != ConnectionPhase.CONNECTING) throw CancellationException()
                            stage = "webrtc_stream"
                            listeningStarted = true
                            mutable.value = mutable.value.copy(phase = ConnectionPhase.LISTENING)
                            trace("ready")
                            startParagraphs()
                        },
                        transcript = { delta ->
                            val label = mutable.value.speaker.takeIf { it != "未標記" && delta.channel == TranscriptChannel.INPUT }
                            val fragment = TranscriptFragment(services.uniqueId(), delta.channel, delta.startMs, delta.endMs, delta.text, label)
                            when {
                                delta.previewOnly -> showVoiceDraft(delta)
                                delta.translationPending -> {
                                    val current = checkNotNull(mutable.value.current)
                                    replaceRecord(current.copy(pendingTranslations = current.pendingTranslations + fragment,
                                        captionConnection = connection), delta.voiceSlot)
                                    mutable.value = mutable.value.copy(transcriptSaved = false)
                                    persistCurrentTranscript(record.id)
                                    mutable.value = mutable.value.copy(transcriptSaved = true)
                                }
                                else -> appendCaption(record.id, fragment, rawDelta = true, settledSlot = delta.voiceSlot)
                            }
                        },
                        usage = { recordUsage(record.id, it) },
                        stopping = { mutable.value = mutable.value.copy(phase = ConnectionPhase.STOPPING) },
                        notice = { message ->
                            mutable.value.current?.let { replaceRecord(it.copy(contentFilterCount = it.contentFilterCount + 1)) }
                            mutable.value = mutable.value.copy(streamNotice = message, transcriptSaved = false, backupStatus = null)
                        },
                    )
                    withVideoSpeechBackup(transport, connection, sessionApiKey, settings, callbacks) { guarded ->
                        checkNotNull(video).runCaptioned(videoRequest, connection, sessionApiKey, settings, guarded) {
                            HttpTextTranslator(services.createHttpClient())
                        }
                    }
                    return@launch
                }
                // Android must create its microphone foreground service while Activity is visible,
                // not after the potentially slow Foundry handshake.
                try {
                    if (!replayOnly) services.microphone.prepareSource(settings.audioSource, onStatus = ::updateMeter, onError = { microphoneFailed(it, record.id) })
                    ensureActive()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    throw TranslationFailure((failure as? AudioCaptureFailure)?.message ?: "無法準備背景翻譯音源。請在 App 前景開始，並允許所需的錄音或音訊擷取授權。", cause = failure)
                }
                if (captions || textOnly) {
                    stage = "text_translation"
                    val stop = CompletableDeferred<Unit>()
                    captionStop = stop
                    val incoming = if (replayOnly) null else {
                        val input = services.microphone as? TeamsCaptionInput
                            ?: throw TranslationFailure("此裝置無法擷取 Teams 字幕。")
                        input.startCaptions { hint -> mutable.value = mutable.value.copy(captionHint = hint) }
                    }
                    mutable.value = mutable.value.copy(phase = ConnectionPhase.LISTENING)
                    listeningStarted = true
                    trace("ready")
                    val translator = HttpTextTranslator(services.createHttpClient())
                    translator.setUsageListener { recordUsage(record.id, it.copy(id = "$transcriptAttemptId-${it.id}")) }
                    try {
                        processTeamsCaptions(incoming, stop,
                            saveInput = { caption ->
                                val end = (caption.atMs - record.createdAtMs).coerceAtLeast(1L)
                                val speaker = mutable.value.speaker.takeUnless { it == "未標記" }
                                appendCaption(record.id, TranscriptFragment(services.uniqueId(), TranscriptChannel.INPUT,
                                    (end - 1400).coerceAtLeast(0), end, caption.text, speaker))
                            },
                            pending = { mutable.value.current?.pendingCaptions().orEmpty() },
                            translate = { line ->
                                val fragments = mutable.value.current?.fragments.orEmpty()
                                val previous = if (captions) fragments.takeWhile { it.id != line.id }
                                    else fragments.filter { it.endMs <= line.startMs }.sortedBy { it.startMs }
                                val context = previous.filter { it.channel == TranscriptChannel.INPUT }.takeLast(3).joinToString(" ") { it.text }
                                if (replayOnly) translator.translate(connection, sessionApiKey, settings, line.text, context)
                                else translator.stream(connection, sessionApiKey, settings, line.text, context) { draft ->
                                    showVoiceDraft(TranscriptDelta(TranscriptChannel.OUTPUT, draft, line.startMs, line.endMs, voiceSlot = 0))
                                }
                            },
                            saveOutput = { line, text ->
                                appendCaption(record.id, line.copy(id = "translation-${line.id}", channel = TranscriptChannel.OUTPUT,
                                    text = text, speakerLabel = null), completedPendingId = line.id)
                            },
                            onStatus = { mutable.value = mutable.value.copy(recoveryStatus = it) },
                            onFailure = { failure ->
                                mutable.value = mutable.value.copy(translationDrafts = emptyMap())
                                trace("text_failure", diagnostics.safeFields(failure, (failure as? TranslationFailure)?.diagnostic, sessionApiKey))
                            })
                    } finally { translator.close(); captionStop = null }
                    return@launch
                }
                stage = "open_audio_journal"
                val journal = try { AudioJournal(services.storage, record.id, connection) }
                catch (failure: Exception) { throw TranslationFailure("無法建立或讀取錄音保存檔，尚未開始收音。請確認裝置儲存空間。", cause = failure) }
                recoveryJournal = journal
                journal.acknowledgeSaved(record.audioCheckpoint)
                if (replayOnly && journal.state.pendingChunks == 0L) return@launch
                RecoveringTranslationSession(journal, transport).run(sessionApiKey, settings, queue,
                    recoverDeferred = replayOnly,
                    manualBackup = request,
                    onManualInterrupted = {
                        trace("manual_asr_interrupted")
                        mutable.value = mutable.value.copy(manualRequested = false)
                    },
                    onDeferred = { range ->
                        trace("audio_deferred", "from_ms=${range.startBytes / 48} to_ms=${range.endBytes / 48}")
                        mutable.value = mutable.value.copy(recoveryStatus = "服務再次拒絕這段錄音，已保留供稍後補回。")
                    },
                    onSpeechBackup = {
                        trace("speech_backup", "manual_requested=${request?.value == true}")
                        mutable.value = mutable.value.copy(backupStatus = "未收到字幕，已切換至 GPT Live Transcribe 補轉錄。")
                    },
                    onVoicePreview = { delta ->
                        if (delta.text.isNotBlank()) markSpeechSeen()
                        showVoiceDraft(delta)
                    },
                    onAttempt = { index, _ ->
                        mutable.value = mutable.value.copy(translationDrafts = emptyMap())
                        attempt = index + 1
                        stage = "connect"
                        trace("connection_attempt")
                    },
                    onReady = {
                        stage = "start_input"
                        ensureActive()
                        if (!mutable.value.active || mutable.value.phase == ConnectionPhase.STOPPING) {
                            if (!listeningStarted && !replayOnly) throw CancellationException()
                        }
                        if (!listeningStarted && !replayOnly) try { services.microphone.start(
                            onAudio = { bytes ->
                                val currentState = mutable.value
                                if (currentState.current?.id == record.id && currentState.active) {
                                    val result = queue.trySend(bytes.copyOf())
                                    if (result.isFailure && !result.isClosed) microphoneFailed("裝置寫入錄音的速度不足，已停止收音；已保存的錄音與文字仍保留。", record.id)
                                }
                            },
                            onError = { microphoneFailed(it, record.id) },
                        ) } catch (cancelled: CancellationException) { throw cancelled }
                        catch (failure: Exception) {
                            throw TranslationFailure((failure as? AudioCaptureFailure)?.message ?: if (settings.audioSource == AudioSource.MICROPHONE)
                                "無法啟用麥克風。請允許麥克風權限，並確認沒有其他 App 或通話占用麥克風，再重新開始。"
                            else "無法啟用所選播放音源。請確認音訊擷取授權與裝置音訊狀態，再重新開始。", cause = failure)
                        }
                        ensureActive()
                        if (mutable.value.phase != ConnectionPhase.STOPPING) mutable.value = mutable.value.copy(
                            phase = ConnectionPhase.LISTENING,
                            recoveryStatus = if (journal.state.deferred.isNotEmpty() && !replayOnly) "部分錄音待補回，後續發言繼續翻譯。"
                                else if (mutable.value.recoveryStatus != null || replayOnly) "已連線，正在補回待處理錄音；已有字幕會保留。" else null)
                        listeningStarted = true
                        stage = "stream"
                        trace("ready")
                        startParagraphs()
                    },
                    onSnapshot = { segment, attempt, events, checkpoint, publish ->
                        val complete = checkpoint != null
                        if (events.isNotEmpty()) {
                            if (!mutable.value.speechSeen && events.any { it.text.isNotBlank() }) markSpeechSeen()
                            val current = mutable.value.current ?: throw TranslationFailure("逐字稿狀態已遺失。")
                            val existing = current.fragments.filter { it.recoverySegment == segment }
                            val label = mutable.value.speaker.takeUnless { it == "未標記" }
                            val pending = mutableListOf<TranscriptFragment>()
                            val byId = (current.recoveredText + existing).associateBy { it.id }
                            val fragments = events.visibleVoiceEvents().mapNotNull { (index, event) ->
                                if (event.translationPending) {
                                    pending += TranscriptFragment("pending-$transcriptAttemptId-$segment-$attempt-$index",
                                        TranscriptChannel.INPUT, event.startMs, event.endMs, event.text, recoverySegment = segment)
                                    return@mapNotNull null
                                }
                                val id = "$transcriptAttemptId-$segment-$attempt-$index"
                                byId[id] ?: TranscriptFragment(id, event.channel, event.startMs, event.endMs,
                                    event.text, if (event.channel == TranscriptChannel.INPUT) label else null, recoverySegment = segment)
                            }
                            // A replay may return an empty channel. Never remove text already received there.
                            val preserved = if (complete) existing.filter { old -> fragments.none { it.channel == old.channel } } else emptyList()
                            val changed = complete && existing.isNotEmpty() && existing.map { it.text } != fragments.map { it.text }
                            // Also evict superseded preview fragments from the draft of this replay attempt.
                            val snapshotIds = events.indices.mapTo(mutableSetOf()) { "$transcriptAttemptId-$segment-$attempt-$it" }
                            val updated = if (!publish) current.copy(recoveredText =
                                current.recoveredText.filterNot { it.id in snapshotIds } + fragments)
                            else current.copy(
                                fragments = current.fragments.filterNot { it.recoverySegment == segment } + fragments + preserved,
                                recoveredText = current.recoveredText.filterNot { it.id in snapshotIds } +
                                    if (changed) existing.filterNot { it in current.recoveredText } else emptyList(),
                                paragraphLayouts = if (changed) emptyList() else current.paragraphLayouts)
                            // Partial attempts still own their PCM. Publish deferred text with the
                            // completed transcript before the journal can acknowledge that audio.
                            val next = if (complete) updated.copy(
                                audioCheckpoint = checkpoint,
                                pendingTranslations = updated.pendingTranslations + pending,
                                captionConnection = updated.captionConnection ?: connection.takeIf { pending.isNotEmpty() })
                            else updated
                            if (complete && pending.isNotEmpty()) trace("translation_deferred", "count=${pending.size}")
                            replaceRecord(next, if (publish) events.last().voiceSlot else -1)
                            if (publish) mutable.value = mutable.value.copy(pendingInWindow = if (complete) 0 else pending.size)
                            if (publish && next.contentFilterCount > 0) mutable.value = mutable.value.copy(
                                streamNotice = "後續字幕已繼續更新。本次收到 ${next.contentFilterCount} 次內容安全篩選通知，被阻擋的片段可能不完整。")
                            mutable.value = mutable.value.copy(transcriptSaved = false)
                            try {
                                persistCurrentTranscript(record.id)
                                mutable.value = mutable.value.copy(transcriptSaved = true,
                                    recoveryStatus = if (journal.state.deferred.isNotEmpty() && !replayOnly) "部分錄音待補回，後續發言繼續翻譯。"
                                    else if (complete && mutable.value.recoveryStatus != null) "待處理片段已補回，繼續接收後續錄音。" else mutable.value.recoveryStatus)
                            } catch (cancelled: CancellationException) { throw cancelled }
                            catch (failure: Exception) {
                                stage = "save_transcript"
                                throw TranslationFailure("逐字稿無法寫入裝置，已停止收音。請先匯出目前逐字稿，再確認儲存空間。", cause = failure)
                            }
                        }
                    },
                    onRetry = { retry, failure ->
                        mutable.value = mutable.value.copy(translationDrafts = emptyMap())
                        trace("retry", "retry=$retry " + diagnostics.safeFields(failure, failure.diagnostic, sessionApiKey))
                        recordDiagnostic(connection, sessionApiKey, failure.diagnostic ?: FoundryDiagnostic(FoundryStages.STREAM, "TIMEOUT"),
                            failure.message.orEmpty(), success = false, showDialog = false)
                        mutable.value = mutable.value.copy(phase = ConnectionPhase.RECONNECTING,
                            recoveryStatus = "連線暫時中斷，正在自動重連（第 $retry 次）。" +
                                if (replayOnly) "已保存的錄音會在恢復後繼續補成文字。" else if (listeningStarted) "收音與本機保存仍持續，恢復後會自動補回文字。" else "連線成功後會開始收音。")
                    },
                    onUsage = { sample -> recordUsage(record.id, sample) },
                    allowRetry = { mutable.value.phase != ConnectionPhase.STOPPING },
                    contextForSegment = { segment ->
                        mutable.value.current?.fragments.orEmpty().filter { (it.recoverySegment ?: Long.MAX_VALUE) < segment }
                            .takeLast(40).joinToString("\n") { "${it.channel}: ${it.text}" }.takeLast(2_000)
                    },
                    attemptId = services::uniqueId,
                    stopCapture = { try { services.microphone.stop() } finally { queue.close() } },
                    onNotice = { notice ->
                        if (notice.diagnostic.code == "CONTENT_FILTER") mutable.value = mutable.value.copy(translationDrafts = emptyMap())
                        trace("service_notice", diagnostics.safeFields(null, notice.diagnostic, sessionApiKey))
                        val current = mutable.value.current?.takeIf { it.id == record.id }
                        if (current != null && notice.diagnostic.code == "CONTENT_FILTER") {
                            val count = current.contentFilterCount.coerceAtMost(Int.MAX_VALUE - 1) + 1
                            replaceRecord(current.copy(contentFilterCount = count))
                            val safeMessage = safeDiagnosticField(notice.message, sessionApiKey)
                            mutable.value = mutable.value.copy(streamNotice = safeMessage, transcriptSaved = false,
                                lastConnectionReport = connectionReport(connection, notice.diagnostic, safeMessage,
                                    false, services.currentTimeMillis(), sessionApiKey, warning = !notice.sessionEnded),
                                lastConnectionReportTitle = "${connection.provider.label} 內容篩選通知")
                            try {
                                persistCurrentTranscript(record.id)
                                mutable.value = mutable.value.copy(transcriptSaved = true)
                            } catch (cancelled: CancellationException) { throw cancelled }
                            catch (failure: Exception) { throw TranslationFailure("內容篩選記錄無法寫入裝置，已停止收音；請先匯出目前逐字稿。", cause = failure) }
                        }
                    })
            } catch (failure: TimeoutCancellationException) {
                trace("session_timeout", diagnostics.safeFields(failure, null, sessionApiKey))
                sessionFailure = "連線等待逾時，請檢查服務狀態。已收到的字幕已保留。"
            } catch (_: CancellationException) {
                // User stop during connection and disposal intentionally cancel; microphone errors supply their own message.
            } catch (failure: Exception) {
                trace("session_failure", diagnostics.safeFields(failure, (failure as? TranslationFailure)?.diagnostic, sessionApiKey))
                sessionFailure = when (failure) {
                    is AudioCaptureFailure -> failure.message
                    is TranslationFailure -> safeDiagnosticField(failure.message.orEmpty(), sessionApiKey)
                    else -> "翻譯處理發生未預期的錯誤。請下載診斷紀錄以確認原因。"
                }
                (failure as? TranslationFailure)?.diagnostic?.let { diagnostic ->
                    recordDiagnostic(connection, sessionApiKey, diagnostic, sessionFailure.orEmpty(), success = false, showDialog = !listeningStarted)
                }
            } finally {
                manualBackup = null
                mutable.value = mutable.value.copy(translationDrafts = emptyMap())
                captionStop = null
                runCatching { services.microphone.stop() }
                queue.cancel()
                audio = null
                withContext(NonCancellable) {
                    paragraphJob?.cancelAndJoin()
                    paragraphJob = null
                    if (sessionFailure == null && paragraphModel.isNotBlank() && !runCatching { hasPendingAudio(record.id) }.getOrDefault(true))
                        formatParagraphs(record.id, connection, sessionApiKey, paragraphModel, final = true)
                }
                transport.setUsageListener {}
                paragraphFormatter?.setUsageListener {}
                mutable.value.current?.takeIf { it.id == record.id }?.let { current ->
                    replaceRecord(current.copy(usage = current.usage?.copy(endedAtMs = services.currentTimeMillis())))
                    if (current.usage?.samples?.isNotEmpty() == true) mutable.value = mutable.value.copy(transcriptSaved = false)
                }
                val latest = mutable.value.current?.takeIf { it.id == record.id }
                // A cancelled periodic formatter can leave a newer in-memory layout after a fragment
                // write marked the transcript saved. Flush received text after joining it; an empty,
                // already-saved session needs no extra IO (including denied or cancelled capture).
                if (latest != null && (latest.fragments.isNotEmpty() || !mutable.value.transcriptSaved)) {
                    var saved = false
                    // persistCurrentTranscript already moves IO to Default. Keep this outer cleanup
                    // on the same dispatcher so returning to a cancelled session cannot skip phase/release.
                    withContext(NonCancellable) {
                        try { persistCurrentTranscript(record.id); saved = true }
                        catch (failure: Exception) {
                            stage = "final_save"
                            trace("save_failed", diagnostics.safeFields(failure, null, sessionApiKey))
                            sessionFailure = "最後收到的字幕無法寫入裝置。請先從逐字稿匯出目前內容，再確認儲存空間。"
                        }
                    }
                    mutable.value = mutable.value.copy(transcriptSaved = saved)
                }
                mutable.value = mutable.value.copy(
                    phase = if (sessionFailure != null) ConnectionPhase.ERROR else ConnectionPhase.IDLE,
                    // A stopped session must leave saved captions readable. Diagnostics are opt-in.
                    message = if (listeningStarted && sessionFailure != null) null else sessionFailure ?: mutable.value.message,
                    showReportInMessage = if (listeningStarted && sessionFailure != null) false else mutable.value.showReportInMessage,
                    sessionIssue = sessionFailure,
                    audioInputStatus = AudioInputStatus(),
                    pendingAudioIds = mutable.value.history.filter { runCatching { hasPendingAudio(it.id) }.getOrDefault(true) }.map { it.id }.toSet(),
                    recoveryStatus = null, captionHint = null, pendingInWindow = 0,
                    replayingSavedAudio = false, videoSession = false, backupStatus = null,
                )
                val endState = mutable.value
                val fragments = endState.current?.fragments.orEmpty()
                val inputChars = fragments.sumOf { if (it.channel == TranscriptChannel.INPUT) it.text.length else 0 }
                val outputChars = fragments.sumOf { if (it.channel == TranscriptChannel.OUTPUT) it.text.length else 0 }
                val counts = "input_chars=$inputChars output_chars=$outputChars meter_ticks=$meterTicks signal_ticks=$signalTicks silenced_ticks=$silencedTicks"
                val videoCounts = if (videoRequest == null) "" else " view_auto=${videoRequest.translateVisibleText} ${videoStats.fields()}"
                if (videoRequest != null) trace("webrtc_summary", videoStats.transportFields())
                trace("session_end", "$counts$videoCounts transcript_saved=${endState.transcriptSaved} pending_text=${endState.current?.pendingCaptions()?.size ?: 0} " +
                    "pending_audio=${record.id in endState.pendingAudioIds}")
                // Do not dismiss the Android foreground service until the final network
                // frames and transcript writes have completed.
                services.microphone.releaseSession()
            }
        }
    }

    private suspend fun appendCaption(id: String, fragment: TranscriptFragment, completedPendingId: String? = null,
                                      rawDelta: Boolean = false, settledSlot: Int = 0) {
        val record = mutable.value.current?.takeIf { it.id == id } ?: throw TranslationFailure("逐字稿已變更。")
        val formatted = if (rawDelta) fragment
        else if (record.settings.audioSource == AudioSource.TEAMS_CAPTIONS) {
            fragment.copy(text = fragment.text.trim() + "\n")
        } else {
            val output = record.fragments.filter { it.channel == TranscriptChannel.OUTPUT }.sortedBy { it.startMs }
            val before = output.lastOrNull { it.startMs <= fragment.startMs }?.text.orEmpty()
            val after = output.firstOrNull { it.startMs > fragment.startMs }?.text.orEmpty()
            val text = separatedTranscript(before, fragment.text)
            fragment.copy(text = if (separatedTranscript(text, after) != after) "$text " else text)
        }
        replaceRecord(record.copy(fragments = record.fragments + formatted,
            pendingTranslations = record.pendingTranslations.filterNot { it.id == completedPendingId }), if (fragment.channel == TranscriptChannel.OUTPUT) settledSlot else -1)
        mutable.value = mutable.value.copy(transcriptSaved = false)
        try { persistCurrentTranscript(id) }
        catch (e: CancellationException) { throw e }
        catch (failure: Exception) { throw TranslationFailure("字幕無法儲存，請先匯出逐字稿。", cause = failure) }
        mutable.value = mutable.value.copy(transcriptSaved = true)
    }

    private suspend fun recordUsage(id: String, sample: UsageSample) {
        val current = mutable.value.current?.takeIf { it.id == id } ?: return
        val usage = current.usage ?: return
        replaceRecord(current.copy(usage = usage.update(sample)))
        mutable.value = mutable.value.copy(transcriptSaved = false)
        try {
            persistCurrentTranscript(id)
            mutable.value = mutable.value.copy(transcriptSaved = true)
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { throw TranslationFailure("用量無法儲存，請確認裝置儲存空間。", cause = failure) }
    }

    fun costRates(): CostRates {
        val connection = mutable.value.preferences.connection()
        return if (connection.validationError() == null)
            mutable.value.preferences.costRateOverrides[connection.costRateKey()] ?: connection.defaultCostRates()
        else connection.defaultCostRates()
    }

    fun saveCostRates(rates: CostRates, meetingId: String? = null): Boolean {
        if (mutable.value.busy || !mutable.value.storageAvailable || !rates.valid()) return false
        val edited = rates.copy(note = "使用者設定費率", checkedDate = taipeiDate(services.currentTimeMillis()))
        return try {
            if (meetingId == null) {
                val connection = mutable.value.preferences.connection()
                connection.validationError()?.let { inform("請先完成連線設定。$it"); return false }
                val preferences = mutable.value.preferences.copy(costRateOverrides =
                    mutable.value.preferences.costRateOverrides + (connection.costRateKey() to edited))
                repository.savePreferences(preferences)
                mutable.value = mutable.value.copy(preferences = preferences)
            } else {
                val meeting = mutable.value.meetingCosts.find { it.id == meetingId } ?: return false
                val updated = meeting.copy(rates = edited)
                val transcript = mutable.value.history.find { it.id == meetingId }
                if (transcript != null) {
                    val next = transcript.copy(usage = updated)
                    repository.saveTranscript(next); replaceRecord(next)
                } else {
                    repository.saveMeetingUsage(updated)
                    mutable.value = mutable.value.copy(meetingCosts = mutable.value.meetingCosts.map { if (it.id == meetingId) updated else it })
                }
            }
            true
        } catch (_: Exception) { inform("費率無法儲存，請確認裝置儲存空間。"); false }
    }

    private suspend fun persistCurrentTranscript(id: String) = transcriptWrites.withLock {
        val latest = mutable.value.current?.takeIf { it.id == id } ?: return@withLock
        withContext(Dispatchers.Default) { repository.saveTranscript(latest) }
    }

    private suspend fun formatParagraphs(id: String, connection: FoundryConnection, key: String, model: String, final: Boolean = false) {
        val snapshot = mutable.value.current?.takeIf { it.id == id } ?: return
        val windows = paragraphWindows(snapshot, final)
        if (windows.isEmpty() || windows.all { currentParagraphLayout(snapshot, it) != null }) {
            mutable.value = mutable.value.copy(paragraphStatus = paragraphProgress(snapshot))
            return
        }
        try {
            mutable.value = mutable.value.copy(paragraphStatus = "AI 正在整理標點與段落…")
            val formatter = paragraphFormatter ?: HttpParagraphFormatter(services.createHttpClient()).also { paragraphFormatter = it }
            formatter.setUsageListener { sample -> recordUsage(id, sample) }
            val layouts = withTimeout(22_000) {
                if (final) formatter.finish(connection, key, model, snapshot) else formatter.format(connection, key, model, snapshot)
            }
            val latest = mutable.value.current?.takeIf { it.id == id } ?: return
            val accepted = layouts.filter { layout ->
                val originalReference = layout.originalReference
                val window = windows.find { it.channel == layout.channel && it.source == layout.source }
                val validBoundaries = paragraphCandidateEnds(layout.source).toSet() + layout.punctuation.map { it.offset } +
                    window?.existingBreakIds().orEmpty().mapNotNull { window?.ends?.getOrNull(it - 1) }
                captionSourceText(latest, layout.channel).startsWith(layout.source) &&
                    window != null && validPunctuation(layout.source, layout.punctuation, layout.finalized) &&
                    (!layout.finalized || final) &&
                    layout.breakOffsets.all { it in validBoundaries } &&
                    (layout.channel != TranscriptChannel.OUTPUT ||
                        (originalReference == windows.find { it.channel == TranscriptChannel.INPUT }?.source &&
                            (originalReference == null || captionSourceText(latest, TranscriptChannel.INPUT).startsWith(originalReference))))
            }
            if (accepted.isEmpty()) {
                mutable.value = mutable.value.copy(paragraphStatus = "字幕已更新，等待下一次 AI 分段。")
                return
            }
            replaceRecord(latest.copy(paragraphLayouts = latest.paragraphLayouts.filter { old -> accepted.none { it.channel == old.channel } } + accepted))
            mutable.value = mutable.value.copy(transcriptSaved = false)
            persistCurrentTranscript(id)
            mutable.value = mutable.value.copy(paragraphStatus = paragraphProgress(mutable.value.current!!), transcriptSaved = true)
        } catch (_: TimeoutCancellationException) {
            mutable.value = mutable.value.copy(paragraphStatus = "AI 標點與分段逾時，先保留已收到的字幕。")
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) {
            val reason = (failure as? TranslationFailure)?.message?.let { safeDiagnosticField(it, key) }
                ?: "請檢查文字模型與配額"
            mutable.value = mutable.value.copy(paragraphStatus = "AI 標點與分段暫時無法使用：$reason；仍顯示原始字幕。")
        }
    }

    private fun microphoneFailed(message: String, recordId: String?) {
        scope.launch {
            if (!mutable.value.active || mutable.value.current?.id != recordId) return@launch
            diagnostics.event("input_interruption", "phase=${mutable.value.phase} input=${mutable.value.current?.settings?.audioSource}")
            sessionFailure = message
            services.microphone.stop()
            if (captionStop != null) captionStop?.complete(Unit) else sessionJob?.cancel()
        }
    }

    fun stop() {
        if (mutable.value.active) diagnostics.event("stop_requested", "phase=${mutable.value.phase}")
        if (mutable.value.videoSession) video?.stop()
        when (mutable.value.phase) {
            ConnectionPhase.CONNECTING, ConnectionPhase.RECONNECTING -> {
                mutable.value = mutable.value.copy(phase = ConnectionPhase.STOPPING)
                services.microphone.stop()
                audio?.close()
                sessionJob?.cancel()
            }
            ConnectionPhase.LISTENING -> {
                mutable.value = mutable.value.copy(phase = ConnectionPhase.STOPPING)
                services.microphone.stop()
                captionStop?.complete(Unit)
                // A normal channel close drains captured audio before the transport sends Stop.
                audio?.close()
                if (mutable.value.replayingSavedAudio) sessionJob?.cancel()
            }
            else -> Unit
        }
    }

    private fun showVoiceDraft(event: TranscriptDelta) {
        val drafts = mutable.value.translationDrafts
        val next = if (event.text.isEmpty()) drafts - event.voiceSlot else drafts + (event.voiceSlot to
            TranscriptFragment("live-draft-${event.voiceSlot}", TranscriptChannel.OUTPUT, event.startMs, event.endMs, event.text))
        mutable.value = mutable.value.copy(translationDrafts = next)
    }

    private fun replaceRecord(record: TranscriptRecord, settledSlot: Int = -1) {
        mutable.value = mutable.value.copy(
            translationDrafts = if (settledSlot < 0) mutable.value.translationDrafts else mutable.value.translationDrafts - settledSlot,
            current = if (mutable.value.current?.id == record.id) record else mutable.value.current,
            meetingCosts = record.usage?.let { usage ->
                (mutable.value.meetingCosts.filterNot { it.id == record.id } + usage.copy(title = record.title)).sortedByDescending { it.startedAtMs }
            } ?: mutable.value.meetingCosts,
            history = mutable.value.history.map { if (it.id == record.id) record else it },
        )
    }

    fun renameTranscript(id: String, title: String) {
        if (mutable.value.active || title.isBlank()) return
        val record = mutable.value.history.find { it.id == id } ?: return
        saveEditedRecord(record.copy(title = title.trim().take(120)))
    }

    fun labelFragment(recordId: String, fragmentId: String, label: String) {
        labelFragments(recordId, listOf(fragmentId), label)
    }

    fun labelFragments(recordId: String, fragmentIds: List<String>, label: String) {
        if (mutable.value.active) return
        val record = mutable.value.history.find { it.id == recordId } ?: return
        val revised = record.copy(fragments = record.fragments.map { fragment ->
            if (fragment.id in fragmentIds && fragment.channel == TranscriptChannel.INPUT)
                fragment.copy(speakerLabel = label.trim().take(80).ifBlank { null }) else fragment
        })
        saveEditedRecord(revised)
    }

    private fun saveEditedRecord(record: TranscriptRecord) {
        try { repository.saveTranscript(record); replaceRecord(record) }
        catch (_: Exception) { inform("逐字稿修改無法儲存，請重試。") }
    }

    fun deleteTranscript(id: String) {
        if (mutable.value.active || !mutable.value.storageAvailable) return
        try {
            AudioJournal.delete(services.storage, id)
            repository.deleteTranscript(id)
            mutable.value = mutable.value.copy(history = mutable.value.history.filterNot { it.id == id },
                current = mutable.value.current?.takeUnless { it.id == id },
                pendingAudioIds = mutable.value.pendingAudioIds - id)
        } catch (_: Exception) { inform("逐字稿無法刪除，請重試。") }
    }

    fun export(record: TranscriptRecord, format: String, channel: TranscriptChannel) {
        try {
            val suffix = if (channel == TranscriptChannel.INPUT) "original" else "translation"
            val text = when (format) {
                "srt" -> SubtitleExporter.srt(record, channel)
                "vtt" -> SubtitleExporter.vtt(record, channel)
                "json" -> WireJson.encodeToString(record)
                else -> SubtitleExporter.text(record)
            }
            val mime = when (format) { "vtt" -> "text/vtt"; "json" -> "application/json"; "srt" -> "application/x-subrip"; else -> "text/plain" }
            val filename = "LiveLingo_${record.createdAtMs}_${if (format in setOf("srt", "vtt")) suffix else "transcript"}.$format"
            services.exporter.export(filename, mime, text)
        } catch (_: Exception) { inform("無法匯出逐字稿，請確認可用的分享或檔案 App。") }
    }

    fun dispose() {
        if (mutable.value.videoSession) video?.stop()
        runCatching { services.microphone.stop() }
        runCatching { services.microphone.releaseSession() }
        audio?.close()
        scope.cancel()
        transport.close()
        paragraphFormatter?.close()
        apiKey = ""
    }
}

/** Final defense for report fields; startup server summaries are separately bounded and redacted. */
internal fun safeDiagnosticField(value: String, secret: String): String {
    val masked = if (secret.isEmpty()) value else value.replace(secret, "[已遮蔽]", ignoreCase = true)
    return masked.map { if (it.isISOControl() || it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069') ' ' else it }.joinToString("").take(600)
}

@OptIn(ExperimentalTime::class)
private fun connectionReport(connection: FoundryConnection, diagnostic: FoundryDiagnostic, message: String,
                             success: Boolean, timestamp: Long, secret: String, warning: Boolean = false): String {
    val endpointFamily = when {
        connection.endpoint.lowercase().contains(".openai.azure.com") -> "<resource>.openai.azure.com"
        connection.endpoint.lowercase().contains(".services.ai.azure.com") -> "<resource>.services.ai.azure.com"
        connection.endpoint.lowercase().contains(".cognitiveservices.azure.com") -> "<resource>.cognitiveservices.azure.com"
        else -> "<已遮蔽資源主機>"
    }
    val originalTime = Instant.fromEpochMilliseconds(timestamp).toString()
    val taiwanTime = Instant.fromEpochMilliseconds(timestamp + 8 * 60 * 60 * 1000).toString().removeSuffix("Z")
    return buildString {
        appendLine("LiveLingo $APP_VERSION · ${connection.provider.label} 連線診斷")
        appendLine("時間：$originalTime（台灣時間：$taiwanTime +08:00）")
        appendLine("結果：${if (warning) "通知（尚未收到工作階段結束事件）" else if (success) "成功" else "失敗"}")
        appendLine("階段：${safeDiagnosticField(diagnostic.stage, secret)}")
        appendLine("分類：${safeDiagnosticField(diagnostic.code, secret)}")
        diagnostic.minimalProbe?.let { appendLine("啟動設定：${if (it) "最小連線測試（只指定模型）" else "實際翻譯（含翻譯指令與所選背景）"}") }
        appendLine("HTTP 狀態：${diagnostic.httpStatus?.toString() ?: if (diagnostic.stage in setOf(FoundryStages.STREAM, FoundryStages.STOP)) "不適用（WebSocket 事件）" else "未取得"}")
        if (diagnostic.stage in setOf(FoundryStages.START, FoundryStages.STREAM, FoundryStages.STOP)) {
            appendLine("WebSocket 關閉碼：${safeWebSocketCloseCode(diagnostic.webSocketCloseCode)?.toString() ?: "未取得"}")
            appendLine("工作階段結束原因：${safeSessionCloseReason(diagnostic.sessionCloseReason) ?: "未收到可辨識的結束原因"}")
        }
        val rtc = diagnostic.stage.startsWith("WebRTC")
        val authentication = when {
            connection.provider == ModelProvider.OPENAI -> "Authorization: Bearer"
            rtc -> "Foundry 資源金鑰（Bearer，HTTP 401 時嘗試 api-key）"
            else -> "api-key 標頭"
        }
        appendLine("認證方式：$authentication")
        val safePath = when (connection.speechModel) {
            SpeechModel.GPT_LIVE -> "/live/sessions"
            SpeechModel.REALTIME_TRANSLATE -> "/realtime/translations"
            SpeechModel.LIVE_TRANSCRIBE -> "/realtime?intent=transcription"
            SpeechModel.MAI_TRANSCRIBE -> "/realtime?intent=transcription"
        }
        val basePath = if (connection.speechModel == SpeechModel.MAI_TRANSCRIBE) "/mai/v1" else if (connection.provider == ModelProvider.OPENAI) "/v1" else "/openai/v1"
        appendLine("資源：${if (rtc) "https" else "wss"}://${if (connection.provider == ModelProvider.OPENAI) "api.openai.com" else endpointFamily}$basePath$safePath")
        val preset = speechPreset(connection.deployment.trim(), connection.provider)?.takeIf { it.kind == connection.speechModel }
        appendLine("語音模型類型：${preset?.label ?: connection.speechModel.protocolLabel}")
        val knownModel = preset?.modelId?.takeIf { connection.provider == ModelProvider.OPENAI }
        appendLine("${if (connection.provider == ModelProvider.OPENAI) "模型" else "部署"}名稱：${knownModel?.let { safeDiagnosticField(it, secret) } ?: "已遮蔽（${connection.deployment.length} 個字元）"}")
        diagnostic.providerCode?.let { appendLine("服務錯誤碼：${safeDiagnosticField(it, secret)}") }
        diagnostic.providerType?.let { appendLine("服務錯誤類型：${safeDiagnosticField(it, secret)}") }
        diagnostic.providerParam?.let { appendLine("相關參數：${safeDiagnosticField(it, secret)}") }
        diagnostic.startupErrorSummary?.let { appendLine("服務錯誤摘要：${safeDiagnosticField(it, secret)}") }
        diagnostic.requestId?.let { appendLine("Request ID：${safeDiagnosticField(it, secret)}") }
        appendLine("說明：${safeDiagnosticField(message, secret)}")
        if (diagnostic.startupErrorSummary != null)
            appendLine("服務錯誤摘要已遮蔽已知敏感內容，分享前請確認。未附上請求標頭、音訊、逐字稿或完整設定。")
        else appendLine("此報告不含 API key、授權標頭、背景知識、音訊或逐字稿。")
    }
}
