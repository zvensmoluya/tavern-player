package io.github.zvensmoluya.tavernplayer.conversation

import androidx.activity.compose.BackHandler

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Surface
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import io.github.zvensmoluya.tavernplayer.ui.ScrollableBottomSheet
import io.github.zvensmoluya.tavernplayer.ui.PlayerIcon
import io.github.zvensmoluya.tavernplayer.ui.PlayerSymbol
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.layout.layout
import io.github.zvensmoluya.tavernplayer.conversation.storage.ConversationSummary
import io.github.zvensmoluya.tavernplayer.conversation.web.rememberCharacterCoverPath
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.github.zvensmoluya.tavernplayer.characters.WorldBookReaderScreen
import io.github.zvensmoluya.tavernplayer.characters.readerSettings
import io.github.zvensmoluya.tavernplayer.worldbooks.WorldBookRepository
import io.github.zvensmoluya.tavernplayer.worldbooks.GlobalWorldBook
import io.github.zvensmoluya.tavernplayer.connections.StoredConnection
import io.github.zvensmoluya.tavernplayer.connections.modelDisplayName
import io.github.zvensmoluya.tavernplayer.content.PresetAsset
import io.github.zvensmoluya.tavernplayer.content.PresetGenerationParameter
import io.github.zvensmoluya.tavernplayer.presets.PresetViewModel
import io.github.zvensmoluya.tavernplayer.presets.PresetUiState

data class BranchLinks(
    val current: ConversationSummary? = null,
    val parentTitle: String? = null,
    val children: List<ConversationSummary> = emptyList(),
    val anchor: String? = null,
    val replyEntry: Int? = null,
)

@Composable
fun ChatRoute(
    viewModel: ChatViewModel,
    presetViewModel: PresetViewModel,
    onBack: () -> Unit,
    onOpenModels: () -> Unit,
    onOpenPresets: () -> Unit,
    worldBookLibrary: WorldBookRepository? = null,
    showChatAvatars: Boolean = false,
    onRename: () -> Unit = {},
    conversationTitle: String? = null,
    links: BranchLinks = BranchLinks(),
    onVisit: (String, String, String) -> Unit = { _, _, _ -> },
    startAtOpening: Boolean = false,
    focusInput: Boolean = false,
    onFocused: () -> Unit = {},
    readRewritePrompt: suspend () -> String = { DEFAULT_REWRITE_PROMPT },
    playmate: (@Composable () -> Unit)? = null,
) {
    val state by viewModel.uiState.collectAsState()
    val presetState by presetViewModel.uiState.collectAsState()
    ChatScreen(
        state = state,
        conversationTitle = conversationTitle ?: state.character.name,
        links = links, focusInput = focusInput, onFocused = onFocused, startAtOpening = startAtOpening,
        presetState = presetState,
        playmate = playmate,
        showChatAvatars = showChatAvatars,
        browserEnvironment = viewModel.browserEnvironment,
        worldBookLibrary = worldBookLibrary,
        browserInvoke = viewModel::invokeBrowser,
        actions = ChatScreenActions(
            updateInput = viewModel::updateInput,
            updateTurnGuidance = viewModel::updateTurnGuidance,
            setDiceToolEnabled = viewModel::setDiceToolEnabled,
            setPresetToolsEnabled = viewModel::setPresetToolsEnabled,
            send = { if (state.selectedConnection == null) onOpenModels() else viewModel.send() },
            cancel = viewModel::cancel,
            retry = viewModel::retry,
            retrySave = viewModel::retrySave,
            regenerate = viewModel::regenerate,
            readRewritePrompt = readRewritePrompt,
            rewrite = { id, prompt, instructions ->
                if (state.selectedConnection == null) onOpenModels() else viewModel.rewrite(id, prompt, instructions)
            },
            editMessage = viewModel::editMessage,
            branch = viewModel::branchFromMessage,
            visit = onVisit,
            previousVariant = viewModel::previousVariant,
            nextVariant = viewModel::nextVariant,
            selectModel = viewModel::selectModel,
            reset = viewModel::resetConversation,
            back = onBack,
            rename = onRename,
            openModels = onOpenModels,
            selectPreset = presetViewModel::activate,
            clearPresetError = presetViewModel::clearActivationError,
            openPresets = onOpenPresets,
            onWorldBookEntryMode = viewModel::setWorldBookEntryMode,
            onWorldBookEntryContent = viewModel::setWorldBookEntryContent,
            onCharacterSetting = viewModel::setCharacterSetting,
            borrowBook = viewModel::borrowWorldBook,
            removeBorrowedBook = viewModel::removeBorrowedBook,
            readSavedPlan = viewModel::readSavedPlan,
        ),
    )
}

data class ChatScreenActions(
    val updateInput: (String) -> Unit,
    val send: () -> Unit,
    val cancel: () -> Unit,
    val retry: () -> Unit,
    val selectModel: (String, String) -> Unit,
    val reset: () -> Unit,
    val openModels: () -> Unit,
    val retrySave: () -> Unit = {},
    val regenerate: () -> Unit = {},
    val previousVariant: () -> Unit = {},
    val nextVariant: () -> Unit = {},
    val back: () -> Unit = {},
    val rename: () -> Unit = {},
    val selectPreset: (String) -> Unit = {},
    val clearPresetError: () -> Unit = {},
    val openPresets: () -> Unit = {},
    val editMessage: (messageId: String, sourceText: String, mode: MessageEditMode) -> Unit = { _, _, _ -> },
    val onWorldBookEntryMode: (String, String, WorldBookEntryMode?) -> Unit = { _, _, _ -> },
    val onWorldBookEntryContent: (String, String, String, () -> Unit) -> Unit = { _, _, _, _ -> },
    val onCharacterSetting: (CharacterSetting, String, () -> Unit) -> Unit = { _, _, _ -> },
    val branch: (String) -> Unit = {},
    val visit: (String, String, String) -> Unit = { _, _, _ -> },
    val readSavedPlan: suspend (String) -> GenerationPlan? = { null },
    val borrowBook: (GlobalWorldBook, () -> Unit) -> Unit = { _, _ -> },
    val removeBorrowedBook: (String) -> Unit = {},
    val updateTurnGuidance: (String) -> Unit = {},
    val setDiceToolEnabled: (Boolean) -> Unit = {},
    val setPresetToolsEnabled: (String, Boolean) -> Unit = { _, _ -> },
    val readRewritePrompt: suspend () -> String = { DEFAULT_REWRITE_PROMPT },
    val rewrite: (messageId: String, prompt: String, instructions: String) -> Unit = { _, _, _ -> },
)

@Composable
private fun RewriteDialog(
    enabled: Boolean,
    readPrompt: suspend () -> String,
    onDismiss: () -> Unit,
    onConfirm: (String, String) -> Unit,
) {
    var instructions by rememberSaveable { mutableStateOf("") }
    var prompt by remember { mutableStateOf<String?>(null) }
    var failed by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        try {
            prompt = readPrompt()
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failed = true
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("改写回复") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("以当前回复为原稿，按现在的设定改写。原稿会保留，可切换对比。")
                OutlinedTextField(
                    value = instructions,
                    onValueChange = { instructions = it },
                    modifier = Modifier.fillMaxWidth().testTag("rewriteInstructions"),
                    label = { Text("本次修改要求（可选）") },
                    placeholder = { Text("例如，保留对白，精简环境描写") },
                    minLines = 3,
                    maxLines = 6,
                )
                if (failed) Text("无法读取改写提示词，请关闭后重试。", color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
        confirmButton = {
            TextButton(
                modifier = Modifier.testTag("confirmRewrite"),
                enabled = enabled && prompt != null,
                onClick = { prompt?.let { onConfirm(it, instructions) } },
            ) { Text("改写") }
        },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatScreen(
    state: ChatUiState,
    actions: ChatScreenActions,
    presetState: PresetUiState = PresetUiState(),
    worldBookLibrary: WorldBookRepository? = null,
    browserEnvironment: io.github.zvensmoluya.tavernplayer.conversation.web.BrowserEnvironment? = null,
    browserInvoke: suspend (BrowserActor, String, String, kotlinx.serialization.json.JsonObject) -> kotlinx.serialization.json.JsonObject = { _, _, _, _ -> error("网页宿主未连接") },
    // 底部条自己让开系统栏与键盘，Scaffold 便以它的高度把消息区压到键盘之上；测试可注入固定值断言这一点。
    bottomBarInsets: WindowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal),
    showChatAvatars: Boolean = false,
    conversationTitle: String = state.character.name,
    playmate: (@Composable () -> Unit)? = null,
    links: BranchLinks = BranchLinks(),
    startAtOpening: Boolean = false,
    focusInput: Boolean = false,
    onFocused: () -> Unit = {},
) {
    var modelPickerVisible by remember { mutableStateOf(false) }
    var writing by rememberSaveable(state.conversationId, state.readOnlyReason) { mutableStateOf(false) }
    BackHandler {
        if (writing) writing = false
        else if (state.canLeave) actions.back()
    }
    var presetPickerVisible by remember { mutableStateOf(false) }
    var traceVisible by remember(state.conversationId) { mutableStateOf(false) }
    var moreMenu by remember(state.conversationId) { mutableStateOf(false) }
    var diceDialog by rememberSaveable(state.conversationId) { mutableStateOf(false) }
    // Never carry an open authorization dialog over to another preset, code revision or conversation.
    var presetToolsDialog by remember(state.conversationId, state.activePresetId, state.presetToolKey, state.presetToolsEnabled) {
        mutableStateOf(false)
    }
    var readingPreview by rememberSaveable(state.conversationId) { mutableStateOf(false) }
    var preparingResources by remember(state.conversationId, browserEnvironment, state.readOnlyReason) { mutableStateOf(false) }
    var worldBookVisible by rememberSaveable(state.conversationId) { mutableStateOf(false) }
    var editingMessageId by remember(state.conversationId) { mutableStateOf<String?>(null) }
    var rewriteMessageId by rememberSaveable(state.conversationId, state.messages.lastOrNull()?.message?.id) {
        mutableStateOf<String?>(null)
    }
    var pathsTurn by remember(state.conversationId) { mutableStateOf<String?>(null) }
    val modelFeedback = remember { SnackbarHostState() }
    var requestedPreset by remember(state.conversationId) { mutableStateOf<String?>(null) }
    val pending = presetState.pendingActivationId
    val turnState = if (pending != null && !state.presetSaving) state.copy(presetSaving = true) else state
    val switchingTo = presetState.presets.firstOrNull { it.id == pending }
    val canChoosePreset = !state.busy && (!presetState.busy || pending != null)
    val showTools = state.conversationId != null && state.readOnlyReason == null
    val showPresetTools = showTools && state.presetToolCount > 0
    val canChangeTools = !state.busy && !turnState.presetSaving
    val canChangePresetTools = canChangeTools && state.presetToolKey.isNotBlank()
    LaunchedEffect(pending, requestedPreset, state.activePresetId, presetState.activationError) {
        val error = presetState.activationError
        if (error != null) {
            modelFeedback.showSnackbar(error)
            actions.clearPresetError()
            requestedPreset = null
        } else if (requestedPreset != null && pending == null && requestedPreset == state.activePresetId) {
            modelFeedback.showSnackbar("已切换到 ${state.activePresetName}")
            requestedPreset = null
        }
    }
    var requestedModel by remember(state.conversationId) { mutableStateOf<Pair<String, String>?>(null) }
    val active = state.selectedConnection
    LaunchedEffect(requestedModel, active?.id, active?.selectedModel, state.switchingModel) {
        val (connectionId, modelId) = requestedModel ?: return@LaunchedEffect
        if (active?.id == connectionId && active.selectedModel == modelId) {
            modelFeedback.showSnackbar("已选用 ${active.modelDisplayName()} · ${active.name}")
            requestedModel = null
        } else if (!state.switchingModel && state.message != null) {
            requestedModel = null
        }
    }
    val colors = MaterialTheme.colorScheme
    Scaffold(
        snackbarHost = { SnackbarHost(modelFeedback) },
        topBar = {
            if (!writing) TopAppBar(
                expandedHeight = 52.dp,
                colors = TopAppBarDefaults.topAppBarColors(containerColor = colors.surface,
                    actionIconContentColor = colors.onSurfaceVariant),
                modifier = Modifier.drawWithContent {
                    drawContent()
                    val y = size.height - 0.5f
                    drawLine(colors.outlineVariant, Offset(0f, y), Offset(size.width, y))
                },
                title = {
                    Text(state.character.name, style = MaterialTheme.typography.titleLarge, fontFamily = FontFamily.Serif,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                },
                navigationIcon = {
                    IconButton(
                        modifier = Modifier.testTag("backToCharacter"),
                        enabled = state.canLeave,
                        onClick = actions.back,
                    ) { PlayerIcon(PlayerSymbol.BACK, "返回") }
                },
                actions = {
                    TextButton(modifier = Modifier.testTag("openWorldBook"), onClick = { worldBookVisible = true },
                        contentPadding = PaddingValues(horizontal = 8.dp)) {
                        PlayerIcon(PlayerSymbol.BOOK, modifier = Modifier.size(17.dp))
                        Text("世界书", modifier = Modifier.padding(start = 5.dp), maxLines = 1)
                    }
                    Box {
                        IconButton(onClick = { moreMenu = true }, modifier = Modifier.testTag("chatMore")) {
                            PlayerIcon(PlayerSymbol.MORE, description = "更多")
                        }
                        DropdownMenu(
                            expanded = moreMenu,
                            onDismissRequest = { moreMenu = false },
                            modifier = Modifier.width(176.dp),
                        ) {
                            DropdownMenuItem(
                                text = { ChatMenuLabel("模型", active?.let { "${it.modelDisplayName()} · ${it.name}" } ?: "未选择") },
                                modifier = Modifier.testTag("chooseModel"), enabled = !state.busy,
                                onClick = { moreMenu = false; modelPickerVisible = true },
                            )
                            DropdownMenuItem(
                                text = { ChatMenuLabel("预设", switchingTo?.let { "正在切换到 ${it.name}" } ?: state.activePresetName) },
                                modifier = Modifier.testTag("choosePreset"), enabled = canChoosePreset,
                                onClick = { moreMenu = false; presetPickerVisible = true },
                            )
                            if (showPresetTools) {
                                val status = when {
                                    state.presetToolsPaused -> "已暂停 · 转正文优先"
                                    state.presetToolsEnabled -> "已开启"
                                    else -> "已关闭"
                                }
                                DropdownMenuItem(
                                    text = { ChatMenuLabel("预设工具", "${state.presetToolCount} 项绑定 · $status") },
                                    modifier = Modifier.testTag("presetTools"),
                                    enabled = canChangePresetTools,
                                    onClick = { moreMenu = false; presetToolsDialog = true },
                                )
                            }
                            if (showTools) {
                                val status = when {
                                    state.diceToolPaused -> "已暂停 · 预设优先"
                                    state.diceToolEnabled -> "已开启"
                                    else -> "已关闭"
                                }
                                DropdownMenuItem(
                                    text = { ChatMenuLabel("掷骰工具", status) },
                                    modifier = Modifier.testTag("diceTool"),
                                    enabled = canChangeTools,
                                    onClick = { moreMenu = false; diceDialog = true },
                                )
                            }
                            if (state.conversationId != null) {
                                DropdownMenuItem(text = { Text("更换对话名") },
                                    onClick = { moreMenu = false; actions.rename() })
                                DropdownMenuItem(text = { Text("导出对话") }, enabled = !state.loadingConversation && state.messages.isNotEmpty(),
                                    onClick = { moreMenu = false; readingPreview = true })
                            }
                            val origin = links.current?.branch
                            if (origin != null && state.messages.none { it.turnId == origin.localTurnId }) {
                                DropdownMenuItem(text = { Text("查看分支来源") }, enabled = !state.busy, onClick = {
                                    moreMenu = false
                                    actions.visit(origin.parentId, origin.parentTurnId, state.messages.lastOrNull()?.turnId.orEmpty())
                                })
                            }
                            if (state.lastTrace != null) {
                                DropdownMenuItem(text = { Text("上下文") }, modifier = Modifier.testTag("openTrace"),
                                    enabled = !state.busy, onClick = { moreMenu = false; traceVisible = true })
                            }
                            if (browserEnvironment != null && state.readOnlyReason == null) {
                                HorizontalDivider()
                                DropdownMenuItem(text = { Text("重新准备网页资源") }, enabled = !state.busy && !preparingResources,
                                    onClick = { moreMenu = false; preparingResources = true })
                            }
                        }
                    }
                },
            )
        },
        bottomBar = {
            Surface(color = if (writing) colors.background else colors.surface) {
                val insets = if (writing) bottomBarInsets.union(WindowInsets.safeDrawing.only(WindowInsetsSides.Top))
                    else bottomBarInsets
                Column(Modifier.windowInsetsPadding(insets)) {
                    if (!writing) HorizontalDivider(color = colors.outlineVariant)
                    if (state.storageFailed) {
                        Row(modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text("对话尚未保存", modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error)
                            OutlinedButton(onClick = actions.retrySave, modifier = Modifier.testTag("retrySave")) { Text("重试保存") }
                        }
                    }
                    if (state.readOnlyReason == null) ChatComposer(turnState, actions, focusInput, onFocused,
                        expanded = writing, onExpandedChange = { writing = it }, playmate = playmate)
                    else Text("仅可阅读历史 · ${state.readOnlyReason}", modifier = Modifier.padding(12.dp))
                }
            }
        },
    ) { padding ->
        // 全屏书写时保留网页实例和上次的视口，不将整页高的输入栏折算成零高度的网页。
        val messageArea = if (writing) Modifier.layout { _, _ -> layout(0, 0) {} }
            else Modifier.fillMaxSize().padding(padding)
        io.github.zvensmoluya.tavernplayer.conversation.web.WebMessageView(turnState, browserEnvironment, browserInvoke,
            showChatAvatars = showChatAvatars,
            startAtOpening = startAtOpening,
            links = links,
            preparingResources = preparingResources,
            onPreparationFinished = { preparingResources = false },
            onAction = { action, id -> when (action) {
                "edit" -> editingMessageId = id
                "paths" -> pathsTurn = id
                "origin" -> links.current?.branch?.let { actions.visit(it.parentId, it.parentTurnId, it.localTurnId) }
                "retry" -> actions.retry()
                "previous" -> actions.previousVariant()
                "next" -> actions.nextVariant()
                "regenerate" -> actions.regenerate()
                "rewrite" -> rewriteMessageId = id
            } }, modifier = messageArea.testTag("webMessageArea"))
    }
    rewriteMessageId?.takeIf { turnState.rewriteAvailable && it == state.messages.lastOrNull()?.message?.id }?.let { id ->
        RewriteDialog(
            enabled = turnState.canRequestTurn,
            readPrompt = actions.readRewritePrompt,
            onDismiss = { rewriteMessageId = null },
            onConfirm = { prompt, instructions ->
                rewriteMessageId = null
                actions.rewrite(id, prompt, instructions)
            },
        )
    }
    if (presetToolsDialog && showPresetTools) {
        AlertDialog(
            onDismissRequest = { presetToolsDialog = false },
            title = { Text(if (state.presetToolsEnabled) "关闭预设工具？" else "开启预设工具？") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("${state.activePresetName} · ${state.presetToolCount} 项绑定", maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text("仅在信任预设来源时开启。本机会运行作者的脚本，包括定义工具的代码。脚本可读写本对话的变量、消息和世界书。",
                        fontWeight = FontWeight.SemiBold)
                    Text("普通工具会将结果发给模型续写，每轮可能多一次计费请求。静默工具只在本地执行。预设工具和掷骰合计每轮最多调用一次。")
                    Text("授权仅限本对话中当前预设的这组工具代码，新分支会继承。代码变更后需重新开启。")
                    Text("工具随预设条目生效。启用「工具调用转正文」时，预设工具和掷骰都会暂停。")
                }
            },
            confirmButton = {
                TextButton(enabled = canChangePresetTools, onClick = {
                    presetToolsDialog = false
                    actions.setPresetToolsEnabled(state.presetToolKey, !state.presetToolsEnabled)
                }) { Text(if (state.presetToolsEnabled) "关闭预设工具" else "信任并开启") }
            },
            dismissButton = { TextButton(onClick = { presetToolsDialog = false }) { Text("取消") } },
        )
    }
    if (diceDialog && showTools) {
        AlertDialog(
            onDismissRequest = { diceDialog = false },
            title = { Text("掷骰工具") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("掷骰后会把结果发给模型续写，可能多一次计费请求。", fontWeight = FontWeight.SemiBold)
                    Text("模型自行决定是否掷骰。每轮主回复最多在本机掷骰一次，网页辅助生成不使用。")
                    Text("设置只影响这场对话，新分支会继承。预设启用「工具调用转正文」时，掷骰自动暂停。")
                }
            },
            confirmButton = {
                TextButton(enabled = canChangeTools, onClick = {
                    diceDialog = false
                    actions.setDiceToolEnabled(!state.diceToolEnabled)
                }) { Text(if (state.diceToolEnabled) "关闭掷骰" else "开启掷骰") }
            },
            dismissButton = { TextButton(onClick = { diceDialog = false }) { Text("取消") } },
        )
    }
    if (readingPreview) {
        io.github.zvensmoluya.tavernplayer.conversation.reading.ReadingExportDialog(
            conversationTitle, state.character.name, state.persona.name, state.messages,
            coverPath = browserEnvironment.rememberCharacterCoverPath(state.character.assetId),
            onClose = { readingPreview = false })
    }
    pathsTurn?.let { anchor ->
        ScrollableBottomSheet(onDismissRequest = { pathsTurn = null }) {
            Text("从这里分出的对话", style = MaterialTheme.typography.titleMedium)
            links.children.filter { it.branch?.parentTurnId == anchor }.forEach { child ->
                TextButton(enabled = !state.busy, onClick = {
                    pathsTurn = null; actions.visit(child.id, requireNotNull(child.branch).localTurnId, anchor)
                }) { Text(child.displayTitle(state.character.name)) }
            }
        }
    }
    editingMessageId?.let { id ->
        state.messages.firstOrNull { it.message.id == id }?.let { target ->
            MessageEditor(target.message, enabled = !state.busy && turnState.canRequestTurn, onDismiss = { editingMessageId = null },
                laterCount = state.messages.lastIndex - state.messages.indexOf(target),
                otherVariants = target.variantCount - 1,
                onRestart = { text ->
                    actions.editMessage(id, text, MessageEditMode.RESTART)
                    editingMessageId = null
                },
                onSave = { text ->
                    actions.editMessage(id, text, MessageEditMode.TEXT_ONLY)
                    editingMessageId = null
                },
                onBranch = { text ->
                    if (text == target.message.sourceText) actions.branch(id)
                    else actions.editMessage(id, text, MessageEditMode.BRANCH)
                    editingMessageId = null
                })
        }
    }
    if (modelPickerVisible) {
        ModelPicker(
            connections = state.readyConnections,
            selectedId = state.selectedConnectionId,
            onSelect = { connectionId, modelId ->
                if (active?.id != connectionId || active.selectedModel != modelId) {
                    requestedModel = connectionId to modelId
                    actions.selectModel(connectionId, modelId)
                }
                modelPickerVisible = false
            },
            onManage = {
                modelPickerVisible = false
                actions.openModels()
            },
            onDismiss = { modelPickerVisible = false },
        )
    }
    if (presetPickerVisible) {
        PresetPicker(
            presets = presetState.presets,
            selectedId = state.activePresetId,
            pendingId = pending,
            enabled = canChoosePreset,
            onSelect = {
                requestedPreset = it
                actions.selectPreset(it)
                presetPickerVisible = false
            },
            onManage = {
                presetPickerVisible = false
                actions.openPresets()
            },
            onDismiss = { presetPickerVisible = false },
        )
    }
    if (traceVisible) {
        state.lastTrace?.let { trace ->
            GenerationContextScreen(trace, state.messages.lastOrNull { it.message.id == trace.replyMessageId },
                actions.readSavedPlan, onDismiss = { traceVisible = false })
        }
    }
    if (worldBookVisible) {
        // 全屏阅读保留底下的会话 WebView，避免打开资料时销毁作者运行环境。
        Dialog(onDismissRequest = { worldBookVisible = false },
            properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
            val busy = state.busy || state.browserGenerating || state.readOnlyReason != null
            WorldBookReaderScreen(
                readerId = "conversation-${state.conversationId}", characterName = state.character.name,
                books = state.character.worldBooks,
                sessionState = state.worldBookState, busy = busy, message = state.worldBookMessage,
                lastInjections = state.lastTrace?.plan?.worldBookInjections,
                onBack = { worldBookVisible = false }, onEntryMode = actions.onWorldBookEntryMode,
                onEntryContent = actions.onWorldBookEntryContent,
                characterSettings = readerSettings(state.character.description, state.character.personality, state.character.scenario),
                onCharacterSetting = actions.onCharacterSetting,
                library = worldBookLibrary, onAddBook = actions.borrowBook, onRemoveBook = actions.removeBorrowedBook,
            )
        }
    }

}

@Composable
private fun MessageEditor(
    message: ConversationMessage,
    enabled: Boolean,
    onDismiss: () -> Unit,
    laterCount: Int,
    otherVariants: Int,
    onRestart: (String) -> Unit,
    onSave: (String) -> Unit,
    onBranch: (String) -> Unit,
) {
    var text by remember(message.id) { mutableStateOf(message.sourceText) }
    var confirmingRestart by remember(message.id) { mutableStateOf(false) }
    if (confirmingRestart) {
        val removed = listOfNotNull(
            "后续 ${laterCount} 条消息".takeIf { laterCount > 0 },
            "这条消息的 ${otherVariants} 个其他候选".takeIf { otherVariants > 0 },
        ).joinToString("和")
        AlertDialog(onDismissRequest = { confirmingRestart = false },
            title = { Text("在当前对话重来？") },
            text = { Text("将移除$removed，并从编辑框中的这句话继续。") },
            confirmButton = { TextButton(enabled = enabled, onClick = { onRestart(text) }) { Text("确认重来") } },
            dismissButton = { TextButton(onClick = { confirmingRestart = false }) { Text("返回编辑") } })
        return
    }
    val changed = text != message.sourceText
    val colors = MaterialTheme.colorScheme
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp).widthIn(max = 540.dp).fillMaxWidth(),
            shape = MaterialTheme.shapes.extraLarge,
            color = colors.surfaceContainerLow,
        ) {
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("编辑消息", style = MaterialTheme.typography.titleLarge)
                        Text(message.authorName, style = MaterialTheme.typography.labelMedium,
                            color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    IconButton(onClick = onDismiss) { PlayerIcon(PlayerSymbol.CLOSE, "取消编辑") }
                }
                TextField(
                    value = text, onValueChange = { text = it }, readOnly = !enabled,
                    modifier = Modifier.fillMaxWidth().weight(1f, fill = false).testTag("webMessageEditor"),
                    minLines = 4, maxLines = 12, textStyle = MaterialTheme.typography.bodyLarge,
                    shape = MaterialTheme.shapes.medium,
                    colors = TextFieldDefaults.colors(
                        focusedContainerColor = colors.surfaceContainerHighest,
                        unfocusedContainerColor = colors.surfaceContainerHighest,
                        focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent,
                    ),
                )
                val actionPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    TextButton(onClick = {
                        if (laterCount > 0 || otherVariants > 0) confirmingRestart = true else onRestart(text)
                    }, modifier = Modifier.weight(1f), contentPadding = actionPadding,
                        enabled = enabled && text.isNotBlank()) { Text("原地重来") }
                    OutlinedButton(contentPadding = actionPadding, onClick = { onBranch(text) }, modifier = Modifier.weight(1f),
                        enabled = enabled && (!changed || text.isNotBlank())) { Text("另开分支") }
                    Button(contentPadding = actionPadding, onClick = { onSave(text) }, modifier = Modifier.weight(1f),
                        enabled = enabled && changed && text.isNotBlank()) { Text("保存文字") }
                }
            }
        }
    }
}

@Composable
private fun ChatMenuLabel(label: String, value: String) {
    Column {
        Text(label)
        if (value.isNotBlank()) Text(value, style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ModelPicker(
    connections: List<StoredConnection>,
    selectedId: String?,
    onSelect: (String, String) -> Unit,
    onManage: () -> Unit,
    onDismiss: () -> Unit,
) {
    ScrollableBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("选择模型", style = MaterialTheme.typography.titleLarge)
            if (connections.isEmpty()) {
                Text(
                    "还没有可用连接。请先添加服务并选择模型。",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            LazyColumn(Modifier.weight(1f, fill = false).testTag("modelChoices")) {
                connections.forEach { connection ->
                    item(key = "group-${connection.id}") {
                        Text(connection.name, Modifier.padding(top = 12.dp, bottom = 4.dp),
                            style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                    }
                    items(connection.commonModels, key = { "model-${connection.id}-$it" }) { modelId ->
                        val selected = connection.id == selectedId && modelId == connection.selectedModel
                        val name = connection.modelDisplayName(modelId)
                        Row(
                            Modifier.fillMaxWidth().testTag("model-${connection.id}-$modelId")
                                .selectable(selected, role = Role.RadioButton) { onSelect(connection.id, modelId) }
                                .heightIn(min = 48.dp).padding(vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(name, fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal)
                                if (name != modelId) Text(modelId, style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            if (selected) PlayerIcon(PlayerSymbol.CHECK, "当前模型", Modifier.size(18.dp))
                        }
                    }
                }
            }
            HorizontalDivider()
            TextButton(onClick = onManage) { Text("管理模型连接") }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PresetPicker(
    presets: List<PresetAsset>,
    selectedId: String,
    enabled: Boolean,
    onSelect: (String) -> Unit,
    onManage: () -> Unit,
    onDismiss: () -> Unit,
    pendingId: String? = null,
) {
    ScrollableBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("选择预设", style = MaterialTheme.typography.titleLarge)
            LazyColumn(
                modifier = Modifier.weight(1f, fill = false).testTag("presetChoices"),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(presets, key = PresetAsset::id) { preset ->
                    Card(
                        modifier = Modifier.fillMaxWidth().testTag("quick-preset-${preset.id}"),
                        enabled = enabled,
                        onClick = { onSelect(preset.id) },
                    ) {
                        Column(Modifier.padding(14.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(preset.name, Modifier.weight(1f),
                                    fontWeight = if (preset.id == selectedId) FontWeight.Bold else FontWeight.Normal)
                                if (preset.id == pendingId) Text("切换中", style = MaterialTheme.typography.labelMedium)
                                else if (preset.id == selectedId) PlayerIcon(PlayerSymbol.CHECK, "当前预设", Modifier.size(18.dp))
                            }
                            Text(
                                "${preset.prompts.count { !it.marker }} 个快速项 · ${preset.regexScripts.size} Regex · " +
                                    if (preset.generationSettings.isEnabled(PresetGenerationParameter.OUTPUT_LIMIT)) {
                                        "回复 ${preset.generationSettings.maxOutputTokens}"
                                    } else {
                                        "回复上限关闭"
                                    },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
            HorizontalDivider()
            TextButton(enabled = enabled, onClick = onManage) { Text("管理预设") }
        }
    }
}
