@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package app.livelingo.app

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.Canvas as DrawCanvas
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.livelingo.core.*
import kotlinx.coroutines.delay
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

private val Ink = Color(0xFF17342F)
private val Mint = Color(0xFF147D68)
private val Canvas = Color(0xFFF4F7F4)
private val Purple = Color(0xFF6955A3)
private val Palette = lightColorScheme(primary = Mint, onPrimary = Color.White,
    secondary = Purple, background = Canvas, surface = Color.White,
    onSurface = Ink, onBackground = Ink, primaryContainer = Color(0xFFD8F2E8),
    secondaryContainer = Color(0xFFEDE7FA), surfaceVariant = Color(0xFFE8EEEA))

private enum class Page(val label: String, val glyph: String) {
    LIVE("即時翻譯", "≋"), KNOWLEDGE("背景知識", "◇"), HISTORY("逐字稿", "▤"), COSTS("費用統計", "$"), SETTINGS("設定", "⚙")
}

@Composable
fun LiveLingoApp(services: PlatformServices, retainedController: AppController? = null) {
    // Android owns a process-scoped controller so background sessions survive Activity recreation.
    // Other platforms still dispose their UI-scoped controller as before.
    val controller = remember(services, retainedController) { retainedController ?: AppController(services) }
    DisposableEffect(controller, retainedController) {
        onDispose { if (retainedController == null) controller.dispose() }
    }
    val state by controller.state.collectAsState()
    val video = controller.video
    val sharing = video?.status?.collectAsState()?.value
    var page by remember { mutableStateOf(Page.LIVE) }
    val clipboard = LocalClipboardManager.current
    var copiedReport by remember(state.lastConnectionReport) { mutableStateOf(false) }
    MaterialTheme(colorScheme = Palette) {
        BoxWithConstraints(Modifier.fillMaxSize().background(Canvas).safeDrawingPadding()) {
            val wide = maxWidth >= 760.dp
            Row(Modifier.fillMaxSize()) {
                if (wide) NavigationRail(containerColor = Color.White, modifier = Modifier.fillMaxHeight(), windowInsets = WindowInsets(0, 0, 0, 0)) {
                    Spacer(Modifier.height(20.dp))
                    BrandMark()
                    Spacer(Modifier.height(26.dp))
                    Page.entries.forEach { item ->
                        NavigationRailItem(selected = item == page, onClick = { page = item },
                            icon = { Text(item.glyph, fontSize = 23.sp) }, label = { Text(item.label) })
                    }
                }
                Column(Modifier.weight(1f)) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 22.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Row(Modifier.weight(1f).padding(end = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            if (!wide) BrandMark()
                            Column(Modifier.weight(1f)) {
                                Text("LiveLingo", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text("即時譯 · 讓對話跨越語言", style = MaterialTheme.typography.labelMedium, color = Mint, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text("v$APP_VERSION", style = MaterialTheme.typography.labelSmall, color = Color(0xFF657971))
                            StatusPill(state.phase, state.connectionTesting, state.audioInputStatus.silencedBySystem, state.replayingSavedAudio, state.current?.settings?.audioSource == AudioSource.TEAMS_CAPTIONS)
                        }
                    }
                    if (video != null && sharing?.source != null &&
                        sharing.phase in setOf(SharePhase.STARTING, SharePhase.SHARING)) {
                        Surface(color = Color(0xFFFFECE7), modifier = Modifier.fillMaxWidth()) {
                            Row(Modifier.padding(horizontal = 18.dp), verticalAlignment = Alignment.CenterVertically) {
                                val tag = if (sharing.phase == SharePhase.SHARING) "傳送中" else "準備中"
                                Text("● ${sharing.source.label} · $tag", color = Color(0xFF923E2C),
                                    style = MaterialTheme.typography.labelLarge, modifier = Modifier.weight(1f))
                                TextButton(onClick = video::pauseSharing) { Text("停止分享") }
                            }
                        }
                    }
                    Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
                        Box(Modifier.widthIn(max = 980.dp).fillMaxSize()) {
                            when (page) {
                                Page.LIVE -> LiveScreen(state, controller, onSettings = { page = Page.SETTINGS })
                                Page.KNOWLEDGE -> KnowledgeScreen(state, controller)
                                Page.HISTORY -> HistoryScreen(state, controller)
                                Page.COSTS -> CostScreen(state, controller, services)
                                Page.SETTINGS -> SettingsScreen(state, controller)
                            }
                        }
                    }
                    if (!wide) NavigationBar(containerColor = Color.White, windowInsets = WindowInsets(0, 0, 0, 0)) {
                        Page.entries.forEach { item ->
                            NavigationBarItem(selected = page == item, onClick = { page = item },
                                icon = { Text(item.glyph, fontSize = 22.sp) }, label = { Text(item.label, maxLines = 1) })
                        }
                    }
                }
            }
        }
        state.message?.let { message ->
            AlertDialog(onDismissRequest = controller::dismissMessage,
                title = { Text(if (state.showReportInMessage) state.lastConnectionReportTitle else "提示") },
                text = { SelectionContainer {
                    Column(Modifier.heightIn(max = 440.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        Text(message)
                        if (state.showReportInMessage) state.lastConnectionReport?.let {
                            HorizontalDivider()
                            Text(it, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                } },
                confirmButton = { TextButton(onClick = controller::dismissMessage) { Text("知道了") } },
                dismissButton = {
                    if (state.showReportInMessage && state.lastConnectionReport != null) {
                        TextButton(onClick = { clipboard.setText(AnnotatedString(state.lastConnectionReport!!)); copiedReport = true }) {
                            Text(if (copiedReport) "已複製" else "複製診斷")
                        }
                    }
                })
        }
    }
}

@Composable private fun BrandMark() {
    Box(Modifier.size(42.dp).background(Mint, RoundedCornerShape(14.dp)), contentAlignment = Alignment.Center) {
        Text("譯", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 22.sp)
    }
}

@Composable private fun StatusPill(phase: ConnectionPhase, testing: Boolean = false, silenced: Boolean = false, replaying: Boolean = false, captions: Boolean = false) {
    val text = if (testing) "測試連線" else when (phase) {
        ConnectionPhase.IDLE -> "待命"
        ConnectionPhase.CONNECTING -> "準備中"
        ConnectionPhase.RECONNECTING -> "自動重連"
        ConnectionPhase.LISTENING -> if (replaying) "補處理中" else if (captions) "字幕模式" else if (silenced) "收音受限" else "收音中"
        ConnectionPhase.STOPPING -> "整理字幕"
        ConnectionPhase.ERROR -> "已停止"
    }
    Surface(shape = CircleShape, color = if (silenced && phase == ConnectionPhase.LISTENING) Color(0xFF9A473E) else if (phase == ConnectionPhase.LISTENING) Mint else Color(0xFFE6ECE7)) {
        Text("● $text", Modifier.padding(horizontal = 12.dp, vertical = 7.dp), fontSize = 12.sp,
            color = if (phase == ConnectionPhase.LISTENING) Color.White else Ink)
    }
}

@Composable private fun SectionCard(title: String? = null, subtitle: String? = null, content: @Composable ColumnScope.() -> Unit) {
    Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(22.dp), colors = CardDefaults.cardColors(containerColor = Color.White)) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            title?.let { Text(it, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold) }
            subtitle?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Color(0xFF657971)) }
            content()
        }
    }
}

@Composable private fun Choice(label: String, selected: String, choices: List<Pair<String, String>>, enabled: Boolean = true, wrapSelection: Boolean = false,
    selectedDetail: String? = null, choiceDetails: Map<String, String> = emptyMap(), onSelect: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    LaunchedEffect(enabled) { if (!enabled) expanded = false }
    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = Color(0xFF657971))
        Box {
            OutlinedButton(onClick = { expanded = true }, enabled = enabled, modifier = Modifier.fillMaxWidth().heightIn(min = if (wrapSelection) 64.dp else 48.dp), shape = RoundedCornerShape(12.dp),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp)) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(selected, maxLines = if (wrapSelection) 3 else 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                    selectedDetail?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                }
                Text("⌄")
            }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                choices.forEach { (id, text) -> DropdownMenuItem(text = {
                    Column(Modifier.widthIn(max = 300.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(text)
                        choiceDetails[id]?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Color(0xFF657971)) }
                    }
                }, enabled = enabled, onClick = { expanded = false; onSelect(id) }) }
            }
        }
    }
}

@Composable private fun LiveScreen(state: AppState, controller: AppController, onSettings: () -> Unit) {
    var customSpeaker by remember { mutableStateOf(false) }
    var speakerName by remember { mutableStateOf("") }
    var advanced by rememberSaveable { mutableStateOf(false) }
    var audioHelp by rememberSaveable { mutableStateOf(false) }
    var speakerOptions by rememberSaveable { mutableStateOf(false) }
    var editSetup by remember(state.current?.id) { mutableStateOf(false) }
    var translationSize by rememberSaveable { mutableIntStateOf(1) }
    var fullTranslation by rememberSaveable { mutableStateOf(false) }
    val source = state.preferences.source
    val target = state.preferences.target
    val knowledge = state.knowledge.find { it.id == state.preferences.knowledgeId }
    val audioSource = state.preferences.audioSource
    val video = controller.video
    val sharing = video?.status?.collectAsState()?.value
    val connection = state.preferences.connection()
    val videoAvailable = video != null && connection.supportsVideo() && audioSource == AudioSource.MICROPHONE
    var selectedVideo by remember(connection, audioSource, state.current?.id) { mutableStateOf<LiveVideoSource?>(null) }
    var translateVisibleText by remember(selectedVideo) { mutableStateOf(false) }
    val choice = selectedVideo?.takeIf { videoAvailable }
    val captions = audioSource == AudioSource.TEAMS_CAPTIONS
    val backupAvailable = !captions && connection.canRecoverSpeech()
    val autoTranscribe = state.preferences.autoTranscribe
    val realtimeAudio = !captions && state.preferences.connection().speechModel == SpeechModel.REALTIME_TRANSLATE
    val audioUnavailable = controller.audioSourceUnavailableReason()
    val needsConnection = !state.hasApiKey || state.preferences.connection().validationError() != null
    val actionEnabled = state.phase != ConnectionPhase.STOPPING && state.storageAvailable && !state.connectionTesting &&
        (state.active || (state.transcriptSaved && audioUnavailable == null))
    val actionLabel = if (state.connectionTesting) "連線測試進行中…" else when (state.phase) {
        ConnectionPhase.CONNECTING -> "取消連線／音源授權"
        ConnectionPhase.RECONNECTING -> "停止並保留待處理錄音"
        ConnectionPhase.LISTENING -> if (state.replayingSavedAudio) "暫停補處理" else "停止並儲存"
        ConnectionPhase.STOPPING -> "接收最後的字幕…"
        else -> when {
            needsConnection -> "先設定翻譯服務"
            choice == LiveVideoSource.CAMERA -> "開啟攝影機並翻譯"
            choice == LiveVideoSource.SCREEN -> "分享螢幕並翻譯"
            state.current == null -> "開始即時翻譯"
            videoAvailable -> "開始下一段（純語音）"
            else -> "開始下一段"
        }
    }
    val onSessionAction: () -> Unit = {
        if (state.active) controller.stop()
        else if (needsConnection) { fullTranslation = false; onSettings() }
        else if (choice != null) {
            fullTranslation = false
            controller.startVideo(LiveVideoRequest(choice, translateVisibleText))
        } else controller.start()
    }
    val current = state.current
    val liveSource = current?.settings?.sourceLanguage ?: source
    val inputs = remember(current?.fragments) { current?.fragments.orEmpty().filter { it.channel == TranscriptChannel.INPUT } }
    val inputLayout = current?.paragraphLayouts?.find { it.channel == TranscriptChannel.INPUT }
    val inputText = remember(current?.id, current?.settings, inputs, inputLayout) {
        liveCaptionText(current?.copy(fragments = inputs), TranscriptChannel.INPUT)
    }
    val sourceLabel = remember(liveSource, inputText) { liveSourceLanguageLabel(liveSource, inputText) }
    val outputs = remember(current?.fragments) { current?.fragments.orEmpty().filter { it.channel == TranscriptChannel.OUTPUT } }
    val outputRecord = remember(current?.id, current?.settings, current?.paragraphLayouts, outputs) { current?.copy(fragments = outputs) }
    val committedText = remember(outputRecord) { liveCaptionText(outputRecord, TranscriptChannel.OUTPUT) }
    val lastOutput = remember(outputs) { outputs.maxByOrNull { it.startMs } }
    val outputText = remember(outputRecord, state.translationDrafts) {
        val drafts = state.translationDrafts.values.sortedBy { it.startMs }
        when {
            outputRecord == null || drafts.isEmpty() -> committedText
            lastOutput == null || drafts.first().startMs >= lastOutput.startMs -> {
                val tail = drafts.joinToString("") { it.text }
                val separator = if (lastOutput?.text?.lastOrNull()?.isWhitespace() == true && tail.firstOrNull()?.isWhitespace() == false) " " else ""
                committedText + separator + outputRecord.localizedText(tail, TranscriptChannel.OUTPUT)
            }
            else -> liveCaptionText(outputRecord.copy(fragments = outputs + drafts), TranscriptChannel.OUTPUT)
        }
    }
    // A translated sign on camera isn't evidence the microphone produced a caption.
    val waitingForSpeech = state.phase == ConnectionPhase.LISTENING && !state.replayingSavedAudio &&
        current?.settings?.audioSource != AudioSource.TEAMS_CAPTIONS && !state.speechSeen &&
        (state.videoSession || (inputText.isBlank() && outputText.isBlank()))
    var noSpeech by remember(current?.id, waitingForSpeech) { mutableStateOf(false) }
    LaunchedEffect(current?.id, waitingForSpeech) {
        if (waitingForSpeech) {
            delay(8_000)
            noSpeech = true
        }
    }
    val offerBackup = noSpeech && state.canRequestBackup
    val needsBackupModel = !captions && connection.provider == ModelProvider.OPENAI &&
        connection.speechModel == SpeechModel.GPT_LIVE && connection.deployment == GPT_LIVE_12_ID &&
        connection.textDeployment.isBlank()
    val requestBackup = { current?.id?.let(controller::requestSpeechBackup); Unit }
    val emptyOutput = when {
        current == null -> "開始翻譯後，譯文會顯示在這裡。"
        !state.active -> when {
            inputText.isNotBlank() -> "已收到原文，這一段沒有收到譯文。"
            state.hadSignal && needsBackupModel -> "這一段沒有收到字幕。請到「設定」選擇文字模型，才能補轉錄。"
            state.hadSignal && backupAvailable && !autoTranscribe && !state.manualRequested && current.contentFilterCount == 0 ->
                "有收音訊號，但沒收到字幕。下次開始前可開啟「自動補轉錄」。"
            else -> "這一段沒有收到譯文。"
        }
        state.phase == ConnectionPhase.CONNECTING -> "正在準備翻譯…"
        state.phase == ConnectionPhase.STOPPING -> "正在接收最後的字幕…"
        state.phase == ConnectionPhase.RECONNECTING -> "正在重新連線…"
        sharing?.readingText == true -> "正在辨識並翻譯畫面文字…"
        inputText.isNotBlank() -> "已收到原文，正在等候譯文…"
        state.audioInputStatus.silencedBySystem -> "系統已將收音靜音，請檢查其他通話或錄音程式。"
        state.streamNotice != null && !state.speechSeen -> state.streamNotice
        state.backupStatus != null -> state.backupStatus
        state.manualRequested && state.streamNotice == null -> "已要求本次補轉錄，正在等待語音字幕…"
        noSpeech && state.noAudioPackets -> "麥克風音訊尚未透過 WebRTC 送出。請檢查網路或改用純語音。"
        noSpeech && state.hadSignal && needsBackupModel -> "未收到語音字幕。請停止後到「設定」選擇文字模型，才能補轉錄。"
        noSpeech && state.hadSignal -> "有收音訊號，尚未收到語音字幕。請靠近麥克風說一句完整的話。" +
            if (sharing?.phase == SharePhase.SHARING) "要翻譯畫面文字，請按「翻譯畫面」。" else ""
        noSpeech -> "未收到原文或譯文，請確認麥克風音量或音源。" +
            if (sharing?.phase == SharePhase.SHARING) "要讀取畫面文字，請按「翻譯畫面」。" else ""
        sharing?.phase == SharePhase.SHARING -> "請說話，或按「翻譯畫面」讀取畫面文字。"
        state.replayingSavedAudio -> "正在處理已保存的錄音…"
        current.settings.audioSource == AudioSource.TEAMS_CAPTIONS -> "等待 Teams 字幕…"
        current.settings.audioSource.isPlayback -> "等待裝置播放音訊…"
        else -> "請對著麥克風說話，譯文會顯示在這裡。"
    }
    val listState = rememberLazyListState()
    LaunchedEffect(state.active, editSetup) { listState.scrollToItem(0) }
    Column(Modifier.fillMaxSize()) {
        LiveContent(listState, active = state.active && current != null,
            camera = sharing?.source == LiveVideoSource.CAMERA, size = translationSize,
            translation = { height ->
                TranscriptPanel("譯文", current?.settings?.targetLanguage?.label ?: target.label, current, TranscriptChannel.OUTPUT,
                    Purple, displayText = outputText, size = translationSize, onSize = { translationSize = it },
                    onExpand = { fullTranslation = true }, liveHeight = height, emptyHint = emptyOutput)
            }) { previewHeight ->
            if (!state.active && (state.current == null || editSetup)) item {
                SectionCard("準備翻譯") {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.weight(1f)) {
                            Choice("聽到的語言", if (realtimeAudio) "自動偵測（模型決定）" else source.label, Language.entries.map { it.name to it.label }, !state.busy && !realtimeAudio, wrapSelection = true) {
                                controller.setLanguages(Language.valueOf(it), target)
                            }
                        }
                        Text("→", modifier = Modifier.padding(top = 22.dp), color = Mint, fontSize = 22.sp)
                        Box(Modifier.weight(1f)) {
                            Choice("翻譯成", target.label, Language.entries.filterNot { it == Language.AUTO }.map { it.name to it.label }, !state.busy, wrapSelection = true) {
                                controller.setLanguages(source, Language.valueOf(it))
                            }
                        }
                    }
                    if (realtimeAudio) Text("即時口譯：自動辨識語言，背景知識與翻譯策略不適用。", style = MaterialTheme.typography.bodySmall)
                    Choice("翻譯來源", audioSource.label, controller.availableAudioSources().map { it.name to it.label }, !state.busy) {
                        controller.selectAudioSource(AudioSource.valueOf(it))
                    }
                    Text(if (captions) "在 Teams 會議中開啟原文即時字幕。支援英文及中文原文。開始後選「單一應用程式」並指定 Teams，再回來框選字幕。請保持字幕可見，建議用分割畫面。"
                        else if (audioSource.isPlayback) "開始後授權擷取允許錄製的媒體音訊。Android 不支援擷取通話音訊，同機 Teams 會議可能收不到聲音。"
                        else "收取現場或另一台裝置外放的聲音。同機 Teams 可能優先使用麥克風，即使 Teams 靜音也不保證釋放音源。",
                        style = MaterialTheme.typography.bodySmall, color = Color(0xFF657971))
                    audioUnavailable?.let { Text(it, color = Color(0xFF9A473E), style = MaterialTheme.typography.bodySmall) }
                    if (videoAvailable) {
                        HorizontalDivider(color = Canvas)
                        Text("影像來源 · GPT-Live 1.2", fontWeight = FontWeight.SemiBold)
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf(null, LiveVideoSource.CAMERA, LiveVideoSource.SCREEN).forEach { item ->
                                FilterChip(selected = choice == item, onClick = { selectedVideo = item },
                                    label = { Text(item?.label ?: "純語音") }, enabled = !state.busy)
                            }
                        }
                        if (choice != null) {
                            if (connection.deployment != GPT_LIVE_12_ID)
                                Text("請先確認這個自訂部署是 GPT-Live 1.2。", color = Purple, style = MaterialTheme.typography.bodySmall)
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Text("自動翻譯畫面文字", Modifier.weight(1f), fontWeight = FontWeight.Medium)
                                Switch(translateVisibleText, { translateVisibleText = it }, enabled = !state.busy)
                            }
                            Text(if (translateVisibleText) "畫面文字穩定後自動嘗試翻譯。"
                                else "畫面預設輔助口譯。要翻譯畫面中的文字，請按「翻譯畫面」。",
                                style = MaterialTheme.typography.bodySmall)
                            Text(if (connection.textDeployment.isBlank())
                                "尚未設定文字模型，僅由 GPT-Live 嘗試讀取畫面，可能不會產生譯文。"
                                else "手動或自動翻譯畫面時，手機會辨識中英文，將辨識出的文字送至 ${connection.provider.label} 的文字模型，另計文字費用，不另傳圖片。",
                                color = Purple, style = MaterialTheme.typography.bodySmall)
                            Text(if (choice == LiveVideoSource.SCREEN)
                                "分享內容可能包含通知和敏感資料，建議選擇單一 App。只收麥克風的聲音。"
                                else "預設使用後鏡頭，可切換前鏡頭。切到背景會關閉相機，麥克風繼續翻譯。",
                                color = Color(0xFF923E2C), style = MaterialTheme.typography.bodySmall)
                            Text("分享期間含語音約 US$0.07／分鐘。裝置僅保留字幕與用量，斷線無法補傳影音。",
                                color = Color(0xFF657971), style = MaterialTheme.typography.bodySmall)
                        }
                    } else if (video != null && connection.supportsVideo()) {
                        Text("選擇「麥克風」後可使用攝影機或分享螢幕。", color = Mint, style = MaterialTheme.typography.bodySmall)
                    } else if (video != null && connection.speechModel == SpeechModel.GPT_LIVE) {
                        TextButton(onClick = onSettings, enabled = !state.busy) { Text("設定 GPT-Live 1.2 以使用影像翻譯") }
                    }
                    HorizontalDivider(color = Canvas)
                    TextButton(onClick = { advanced = !advanced }, modifier = Modifier.fillMaxWidth(), contentPadding = PaddingValues(0.dp)) {
                        Text("更多選項", Modifier.weight(1f), fontWeight = FontWeight.SemiBold)
                        Text(if (advanced) "收合 ⌃" else "展開 ⌄")
                    }
                    if (!advanced) Text(if (realtimeAudio) "本模型自動決定口譯策略"
                        else "${knowledge?.name ?: "未使用背景知識"} · ${state.preferences.pace.label} · ${state.preferences.quality.label}",
                        style = MaterialTheme.typography.bodySmall, color = Color(0xFF657971))
                    if (advanced) {
                        Choice("背景知識", knowledge?.name ?: "不使用背景知識", listOf("" to "不使用背景知識") + state.knowledge.map { it.id to it.name }, !state.busy && !realtimeAudio) {
                            controller.selectKnowledge(it.ifBlank { null })
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Box(Modifier.weight(1f)) {
                                Choice("翻譯速度", state.preferences.pace.label, TranslationPace.entries.map { it.name to it.label }, !state.busy && !realtimeAudio) {
                                    controller.setTranslationOptions(TranslationPace.valueOf(it), state.preferences.quality)
                                }
                            }
                            Box(Modifier.weight(1f)) {
                                Choice("翻譯品質", state.preferences.quality.label, TranslationQuality.entries.map { it.name to it.label }, !state.busy && !realtimeAudio) {
                                    controller.setTranslationOptions(state.preferences.pace, TranslationQuality.valueOf(it))
                                }
                            }
                        }
                        Text("優先即時會更快開始翻譯；平衡模式多保留一些上下文。實際速度與準確度仍依服務及收音而定。",
                            style = MaterialTheme.typography.bodySmall, color = Color(0xFF657971))
                        if (source == Language.AUTO) Text("語言名稱依原文字幕推測，無法只靠文字辨別口音。", style = MaterialTheme.typography.bodySmall, color = Color(0xFF657971))
                        if (source == Language.INDIAN_ENGLISH) Text("印度英文會加入口音與用語提示，實際辨識仍取決於收音品質。", style = MaterialTheme.typography.bodySmall, color = Color(0xFF657971))
                    }
                    TextButton(onClick = { audioHelp = !audioHelp }, contentPadding = PaddingValues(0.dp)) { Text(if (audioHelp) "收合收音說明 ⌃" else "收音與背景執行說明 ⌄") }
                    if (audioHelp) Text(if (captions) "字幕圖像在手機上辨識。目前支援英文及中文原文。鎖定或隱藏 Teams 後可能暫停；翻譯服務離線時會先保存已辨識原文，再依序補譯。" else if (audioSource.isPlayback)
                        "裝置播放音訊只擷取允許錄製的媒體，不混入麥克風。其他 App 的播放聲音也可能被收取，通話或禁止錄製的內容可能無聲。每次開始須同意 Android 的螢幕分享／錄製授權；LiveLingo 只讀取音訊、不擷取畫面。鎖定螢幕可能停止擷取。"
                    else "Android 開始翻譯後可切換 App 或鎖定螢幕，並從常駐通知停止。iOS 目前須保持 App 在前景。",
                        style = MaterialTheme.typography.bodySmall, color = Color(0xFF657971))
                    if (editSetup) TextButton(onClick = { editSetup = false }) { Text("完成設定，回到字幕") }
                }
            }
            if (state.videoSession && video != null && sharing?.source != null) item {
                VideoTools(video, sharing, previewHeight)
            }
            if (state.active || (state.current != null && !editSetup)) item {
                SectionCard {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("${if (state.active) sourceLabel else source.label} → ${target.label}", fontWeight = FontWeight.SemiBold)
                            Text("${audioSource.label} · ${state.preferences.provider.label}", style = MaterialTheme.typography.bodySmall, color = Color(0xFF657971))
                        }
                        if (!state.active) TextButton(onClick = { editSetup = true }, enabled = !state.busy) { Text("調整設定") }
                    }
                    if (!state.active && videoAvailable)
                        Text("要重新使用攝影機或分享螢幕，請按「調整設定」選擇影像來源。", style = MaterialTheme.typography.bodySmall)
                    if (state.current?.settings?.audioSource == AudioSource.TEAMS_CAPTIONS && !state.replayingSavedAudio && state.phase == ConnectionPhase.LISTENING) {
                        state.captionHint?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                        OutlinedButton(onClick = controller::selectCaptionRegion) { Text("框選字幕範圍") }
                    }
                    if (state.current?.settings?.audioSource != AudioSource.TEAMS_CAPTIONS && !state.replayingSavedAudio && state.phase in setOf(ConnectionPhase.LISTENING, ConnectionPhase.RECONNECTING) && controller.reportsAudioLevel()) {
                        LinearProgressIndicator(progress = { state.audioInputStatus.level }, modifier = Modifier.fillMaxWidth(), color = Mint)
                        Text(when {
                            state.audioInputStatus.silencedBySystem -> "收音遭系統靜音"
                            state.audioInputStatus.signalPresent -> "正在收音"
                            else -> "等待聲音…"
                        }, style = MaterialTheme.typography.labelSmall, color = Color(0xFF657971))
                        state.audioInputStatus.warning?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Color(0xFF9A473E)) }
                    }
                }
            }
            state.recoveryStatus?.let { status -> item {
                SectionCard(if (state.current?.settings?.audioSource == AudioSource.TEAMS_CAPTIONS) "字幕補譯" else if (state.phase == ConnectionPhase.RECONNECTING) "正在恢復連線" else "錄音補處理") {
                    Text(status, style = MaterialTheme.typography.bodySmall, color = Ink)
                }
            } }
            val deferredCount = (state.current?.pendingTranslations?.size ?: 0) + state.pendingInWindow
            if (deferredCount > 0 && state.phase == ConnectionPhase.LISTENING && !state.replayingSavedAudio) item {
                Text("有 ${deferredCount} 段待補譯，後續發言會繼續翻譯。", style = MaterialTheme.typography.bodySmall)
            }
            if (!state.active && state.current?.pendingCaptions()?.isNotEmpty() == true) item {
                ResumeCaptionsButton(state.current, controller)
            }
            if (state.current?.id in state.pendingAudioIds && !state.active) item {
                SectionCard("還有錄音待補回文字") {
                    Text("錄音已保留在這台裝置，連上網路後可繼續補處理到同一份逐字稿。", style = MaterialTheme.typography.bodySmall)
                    Button(onClick = { state.current?.id?.let(controller::resumePendingAudio) }, enabled = !state.busy) { Text("補回待處理錄音") }
                }
            }
            if (state.sessionIssue != null || (state.current?.contentFilterCount ?: 0) > 0) item {
                SectionCard(if (state.sessionIssue != null) "翻譯已中斷" else "部分片段可能不完整") {
                    Text(if (state.sessionIssue != null && (state.current?.contentFilterCount ?: 0) > 0)
                        "收到內容篩選通知後，翻譯連線已結束。最後片段可能不完整，詳細原因請查看診斷。"
                    else state.sessionIssue ?: state.streamNotice ?: "本次有內容安全篩選記錄，已收到的字幕仍保留。",
                        style = MaterialTheme.typography.bodySmall, color = Color(0xFF9A473E))
                    if (!state.active) Text(if (state.transcriptSaved) "逐字稿已儲存。點下方「開始下一段」即可收取新的音訊。" else "逐字稿尚未完整儲存，請先到「逐字稿」匯出。",
                        style = MaterialTheme.typography.bodySmall, color = Ink)
                    OutlinedButton(onClick = controller::downloadDiagnosticLog) { Text("下載診斷紀錄") }
                    if (state.lastConnectionReport != null) TextButton(onClick = controller::showConnectionReport) { Text("查看診斷") }
                }
            }
            if (state.current != null) {
                item {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text(if (state.active) "即時字幕" else "上一段字幕", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        Text(when { state.current.fragments.isEmpty() -> if (state.active) "等待字幕" else "未收到字幕"; state.transcriptSaved -> "已自動儲存"; state.phase == ConnectionPhase.ERROR -> "請先匯出"; else -> "儲存中" },
                            style = MaterialTheme.typography.labelMedium, color = Mint)
                    }
                }
                if (!state.active) item {
                    TranscriptPanel("譯文", state.current.settings.targetLanguage.label, state.current, TranscriptChannel.OUTPUT,
                        Purple, displayText = outputText, size = translationSize, onSize = { translationSize = it },
                        onExpand = { fullTranslation = true }, emptyHint = emptyOutput)
                }
                item { TranscriptPanel("原文", sourceLabel, state.current, TranscriptChannel.INPUT, Mint, displayText = inputText) }
                state.paragraphStatus?.let { status -> item { Text(status, style = MaterialTheme.typography.bodySmall, color = Color(0xFF657971)) } }
                if (state.active) item {
                    SectionCard {
                        TextButton(onClick = { speakerOptions = !speakerOptions }, contentPadding = PaddingValues(0.dp)) { Text("發言者：${state.speaker}  ${if (speakerOptions) "⌃" else "⌄"}") }
                        if (speakerOptions) {
                            Text("手動標記接下來收到的原文，可在逐字稿修正。", style = MaterialTheme.typography.bodySmall, color = Color(0xFF657971))
                            Choice("發言者標記", state.speaker,
                                listOf("未標記" to "未標記", "發言者 A" to "發言者 A", "發言者 B" to "發言者 B", "發言者 C" to "發言者 C", "CUSTOM" to "自訂姓名…")) {
                                if (it == "CUSTOM") { speakerName = ""; customSpeaker = true } else controller.setSpeaker(it)
                            }
                        }
                    }
                }
                if (!state.active && state.current.fragments.isNotEmpty()) item {
                    Text("完整內容與字幕匯出可在「逐字稿」查看。開始下一段後，這一段仍會保留。", style = MaterialTheme.typography.bodySmall, color = Color(0xFF657971))
                }
            }
        }
        // Outside the scrolling content: the primary action remains reachable above navigation.
        Surface(color = Color.White, shadowElevation = 3.dp) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (!state.active) {
                    if (needsBackupModel && !needsConnection) {
                        TextButton(onClick = onSettings, enabled = !state.busy) {
                            Text("尚無法補轉錄，點此設定文字模型")
                        }
                    }
                    if (backupAvailable && !needsConnection) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text("有聲音但無字幕時，自動補轉錄", fontWeight = FontWeight.SemiBold,
                                    style = MaterialTheme.typography.labelLarge)
                                Text("OpenAI GPT Live Transcribe 和文字翻譯另計費。" +
                                    if (choice == null) "啟用時會切換語音服務。" else "啟用時仍保留即時影音連線。",
                                    color = Color(0xFF657971), style = MaterialTheme.typography.labelSmall)
                            }
                            Switch(autoTranscribe, controller::setAutoTranscribe, enabled = !state.busy)
                        }
                    }
                    val media = if (choice != null) "麥克風與${choice.label}內容" else if (captions) "框內辨識出的文字" else "音訊"
                    val textCost = if (choice != null && connection.textDeployment.isNotBlank()) "畫面文字翻譯另計文字模型費用。" else ""
                    Text("$media${if (knowledge != null) "與所選背景知識" else ""}會傳至 ${state.preferences.provider.label}。$textCost",
                        style = MaterialTheme.typography.labelSmall, color = Color(0xFF657971))
                }
                if (state.current == null && choice == null) TextButton(onClick = { fullTranslation = true }) { Text("全螢幕譯文") }
                if (offerBackup) SpeechBackupAction(state.videoSession, autoTranscribe, requestBackup)
                if (state.active) state.backupStatus?.let {
                    Text(it, style = MaterialTheme.typography.labelSmall, color = Purple)
                }
                Button(onClick = onSessionAction, enabled = actionEnabled,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp), shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = if (state.active) Color(0xFF9A473E) else Mint)) {
                    if (state.phase in setOf(ConnectionPhase.CONNECTING, ConnectionPhase.STOPPING)) {
                        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = Color.White)
                        Spacer(Modifier.width(10.dp))
                    }
                    Text(actionLabel, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
    if (fullTranslation) {
        Dialog(onDismissRequest = { fullTranslation = false }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            Surface(Modifier.fillMaxSize(), color = Color.White) {
                TranscriptPanel("譯文", state.current?.settings?.targetLanguage?.label ?: target.label, state.current, TranscriptChannel.OUTPUT,
                    Purple, displayText = outputText, size = translationSize, onSize = { translationSize = it },
                    onExpand = { fullTranslation = false }, fullScreen = true, emptyHint = emptyOutput,
                    backupAction = if (offerBackup) ({ SpeechBackupAction(state.videoSession, autoTranscribe, requestBackup) }) else null,
                    status = when {
                        sharing?.readingText == true -> "正在翻譯畫面 · 影音傳送中"
                        sharing?.phase == SharePhase.SHARING && sharing.notice != null -> "影音傳送中 · ${sharing.notice}"
                        sharing?.phase == SharePhase.SHARING -> "${sharing.source?.label} · 影音傳送中"
                        sharing?.phase == SharePhase.PAUSED -> "影像已關閉 · 麥克風收音中"
                        else -> (state.backupStatus ?: state.recoveryStatus).takeIf { state.active }
                    }, sessionAction = {
                        if (sharing?.phase == SharePhase.SHARING && video != null) {
                            TextButton(onClick = video::pauseSharing) { Text("停止分享") }
                        }
                        IconButton(onClick = onSessionAction, enabled = actionEnabled,
                            modifier = Modifier.semantics { contentDescription = actionLabel }) {
                            if (state.phase == ConnectionPhase.STOPPING) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                            else {
                                val tint = if (!actionEnabled) Color.Gray else if (state.active) Color(0xFF9A473E) else Mint
                                DrawCanvas(Modifier.size(22.dp)) {
                                    if (state.active) drawRect(tint)
                                    else drawPath(Path().apply { moveTo(size.width * 0.16f, 0f); lineTo(size.width, size.height / 2)
                                        lineTo(size.width * 0.16f, size.height); close() }, tint)
                                }
                            }
                        }
                    })
            }
        }
    }
    if (customSpeaker) AlertDialog(onDismissRequest = { customSpeaker = false }, title = { Text("自訂發言者") },
        text = { OutlinedTextField(speakerName, { speakerName = it.take(80) }, label = { Text("姓名或稱呼") }, singleLine = true) },
        confirmButton = { TextButton(onClick = { controller.setSpeaker(speakerName); customSpeaker = false }) { Text("套用") } },
        dismissButton = { TextButton(onClick = { customSpeaker = false }) { Text("取消") } })
}

@Composable internal fun SpeechBackupAction(video: Boolean, auto: Boolean, onClick: () -> Unit) {
    val detail = when {
        !video -> "切換語音服務並補送未確認的錄音。"
        auto -> "保留影音連線，最多補回最近 8 秒。"
        else -> "保留影音連線，按下後請再說一次。"
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("尚無語音字幕。$detail" + "OpenAI 轉錄與文字翻譯另計費。", Modifier.weight(1f),
            style = MaterialTheme.typography.labelSmall, color = Ink)
        OutlinedButton(onClick = onClick, contentPadding = PaddingValues(horizontal = 12.dp)) {
            Text("本次補轉錄")
        }
    }
}

/** Reserve space for incoming translations without forcing the user away from the camera or source.
 * Very short split-screen windows scroll as a single list, with the translation first. */
@Composable internal fun ColumnScope.LiveContent(
    listState: LazyListState, active: Boolean, camera: Boolean, size: Int,
    translation: @Composable (Dp) -> Unit, content: LazyListScope.(Dp) -> Unit,
) {
    BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
        val pinned = active && maxHeight >= 300.dp
        val translationHeight = if (pinned)
            (maxHeight * (if (camera) 0.42f else 0.56f)).coerceIn(140.dp, (captionPanelHeights[size] + 64).dp)
        else maxHeight.coerceIn(130.dp, 210.dp)
        val previewHeight = if (pinned) (maxHeight - translationHeight - 96.dp).coerceIn(96.dp, 190.dp) else 160.dp
        Column(Modifier.fillMaxSize()) {
            if (pinned) Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) { translation(translationHeight) }
            LazyColumn(state = listState, modifier = Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = if (pinned) 12.dp else 0.dp, bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (active && !pinned) item { translation(translationHeight) }
                content(previewHeight)
            }
        }
    }
}

@Composable private fun VideoTools(video: LiveVideo, status: LiveVideoStatus, previewHeight: Dp) {
    val camera = status.source == LiveVideoSource.CAMERA
    val sharing = status.phase == SharePhase.SHARING
    Column(Modifier.fillMaxWidth().background(Color.White, RoundedCornerShape(22.dp)).padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        when (status.phase) {
            SharePhase.CONNECTING -> Text("正在取得授權並建立 WebRTC 連線…")
            SharePhase.STARTING -> Text("正在準備影像…")
            SharePhase.PAUSED -> OutlinedButton(onClick = video::resumeSharing) {
                Text(if (camera) "重新開啟攝影機" else "重新選擇分享畫面")
            }
            SharePhase.SHARING -> {
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Button(onClick = video::translateView, enabled = !status.readingText, contentPadding = PaddingValues(horizontal = 14.dp)) {
                        Text(if (status.readingText) "辨識翻譯中…" else "翻譯畫面")
                    }
                    if (camera) OutlinedButton(onClick = video::switchCamera) {
                        Text(if (status.front) "切換後鏡頭" else "切換前鏡頭")
                    }
                }
                if (!camera) Text("切到要分享的 App。建議使用分割畫面同時查看譯文。", style = MaterialTheme.typography.bodySmall)
            }
            SharePhase.OFF -> Unit
        }
        status.notice?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Purple) }
        if (camera && (sharing || status.phase == SharePhase.STARTING)) {
            Box(Modifier.fillMaxWidth().height(previewHeight).background(Color(0xFF122522)), contentAlignment = Alignment.Center) {
                video.Preview(Modifier.fillMaxSize())
            }
        }
    }
}

private val captionFontSizes = listOf(15, 18, 22, 28, 36, 48)
private val captionPanelHeights = listOf(160, 230, 280, 330, 380, 430)

@Composable internal fun TranscriptPanel(title: String, language: String, record: TranscriptRecord?, channel: TranscriptChannel,
    color: Color, displayText: String? = null, size: Int = 1, onSize: (Int) -> Unit = {}, onExpand: () -> Unit = {},
    fullScreen: Boolean = false, liveHeight: Dp? = null, emptyHint: String? = null, status: String? = null,
    backupAction: (@Composable () -> Unit)? = null, sessionAction: (@Composable () -> Unit)? = null) {
    val text = displayText ?: remember(record?.fragments, record?.paragraphLayouts, record?.settings, channel) { liveCaptionText(record, channel) }
    val scroll = rememberScrollState()
    LaunchedEffect(record?.id, text, scroll.maxValue) { scroll.scrollTo(if (text.isBlank()) 0 else scroll.maxValue) }
    val panel = if (fullScreen) Modifier.fillMaxSize().safeDrawingPadding() else
        Modifier.fillMaxWidth().background(Color.White, RoundedCornerShape(22.dp))
    Column(if (liveHeight == null) panel.padding(16.dp) else panel.height(liveHeight).padding(horizontal = 12.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(if (liveHeight == null) 6.dp else 2.dp)) {
        if (liveHeight != null) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(title, color = color, fontWeight = FontWeight.Bold, maxLines = 1)
                    Text(language, color = Color(0xFF657971), style = MaterialTheme.typography.labelSmall,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                CaptionControls(size, onSize, onExpand)
            }
        } else {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(title, color = color, fontWeight = FontWeight.Bold)
                Text(language, Modifier.weight(1f), color = Color(0xFF657971), style = MaterialTheme.typography.labelMedium,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                sessionAction?.invoke()
            }
            if (channel == TranscriptChannel.OUTPUT) CaptionControls(size, onSize, onExpand, fullScreen)
        }
        status?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Ink) }
        backupAction?.invoke()
        // LazyColumn measures its items with unbounded height. Let the list scroll
        // the empty hint and only nest a scroll area when the panel has a height.
        val area = when {
            fullScreen || liveHeight != null -> Modifier.weight(1f).verticalScroll(scroll)
            text.isBlank() -> Modifier.padding(vertical = 18.dp)
            else -> Modifier.height(captionPanelHeights[size].dp).verticalScroll(scroll)
        }
        Box(area.fillMaxWidth()) {
            if (text.isBlank()) {
                Text(emptyHint ?: "原始語音的辨識文字會保留在這裡。", color = Color(0xFF657971), style = MaterialTheme.typography.bodyMedium)
            } else {
                SelectionContainer {
                    Text(text, fontSize = captionFontSizes[size].sp, lineHeight = (captionFontSizes[size] * 1.55f).sp)
                }
            }
        }
    }
}

@Composable private fun CaptionControls(size: Int, onSize: (Int) -> Unit, onExpand: () -> Unit, fullScreen: Boolean = false) {
    Row(Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
        TextButton(onClick = { onSize(size - 1) }, enabled = size > 0) { Text("縮小") }
        TextButton(onClick = { onSize(size + 1) }, enabled = size < captionFontSizes.lastIndex) { Text("放大") }
        TextButton(onClick = onExpand) { Text(if (fullScreen) "退出全螢幕" else "全螢幕") }
    }
}

@Composable private fun KnowledgeScreen(state: AppState, controller: AppController) {
    var editorOpen by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<BackgroundKnowledge?>(null) }
    var deleting by remember { mutableStateOf<BackgroundKnowledge?>(null) }
    LazyColumn(contentPadding = PaddingValues(18.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        item { PageIntro("背景知識", "把術語、會議脈絡與偏好用語先準備好。每次翻譯前，選擇適合的一組。") }
        item { Button(onClick = { editing = null; editorOpen = true }, enabled = !state.active && state.storageAvailable, shape = RoundedCornerShape(12.dp)) { Text("＋ 新增背景知識") } }
        if (state.active) item { Text("翻譯進行中無法修改背景知識；停止後即可編輯。", style = MaterialTheme.typography.bodySmall) }
        if (state.knowledge.isEmpty()) item { SectionCard("尚未建立背景知識", "可以先加入專案名稱、常用縮寫與人名。內容會作為翻譯參考，不是保證採用的字典。") {} }
        items(state.knowledge, key = { it.id }) { entry ->
            SectionCard(entry.name) {
                Text(entry.content, maxLines = 5, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = { controller.selectKnowledge(entry.id) }, enabled = !state.active) { Text(if (state.preferences.knowledgeId == entry.id) "✓ 已選用" else "選用") }
                    TextButton(onClick = { editing = entry; editorOpen = true }, enabled = !state.active) { Text("編輯") }
                    TextButton(onClick = { deleting = entry }, enabled = !state.active) { Text("刪除", color = Color(0xFFA8443D)) }
                }
            }
        }
    }
    if (editorOpen) KnowledgeEditor(editing, onDismiss = { editorOpen = false }, onSave = { name, text ->
        if (controller.saveKnowledge(editing?.id, name, text)) editorOpen = false
    })
    deleting?.let { entry -> ConfirmDelete("刪除「${entry.name}」？", "已儲存逐字稿中的背景知識快照會保留。", { deleting = null }) { controller.deleteKnowledge(entry.id); deleting = null } }
}

@Composable private fun KnowledgeEditor(value: BackgroundKnowledge?, onDismiss: () -> Unit, onSave: (String, String) -> Unit) {
    var name by remember(value?.id) { mutableStateOf(value?.name.orEmpty()) }
    var content by remember(value?.id) { mutableStateOf(value?.content.orEmpty()) }
    AlertDialog(onDismissRequest = onDismiss, title = { Text(if (value == null) "新增背景知識" else "編輯背景知識") },
        text = { Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedTextField(name, { name = it.take(80) }, label = { Text("名稱") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(content, { content = it.take(12_000) }, label = { Text("場景、術語與翻譯偏好") }, modifier = Modifier.fillMaxWidth().heightIn(min = 180.dp, max = 280.dp))
            Text("${content.length} / 12,000 字。啟動翻譯時，這些內容會傳送至 Microsoft Foundry。", style = MaterialTheme.typography.bodySmall)
        } }, confirmButton = { TextButton(onClick = { onSave(name, content) }, enabled = name.isNotBlank() && content.isNotBlank()) { Text("儲存") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } })
}

@Composable private fun ResumeCaptionsButton(record: TranscriptRecord, controller: AppController) {
    val remaining = record.pendingCaptions().size
    if (remaining > 0) OutlinedButton(onClick = { controller.resumeCaptions(record.id) }) { Text("補譯 ${remaining} 段原文") }
}

@Composable private fun HistoryScreen(state: AppState, controller: AppController) {
    var selectedId by remember { mutableStateOf<String?>(null) }
    var deleting by remember { mutableStateOf<TranscriptRecord?>(null) }
    val record = state.history.find { it.id == selectedId }
    if (record != null) {
        TranscriptDetail(record, state.active, record.id in state.pendingAudioIds, controller, onBack = { selectedId = null })
    } else {
        LazyColumn(contentPadding = PaddingValues(18.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            item { PageIntro("對話留下來", "每一段翻譯都自動儲存在這台裝置；可回看、修正手動發言者標記，或匯出字幕。") }
            if (state.history.isEmpty()) item { SectionCard("還沒有逐字稿", "完成第一段翻譯後，內容就會出現在這裡。") {} }
            items(state.history, key = { it.id }) { item ->
                SectionCard(item.title) {
                    Text(formatDate(item.createdAtMs), style = MaterialTheme.typography.labelMedium, color = Mint)
                    Text("${item.fragments.size} 個串流片段 · ${formatTime(item.fragments.maxOfOrNull { it.endMs } ?: 0)}", style = MaterialTheme.typography.bodySmall)
                    if (item.contentFilterCount > 0) Text("有內容篩選記錄，部分片段可能不完整", style = MaterialTheme.typography.bodySmall, color = Color(0xFF9A473E))
                    if (!state.busy) ResumeCaptionsButton(item, controller)
                    if (item.id in state.pendingAudioIds) {
                        Text("有已保存的錄音待補回文字", style = MaterialTheme.typography.bodySmall, color = Mint)
                        TextButton(onClick = { controller.resumePendingAudio(item.id) }, enabled = !state.busy) { Text("補回待處理錄音") }
                    }
                    item.settings.knowledge?.let { Text("背景：${it.name}", style = MaterialTheme.typography.bodySmall) }
                    Text(liveCaptionText(item, TranscriptChannel.OUTPUT).ifBlank { "尚未收到字幕" }, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Row {
                        TextButton(onClick = { selectedId = item.id }) { Text("開啟逐字稿 →") }
                        Spacer(Modifier.weight(1f))
                        TextButton(onClick = { deleting = item }, enabled = !state.active) { Text("刪除", color = Color(0xFFA8443D)) }
                    }
                }
            }
        }
    }
    deleting?.let { item -> ConfirmDelete("刪除這份逐字稿？", "此動作會刪除裝置上的記錄，無法復原；已匯出的檔案不受影響。", { deleting = null }) { controller.deleteTranscript(item.id); deleting = null } }
}

@Composable private fun TranscriptDetail(record: TranscriptRecord, active: Boolean, pendingAudio: Boolean, controller: AppController, onBack: () -> Unit) {
    var channel by remember(record.id) { mutableStateOf(TranscriptChannel.OUTPUT) }
    var exportOpen by remember { mutableStateOf(false) }
    var labeling by remember { mutableStateOf<DisplayCue?>(null) }
    var label by remember { mutableStateOf("") }
    var rename by remember { mutableStateOf(false) }
    var title by remember(record.id) { mutableStateOf(record.title) }
    var showTimestamps by remember(record.id) { mutableStateOf(false) }
    var showRecoveredText by remember(record.id) { mutableStateOf(false) }
    val cues = displayCues(record, channel)
    LazyColumn(contentPadding = PaddingValues(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item { TextButton(onClick = onBack) { Text("← 所有逐字稿") } }
        item { PageIntro(record.title, formatDate(record.createdAtMs)) }
        if (!active && record.pendingCaptions().isNotEmpty()) item { ResumeCaptionsButton(record, controller) }
        if (pendingAudio && !active) item {
            Button(onClick = { controller.resumePendingAudio(record.id) }) { Text("補回待處理錄音") }
        }
        if (record.recoveredText.isNotEmpty()) item {
            SectionCard {
                TextButton(onClick = { showRecoveredText = !showRecoveredText }) { Text(if (showRecoveredText) "收起重連前文字" else "查看重連前文字備份") }
                if (showRecoveredText) {
                    Text("重連前已收到的片段保留於此；上方逐字稿使用補處理後的內容。JSON 匯出也會保留這些片段。", style = MaterialTheme.typography.bodySmall)
                    for (track in TranscriptChannel.entries) SelectionContainer {
                        Text((if (track == TranscriptChannel.INPUT) "原文：" else "譯文：") + record.recoveredText.filter { it.channel == track }.joinToString("") { it.text })
                    }
                }
            }
        }
        item { Text("音源：${record.settings.audioSource.label}", style = MaterialTheme.typography.bodySmall) }
        if (record.contentFilterCount > 0) item {
            Text("本次收到 ${record.contentFilterCount} 次內容安全篩選通知，部分片段可能不完整。", style = MaterialTheme.typography.bodySmall, color = Color(0xFF9A473E))
        }
        item { Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { exportOpen = true }, shape = RoundedCornerShape(12.dp)) { Text("匯出字幕") }
            OutlinedButton(onClick = { title = record.title; rename = true }, enabled = !active, shape = RoundedCornerShape(12.dp)) { Text("重新命名") }
        } }
        item { Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(selected = channel == TranscriptChannel.OUTPUT, onClick = { channel = TranscriptChannel.OUTPUT }, label = { Text("譯文") })
            FilterChip(selected = channel == TranscriptChannel.INPUT, onClick = { channel = TranscriptChannel.INPUT }, label = { Text("原文") })
        } }
        item { Text("原文與譯文的時間戳各自保留，並非逐句精準對齊。發言者標記由使用者手動指定。", style = MaterialTheme.typography.bodySmall, color = Color(0xFF657971)) }
        if (cues.isEmpty()) item { SectionCard("這個軌道還沒有字幕") {} }
        else item { SectionCard("閱讀段落") {
            SelectionContainer { Text(liveCaptionText(record, channel), fontSize = 18.sp, lineHeight = 28.sp) }
            TextButton(onClick = { showTimestamps = !showTimestamps }) {
                Text(if (showTimestamps) "收起時間戳明細" else "顯示時間戳與發言者編輯")
            }
        } }
        if (showTimestamps) items(cues, key = { it.ids.first() }) { cue ->
            SectionCard {
                Text("${formatTime(cue.start)} → ${formatTime(cue.end)}", style = MaterialTheme.typography.labelMedium, color = if (channel == TranscriptChannel.INPUT) Mint else Purple)
                cue.speaker?.let { Text("手動標記：$it", style = MaterialTheme.typography.labelMedium) }
                SelectionContainer { Text(cue.text.trim(), fontSize = 18.sp, lineHeight = 28.sp) }
                if (channel == TranscriptChannel.INPUT) TextButton(onClick = { labeling = cue; label = cue.speaker.orEmpty() }, enabled = !active) { Text("標記發言者") }
            }
        }
    }
    if (exportOpen) ExportDialog(record, controller) { exportOpen = false }
    labeling?.let { cue -> AlertDialog(onDismissRequest = { labeling = null }, title = { Text("手動標記發言者") },
        text = { Column { Text("只套用到這段原文；留空可清除標記。", style = MaterialTheme.typography.bodySmall); OutlinedTextField(label, { label = it.take(80) }, label = { Text("姓名或稱呼") }, singleLine = true) } },
        confirmButton = { TextButton(onClick = { controller.labelFragments(record.id, cue.ids, label); labeling = null }) { Text("儲存") } },
        dismissButton = { TextButton(onClick = { labeling = null }) { Text("取消") } }) }
    if (rename) AlertDialog(onDismissRequest = { rename = false }, title = { Text("逐字稿名稱") },
        text = { OutlinedTextField(title, { title = it.take(120) }, singleLine = true) },
        confirmButton = { TextButton(onClick = { controller.renameTranscript(record.id, title); rename = false }, enabled = title.isNotBlank()) { Text("儲存") } },
        dismissButton = { TextButton(onClick = { rename = false }) { Text("取消") } })
}

@Composable private fun ExportDialog(record: TranscriptRecord, controller: AppController, onDismiss: () -> Unit) {
    var format by remember { mutableStateOf("srt") }
    var channel by remember { mutableStateOf(TranscriptChannel.OUTPUT) }
    AlertDialog(onDismissRequest = onDismiss, title = { Text("匯出逐字稿") }, text = { Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Choice("檔案格式", listOf("srt" to "SRT 字幕", "vtt" to "WebVTT 字幕", "txt" to "純文字（含原文與譯文）", "json" to "JSON 完整資料").first { it.first == format }.second,
            listOf("srt" to "SRT 字幕", "vtt" to "WebVTT 字幕", "txt" to "純文字（含原文與譯文）", "json" to "JSON 完整資料")) { format = it }
        if (format in setOf("srt", "vtt")) Choice("字幕軌道", if (channel == TranscriptChannel.OUTPUT) "譯文" else "原文", listOf("OUTPUT" to "譯文", "INPUT" to "原文")) { channel = TranscriptChannel.valueOf(it) }
        Text("原文與譯文分別匯出，保留各自時間戳。分享前請確認內容及手動發言者標記。", style = MaterialTheme.typography.bodySmall)
        if (format == "json") Text("JSON 會包含本次使用的背景知識全文。", style = MaterialTheme.typography.bodySmall, color = Purple)
    } }, confirmButton = { TextButton(onClick = { controller.export(record, format, channel); onDismiss() }) { Text("匯出／分享") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } })
}

@Composable private fun SettingsScreen(state: AppState, controller: AppController) {
    val provider = state.preferences.provider
    val isOpenAi = provider == ModelProvider.OPENAI
    var endpoint by remember(provider, state.preferences.foundryEndpoint) { mutableStateOf(if (isOpenAi) "https://api.openai.com" else state.preferences.foundryEndpoint) }
    var deployment by remember(provider, state.preferences.connection().deployment) { mutableStateOf(state.preferences.connection().deployment) }
    var paragraphModel by remember(provider, state.preferences.paragraphModel()) { mutableStateOf(state.preferences.paragraphModel()) }
    var speechKind by remember(provider, state.preferences.connection().speechModel) { mutableStateOf(state.preferences.connection().speechModel) }
    var textKind by remember(provider, state.preferences.connection().textModelKind) { mutableStateOf(state.preferences.connection().textModelKind) }
    var customModelRole by remember(provider) { mutableStateOf<ModelRole?>(null) }
    var sourceTranscript by remember(provider, state.preferences.connection().sourceTranscriptionModel) { mutableStateOf(state.preferences.connection().sourceTranscriptionModel) }
    var apiKey by remember(provider) { mutableStateOf("") }
    var clearConfirm by remember { mutableStateOf(false) }
    val clipboard = LocalClipboardManager.current
    val uriHandler = LocalUriHandler.current
    var copiedReport by remember(state.lastConnectionReport) { mutableStateOf(false) }
    val previewConnection = FoundryConnection(endpoint.trim(), deployment.trim(), provider, speechKind, textKind, paragraphModel.trim(), sourceTranscript.trim())
    val webSocketPreview = if (previewConnection.validationError() == null) previewConnection.webSocketUrl() else null
    LazyColumn(contentPadding = PaddingValues(18.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        item { PageIntro("翻譯服務與模型", "選擇服務，分別保存模型與 API key。") }
        item { SectionCard("服務提供者") {
            Choice("使用哪個服務", provider.label, ModelProvider.entries.map { it.name to it.label }, !state.busy) {
                controller.selectProvider(ModelProvider.valueOf(it))
            }
            Text("Microsoft Foundry 與 OpenAI 的設定、金鑰獨立保存，切換後可繼續使用原本的資料。", style = MaterialTheme.typography.bodySmall)
        } }
        item { SectionCard("診斷紀錄", "保存最近的連線、重試與字幕儲存狀態。可將文字檔提供給協助排錯的人。") {
            OutlinedButton(onClick = controller::downloadDiagnosticLog) { Text("下載診斷紀錄") }
        } }
        item { SectionCard("連線設定", "API key 使用裝置的安全儲存機制加密保存。") {
            if (!isOpenAi) OutlinedTextField(endpoint, { endpoint = it }, label = { Text("Azure OpenAI／Foundry 資源端點") }, placeholder = { Text("https://your-resource.openai.azure.com") }, singleLine = true, enabled = !state.busy, modifier = Modifier.fillMaxWidth())
            else Text("OpenAI 官方端點：api.openai.com", style = MaterialTheme.typography.bodySmall, color = Mint)
            ModelDropdown("即時語音模型", state.preferences, previewConnection, ModelRole.SPEECH, !state.busy,
                onCustom = { customModelRole = ModelRole.SPEECH }) {
                speechKind = SpeechModel.valueOf(it.kind)
                deployment = it.modelId
            }
            Text(speechKind.description, style = MaterialTheme.typography.bodySmall)
            val speechPrice = speechKind.price(provider, previewConnection.deployment)
            Text(speechPrice.note, style = MaterialTheme.typography.bodySmall, color = Color(0xFF657971))
            TextButton(onClick = { runCatching { uriHandler.openUri(speechPrice.sourceUrl) }.onFailure { controller.inform("無法開啟定價網頁。") } }) { Text("語音費用來源 ↗") }
            if (!isOpenAi) Text("選單會顯示模型與部署名稱；若使用自訂部署，請選「新增自訂部署…」，儲存後即可直接選用。", style = MaterialTheme.typography.bodySmall)
            if (speechKind == SpeechModel.REALTIME_TRANSLATE) {
                ModelDropdown("原文字幕", state.preferences, previewConnection, ModelRole.SOURCE_TRANSCRIPT, !state.busy,
                    onCustom = { customModelRole = ModelRole.SOURCE_TRANSCRIPT }) { sourceTranscript = it.modelId }
                Text(if (isOpenAi) "原文字幕可選擇不顯示；啟用轉錄時另計用量。" else "啟用原文字幕須有 gpt-realtime-whisper 部署，另計用量；也可選擇不顯示。", style = MaterialTheme.typography.bodySmall)
            }
            OutlinedTextField(apiKey, { apiKey = it }, label = { Text(if (state.hasApiKey) "新 API key（留空保留原值）" else "${provider.label} API key") }, singleLine = true, visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                enabled = !state.busy, modifier = Modifier.fillMaxWidth())
            if (state.hasApiKey) Text("✓ API key 已加密儲存在這台裝置", style = MaterialTheme.typography.bodySmall, color = Mint)
            if (!isOpenAi) Text("使用 Azure 資源的 HTTPS 根網址；變更端點時須重新輸入對應的 API key。", style = MaterialTheme.typography.bodySmall)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("AI 標點與分段", modifier = Modifier.weight(1f), fontWeight = FontWeight.SemiBold)
                Switch(state.preferences.aiParagraphs, controller::setAiParagraphs, enabled = !state.busy)
            }
            ModelDropdown("文字模型（翻譯、補譯與分段）",
                state.preferences, previewConnection, ModelRole.TEXT, !state.busy,
                onCustom = { customModelRole = ModelRole.TEXT }) {
                textKind = TextModel.valueOf(it.kind)
                paragraphModel = it.modelId
            }
            Text(textKind.price(provider).note, style = MaterialTheme.typography.bodySmall, color = Color(0xFF657971))
            TextButton(onClick = { runCatching { uriHandler.openUri(textKind.price(provider).sourceUrl) }.onFailure { controller.inform("無法開啟定價網頁。") } }) { Text("文字費用來源 ↗") }
            if (speechKind.transcribes) Text("每約 3 秒完成一段原文轉錄，再由文字模型翻譯；即使關閉 AI 分段，文字翻譯仍會執行並計費。", style = MaterialTheme.typography.bodySmall)
            if (state.preferences.aiParagraphs) Text("收音時定期整理新字幕的標點與段落，停止時完成最後一段，譯文依原文分段。只補標點與換行，不改寫文字或數字。此功能會使用所選文字模型並計費，需有可用部署與配額。", style = MaterialTheme.typography.bodySmall)
            Text("口譯遇到中英切換時，依已辨識的原文逐句產生譯文。目標為繁中時，純中文可在裝置上轉為台灣繁體；其他需要翻譯的句子使用此文字模型，依文字用量計費。", style = MaterialTheme.typography.bodySmall)
            Text("費用為美元公開參考價，查核：${previewConnection.priceCheckedDates()}；非帳單即時報價。實際費用依用量、部署與合約而定。", style = MaterialTheme.typography.bodySmall, color = Color(0xFF657971))
            if (!isOpenAi) TextButton(onClick = { runCatching { uriHandler.openUri(FOUNDRY_PRICING_URL) }.onFailure { controller.inform("無法開啟定價網頁。") } }) { Text("查看 Azure 官方定價 ↗") }
            webSocketPreview?.let { preview ->
                SelectionContainer { Text("實際連線網址：\n$preview", style = MaterialTheme.typography.labelSmall, color = Mint) }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { if (controller.saveConnection(endpoint, deployment, apiKey, paragraphModel, speechKind, textKind, sourceTranscript)) apiKey = "" }, enabled = !state.busy && state.storageAvailable, shape = RoundedCornerShape(12.dp)) { Text("儲存連線設定") }
                TextButton(onClick = { clearConfirm = true }, enabled = !state.busy && state.storageAvailable) { Text("移除 API key") }
            }
            OutlinedButton(
                onClick = { if (state.connectionTesting) controller.cancelConnectionTest() else controller.testConnection(endpoint, deployment, apiKey, speechKind, textKind, paragraphModel, sourceTranscript) },
                enabled = !state.active && state.storageAvailable,
                modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp),
            ) {
                if (state.connectionTesting) {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(10.dp))
                }
                Text(if (state.connectionTesting) "取消連線測試" else "測試連線")
            }
            Text("測試目前欄位中的語音模型連線，不啟用麥克風、不儲存欄位。文字翻譯與 AI 分段需有字幕時才能驗證。", style = MaterialTheme.typography.bodySmall)
            if (speechKind == SpeechModel.GPT_LIVE) Text("GPT-Live 先以最小設定測試模型能否使用；測試成功後，再回即時翻譯確認翻譯設定與收音。", style = MaterialTheme.typography.bodySmall)
            Text("測試會建立並關閉所選語音模型的工作階段，可能產生服務用量。", style = MaterialTheme.typography.bodySmall)
        } }
        state.lastConnectionReport?.let { report -> item { SectionCard("最近一次連線診斷", "自訂名稱與已知敏感內容已遮蔽；服務錯誤摘要請先確認再分享。") {
            Text(report, style = MaterialTheme.typography.bodySmall, maxLines = 7, overflow = TextOverflow.Ellipsis)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = controller::showConnectionReport) { Text("查看完整診斷") }
                TextButton(onClick = { clipboard.setText(AnnotatedString(report)); copiedReport = true }) { Text(if (copiedReport) "已複製" else "複製") }
                TextButton(onClick = controller::exportConnectionReport) { Text("分享") }
            }
        } } }
        item { SectionCard("開始使用") {
            Text("1  選擇 Microsoft Foundry 或 OpenAI。\n\n2  從下拉選單選擇模型，填入該服務的 API key 並儲存。Foundry 自訂部署可由選單新增。\n\n3  回到即時翻譯，選語言與背景知識，允許麥克風後開始。", style = MaterialTheme.typography.bodyMedium)
        } }
        item { SectionCard("翻譯策略說明") {
            Text("開始翻譯前，可在「即時翻譯」選擇速度與品質。優先即時偏向短語盡早輸出；平衡保留較多上下文。忠實原文偏重數字、語義與完整性；自然流暢偏重譯句自然。所有策略均禁止增添未說出的事實。", style = MaterialTheme.typography.bodyMedium)
            Text("GPT-Live 的 session.start 不支援直接指定 temperature、推理強度或 Realtime VAD 靜音閾值；因此上述控制採用提示指令，不能保證固定延遲。", style = MaterialTheme.typography.bodySmall, color = Color(0xFF657971))
        } }
        item { SectionCard("資料與收音") {
            Text("逐字稿與背景知識儲存在這台裝置；App 不保存原始錄音。音訊及模型適用的背景知識只送至所選服務；轉錄方案會再傳送原文進行文字翻譯，啟用 AI 分段時也會傳送字幕。", style = MaterialTheme.typography.bodyMedium)
            Text("API key 僅用於對應服務，不會包含在逐字稿或匯出內容中。繁中台灣另經本機字詞轉換，數字不變。", style = MaterialTheme.typography.bodySmall)
            Text("Android 開始翻譯後可切換至背景或鎖定螢幕，系統會顯示麥克風前景服務通知及停止操作。來電、音訊中斷、系統強制停止或網路錯誤仍可能中止；iOS 目前需維持前景。", style = MaterialTheme.typography.bodySmall)
            Text("目前提供手動發言者標記，不自動推測多人身分。轉錄模式的字幕時間由音訊區段估算；口譯模式使用串流時間，均非逐字對齊。", style = MaterialTheme.typography.bodySmall)
        } }
        item { Text("LiveLingo $APP_VERSION · Kotlin Multiplatform\nAndroid / iOS · Microsoft Foundry / OpenAI", style = MaterialTheme.typography.labelSmall, color = Color(0xFF657971), modifier = Modifier.padding(6.dp)) }
    }
    if (clearConfirm) ConfirmDelete("移除 ${provider.label} API key？", "只移除目前所選服務的金鑰。", { clearConfirm = false }) { controller.clearApiKey(); clearConfirm = false }
    customModelRole?.let { role ->
        CustomModelDialog(role, provider, previewConnection.selection(role), !state.busy, onDismiss = { customModelRole = null }) { selection ->
            when (role) {
                ModelRole.SPEECH -> { speechKind = SpeechModel.valueOf(selection.kind); deployment = selection.modelId }
                ModelRole.TEXT -> { textKind = TextModel.valueOf(selection.kind); paragraphModel = selection.modelId }
                ModelRole.SOURCE_TRANSCRIPT -> sourceTranscript = selection.modelId
            }
            customModelRole = null
        }
    }
}

@Composable private fun ModelDropdown(label: String, preferences: AppPreferences, connection: FoundryConnection,
    role: ModelRole, enabled: Boolean, onCustom: () -> Unit, onSelect: (ModelSelection) -> Unit) {
    val options = modelSelections(preferences, connection, role)
    val selected = connection.selection(role)
    fun price(selection: ModelSelection): String? = when (role) {
        ModelRole.SPEECH -> SpeechModel.entries.find { it.name == selection.kind }?.price(connection.provider, selection.modelId)?.label
        ModelRole.TEXT -> TextModel.entries.find { it.name == selection.kind }?.price(connection.provider)?.label
        ModelRole.SOURCE_TRANSCRIPT -> null
    }
    Choice(label, selected.menuLabel(role, connection.provider),
        options.map { it.key to it.menuLabel(role, connection.provider) } +
            ("custom" to if (connection.provider == ModelProvider.OPENAI) "新增自訂模型…" else "新增自訂部署…"),
        enabled, wrapSelection = true, selectedDetail = price(selected),
        choiceDetails = options.mapNotNull { option -> price(option)?.let { option.key to it } }.toMap()) { key ->
        if (key == "custom") onCustom() else options.find { it.key == key }?.let(onSelect)
    }
}

@Composable private fun CustomModelDialog(role: ModelRole, provider: ModelProvider, initial: ModelSelection,
    enabled: Boolean, onDismiss: () -> Unit, onSelect: (ModelSelection) -> Unit) {
    var kind by remember { mutableStateOf(initial.kind) }
    var modelId by remember { mutableStateOf(initial.modelId) }
    val selection = ModelSelection(kind, modelId.trim())
    val error = selection.validationError(role, provider)
    val foundry = provider == ModelProvider.FOUNDRY
    AlertDialog(onDismissRequest = onDismiss, title = { Text(if (foundry) "自訂部署" else "自訂模型") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(if (foundry) "填入此資源內的實際部署名稱；回到設定儲存後，便會保留在選單中。"
                else "標準模型可直接從選單選取。只有使用其他版本或相容模型時，才需在此指定名稱。", style = MaterialTheme.typography.bodySmall)
            val kinds = when (role) {
                ModelRole.SPEECH -> SpeechModel.entries.filter { it.supportedBy(provider) }.map { it.name to it.protocolLabel }
                ModelRole.TEXT -> TextModel.entries.map { it.name to it.label }
                ModelRole.SOURCE_TRANSCRIPT -> emptyList()
            }
            if (kinds.isNotEmpty()) Choice("模型類型", kinds.find { it.first == kind }?.second ?: "請選擇", kinds, enabled, wrapSelection = true) {
                kind = it
                modelId = if (foundry) "" else when (role) {
                    ModelRole.SPEECH -> SpeechModel.valueOf(it).modelId
                    ModelRole.TEXT -> TextModel.valueOf(it).modelId
                    ModelRole.SOURCE_TRANSCRIPT -> ""
                }
            }
            OutlinedTextField(modelId, { modelId = it }, label = { Text(if (foundry) "部署名稱" else "自訂模型 ID") },
                singleLine = true, enabled = enabled, modifier = Modifier.fillMaxWidth(),
                isError = modelId.isNotBlank() && error != null,
                supportingText = { if (modelId.isNotBlank() && error != null) Text(error) })
        }
    }, confirmButton = { TextButton(onClick = { onSelect(selection) }, enabled = enabled && modelId.isNotBlank() && error == null) { Text("套用") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } })
}

@Composable private fun PageIntro(title: String, subtitle: String) {
    Column(Modifier.padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
        Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = Color(0xFF657971), lineHeight = 23.sp)
    }
}

@Composable private fun ConfirmDelete(title: String, message: String, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    AlertDialog(onDismissRequest = onDismiss, title = { Text(title) }, text = { Text(message) },
        confirmButton = { TextButton(onClick = onConfirm) { Text("刪除", color = Color(0xFFA8443D)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } })
}

private fun formatTime(ms: Long): String {
    val seconds = ms.coerceAtLeast(0) / 1000
    return "${(seconds / 3600).toString().padStart(2, '0')}:${(seconds / 60 % 60).toString().padStart(2, '0')}:${(seconds % 60).toString().padStart(2, '0')}"
}

@OptIn(ExperimentalTime::class)
private fun formatDate(ms: Long): String = Instant.fromEpochMilliseconds(ms + 8 * 60 * 60 * 1000)
    .toString().replace('T', ' ').take(16) + "（台灣時間）"
