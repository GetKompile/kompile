package ai.kompile.chat.local.android.ui.screens

import android.content.Intent
import android.net.Uri
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.AddComment
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DrawerState
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.core.content.FileProvider
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ai.kompile.chat.local.android.BuildConfig
import ai.kompile.chat.local.android.R
import ai.kompile.chat.local.android.diagnostics.ImportDiagnostic
import ai.kompile.chat.local.android.diagnostics.DspDiagnosticsTraceLog
import ai.kompile.chat.local.android.diagnostics.ExecutionDiagnosticsTraceLog
import ai.kompile.chat.local.android.diagnostics.ImportDiagnosticPolicy
import ai.kompile.chat.local.android.diagnostics.InferenceStageKind
import ai.kompile.chat.local.android.diagnostics.SmokeDecodeTraceLog
import ai.kompile.chat.local.android.harness.HarnessConfigUi
import ai.kompile.chat.local.android.prefs.AppPreferences
import ai.kompile.chat.local.android.ui.components.FormattedChatMarkdown
import ai.kompile.chat.local.android.viewmodel.ChatViewModel
import ai.kompile.chat.local.android.viewmodel.HarnessViewModel
import ai.kompile.chat.local.android.viewmodel.EngineNotice
import ai.kompile.chat.local.android.viewmodel.GraphUiState
import ai.kompile.chat.local.android.viewmodel.HuggingFaceImportUiState
import ai.kompile.chat.local.android.viewmodel.ImportOperationKind
import ai.kompile.chat.local.android.viewmodel.ModelLoadProgressUi
import ai.kompile.chat.local.android.viewmodel.ModelUiState
import ai.kompile.chat.local.android.viewmodel.ProjectImportOutcome
import ai.kompile.chat.local.android.viewmodel.StreamingUiState
import ai.kompile.chat.local.android.viewmodel.ToolActivityUi
import ai.kompile.chat.local.android.viewmodel.ToolRoundUi
import ai.kompile.chat.local.android.viewmodel.UiMessage
import ai.kompile.chat.local.android.viewmodel.backendDisplayLabel
import ai.kompile.chat.local.android.viewmodel.engineNotice
import ai.kompile.chat.local.android.viewmodel.modelStatusUi
import ai.kompile.chat.local.android.viewmodel.routeBadgeUi
import ai.kompile.chat.local.android.viewmodel.routeCanCancelGeneration
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal fun shouldShowHuggingFaceImportOnChat(
    state: HuggingFaceImportUiState,
    modelState: ModelUiState
): Boolean = modelState !is ModelUiState.Ready && state is HuggingFaceImportUiState.Observable

private const val DEBUG_CLIPBOARD_MAX_BYTES = 192 * 1024
private const val DEBUG_EXPORT_TAG = "ChatDebugExport"

/**
 * Keep clipboard writes below Android's Binder transaction limit. The native trace can
 * contain several rotated files, so this is intentionally enforced on the final UTF-8
 * payload rather than relying on the individual trace-file bounds.
 */
private fun boundDebugClipboardText(value: String): String {
    val utf8 = value.toByteArray(Charsets.UTF_8)
    if (utf8.size <= DEBUG_CLIPBOARD_MAX_BYTES) return value

    var charCount = 0
    var byteCount = 0
    while (charCount < value.length) {
        val codePoint = value.codePointAt(charCount)
        val codePointBytes = String(Character.toChars(codePoint)).toByteArray(Charsets.UTF_8).size
        if (byteCount + codePointBytes > DEBUG_CLIPBOARD_MAX_BYTES) break
        byteCount += codePointBytes
        charCount += Character.charCount(codePoint)
    }
    return value.substring(0, charCount) +
        "\\n[debug log truncated for clipboard safety; original_utf8_bytes=${utf8.size}]"
}

internal fun copyableChatTranscript(
    messages: List<UiMessage>,
    route: String,
    error: String?,
    errorStackTrace: String?,
    streaming: StreamingUiState? = null
): String = buildString {
    appendLine("Kompile Chat raw transcript")
    appendLine("Route: $route")
    messages.forEachIndexed { messageIndex, message ->
        appendLine()
        appendLine("message[$messageIndex].role=${message.role}")
        appendLine("message[$messageIndex].content:")
        appendLine(message.content)
        message.toolRounds.forEachIndexed { roundIndex, round ->
            appendLine("message[$messageIndex].tool[$roundIndex].name=${round.tool}")
            appendLine("message[$messageIndex].tool[$roundIndex].arguments:")
            appendLine(round.argsJson)
            appendLine("message[$messageIndex].tool[$roundIndex].result:")
            appendLine(round.resultJson)
        }
        message.protocolExchanges.forEachIndexed { exchangeIndex, exchange ->
            appendLine("message[$messageIndex].protocol[$exchangeIndex].request_json:")
            appendLine(exchange.requestJson)
            appendLine("message[$messageIndex].protocol[$exchangeIndex].raw_response:")
            appendLine(exchange.rawResponse)
            if (exchange.protocolErrors.isNotEmpty()) {
                appendLine("message[$messageIndex].protocol[$exchangeIndex].errors:")
                exchange.protocolErrors.forEach { appendLine(it) }
            }
        }
    }
    streaming?.let { live ->
        appendLine()
        appendLine("streaming.phase=${live.phase}")
        appendLine("streaming.reasoning:")
        appendLine(live.reasoning)
        appendLine("streaming.content:")
        appendLine(live.content)
        live.toolActivities.forEachIndexed { index, activity ->
            appendLine("streaming.tool[${index}].name=${activity.tool}")
            appendLine("streaming.tool[${index}].status=${activity.status}")
            appendLine("streaming.tool[${index}].arguments:")
            appendLine(activity.argsJson)
            appendLine("streaming.tool[${index}].result:")
            appendLine(activity.resultJson)
        }
        live.protocolExchanges.forEachIndexed { index, exchange ->
            appendLine("streaming.protocol[${index}].request_json:")
            appendLine(exchange.requestJson)
            appendLine("streaming.protocol[${index}].raw_response:")
            appendLine(exchange.rawResponse)
            if (exchange.protocolErrors.isNotEmpty()) {
                appendLine("streaming.protocol[${index}].errors:")
                exchange.protocolErrors.forEach { appendLine(it) }
            }
        }
    }
    if (!error.isNullOrBlank()) {
        appendLine()
        appendLine("current_error:")
        appendLine(error)
    }
    if (!errorStackTrace.isNullOrBlank()) {
        appendLine("current_error_stack:")
        appendLine(errorStackTrace)
    }
}.trimEnd()

internal fun fullChatDebugTranscript(
    messages: List<UiMessage>,
    route: String,
    modelState: ModelUiState,
    graphState: GraphUiState,
    importOperation: ImportOperationKind,
    modelLoadProgress: ModelLoadProgressUi?,
    diagnostics: List<ImportDiagnostic>,
    error: String?,
    errorStackTrace: String?,
    streaming: StreamingUiState?,
    smokeDecodeTrace: String,
    dspDiagnosticsTrace: String = "",
    capturedAtEpochMillis: Long = System.currentTimeMillis()
): String = buildString {
    appendLine("Kompile Chat debug transcript")
    appendLine("captured_at_epoch_ms=${capturedAtEpochMillis}")
    appendLine("execution_log_path=${ExecutionDiagnosticsTraceLog.LOG_RELATIVE_PATH}")
    appendLine("route=${route}")
    appendLine("model_state=${modelState.debugDescription()}")
    appendLine("graph_state=${graphState.debugDescription()}")
    appendLine("import_operation=${importOperation.name}")
    modelLoadProgress?.let {
        appendLine("model_load_progress.title=${it.title}")
        appendLine("model_load_progress.detail=${it.detail}")
    }
    appendLine()
    appendLine("=== raw transcript ===")
    appendLine(copyableChatTranscript(messages, route, error, errorStackTrace, streaming))
    appendLine()
    appendLine("=== import diagnostics ===")
    appendLine(ImportDiagnosticPolicy.copyText(diagnostics).ifBlank { "none" })
    appendLine()
    appendLine("=== persisted DSP execution trace ===")
    appendLine(dspDiagnosticsTrace.trimEnd().ifBlank { "none" })
    appendLine()
    appendLine("=== persisted smoke/native trace ===")
    appendLine(smokeDecodeTrace.trimEnd().ifBlank { "none" })
}.trimEnd()

internal fun copyableChatDebugTranscript(
    messages: List<UiMessage>,
    route: String,
    modelState: ModelUiState,
    graphState: GraphUiState,
    importOperation: ImportOperationKind,
    modelLoadProgress: ModelLoadProgressUi?,
    diagnostics: List<ImportDiagnostic>,
    error: String?,
    errorStackTrace: String?,
    streaming: StreamingUiState?,
    smokeDecodeTrace: String,
    dspDiagnosticsTrace: String = "",
    capturedAtEpochMillis: Long = System.currentTimeMillis()
): String = fullChatDebugTranscript(
    messages = messages,
    route = route,
    modelState = modelState,
    graphState = graphState,
    importOperation = importOperation,
    modelLoadProgress = modelLoadProgress,
    diagnostics = diagnostics,
    error = error,
    errorStackTrace = errorStackTrace,
    streaming = streaming,
    smokeDecodeTrace = smokeDecodeTrace,
    dspDiagnosticsTrace = dspDiagnosticsTrace,
    capturedAtEpochMillis = capturedAtEpochMillis
).let(::boundDebugClipboardText)

private fun ModelUiState.debugDescription(): String = when (this) {
    ModelUiState.Checking -> "Checking"
    ModelUiState.Missing -> "Missing"
    is ModelUiState.Ready -> "Ready(path=${path},route=${route})"
    is ModelUiState.Failed -> "Failed(path=${path},message=${message})"
}

private fun GraphUiState.debugDescription(): String = when (this) {
    GraphUiState.WaitingForModel -> "WaitingForModel"
    GraphUiState.Checking -> "Checking"
    is GraphUiState.Ready -> "Ready(path=${path})"
    is GraphUiState.Failed -> "Failed(path=${path},message=${message})"
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatScreen(
    onOpenSettings: () -> Unit,
    vm: ChatViewModel,
    harnessVm: HarnessViewModel? = null,
    onOpenProviders: () -> Unit = onOpenSettings,
    onOpenPeers: () -> Unit = {},
    drawerState: DrawerState = rememberDrawerState(initialValue = DrawerValue.Closed),
) {
    val harnessConfig by (harnessVm?.activeConfig ?: remember { kotlinx.coroutines.flow.MutableStateFlow(HarnessConfigUi()) }).collectAsState()
    val useHarnessRoute = harnessVm != null && !harnessConfig.isLocalRoute
    val harnessMessages by (harnessVm?.messages ?: remember { kotlinx.coroutines.flow.MutableStateFlow(emptyList()) }).collectAsState()
    val harnessGenerating by (harnessVm?.isGenerating ?: remember { kotlinx.coroutines.flow.MutableStateFlow(false) }).collectAsState()
    val harnessStreaming by (harnessVm?.streamingState ?: remember { kotlinx.coroutines.flow.MutableStateFlow(null) }).collectAsState()
    val harnessError by (harnessVm?.errorBanner ?: remember { kotlinx.coroutines.flow.MutableStateFlow(null) }).collectAsState()
    val harnessSessions by (harnessVm?.sessions ?: remember { kotlinx.coroutines.flow.MutableStateFlow(emptyList()) }).collectAsState()
    val harnessActiveSessionId by (harnessVm?.activeSessionId ?: remember { kotlinx.coroutines.flow.MutableStateFlow("default") }).collectAsState()
    val harnessPeers by (harnessVm?.peers ?: remember { kotlinx.coroutines.flow.MutableStateFlow(emptyList()) }).collectAsState()
    val harnessPeerChats by (harnessVm?.peerChats ?: remember { kotlinx.coroutines.flow.MutableStateFlow(emptyList()) }).collectAsState()
    val harnessPeerChatsTotal by (harnessVm?.peerChatsTotal ?: remember { kotlinx.coroutines.flow.MutableStateFlow(0) }).collectAsState()
    val harnessPeerChatsLimit by (harnessVm?.peerChatsLimit ?: remember { kotlinx.coroutines.flow.MutableStateFlow(100) }).collectAsState()
    val harnessPeerChatsLoading by (harnessVm?.peerChatsLoading ?: remember { kotlinx.coroutines.flow.MutableStateFlow(false) }).collectAsState()
    val harnessPeerChatsErrors by (harnessVm?.peerChatsErrors ?: remember { kotlinx.coroutines.flow.MutableStateFlow(emptyList()) }).collectAsState()
    val harnessSlashCommands by (harnessVm?.slashCommands ?: remember { kotlinx.coroutines.flow.MutableStateFlow(emptyList()) }).collectAsState()
    val harnessSessionState by (harnessVm?.sessionState ?: remember { kotlinx.coroutines.flow.MutableStateFlow(ai.kompile.chat.local.android.harness.HarnessSessionStateUi()) }).collectAsState()
    val harnessContextBudget by (harnessVm?.contextBudget ?: remember { kotlinx.coroutines.flow.MutableStateFlow(ai.kompile.chat.local.android.harness.HarnessContextBudgetUi()) }).collectAsState()
    val harnessAttachments by (harnessVm?.pendingAttachments ?: remember { kotlinx.coroutines.flow.MutableStateFlow(emptyList()) }).collectAsState()
    var showSessionConfigDialog by remember { mutableStateOf(false) }
    var showSessionInsightsDialog by remember { mutableStateOf(false) }
    var showOverflowMenu by remember { mutableStateOf(false) }
    var showOpenByIdDialog by remember { mutableStateOf(false) }
    var openByIdInput by remember { mutableStateOf("") }

    val localMessages by vm.messages.collectAsState()
    val localThinking  by vm.thinking.collectAsState()
    val localStreaming by vm.streaming.collectAsState()
    val localError      by vm.error.collectAsState()
    val messages = if (useHarnessRoute) harnessMessages else localMessages
    val thinking = if (useHarnessRoute) harnessGenerating else localThinking
    val streaming = if (useHarnessRoute) harnessStreaming else localStreaming
    val error = if (useHarnessRoute) harnessError else localError
    val errorStackTrace by vm.errorStackTrace.collectAsState()
    val localRoute by vm.activeRoute.collectAsState()
    val route = if (useHarnessRoute) {
        "${harnessConfig.provider.uppercase()}${if (harnessConfig.model.isNotBlank()) " · ${harnessConfig.model}" else ""}"
    } else {
        localRoute
    }
    val modelState by vm.modelState.collectAsState()
    val modelLoadProgress by vm.modelLoadProgress.collectAsState()
    val graphState by vm.graphState.collectAsState()
    val diagnostics by vm.importDiagnostics.collectAsState()
    val importOperation by vm.importOperation.collectAsState()
    val huggingFaceImportState by vm.huggingFaceImportState.collectAsState()
    val clipboard = LocalClipboardManager.current
    val traceContext = LocalContext.current
    val shareChatDeepLink: (String, String, String) -> Unit = { sessionId, peer, source ->
        val link = ai.kompile.chat.local.android.harness.ChatDeepLink.buildDeepLink(
            chatId = sessionId,
            peer = peer,
            source = source,
        )
        clipboard.setText(AnnotatedString(link))
        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "Kompile Chat ($sessionId)")
            putExtra(Intent.EXTRA_TEXT, link)
        }
        runCatching {
            traceContext.startActivity(Intent.createChooser(sendIntent, "Share Kompile chat link"))
        }
    }
    val copySmokeDecodeTrace = {
        clipboard.setText(AnnotatedString(SmokeDecodeTraceLog(traceContext).readContents()))
    }
    val copyTranscript = {
        clipboard.setText(
            AnnotatedString(
                copyableChatTranscript(messages, route, error, errorStackTrace, streaming)
            )
        )
    }
    val captureFullDebugText: () -> String = {
        val smokeDecodeTrace = SmokeDecodeTraceLog(traceContext).readContents()
        val dspDiagnosticsTrace = DspDiagnosticsTraceLog(traceContext).contentsDescription()
        val fullDebugText = fullChatDebugTranscript(
            messages = messages,
            route = route,
            modelState = modelState,
            graphState = graphState,
            importOperation = importOperation,
            modelLoadProgress = modelLoadProgress,
            diagnostics = diagnostics,
            error = error,
            errorStackTrace = errorStackTrace,
            streaming = streaming,
            smokeDecodeTrace = smokeDecodeTrace,
            dspDiagnosticsTrace = dspDiagnosticsTrace,
        )
        ExecutionDiagnosticsTraceLog(traceContext).writeSnapshot(fullDebugText)
        fullDebugText
    }

    val copyDebugTranscript: () -> Unit = {
        runCatching {
            clipboard.setText(AnnotatedString(boundDebugClipboardText(captureFullDebugText())))
        }.onFailure { failure ->
            // A clipboard/Binder failure must never take down the chat screen.
            Log.e(DEBUG_EXPORT_TAG, "Unable to copy debug transcript", failure)
        }
        Unit
    }

    val shareDebugTranscript: () -> Unit = {
        runCatching {
            captureFullDebugText()
            val snapshotFile = ExecutionDiagnosticsTraceLog(traceContext).snapshotFile()
            check(snapshotFile.isFile) {
                "Complete execution diagnostics snapshot was not created."
            }
            val snapshotUri = FileProvider.getUriForFile(
                traceContext,
                "${traceContext.packageName}.fileprovider",
                snapshotFile
            )
            val sendIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, snapshotUri)
                putExtra(Intent.EXTRA_SUBJECT, "Kompile Chat execution diagnostics")
                putExtra(
                    Intent.EXTRA_TEXT,
                    "Execution summary attached as execution.log. Share the complete DSP trace separately from Settings."
                )
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            traceContext.startActivity(
                Intent.createChooser(sendIntent, "Share execution diagnostics")
            )
        }.onFailure { failure ->
            Log.e(DEBUG_EXPORT_TAG, "Unable to share execution diagnostics", failure)
        }
        Unit
    }

    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val importing = importOperation != ImportOperationKind.NONE
    var importError by remember { mutableStateOf<String?>(null) }
    var importErrorStackTrace by remember { mutableStateOf<String?>(null) }
    var stopUnloadInProgress by remember { mutableStateOf(false) }
    val showStopAndUnload = modelState is ModelUiState.Ready || thinking
    val stopAndUnloadLabel = if (thinking) "Stop & unload" else "Unload model"
    val stopAndUnload: () -> Unit = {
        if (!stopUnloadInProgress) {
            stopUnloadInProgress = true
            scope.launch {
                try {
                    vm.stopResponseAndUnloadModel()
                } finally {
                    stopUnloadInProgress = false
                }
            }
        }
    }

    val projectPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        uri?.let {
            scope.launch {
                importError = null
                importErrorStackTrace = null
                when (val outcome = vm.importProjectAndActivate(it)) {
                    is ProjectImportOutcome.Active -> Unit
                    is ProjectImportOutcome.Failed -> {
                        importError = outcome.displayMessage
                        importErrorStackTrace = outcome.stackTrace
                    }
                }
            }
        }
    }

    // A staged .sdz is the primary first-run artifact (Settings mirrors this); the
    // chat screen must accept it directly or the browser-staging flow dead-ends here.
    val modelPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        uri?.let {
            scope.launch {
                importError = null
                importErrorStackTrace = null
                val result = vm.importModelAndActivate(it)
                if (result.isFailure) {
                    val failure = result.exceptionOrNull()
                    importError = failure?.message ?: "Complete model import failed."
                    importErrorStackTrace = failure?.stackTraceToString()
                }
            }
        }
    }

    val engineReady = modelState is ModelUiState.Ready && graphState is GraphUiState.Ready
    val isImeVisible = WindowInsets.ime.getBottom(LocalDensity.current) > 0
    val isListDragged by listState.interactionSource.collectIsDraggedAsState()
    var pinnedToBottom by remember(harnessActiveSessionId) { mutableStateOf(true) }
    val isListAtBottom by remember {
        derivedStateOf {
            val info = listState.layoutInfo
            val total = info.totalItemsCount
            if (total == 0) return@derivedStateOf true
            val lastVisible = info.visibleItemsInfo.lastOrNull() ?: return@derivedStateOf true
            lastVisible.index >= total - 1 && !listState.canScrollForward
        }
    }

    // Sticky-bottom tracking: unpin when user scrolls up; re-pin once back at bottom.
    LaunchedEffect(isListDragged, listState.isScrollInProgress, isListAtBottom) {
        if (isListDragged && !isListAtBottom) {
            pinnedToBottom = false
        } else if (!isListDragged && !listState.isScrollInProgress && isListAtBottom) {
            pinnedToBottom = true
        }
    }

    // Smart auto-scroll to the true bottom sentinel only while pinned to bottom.
    LaunchedEffect(
        harnessActiveSessionId,
        messages.size,
        thinking,
        streaming?.content?.length,
        streaming?.reasoning?.length,
        isImeVisible,
        pinnedToBottom,
    ) {
        if (!pinnedToBottom) return@LaunchedEffect
        val total = listState.layoutInfo.totalItemsCount
        if (total > 0) {
            withFrameNanos { }
            val latestTarget = (listState.layoutInfo.totalItemsCount - 1).coerceAtLeast(0)
            listState.scrollToItem(latestTarget)
        }
    }

    // Connect and load local + connected-peer chats automatically whenever the chat sidebar opens.
    LaunchedEffect(drawerState.isOpen, harnessVm) {
        if (drawerState.isOpen && harnessVm != null) {
            harnessVm.ensurePeersAndChatsLoaded(forcePeerRefresh = harnessPeerChats.isEmpty())
        }
    }

    ModalNavigationDrawer(
        drawerState = drawerState,
        gesturesEnabled = harnessVm != null,
        drawerContent = {
            if (harnessVm != null) {
                ModalDrawerSheet(
                    modifier = Modifier.widthIn(min = 280.dp, max = 336.dp),
                    windowInsets = WindowInsets(0, 0, 0, 0),
                ) {
                    ChatHistorySidebar(
                        sessions = harnessSessions,
                        activeSessionId = harnessActiveSessionId,
                        peers = harnessPeers,
                        peerChats = harnessPeerChats,
                        peerChatsTotal = harnessPeerChatsTotal,
                        canLoadMorePeerChats = harnessPeerChats.size < harnessPeerChatsTotal && harnessPeerChatsLimit < 200,
                        peerChatsLoading = harnessPeerChatsLoading,
                        peerChatsErrors = harnessPeerChatsErrors,
                        isVisible = drawerState.isOpen,
                        onNewChat = {
                            harnessVm.newSession()
                            scope.launch { drawerState.close() }
                        },
                        onSelectSession = { sessionId ->
                            harnessVm.openSession(sessionId)
                            scope.launch { drawerState.close() }
                        },
                        onRenameSession = { sessionId, title ->
                            harnessVm.renameSession(sessionId, title)
                        },
                        onClearSessionContext = { sessionId ->
                            harnessVm.clearSessionContext(sessionId)
                        },
                        onDeleteSession = { sessionId ->
                            harnessVm.deleteSession(sessionId)
                        },
                        onShareSessionLink = { sessionId ->
                            shareChatDeepLink(sessionId, "", "kompile")
                        },
                        onSelectPeerChat = { chat ->
                            scope.launch { drawerState.close() }
                            harnessVm.openPeerChat(chat.peer, chat.sessionId, chat.source)
                        },
                        onSharePeerChatLink = { chat ->
                            shareChatDeepLink(chat.sessionId, chat.peer, chat.source)
                        },
                        onOpenById = {
                            scope.launch { drawerState.close() }
                            showOpenByIdDialog = true
                        },
                        onSearchPeerChats = { query ->
                            if (harnessPeers.isNotEmpty()) {
                                harnessVm.searchPeerChats(query = query)
                            }
                        },
                        onLoadMorePeerChats = {
                            if (harnessPeers.isNotEmpty()) {
                                harnessVm.loadMorePeerChats()
                            }
                        },
                        onSilentRefreshPeerChats = { query ->
                            if (harnessPeers.isNotEmpty()) {
                                harnessVm.loadPeerChats(peerName = "all", query = query, quiet = true, silent = true)
                            }
                        },
                        onRefreshAll = { peerFilter, query ->
                            harnessVm.refreshSessions()
                            if (harnessPeers.isNotEmpty()) {
                                harnessVm.loadPeerChats(
                                    peerName = peerFilter.ifBlank { "all" },
                                    query = query,
                                    quiet = true,
                                )
                            }
                        },
                        onOpenPeersScreen = {
                            scope.launch { drawerState.close() }
                            onOpenPeers()
                        },
                        onClose = {
                            scope.launch { drawerState.close() }
                        },
                    )
                }
            }
        },
    ) {
    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        bottomBar = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars))
            ) {
                // With history on screen the startup panel is gone, so a disabled input must
                // still explain itself: surface the exact model/graph state above the bar.
                if (!useHarnessRoute && messages.isNotEmpty() && !thinking) {
                    engineNotice(modelState, graphState)?.let { notice ->
                        EngineStatusBanner(notice = notice, onOpenSettings = onOpenSettings)
                    }
                }

                // Input bar lives in Scaffold.bottomBar so Material 3 always reserves its full
                // intrinsic height above the IME before sizing the message viewport — preventing
                // headers or keyboard resize from collapsing the text field.
                ChatInputBar(
                    enabled = if (useHarnessRoute) !thinking else (!thinking && engineReady && !importing),
                    generating = thinking,
                    canCancelGeneration = if (useHarnessRoute) true else routeCanCancelGeneration(route),
                    slashCommands = if (useHarnessRoute) harnessSlashCommands else emptyList(),
                    onSend = { text ->
                        pinnedToBottom = true
                        if (useHarnessRoute) {
                            harnessVm?.sendHarnessMessage(
                                userText = text,
                                hostGraphToolCatalogJson = vm.localGraphToolCatalogJson(),
                                executeHostGraphTool = { toolName, argsJson ->
                                    vm.executeLocalGraphTool(toolName, argsJson)
                                },
                            )
                        } else {
                            vm.sendMessage(text)
                        }
                    },
                    onCancel = {
                        if (useHarnessRoute) harnessVm?.cancelGeneration() else vm.cancelGeneration()
                    }
                )
            }
        },
        topBar = {
            TopAppBar(
                title = {
                    // Brand lockup mirrors the kompile-app-main header: mark + wordmark.
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            painter = painterResource(id = R.drawable.kompile_logo),
                            contentDescription = stringResource(R.string.brand_logo_description),
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(26.dp)
                        )
                        Spacer(Modifier.width(8.dp))
                        Column {
                            Text(
                                text = "Kompile Chat",
                                style = MaterialTheme.typography.titleMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            // Route badge names the exact device backend even before a model loads.
                            RouteBadge(
                                route = route,
                                targetProfile = BuildConfig.SDX_TARGET_PROFILE,
                                remoteRoute = useHarnessRoute,
                            )
                        }
                    }
                },
                navigationIcon = {
                    if (harnessVm != null) {
                        IconButton(
                            onClick = { scope.launch { drawerState.open() } },
                            modifier = Modifier.testTag("open_chat_sidebar_button"),
                        ) {
                            Icon(Icons.Default.Menu, contentDescription = "Open chat sidebar")
                        }
                    }
                },
                actions = {
                    // Small local context windows make resetting the conversation a
                    // first-class action, not a hidden side effect of Settings changes.
                    IconButton(
                        onClick = {
                            if (useHarnessRoute) harnessVm?.newSession() else vm.clearHistory()
                        },
                        enabled = messages.isNotEmpty() && !thinking && !importing
                    ) {
                        Icon(Icons.Default.AddComment, contentDescription = "New chat")
                    }
                    if (harnessVm == null) {
                        IconButton(onClick = onOpenSettings) {
                            Icon(Icons.Default.Settings, contentDescription = "Settings")
                        }
                    }
                    Box {
                        IconButton(onClick = { showOverflowMenu = true }) {
                            Icon(Icons.Default.MoreVert, contentDescription = "Chat actions")
                        }
                        DropdownMenu(
                            expanded = showOverflowMenu,
                            onDismissRequest = { showOverflowMenu = false },
                        ) {
                            if (harnessVm != null) {
                                DropdownMenuItem(
                                    text = { Text("Share chat link") },
                                    leadingIcon = { Icon(Icons.Default.Share, contentDescription = "Share chat link") },
                                    onClick = {
                                        showOverflowMenu = false
                                        shareChatDeepLink(harnessActiveSessionId, "", "kompile")
                                    },
                                )
                                DropdownMenuItem(
                                    text = { Text("Copy chat ID") },
                                    leadingIcon = { Icon(Icons.Default.ContentCopy, contentDescription = "Copy chat ID") },
                                    onClick = {
                                        showOverflowMenu = false
                                        clipboard.setText(AnnotatedString(harnessActiveSessionId))
                                    },
                                )
                                DropdownMenuItem(
                                    text = { Text("Open chat by ID / link") },
                                    leadingIcon = { Icon(Icons.Default.Link, contentDescription = "Open chat by ID") },
                                    onClick = {
                                        showOverflowMenu = false
                                        showOpenByIdDialog = true
                                    },
                                )
                            }
                            DropdownMenuItem(
                                text = { Text("Copy transcript") },
                                leadingIcon = { Icon(Icons.Default.ContentCopy, contentDescription = "Copy transcript") },
                                enabled = messages.isNotEmpty() || streaming != null || !error.isNullOrBlank(),
                                onClick = {
                                    showOverflowMenu = false
                                    copyTranscript()
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("Copy debug log") },
                                leadingIcon = { Icon(Icons.Default.Build, contentDescription = "Copy debug log") },
                                modifier = Modifier.testTag("copy_debug_log_button"),
                                onClick = {
                                    showOverflowMenu = false
                                    copyDebugTranscript()
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("Share debug log") },
                                leadingIcon = { Icon(Icons.Default.Share, contentDescription = "Share debug log") },
                                modifier = Modifier.testTag("share_debug_log_button"),
                                onClick = {
                                    showOverflowMenu = false
                                    shareDebugTranscript()
                                },
                            )
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface
                )
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            if (harnessVm != null) {
                val attachmentPicker = rememberLauncherForActivityResult(
                    ActivityResultContracts.GetContent()
                ) { uri: Uri? ->
                    uri?.let {
                        val cr = traceContext.contentResolver
                        val mime = cr.getType(it) ?: "application/octet-stream"
                        val isImg = mime.startsWith("image/")
                        val bytes = runCatching { cr.openInputStream(it)?.use { s -> s.readBytes() } }.getOrNull()
                        if (bytes != null) {
                            val name = it.lastPathSegment?.substringAfterLast('/') ?: "attachment"
                            val att = if (isImg) {
                                ai.kompile.chat.local.android.harness.HarnessAttachmentUi(
                                    name = name,
                                    path = it.toString(),
                                    mimeType = mime,
                                    isImage = true,
                                    base64Data = android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP),
                                )
                            } else {
                                ai.kompile.chat.local.android.harness.HarnessAttachmentUi(
                                    name = name,
                                    path = it.toString(),
                                    mimeType = mime,
                                    isImage = false,
                                    textContent = bytes.toString(Charsets.UTF_8).take(32_000),
                                )
                            }
                            harnessVm.addAttachment(att)
                        }
                    }
                }
                androidx.compose.foundation.lazy.LazyRow(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    item {
                        OutlinedButton(
                            onClick = onOpenProviders,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                        ) {
                            Text(
                                text = if (useHarnessRoute) {
                                    "Route: ${harnessConfig.provider}${if (harnessConfig.model.isNotBlank()) " / ${harnessConfig.model}" else ""}"
                                } else {
                                    "Backend: ${backendDisplayLabel(BuildConfig.SDX_TARGET_PROFILE)}"
                                },
                                maxLines = 1,
                                style = MaterialTheme.typography.labelMedium,
                            )
                        }
                    }
                    item {
                        OutlinedButton(
                            onClick = { showSessionConfigDialog = true },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                        ) {
                            Text("Config & Safety", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                    item {
                        OutlinedButton(
                            onClick = { harnessVm.setPlanMode(!harnessSessionState.planMode) },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                        ) {
                            Text(
                                if (harnessSessionState.planMode) "Plan: ON" else "Plan: OFF",
                                style = MaterialTheme.typography.labelMedium,
                            )
                        }
                    }
                    item {
                        OutlinedButton(
                            onClick = { scope.launch { drawerState.open() } },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                        ) {
                            Text("Chats (${harnessSessions.size})", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                    if (useHarnessRoute) {
                        item {
                            OutlinedButton(
                                onClick = { harnessVm.compactSession() },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                            ) {
                                val usedTok = harnessContextBudget.estimatedTokens
                                val maxTok = harnessContextBudget.contextWindowTokens
                                val usedStr = if (usedTok >= 1_000L) String.format(java.util.Locale.US, "%.1fk", usedTok / 1000.0) else "$usedTok"
                                val maxStr = if (maxTok >= 1_000) "${maxTok / 1_000}k" else "$maxTok"
                                Text(
                                    "Ctx ${harnessContextBudget.percentUsed.toInt()}% ($usedStr/$maxStr) · Compact",
                                    style = MaterialTheme.typography.labelMedium,
                                )
                            }
                        }
                        item {
                            OutlinedButton(
                                onClick = { showSessionInsightsDialog = true },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                            ) {
                                Text("Insights", style = MaterialTheme.typography.labelMedium)
                            }
                        }
                        item {
                            OutlinedButton(
                                onClick = { attachmentPicker.launch("*/*") },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                            ) {
                                Text(
                                    if (harnessAttachments.isEmpty()) "Attach" else "Attach (${harnessAttachments.size})",
                                    style = MaterialTheme.typography.labelMedium,
                                )
                            }
                        }
                    }
                }
            }
            if (!useHarnessRoute && (!isImeVisible || modelState !is ModelUiState.Ready || importing)) {
                ModelStatusHeader(
                    modelState = modelState,
                    importOperation = importOperation,
                    loadProgress = modelLoadProgress,
                    onStopAndUnload = if (showStopAndUnload) stopAndUnload else null,
                    stopAndUnloadEnabled = showStopAndUnload && !importing && !stopUnloadInProgress,
                    stopAndUnloadInProgress = stopUnloadInProgress,
                    stopAndUnloadLabel = stopAndUnloadLabel,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                )
            }
            if (!isImeVisible) {
                ToolUsageIndicator(
                    graphState = graphState,
                    streaming = streaming,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                )
            }

            // Thinking indicator.
            if (thinking) {
                LinearProgressIndicator(
                    modifier = Modifier.fillMaxWidth(),
                    color = MaterialTheme.colorScheme.primary
                )
            }

            if (shouldShowHuggingFaceImportOnChat(huggingFaceImportState, modelState)) {
                HuggingFaceImportProgressPanel(
                    state = huggingFaceImportState,
                    onCancelStep = vm::cancelHuggingFaceStep,
                    onRetryStep = vm::retryHuggingFaceStep,
                    onOpenAppStorageSettings = { vm.openAppStorageSettings() },
                    onCopySmokeDecodeTrace = copySmokeDecodeTrace,
                    diagnostics = diagnostics,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp)
                )
            }

            error?.let { message ->
                val diagnostic = ImportDiagnosticPolicy.errorForMessage(
                    diagnostics,
                    message,
                    operationPrefix = "local chat"
                )
                val exactStackTrace = errorStackTrace?.takeIf(String::isNotBlank)
                CopyableRuntimeError(
                    message = message,
                    technicalDetails = exactStackTrace
                        ?: diagnostic?.technicalDetails.orEmpty(),
                    clipboardText = exactStackTrace?.let {
                        "$message\n\nFull stack trace:\n$it"
                    } ?: ImportDiagnosticPolicy.copyTextForError(
                        message,
                        diagnostics,
                        operationPrefix = "local chat"
                    ),
                    exactStackTrace = exactStackTrace != null,
                    onDismiss = vm::clearError,
                    onCopySmokeDecodeTrace = copySmokeDecodeTrace,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp)
                )
            }

            // Message list.
            if (messages.isEmpty() && streaming == null && !thinking) {
                if (useHarnessRoute) {
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .padding(20.dp),
                        verticalArrangement = Arrangement.Center,
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(
                            text = if (harnessConfig.isPeerRoute && harnessConfig.model.isBlank()) {
                                "Kompile Peer route needs a model"
                            } else {
                                "Connected via ${harnessConfig.provider}${if (harnessConfig.model.isNotBlank()) " · ${harnessConfig.model}" else ""}"
                            },
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = if (harnessConfig.isPeerRoute && harnessConfig.model.isBlank()) {
                                "Pick a model exposed by one of your paired peers (<peer>/<model>) before sending a message."
                            } else {
                                "Persistent memory, paired peers, sources, skills, roles, and local knowledge graph tools are active. Type a message or /skill below."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (harnessConfig.isPeerRoute && harnessConfig.model.isBlank()) {
                            Spacer(Modifier.height(12.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(onClick = onOpenPeers) { Text("Pick Peer Model") }
                                OutlinedButton(onClick = onOpenProviders) { Text("Providers") }
                            }
                        }
                    }
                } else {
                    StartupStatePanel(
                        modelState = modelState,
                        graphState = graphState,
                        importError = importError,
                        importErrorStackTrace = importErrorStackTrace,
                        diagnostics = diagnostics,
                        onImportModel = { modelPicker.launch("*/*") },
                        onImportProject = { projectPicker.launch("*/*") },
                        onPrepareProject = onOpenSettings,
                        onOpenSettings = onOpenSettings,
                        onCopySmokeDecodeTrace = copySmokeDecodeTrace,
                        modifier = Modifier.weight(1f)
                    )
                }
            } else {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                ) {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        items(messages, key = { it.id }) { msg ->
                            val speakingId = harnessVm?.speakingMessageId?.collectAsState()?.value
                            val msgKey = msg.id.toString()
                            val stagingUrl = remember(traceContext) {
                                AppPreferences(traceContext).modelStagingUrl
                            }
                            MessageRow(
                                msg = msg,
                                isSpeaking = speakingId == msgKey,
                                onToggleSpeak = if (harnessVm != null && msg.role != "user" && msg.content.isNotBlank()) {
                                    {
                                        harnessVm.toggleSpeakMessage(
                                            messageId = msgKey,
                                            text = msg.content,
                                            stagingBaseUrl = stagingUrl,
                                        )
                                    }
                                } else null,
                            )
                        }
                        streaming?.let { live ->
                            item(key = "streaming-assistant") {
                                StreamingAssistantRow(live)
                            }
                        } ?: if (thinking) {
                            item(key = "thinking") {
                                ThinkingBubble()
                            }
                        } else {
                            // No live generation row.
                        }
                        item(key = "chat_bottom_anchor") {
                            Spacer(Modifier.height(4.dp))
                        }
                    }

                    if (!pinnedToBottom && !isListAtBottom && (messages.isNotEmpty() || streaming != null)) {
                        SmallFloatingActionButton(
                            onClick = {
                                pinnedToBottom = true
                                scope.launch {
                                    val target = (listState.layoutInfo.totalItemsCount - 1).coerceAtLeast(0)
                                    listState.animateScrollToItem(target)
                                }
                            },
                            containerColor = MaterialTheme.colorScheme.primaryContainer,
                            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier
                                .align(Alignment.BottomEnd)
                                .padding(14.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Default.ArrowDownward,
                                contentDescription = "Jump to latest message",
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                }
            }
        }
    }
    } // ModalNavigationDrawer

    if (showSessionConfigDialog && harnessVm != null) {
        SessionConfigDialog(
            harnessVm = harnessVm,
            onDismiss = { showSessionConfigDialog = false },
        )
    }

    if (showSessionInsightsDialog && harnessVm != null) {
        SessionInsightsDialog(
            harnessVm = harnessVm,
            onDismiss = { showSessionInsightsDialog = false },
        )
    }

    if (showOpenByIdDialog && harnessVm != null) {
        AlertDialog(
            onDismissRequest = { showOpenByIdDialog = false },
            title = { Text("Open chat by ID or link") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "Paste a chat ID, kompile://chat/<id> link, or Web Harness URL.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedTextField(
                        value = openByIdInput,
                        onValueChange = { openByIdInput = it },
                        singleLine = true,
                        placeholder = { Text("kompile://chat/… or chat-id") },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val raw = openByIdInput.trim()
                        if (raw.isNotEmpty()) {
                            val accepted = harnessVm.handleIncomingDeepLink(raw)
                            if (accepted) {
                                openByIdInput = ""
                                showOpenByIdDialog = false
                            } else {
                                harnessVm.openChatById(raw)
                            }
                        }
                    },
                    enabled = openByIdInput.trim().isNotEmpty(),
                ) {
                    Text("Open")
                }
            },
            dismissButton = {
                TextButton(onClick = { showOpenByIdDialog = false }) {
                    Text("Cancel")
                }
            },
        )
    }
}

// ── Sub-composables ───────────────────────────────────────────────────────────

@Composable
internal fun ModelStatusHeader(
    modelState: ModelUiState,
    importOperation: ImportOperationKind,
    loadProgress: ModelLoadProgressUi? = null,
    onStopAndUnload: (() -> Unit)? = null,
    stopAndUnloadEnabled: Boolean = false,
    stopAndUnloadInProgress: Boolean = false,
    stopAndUnloadLabel: String = "Unload model",
    modifier: Modifier = Modifier,
) {
    val status = modelStatusUi(modelState, importOperation, loadProgress)
    val containerColor = when {
        status.error -> MaterialTheme.colorScheme.errorContainer
        status.loading -> MaterialTheme.colorScheme.primaryContainer
        else -> MaterialTheme.colorScheme.surfaceVariant
    }

    Surface(
        color = containerColor,
        shape = RoundedCornerShape(8.dp),
        modifier = modifier
            .fillMaxWidth()
            .testTag("top_model_status"),
    ) {
        Column {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            ) {
                if (status.loading) {
                    CircularProgressIndicator(
                        modifier = Modifier
                            .size(20.dp)
                            .testTag("model_loading_indicator"),
                        strokeWidth = 2.dp,
                    )
                } else {
                    Icon(
                        imageVector = Icons.Default.Memory,
                        contentDescription = null,
                        modifier = Modifier.size(20.dp),
                    )
                }
                Spacer(Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = status.title,
                        style = MaterialTheme.typography.labelLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = status.detail,
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                onStopAndUnload?.let { onClick ->
                    Spacer(Modifier.width(8.dp))
                    Button(
                        onClick = onClick,
                        enabled = stopAndUnloadEnabled,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                        modifier = Modifier.testTag("stop_unload_model_button"),
                    ) {
                        if (stopAndUnloadInProgress) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                            )
                        } else {
                            Text(
                                text = stopAndUnloadLabel,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
            if (status.loading) {
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(3.dp)
                        .testTag("model_compiler_progress"),
                )
            }
        }
    }
}

@Composable
private fun ToolUsageIndicator(
    graphState: GraphUiState,
    streaming: StreamingUiState?,
    modifier: Modifier = Modifier
) {
    val runningTool = streaming?.toolActivities?.lastOrNull { it.status == "running" }
    val label = when {
        runningTool != null -> "Tool running: ${runningTool.tool}"
        streaming?.phase == "planning_tool_use" -> "Tools: planning a graph action"
        streaming?.phase == "protocol_retry" -> "Tools: protocol retry"
        graphState is GraphUiState.Ready -> "Tools: automatic for graph questions"
        else -> "Tools: unavailable until the graph is ready"
    }
    val active = runningTool != null || streaming?.phase == "planning_tool_use"
    Surface(
        color = if (active) {
            MaterialTheme.colorScheme.secondaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f)
        },
        shape = RoundedCornerShape(6.dp),
        modifier = modifier.fillMaxWidth().testTag("tool_usage_indicator")
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
        ) {
            Icon(
                imageVector = Icons.Default.Build,
                contentDescription = "Tool usage",
                tint = if (active) MaterialTheme.colorScheme.secondary
                else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(16.dp)
            )
            Spacer(Modifier.width(6.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = if (active) MaterialTheme.colorScheme.onSecondaryContainer
                else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun RouteBadge(
    route: String,
    targetProfile: String = "",
    remoteRoute: Boolean = false,
) {
    val badge = routeBadgeUi(
        route = route,
        targetProfile = targetProfile,
        remoteRoute = remoteRoute,
    )
    val color = if (badge.active) {
        MaterialTheme.colorScheme.tertiary
    } else {
        MaterialTheme.colorScheme.error
    }
    Surface(
        shape = RoundedCornerShape(4.dp),
        color = color.copy(alpha = 0.15f),
        modifier = Modifier.padding(top = 2.dp)
    ) {
        Text(
            text = badge.label,
            style = MaterialTheme.typography.labelSmall,
            color = color,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp)
        )
    }
}

@Composable
private fun CopyableRuntimeError(
    message: String,
    technicalDetails: String,
    clipboardText: String,
    exactStackTrace: Boolean,
    onDismiss: () -> Unit,
    onCopySmokeDecodeTrace: () -> Unit,
    modifier: Modifier = Modifier
) {
    val clipboard = LocalClipboardManager.current
    var expanded by remember(technicalDetails) { mutableStateOf(false) }
    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.errorContainer
        )
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(
                "Execution error",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onErrorContainer
            )
            Text(
                message,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onErrorContainer
            )
            if (technicalDetails.isNotBlank()) {
                OutlinedButton(
                    onClick = { expanded = !expanded },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(if (expanded) "Hide full stack trace" else "Show full stack trace")
                }
                if (expanded) {
                    SelectionContainer {
                        Text(
                            technicalDetails,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onErrorContainer
                        )
                    }
                }
            }
            OutlinedButton(
                onClick = onCopySmokeDecodeTrace,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Copy smoke-decode trace")
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = { clipboard.setText(AnnotatedString(clipboardText)) },
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Copy full error")
                }
                OutlinedButton(onClick = onDismiss, modifier = Modifier.weight(1f)) {
                    Text("Dismiss")
                }
            }
            Text(
                if (exactStackTrace) {
                    "The complete untruncated stack trace is available above and through Copy full error."
                } else {
                    "Sanitized retained diagnostics are available above and through Copy full error."
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onErrorContainer
            )
        }
    }
}

@Composable
internal fun CopyableStartupError(
    message: String,
    diagnostics: List<ImportDiagnostic>,
    exactStackTrace: String? = null,
    onCopySmokeDecodeTrace: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val clipboard = LocalClipboardManager.current
    val diagnostic = ImportDiagnosticPolicy.errorForMessage(diagnostics, message)
    val technicalDetails = exactStackTrace?.takeIf(String::isNotBlank)
        ?: diagnostic?.technicalDetails?.takeIf(String::isNotBlank)
    var expanded by remember(technicalDetails, exactStackTrace) {
        mutableStateOf(exactStackTrace == null && technicalDetails != null)
    }
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        if (technicalDetails != null) {
            Text(
                "Technical log",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.error
            )
            OutlinedButton(
                onClick = { expanded = !expanded },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(if (expanded) "Hide full stack trace" else "Show full stack trace")
            }
            if (expanded) {
                SelectionContainer {
                    Text(
                        technicalDetails,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        } else {
            Text(
                "No additional stack trace was captured for this error.",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        OutlinedButton(
            onClick = {
                clipboard.setText(
                    AnnotatedString(
                        exactStackTrace?.let {
                            "$message\n\nFull stack trace:\n$it"
                        } ?: ImportDiagnosticPolicy.copyTextForError(message, diagnostics)
                    )
                )
            },
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Copy error details")
        }
        onCopySmokeDecodeTrace?.let { copyTrace ->
            OutlinedButton(
                onClick = copyTrace,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Copy smoke-decode trace")
            }
        }
        Text(
            if (exactStackTrace != null) {
                "The complete untruncated stack trace is available above and through Copy error details."
            } else {
                "Sanitized technical details are retained in Settings → App Diagnostics."
            },
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
internal fun StartupStatePanel(
    modelState: ModelUiState,
    graphState: GraphUiState,
    importError: String?,
    importErrorStackTrace: String?,
    diagnostics: List<ImportDiagnostic>,
    onImportModel: () -> Unit,
    onImportProject: () -> Unit,
    onPrepareProject: () -> Unit,
    onOpenSettings: () -> Unit,
    onCopySmokeDecodeTrace: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    Box(modifier = modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
            modifier = Modifier.padding(horizontal = 24.dp)
        ) {
            // First-run surface leads with the Kompile brand mark; the text below
            // carries the state, so the mark stays decorative.
            Icon(
                painter = painterResource(id = R.drawable.kompile_logo),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier
                    .size(56.dp)
                    .padding(bottom = 12.dp)
            )

            when {
                modelState is ModelUiState.Missing -> {
                    Text("Import a local model", style = MaterialTheme.typography.titleMedium)
                    Text(
                        importError ?: "Choose a target-prepared chat model (.sdz) for chat only, or a "
                            + "full project (.kproject) that also activates the knowledge graph "
                            + "and Markdown sources. Settings keeps raw Hugging Face GGML/GGUF "
                            + "acquisition separate from prepared Kompile artifacts.",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (importError == null) {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        } else {
                            MaterialTheme.colorScheme.error
                        },
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(top = 6.dp)
                    )
                    if (importError != null) {
                        CopyableStartupError(
                            importError,
                            diagnostics,
                            exactStackTrace = importErrorStackTrace,
                            onCopySmokeDecodeTrace = onCopySmokeDecodeTrace
                        )
                    }
                    Spacer(Modifier.height(16.dp))
                    Button(onClick = onImportModel) {
                        Icon(Icons.Default.FolderOpen, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text("Import chat model (.sdz)")
                    }
                    Spacer(Modifier.height(8.dp))
                    OutlinedButton(onClick = onImportProject) {
                        Icon(Icons.Default.FolderOpen, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text("Import full project (.kproject)")
                    }
                    Spacer(Modifier.height(8.dp))
                    OutlinedButton(onClick = onPrepareProject) {
                        Text("Get or prepare a model")
                    }
                    Text(
                        "Hugging Face opens directly for GGML/GGUF. A Kompile server is only an optional source of prepared .sdz/.kproject downloads.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(top = 8.dp)
                    )
                }

                modelState is ModelUiState.Failed -> {
                    Text("Model could not be opened", style = MaterialTheme.typography.titleMedium)
                    Text(
                        modelState.message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(top = 6.dp)
                    )
                    CopyableStartupError(
                        modelState.message,
                        diagnostics,
                        exactStackTrace = modelState.stackTrace,
                        onCopySmokeDecodeTrace = onCopySmokeDecodeTrace
                    )
                    Spacer(Modifier.height(16.dp))
                    Button(onClick = onImportModel) { Text("Choose another model (.sdz)") }
                    Spacer(Modifier.height(8.dp))
                    OutlinedButton(onClick = onImportProject) { Text("Import full project (.kproject)") }
                }

                modelState is ModelUiState.Checking -> {
                    Text("Checking local model…", style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(12.dp))
                    CircularProgressIndicator()
                }

                graphState is GraphUiState.Failed -> {
                    Text("Knowledge graph could not be opened", style = MaterialTheme.typography.titleMedium)
                    Text(
                        graphState.message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(top = 6.dp)
                    )
                    CopyableStartupError(
                        graphState.message,
                        diagnostics,
                        exactStackTrace = graphState.stackTrace,
                        onCopySmokeDecodeTrace = onCopySmokeDecodeTrace
                    )
                    Spacer(Modifier.height(16.dp))
                    Button(onClick = onOpenSettings) { Text("Open settings") }
                }

                graphState is GraphUiState.Checking || graphState is GraphUiState.WaitingForModel -> {
                    Text("Opening offline knowledge graph…", style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(12.dp))
                    CircularProgressIndicator()
                }

                else -> {
                    Text(
                        text = "Start a conversation",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )
                    Text(
                        text = "Ask anything — graph tools activate automatically",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(top = 4.dp)
                    )
                }
            }
        }
    }
}

/**
 * Compact strip above the input bar naming why sending is unavailable. Actionable
 * states (missing/failed model or graph) link to Settings; transient states show
 * progress instead so the user knows the app is working, not wedged.
 */
@Composable
private fun EngineStatusBanner(
    notice: EngineNotice,
    onOpenSettings: () -> Unit
) {
    val clipboard = LocalClipboardManager.current
    Surface(
        color = if (notice.actionable)
            MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.6f)
        else
            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
        ) {
            if (!notice.actionable) {
                CircularProgressIndicator(
                    modifier = Modifier.size(14.dp),
                    strokeWidth = 2.dp,
                    color = MaterialTheme.colorScheme.primary
                )
                Spacer(Modifier.width(8.dp))
            }
            Text(
                text = notice.message,
                style = MaterialTheme.typography.bodySmall,
                color = if (notice.actionable)
                    MaterialTheme.colorScheme.onErrorContainer
                else
                    MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f)
            )
            if (notice.actionable) {
                Spacer(Modifier.width(8.dp))
                OutlinedButton(
                    onClick = { clipboard.setText(AnnotatedString(notice.message)) }
                ) {
                    Text("Copy")
                }
                Spacer(Modifier.width(8.dp))
                OutlinedButton(onClick = onOpenSettings) {
                    Text("Settings")
                }
            }
        }
    }
}

@Composable
private fun StreamingAssistantRow(live: StreamingUiState) {
    var nowMs by remember(live.startedAtMs) { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(live.startedAtMs, live.phase) {
        if (live.phase == "complete" || live.phase == "failed") return@LaunchedEffect
        while (true) {
            nowMs = System.currentTimeMillis()
            delay(1_000L)
        }
    }
    val elapsedSec = ((nowMs - live.startedAtMs).coerceAtLeast(0L) / 1_000L).toInt()
    val elapsedText = formatElapsedDuration(elapsedSec)
    val runningTool = live.toolActivities.lastOrNull { it.status == "running" }
    val activeStage = resolveVisibleStage(live, runningTool)
    val statusTitle = liveStreamTitle(live, runningTool, activeStage, nowMs, elapsedSec, elapsedText)
    val statusDetail = liveStreamDetail(live, runningTool, activeStage, elapsedSec)
    val metricsLine = liveStreamMetricsLine(live)
    val isActive = live.phase != "complete" && live.phase != "failed"

    Column(modifier = Modifier.fillMaxWidth()) {
        if (live.reasoning.isNotBlank()) {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(end = 48.dp),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.6f)
                )
            ) {
                Column(modifier = Modifier.padding(10.dp)) {
                    Text(
                        text = "Thinking",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onTertiaryContainer
                    )
                    Spacer(Modifier.height(4.dp))
                    SelectionContainer {
                        Text(
                            text = live.reasoning,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onTertiaryContainer
                        )
                    }
                }
            }
            Spacer(Modifier.height(6.dp))
        }

        if (live.content.isNotBlank()) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surfaceVariant,
                modifier = Modifier
                    .align(Alignment.Start)
                    .widthIn(max = 320.dp)
                    .padding(end = 48.dp)
            ) {
                Text(
                    text = live.content,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)
                )
            }
            if (isActive) {
                Spacer(Modifier.height(4.dp))
                Column(modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(12.dp),
                            strokeWidth = 1.75.dp,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Spacer(Modifier.width(6.dp))
                        StageBadgeChip(activeStage)
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = statusTitle,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (!metricsLine.isNullOrBlank()) {
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = metricsLine,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
                            modifier = Modifier.padding(start = 18.dp)
                        )
                    }
                }
            }
        } else {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f),
                modifier = Modifier
                    .align(Alignment.Start)
                    .padding(end = 32.dp, top = 2.dp, bottom = 2.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp)
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Spacer(Modifier.width(10.dp))
                    Column {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            StageBadgeChip(activeStage)
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = statusTitle,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                        if (!statusDetail.isNullOrBlank()) {
                            Spacer(Modifier.height(2.dp))
                            Text(
                                text = statusDetail,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        if (!metricsLine.isNullOrBlank()) {
                            Spacer(Modifier.height(2.dp))
                            Text(
                                text = metricsLine,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary.copy(alpha = 0.9f)
                            )
                        }
                    }
                }
            }
        }

        live.toolActivities.forEach { activity ->
            LiveToolActivityCard(activity)
            Spacer(Modifier.height(4.dp))
        }
    }
}

@Composable
private fun StageBadgeChip(stage: InferenceStageKind) {
    val containerColor = when (stage) {
        InferenceStageKind.DSP_COMPILE, InferenceStageKind.PLAN_WARMUP ->
            MaterialTheme.colorScheme.tertiaryContainer
        InferenceStageKind.PREFILL ->
            MaterialTheme.colorScheme.secondaryContainer
        InferenceStageKind.DECODE ->
            MaterialTheme.colorScheme.primaryContainer
        else -> MaterialTheme.colorScheme.surfaceVariant
    }
    val contentColor = when (stage) {
        InferenceStageKind.DSP_COMPILE, InferenceStageKind.PLAN_WARMUP ->
            MaterialTheme.colorScheme.onTertiaryContainer
        InferenceStageKind.PREFILL ->
            MaterialTheme.colorScheme.onSecondaryContainer
        InferenceStageKind.DECODE ->
            MaterialTheme.colorScheme.onPrimaryContainer
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = containerColor,
    ) {
        Text(
            text = stage.badge,
            style = MaterialTheme.typography.labelSmall,
            color = contentColor,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
        )
    }
}

private fun resolveVisibleStage(
    live: StreamingUiState,
    runningTool: ToolActivityUi?,
): InferenceStageKind = when {
    runningTool != null -> InferenceStageKind.TOOL
    live.content.isNotBlank() || live.reasoning.isNotBlank() -> InferenceStageKind.DECODE
    live.stageKind != InferenceStageKind.STARTING -> live.stageKind
    live.phase == "loading_model" -> InferenceStageKind.MODEL_LOAD
    live.phase == "running_tool" -> InferenceStageKind.TOOL
    live.phase == "synthesizing" -> InferenceStageKind.FINALIZING
    else -> InferenceStageKind.PREFILL
}

private fun liveStreamTitle(
    live: StreamingUiState,
    runningTool: ToolActivityUi?,
    activeStage: InferenceStageKind,
    nowMs: Long,
    elapsedSec: Int,
    elapsedText: String,
): String {
    if (runningTool != null) {
        return "${runningTool.tool} · $elapsedText"
    }
    if (live.content.isNotBlank()) {
        val chars = live.content.length
        val firstTok = live.firstTokenAtMs
        val ratePart = if (firstTok != null && live.generatedChunks > 1) {
            val decodeSec = ((nowMs - firstTok).coerceAtLeast(100L)) / 1000.0
            val rate = live.generatedChunks / decodeSec
            String.format(java.util.Locale.US, " · %.1f tok/s", rate)
        } else {
            ""
        }
        return "${live.generatedChunks} tok ($chars chars)$ratePart · $elapsedText"
    }
    if (!live.nativeActivity.isNullOrBlank()) {
        return "${live.nativeActivity} · $elapsedText"
    }
    if (live.reasoning.isNotBlank()) {
        return "Thinking… · ${live.reasoning.length} chars · $elapsedText"
    }
    val base = when {
        activeStage == InferenceStageKind.MODEL_LOAD || live.phase == "loading_model" ->
            "Loading model & runtime…"
        activeStage == InferenceStageKind.DSP_COMPILE ->
            "Compiling DSP / shaders…"
        activeStage == InferenceStageKind.PLAN_WARMUP ->
            "Warming up decode plan…"
        live.phase == "starting" || live.phase == "tools_disabled" ->
            if (live.promptTokens != null) "Prefill (${live.promptTokens} tokens)…"
            else if (elapsedSec < 3) "Preparing prompt…"
            else "Running prompt prefill…"
        else -> streamPhaseLabel(live.phase)
    }
    return "$base · $elapsedText"
}

private fun liveStreamDetail(
    live: StreamingUiState,
    runningTool: ToolActivityUi?,
    activeStage: InferenceStageKind,
    elapsedSec: Int,
): String? {
    if (runningTool != null || live.content.isNotBlank()) return null
    if (!live.nativeActivityDetail.isNullOrBlank()) return live.nativeActivityDetail
    if (live.reasoning.isNotBlank()) return "Model is reasoning before writing the final answer"
    return when (activeStage) {
        InferenceStageKind.MODEL_LOAD -> "Loading model weights and initializing device buffers"
        InferenceStageKind.DSP_COMPILE -> "Compiling DSP shaders and device pipelines (cached for later turns)"
        InferenceStageKind.PLAN_WARMUP -> "Freezing tensor shapes and capturing accelerator replay plan"
        InferenceStageKind.PREFILL -> "Evaluating prompt tokens into KV cache before first output token"
        else -> if (live.phase == "loading_model") {
            "Loading model weights and initializing device buffers"
        } else if (elapsedSec >= 3 && (live.phase == "starting" || live.phase == "tools_disabled")) {
            "Evaluating prompt tokens into KV cache before first output token"
        } else {
            null
        }
    }
}

private fun liveStreamMetricsLine(live: StreamingUiState): String? {
    val parts = ArrayList<String>(4)
    if (live.dspCompileElapsedMs >= 1_000L) {
        val shaderInfo = if (live.compiledShaders > 0) " (${live.compiledShaders})" else ""
        parts.add("DSP ${formatElapsedDuration((live.dspCompileElapsedMs / 1_000L).toInt())}$shaderInfo")
    } else if (live.compiledShaders > 0 || live.cachedShaders > 0) {
        parts.add("Shaders ${live.compiledShaders} new/${live.cachedShaders} cached")
    }
    if (live.prefillElapsedMs >= 1_000L) {
        val tokInfo = live.promptTokens?.let { " ${it}t" } ?: ""
        parts.add("Prefill ${formatElapsedDuration((live.prefillElapsedMs / 1_000L).toInt())}$tokInfo")
    } else if (live.promptTokens != null && live.content.isNotBlank()) {
        val firstTok = live.firstTokenAtMs
        if (firstTok != null) {
            val ttftSec = ((firstTok - live.startedAtMs).coerceAtLeast(0L) / 1_000L).toInt()
            parts.add("TTFT ${formatElapsedDuration(ttftSec)} (${live.promptTokens}t)")
        }
    }
    if (!live.runtimeMemorySummary.isNullOrBlank()) {
        parts.add(live.runtimeMemorySummary)
    }
    return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
}

private fun formatElapsedDuration(totalSeconds: Int): String {
    val safe = totalSeconds.coerceAtLeast(0)
    return if (safe < 60) "${safe}s" else "${safe / 60}:${(safe % 60).toString().padStart(2, '0')}"
}

private fun streamPhaseLabel(phase: String): String = when (phase) {
    "loading_model" -> "Loading model…"
    "starting" -> "Preparing prompt…"
    "tools_disabled" -> "Running prompt prefill…"
    "tools_available" -> "Preparing graph tools…"
    "planning_tool_use" -> "Planning tool use…"
    "running_tool" -> "Running graph tool…"
    "synthesizing" -> "Writing the final response…"
    "protocol_retry" -> "Retrying the response protocol…"
    "complete" -> "Complete"
    "failed" -> "Generation stopped"
    else -> "Generating…"
}

@Composable
private fun LiveToolActivityCard(activity: ToolActivityUi) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 4.dp, end = 48.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.45f)
        ),
        shape = RoundedCornerShape(8.dp)
    ) {
        Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (activity.status == "running") {
                    CircularProgressIndicator(
                        modifier = Modifier.size(14.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.secondary
                    )
                } else {
                    Icon(
                        imageVector = Icons.Default.Build,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.secondary,
                        modifier = Modifier.size(14.dp)
                    )
                }
                Spacer(Modifier.width(6.dp))
                Text(
                    text = if (activity.status == "running") {
                        "Using ${activity.tool}"
                    } else {
                        "Used ${activity.tool}"
                    },
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSecondaryContainer
                )
            }
            if (activity.status == "complete" && activity.resultJson.isNotBlank()) {
                Spacer(Modifier.height(4.dp))
                MonoLabel("Result")
                MonoBlock(activity.resultJson)
            }
        }
    }
}

@Composable
private fun ThinkingBubble() {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.Start
    ) {
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.surfaceVariant,
            modifier = Modifier.padding(end = 48.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    strokeWidth = 2.dp,
                    color = MaterialTheme.colorScheme.primary
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "Thinking...",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun MessageRow(
    msg: UiMessage,
    isSpeaking: Boolean = false,
    onToggleSpeak: (() -> Unit)? = null,
) {
    if (msg.role == "compaction") {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(1.dp)
                    .background(MaterialTheme.colorScheme.outlineVariant)
            )
            Text(
                text = msg.content.ifBlank { "Context compacted" },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(1.dp)
                    .background(MaterialTheme.colorScheme.outlineVariant)
            )
        }
        return
    }
    val isUser = msg.role == "user"

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = if (isUser) Arrangement.End else Arrangement.Start,
            verticalAlignment = Alignment.Bottom,
        ) {
            Surface(
                shape = RoundedCornerShape(
                    topStart = 12.dp,
                    topEnd = 12.dp,
                    bottomStart = if (isUser) 12.dp else 2.dp,
                    bottomEnd = if (isUser) 2.dp else 12.dp
                ),
                color = if (isUser)
                    MaterialTheme.colorScheme.primaryContainer
                else
                    MaterialTheme.colorScheme.surfaceVariant,
                modifier = Modifier
                    .widthIn(max = 320.dp)
                    .then(if (isUser) Modifier.padding(start = 48.dp) else Modifier.padding(end = 4.dp))
            ) {
                FormattedChatMarkdown(
                    text = msg.content,
                    textColor = if (isUser)
                        MaterialTheme.colorScheme.onPrimaryContainer
                    else
                        MaterialTheme.colorScheme.onSurfaceVariant,
                    isUserBubble = isUser,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                )
            }
            if (!isUser && onToggleSpeak != null) {
                IconButton(
                    onClick = onToggleSpeak,
                    modifier = Modifier.size(32.dp)
                ) {
                    Icon(
                        imageVector = if (isSpeaking) Icons.Default.Stop else Icons.Default.VolumeUp,
                        contentDescription = if (isSpeaking) "Stop speaking" else "Speak message",
                        tint = if (isSpeaking) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
        }

        // Tool-round cards for assistant messages.
        if (msg.toolRounds.isNotEmpty()) {
            Spacer(Modifier.height(4.dp))
            msg.toolRounds.forEach { round ->
                ToolRoundCard(round = round)
                Spacer(Modifier.height(4.dp))
            }
        }
    }
}

@Composable
private fun ToolRoundCard(round: ToolRoundUi) {
    var expanded by remember { mutableStateOf(false) }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 4.dp, end = 48.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.4f)
        ),
        shape = RoundedCornerShape(8.dp)
    ) {
        // Header row — always visible.
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { expanded = !expanded }
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = Icons.Default.Build,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.secondary,
                modifier = Modifier.size(14.dp)
            )
            Spacer(Modifier.width(6.dp))
            Text(
                text = "Tool: ${round.tool}",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.secondary,
                modifier = Modifier.weight(1f)
            )
            Icon(
                imageVector = if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                contentDescription = if (expanded) "Collapse" else "Expand",
                tint = MaterialTheme.colorScheme.secondary,
                modifier = Modifier.size(16.dp)
            )
        }

        // Expanded detail — args + result.
        AnimatedVisibility(
            visible = expanded,
            enter = expandVertically(),
            exit = shrinkVertically()
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp)
                    .padding(bottom = 10.dp)
            ) {
                MonoLabel("Args:")
                MonoBlock(round.argsJson)
                Spacer(Modifier.height(6.dp))
                MonoLabel("Result:")
                MonoBlock(round.resultJson)
            }
        }
    }
}

@Composable
private fun MonoLabel(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
    )
}

@Composable
private fun MonoBlock(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall.copy(
            fontFamily = FontFamily.Monospace
        ),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier
            .fillMaxWidth()
            .background(
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                shape = RoundedCornerShape(4.dp)
            )
            .padding(8.dp)
    )
}

@Composable
private fun ChatInputBar(
    enabled: Boolean,
    generating: Boolean,
    canCancelGeneration: Boolean,
    slashCommands: List<ai.kompile.chat.local.android.harness.HarnessSlashCommandUi> = emptyList(),
    onSend: (String) -> Unit,
    onCancel: () -> Unit
) {
    var text by remember { mutableStateOf("") }

    fun doSend() {
        val trimmed = text.trim()
        if (trimmed.isNotEmpty() && enabled) {
            onSend(trimmed)
            text = ""
        }
    }

    val matchingCommands = remember(text, slashCommands) {
        if (text.startsWith("/") && !text.contains(' ') && slashCommands.isNotEmpty()) {
            val prefix = text.substring(1).lowercase()
            slashCommands.filter { it.name.lowercase().startsWith(prefix) }.take(8)
        } else {
            emptyList()
        }
    }

    Surface(
        tonalElevation = 3.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            if (matchingCommands.isNotEmpty()) {
                androidx.compose.foundation.lazy.LazyRow(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    items(matchingCommands.size) { idx ->
                        val cmd = matchingCommands[idx]
                        OutlinedButton(
                            onClick = { text = "${cmd.command} " },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                        ) {
                            Text(cmd.command, style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.Bottom
            ) {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 52.dp),
                placeholder = { Text("Message") },
                minLines = 1,
                maxLines = 4,
                shape = RoundedCornerShape(24.dp),
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.Sentences,
                    imeAction = ImeAction.Send
                ),
                keyboardActions = KeyboardActions(onSend = { doSend() }),
                enabled = enabled,
                trailingIcon = if (text.isNotBlank()) {
                    {
                        IconButton(onClick = { text = "" }) {
                            Icon(Icons.Default.Close, contentDescription = "Clear input")
                        }
                    }
                } else null
            )
            Spacer(Modifier.width(8.dp))
            if (generating) {
                if (canCancelGeneration) {
                    IconButton(onClick = onCancel) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = "Cancel generation",
                            tint = MaterialTheme.colorScheme.error
                        )
                    }
                } else {
                    Box(
                        modifier = Modifier.size(48.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(24.dp),
                            strokeWidth = 2.dp
                        )
                    }
                }
            } else {
                IconButton(
                    onClick = { doSend() },
                    enabled = enabled && text.isNotBlank()
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.Send,
                        contentDescription = "Send",
                        tint = if (enabled && text.isNotBlank())
                            MaterialTheme.colorScheme.primary
                        else
                            MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
                    )
                }
            }
        }
        }
    }
}
