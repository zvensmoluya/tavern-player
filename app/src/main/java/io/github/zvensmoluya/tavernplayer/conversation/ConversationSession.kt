package io.github.zvensmoluya.tavernplayer.conversation

import io.github.zvensmoluya.tavernplayer.connections.activeConnectionId
import io.github.zvensmoluya.tavernplayer.connections.modelDisplayName
import io.github.zvensmoluya.tavernplayer.connections.credentialFailureText
import io.github.zvensmoluya.tavernplayer.conversation.mvu.MvuMessageResult
import io.github.zvensmoluya.tavernplayer.conversation.mvu.MvuConversationRuntime
import io.github.zvensmoluya.tavernplayer.conversation.ejs.QuickJsEjsRuntime
import io.github.zvensmoluya.modelgateway.GatewayException
import io.github.zvensmoluya.modelgateway.ModelProtocol
import io.github.zvensmoluya.tavernplayer.connections.ConnectionRepository
import io.github.zvensmoluya.tavernplayer.connections.CredentialStatus
import io.github.zvensmoluya.tavernplayer.connections.StoredConnection
import io.github.zvensmoluya.tavernplayer.content.BrowserProgram
import io.github.zvensmoluya.tavernplayer.content.BrowserProgramReader
import io.github.zvensmoluya.tavernplayer.content.PresetAsset
import io.github.zvensmoluya.tavernplayer.content.consumesToolCalls
import io.github.zvensmoluya.tavernplayer.content.RegexPlacement
import io.github.zvensmoluya.tavernplayer.worldbooks.GlobalWorldBook
import io.github.zvensmoluya.tavernplayer.content.mvuProgram
import io.github.zvensmoluya.tavernplayer.presets.ActivePresetSource
import io.github.zvensmoluya.tavernplayer.presets.PresetRepository
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.job
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*

enum class ChatMessageStatus { COMPLETE, STREAMING, PARTIAL, CANCELLED, ERROR, INTERRUPTED }

enum class GenerationPhase { IDLE, ACTIVE, STOPPING, FINISHING }

enum class MessageEditMode { TEXT_ONLY, BRANCH, RESTART }

data class AssistantGenerationMetadata(
    val presetId: String,
    val presetName: String,
    val presetContentSha256: String,
    val adapterId: String,
    val model: String,
    val usage: GenerationUsage? = null,
    val finishReason: String? = null,
)

data class ChatMessageState(
    val message: ConversationMessage,
    val status: ChatMessageStatus = ChatMessageStatus.COMPLETE,
    val replyNotice: String? = null,
    val metadata: AssistantGenerationMetadata? = null,
    val variantIndex: Int = 0,
    val variantCount: Int = 1,
    val displayContent: String = message.content,
    val displayReasoning: List<String> = message.reasoning.map(ReasoningBlock::text),
    val edited: Boolean = false,
    val turnId: String = message.id,
    val hidden: Boolean = false,
    val displayChanges: Map<String, String> = emptyMap(),
    val turnGuidance: String = "",
)


data class GenerationTraceState(
    val replyMessageId: String? = null,
    val plan: GenerationPlan? = null,
    val compileDiagnostics: List<CompilationDiagnostic> = emptyList(),
    val compileTrace: List<CompilationTraceEntry> = emptyList(),
    val providerPreview: ProviderRequestPreview? = null,
    val streamDiagnostics: List<String> = emptyList(),
    val usage: GenerationUsage? = null,
    val requestUsages: List<GenerationUsage> = emptyList(),
    val finishReason: String? = null,
    val error: String? = null,
)

data class ChatUiState(
    val readOnlyReason: String? = null,
    val storageFailed: Boolean = false,
    val executionMode: ConversationExecutionMode = ConversationExecutionMode.BROWSER,
    val browserSnapshot: JsonObject = JsonObject(emptyMap()),
    val browserOperationRunning: Boolean = false,
    val generationPhase: GenerationPhase = GenerationPhase.IDLE,
    val preparingTurn: Boolean = false,
    val anotherGenerating: Boolean = false,
    val browserGeneration: JsonObject = JsonObject(emptyMap()),
    val conversationId: String? = null,
    val character: CharacterSnapshot = EMPTY_CHARACTER,
    val worldBookState: ConversationWorldBookState = ConversationWorldBookState(),
    val worldBookSaving: Boolean = false,
    val worldBookMessage: String? = null,
    val persona: Persona = Persona("traveler", "旅人"),
    val messages: List<ChatMessageState> = emptyList(),
    val input: String = "",
    val readyConnections: List<StoredConnection> = emptyList(),
    val selectedConnectionId: String? = null,
    val switchingModel: Boolean = false,
    val streamingModelName: String? = null,
    val activePresetId: String = "",
    val activePresetName: String = "",
    val loadingConnections: Boolean = true,
    val loadingConversation: Boolean = false,
    val editingMessage: Boolean = false,
    val retryAvailable: Boolean = false,
    val regenerateAvailable: Boolean = false,
    val variantNavigationAvailable: Boolean = false,
    val message: String? = null,
    val lastTrace: GenerationTraceState? = null,
    val conversationState: Map<String, kotlinx.serialization.json.JsonElement> = emptyMap(),
    val turnGuidance: String = "",
    val presetSaving: Boolean = false,
    val diceToolEnabled: Boolean = false,
    val diceToolPaused: Boolean = false,
    val toolProgress: String? = null,
    val presetToolCount: Int = 0,
    val presetToolKey: String = "",
    val presetToolsEnabled: Boolean = false,
    val presetToolsPaused: Boolean = false,
    /** Shared only while every row before the last is unchanged in both the UI and author snapshot. */
    val messagePrefixKey: Any? = null,
) {
    val running: Boolean get() = !browserOperationRunning && generationPhase != GenerationPhase.IDLE
    val browserGenerating: Boolean get() = browserOperationRunning && generationPhase != GenerationPhase.IDLE
    val busy: Boolean get() = switchingModel || generationPhase != GenerationPhase.IDLE || storageFailed || editingMessage || worldBookSaving || loadingConversation || browserOperationRunning
    internal val eraScriptId: String? get() = browserSnapshot["era146ScriptId"]?.jsonPrimitive?.contentOrNull
    val canLeave: Boolean get() = !storageFailed && !editingMessage && !worldBookSaving && !loadingConversation && !browserOperationRunning
    val canDraft: Boolean get() = canLeave && !preparingTurn
    val canRequestTurn: Boolean get() = !presetSaving && !anotherGenerating && (!busy || (browserOperationRunning && generationPhase == GenerationPhase.IDLE &&
        !storageFailed && !editingMessage && !worldBookSaving && !loadingConversation && eraScriptId != null))
    val selectedConnection: StoredConnection?
        get() = readyConnections.firstOrNull { it.id == selectedConnectionId }
    val rewriteAvailable: Boolean
        get() = regenerateAvailable && messages.size >= 2 && !messages[messages.lastIndex - 1].hidden &&
            messages.last().let { !it.hidden && it.status != ChatMessageStatus.STREAMING && it.message.sourceText.isNotBlank() }
}

class ConversationSession(
    private val repository: ConnectionRepository,
    private val compiler: PromptCompiler,
    private val generator: ConversationGenerator,
    private val conversationRepository: ConversationRepository? = null,
    private val presetSource: ActivePresetSource,
    characterAsset: CharacterAsset = DemoConversationContent.character,
    persona: Persona = DemoConversationContent.persona,
    private val idGenerator: () -> String = { UUID.randomUUID().toString() },
    private val now: () -> Long = System::currentTimeMillis,
    private val projectionDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val mvuRuntime: MvuConversationRuntime = MvuConversationRuntime(),
    private val ejsRuntime: QuickJsEjsRuntime = QuickJsEjsRuntime(),
    val browserEnvironment: io.github.zvensmoluya.tavernplayer.conversation.web.BrowserEnvironment? = null,
    private val globalWorldBooks: suspend () -> GlobalWorldBookSnapshot = { GlobalWorldBookSnapshot() },
    private val replies: ReplyTracker = ReplyTracker(),
    private val loadToolHost: () -> String = { checkNotNull(browserEnvironment).presetToolHost },
) {
    private val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Main.immediate)
    private val presetRepository = presetSource as? PresetRepository
    private val presetSaving get() = (presetRepository?.activeChanges?.value ?: 0) > 0
    private var sessionPreset = presetRepository?.library?.value?.let { SessionPreset(it.activePreset, it.browserView) }
        ?: SessionPreset(presetSource.activePreset.value, null)
    private val currentPreset get() = sessionPreset.asset
    private var floorInterceptor: FloorInterceptor? = null
    private var presetRefresh: Job? = null
    private val presetRefreshMutex = Mutex()
    @Volatile private var displayRevision = 0L
    private var record: ConversationRecord = fallbackRecord(characterAsset, persona, currentPreset)
    private var publishedRecord = record
    private val displayCache = record.selectedMessages().associate { it.id to it.content }.toMutableMap()
    private val displayReasoningCache = record.selectedMessages()
        .associate { message -> message.id to message.reasoning.map(ReasoningBlock::text) }
        .toMutableMap()
    private val _uiState = MutableStateFlow(
        record.toUiState(
            loadingConnections = true,
            activePreset = sessionPreset,
            displayContents = displayCache,
            displayReasoning = displayReasoningCache,
        ).copy(presetSaving = presetSaving),
    )
    val uiState: StateFlow<ChatUiState> = _uiState.asStateFlow()
    private val browserHostMutex = Mutex()
    private data class EraSelection(val conversation: String, val epoch: Long, val variant: String, val script: String)
    private val savedEraSelection = MutableStateFlow<EraSelection?>(null)
    private var pendingEraAction: Job? = null
    private var browserGenerationId: String? = null
    private var pendingBrowserDraft: String? = null
    private var pendingBrowserGuidance: String? = null
    private var generationJob: Job? = null
    private var persistenceJob: Job? = null
    private var persistenceDirty = false
    private val assistantBuffer = StringBuilder()
    private var rawAssistant: String
        get() = assistantBuffer.toString()
        set(value) { assistantBuffer.setLength(0); assistantBuffer.append(value) }
    private var persistedRecord: ConversationRecord? = null
    private val commitMutex = Mutex()
    private var epoch = 0L
    private var closing = false
    private var retryingSave = false
    private var storageFailure: Exception? = null
    private var pendingCommit: Pair<ConversationRecord, String?>? = null
    private var journal: StreamJournal? = null
    private var deferPublication = false
    private var previewJob: Job? = null
    private var lastPreviewAt = 0L
    private var replyResult = ReplyResult.FAILED
    private var streamFinishReason: String? = null
    private var rawStateConfirmation: String? = null
    private class BufferedReasoning(val text: StringBuilder = StringBuilder(), var signature: String? = null)
    private val rawReasoning = mutableListOf<BufferedReasoning>()

    init {
        if (presetRepository != null) scope.launch {
            presetRepository.activeChanges.collect { count ->
                _uiState.update { it.copy(presetSaving = count > 0) }
            }
        }
        scope.launch {
            replies.generatingId.collect { id ->
                _uiState.update { it.copy(anotherGenerating = id != null && id != record.id) }
            }
        }
        if (record.character.mvuProgram != null) {
            _uiState.update { it.copy(loadingConversation = true) }
            scope.launch {
                try {
                    record = mvuRuntime.initialize(record, currentPreset, compiler)
                    syncRecord()
                } catch (error: Exception) {
                    _uiState.update { it.copy(message = "MVU 初始化失败：${error.userMessage()}") }
                } finally {
                    _uiState.update { it.copy(loadingConversation = false) }
                }
            }
        }
        scope.launch {
            repository.state.collect { gatewayState ->
                val ready = gatewayState.connections.filter { connection ->
                    connection.selectedModel.isNotBlank() && repository.credentialStatus(connection) in READY_STATUSES
                }.sortedBy { it.name.lowercase() }
                val selected = activeConnectionId(ready, gatewayState.recentConnectionId)
                _uiState.update {
                    it.copy(readyConnections = ready, selectedConnectionId = selected, loadingConnections = false)
                }
            }
        }
        scope.launch {
            val changes = presetRepository?.library?.map { it.activePreset to it.browserView }
                ?: presetSource.activePreset.map { it to null }
            var initial = true
            changes.collect { (active, library) ->
                val previous = sessionPreset
                if (active !== previous.asset || library !== previous.library) sessionPreset = SessionPreset(active, library)
                if (previous.asset.id != active.id || floorInterceptor?.matches(sessionPreset.floorScript) == false) {
                    floorInterceptor = null
                }
                val refresh = initial || sessionPreset.changesDisplay(previous)
                initial = false
                _uiState.update {
                    it.copy(activePresetId = active.id, activePresetName = active.name,
                        diceToolPaused = it.diceToolEnabled && active.sPreset.consumesToolCalls,
                        presetToolCount = sessionPreset.toolCount, presetToolKey = sessionPreset.toolKey,
                        presetToolsEnabled = sessionPreset.authorized(record),
                        presetToolsPaused = sessionPreset.authorized(record) && active.sPreset.consumesToolCalls,
                        browserSnapshot = JsonObject(it.browserSnapshot + sessionPreset.browserFields(it.character)))
                }
                if (refresh) schedulePresetRefresh()
            }
        }
    }

    fun loadConversation(conversationId: String) {
        val state = _uiState.value
        if (state.busy || state.conversationId == conversationId) return
        _uiState.update { it.copy(loadingConversation = true) }
        scope.launch {
            try {
                if (persistedRecord != null) persistNow()
                val opened = conversationRepository?.openForPlay(conversationId, currentPreset, browserEnvironment?.fingerprint) ?: return@launch
                epoch++
                savedEraSelection.value = null
                record = opened.record
                floorInterceptor = null
                persistedRecord = opened.record
                displayCache.clear(); displayReasoningCache.clear()
                storageFailure = null
                _uiState.update { it.copy(storageFailed = false, readOnlyReason = opened.readOnlyReason) }
                syncRecord(retryAvailable = record.turns.lastOrNull()?.role == MessageRole.USER, message = null, trace = null)
                if (opened.readOnlyReason == null) refreshDisplayCache()
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                android.util.Log.e("ConversationSession", "Failed to open saved conversation (${error.javaClass.simpleName})")
                _uiState.update { it.copy(message = "读取或恢复本地对话时出错，请重试") }
            } finally { _uiState.update { it.copy(loadingConversation = false) } }
        }
    }

    suspend fun readSavedPlan(variantId: String): GenerationPlan? = conversationRepository?.readPlan(variantId)

    fun updateInput(value: String) = updateDraft(text = value)

    fun updateTurnGuidance(value: String) = updateDraft(guidance = value)

    fun setDiceToolEnabled(enabled: Boolean) {
        if (_uiState.value.busy || record.diceToolEnabled == enabled) return
        launchChatOperation(generates = false) {
            record = commit(record.copy(diceToolEnabled = enabled))
            syncRecord()
        }
    }

    fun setPresetToolsEnabled(key: String, enabled: Boolean) {
        if (_uiState.value.busy || presetSaving || key.isEmpty() || key != sessionPreset.toolKey ||
            enabled == sessionPreset.authorized(record)) return
        launchChatOperation(generates = false) {
            record = commit(record.copy(presetToolsAuthorization = if (enabled) key else ""))
            syncRecord()
        }
    }

    private fun updateDraft(text: String? = null, guidance: String? = null) {
        if (_uiState.value.readOnlyReason != null) return
        if (_uiState.value.browserOperationRunning) {
            if (text != null) pendingBrowserDraft = text
            if (guidance != null) pendingBrowserGuidance = guidance
            _uiState.update { it.copy(input = text ?: it.input, turnGuidance = guidance ?: it.turnGuidance) }
            return
        }
        if (_uiState.value.loadingConversation || _uiState.value.preparingTurn) return
        val previous = record
        record = previous.withDraft(text ?: previous.draft, guidance ?: previous.draftGuidance)
        if (publishedRecord === previous) publishedRecord = record
        _uiState.update { state ->
            state.copy(input = record.draft, turnGuidance = record.draftGuidance, message = null,
                browserSnapshot = JsonObject(state.browserSnapshot + mapOf(
                    "draft" to JsonPrimitive(record.draft), "revision" to JsonPrimitive(BrowserConversation.revision(record)))))
        }
        schedulePersist()
    }

    private fun applyPendingDraft() {
        if (pendingBrowserDraft == null && pendingBrowserGuidance == null) return
        val text = pendingBrowserDraft
        val guidance = pendingBrowserGuidance
        pendingBrowserDraft = null
        pendingBrowserGuidance = null
        updateDraft(text, guidance)
    }

    /**
     * 玩家对单项世界书的使用方式与正文调整，单独保存到本对话。
     *
     * 结果落在会话级的 `worldBookState` 上——不改角色资产，也不随消息候选回退。
     * 一次保存成功后才发布，失败保留原状态并给出提示。
     */
    fun setWorldBookEntryMode(bookId: String, entryId: String, mode: WorldBookEntryMode?) = commitWorldBook {
        ConversationWorldBookController.setMode(record, bookId, entryId, mode)
    }

    fun setWorldBookEntryContent(bookId: String, entryId: String, content: String, onSaved: () -> Unit = {}) = commitWorldBook(onSaved) {
        ConversationWorldBookController.setContent(record, bookId, entryId, content)
    }

    fun setCharacterSetting(field: CharacterSetting, content: String, onSaved: () -> Unit) = commitWorldBook(onSaved) {
        ConversationWorldBookController.setCharacterSetting(record, field, content)
    }

    fun borrowWorldBook(asset: GlobalWorldBook, onSaved: () -> Unit) = commitWorldBook(onSaved) {
        val copy = withContext(projectionDispatcher) { asset.borrow() }
        ConversationWorldBookController.addBook(record, copy)
    }

    fun removeBorrowedBook(bookId: String) = commitWorldBook { ConversationWorldBookController.removeBook(record, bookId) }

    private fun commitWorldBook(onSaved: () -> Unit = {}, edit: suspend () -> ConversationRecord) {
        if (_uiState.value.readOnlyReason != null) return
        if (_uiState.value.busy || _uiState.value.browserGenerating) return
        val originalEpoch = epoch
        _uiState.update { it.copy(worldBookSaving = true, worldBookMessage = null) }
        scope.launch {
            try {
                val proposed = edit()
                if (epoch != originalEpoch) return@launch
                if (proposed != record) {
                    record = commit(proposed)
                    syncRecord()
                }
                onSaved()
            } catch (error: Exception) {
                if (error is kotlinx.coroutines.CancellationException) throw error
                _uiState.update { it.copy(worldBookMessage = error.message ?: "世界书调整未能保存，请重试") }
            } finally {
                _uiState.update { it.copy(worldBookSaving = false) }
            }
        }
    }

    private suspend fun <T> withGeneration(browserId: String? = null, stream: Boolean = false, block: suspend () -> T): T = coroutineScope {
        check(generationJob == null)
        replies.begin(record.id)
        replyResult = ReplyResult.FAILED
        generationJob = currentCoroutineContext().job
        browserGenerationId = browserId
        _uiState.update { state ->
            if (browserId == null) state.copy(generationPhase = GenerationPhase.ACTIVE, preparingTurn = true, message = null)
            else state.copy(generationPhase = GenerationPhase.ACTIVE, browserOperationRunning = true,
                browserGeneration = buildJsonObject {
                    put("id", browserId); put("text", ""); put("stream", stream); put("status", "running")
                })
        }
        try {
            currentCoroutineContext().ensureActive()
            block()
        } finally {
            val stopped = _uiState.value.generationPhase == GenerationPhase.STOPPING
            generationJob = null
            browserGenerationId = null
            replies.end(when {
                browserId != null || closing || stopped -> null
                storageFailure != null -> ReplyResult.FAILED
                else -> replyResult
            })
            _uiState.update { it.copy(generationPhase = GenerationPhase.IDLE, preparingTurn = false, streamingModelName = null,
                browserOperationRunning = false, toolProgress = null) }
        }
    }

    private fun launchChatOperation(generates: Boolean = true, block: suspend () -> Unit) {
        if (_uiState.value.readOnlyReason != null) return
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            suspend fun execute() {
                try {
                    block()
                } catch (cancelled: CancellationException) {
                    if (storageFailure == null) abortBeforeStreaming("已停止生成")
                    throw cancelled
                } catch (error: Exception) {
                    if (storageFailure == null) abortBeforeStreaming(error.userMessage())
                }
            }
            if (generates) withGeneration { execute() }
            else {
                _uiState.update { it.copy(editingMessage = true, message = null) }
                try { execute() } finally { _uiState.update { it.copy(editingMessage = false) } }
            }
        }
    }

    private fun eraSelection(state: ChatUiState): EraSelection? {
        val script = state.eraScriptId ?: return null
        val tail = record.turns.lastOrNull()?.selected ?: return null
        return EraSelection(record.id, epoch, tail.id, script)
    }

    /** Accept a player's tap while ERA is finishing. Leave the bridge writable until it acknowledges. */
    private fun waitForEra(draft: String? = null, action: () -> Unit): Boolean {
        val state = _uiState.value
        if (presetSaving || !state.canRequestTurn || state.readOnlyReason != null || replies.generatingId.value != null) return true
        val selection = eraSelection(state) ?: return state.busy
        if (pendingEraAction?.isActive == true) return true
        if (!state.busy && savedEraSelection.value == selection) return false
        fun sameDraft(ui: ChatUiState) = draft == null || (ui.input == draft && ui.turnGuidance == state.turnGuidance)
        pendingEraAction = scope.launch {
            _uiState.update { it.copy(message = "正在等待角色状态保存…") }
            val ready = withTimeoutOrNull(30_000) {
                uiState.combine(savedEraSelection) { ui, saved ->
                    val current = eraSelection(ui)
                    when {
                        current != selection || ui.storageFailed || ui.presetSaving || !sameDraft(ui) -> false
                        saved == selection && !ui.busy -> true
                        else -> null
                    }
                }.first { it != null }
            }
            pendingEraAction = null
            if (eraSelection(_uiState.value) == selection) {
                if (ready == null) _uiState.update { it.copy(message = "ERA 尚未完成本轮保存，请检查网页运行提示后重试") }
                else if (_uiState.value.message == "正在等待角色状态保存…") _uiState.update { it.copy(message = null) }
                if (ready == true && sameDraft(_uiState.value)) action()
            }
        }
        return true
    }

    private fun captureInterceptor(preset: PresetAsset) = floorInterceptor?.takeIf {
        currentPreset.id == preset.id && currentPreset.contentSha256 == preset.contentSha256 &&
            it.matches(sessionPreset.floorScript) && !preset.sPreset.outputPreprocessing.enabled
    }

    fun send() {
        val state = _uiState.value
        val connection = state.selectedConnection
        if (state.input.isBlank() || waitForEra(state.input, ::send)) return
        if (connection == null) {
            _uiState.update { it.copy(message = "请先配置可用模型") }
            return
        }
        val inputText = state.input
        val capturedPreset = presetSource.captureActive()
        val interceptor = captureInterceptor(capturedPreset)
        launchChatOperation {
            val generationId = idGenerator()
            record = mvuRuntime.initialize(record, capturedPreset, compiler)
            val historyBefore = record.promptMessages()
            val runtimeBeforeInput = record.runtimeState
            val projected = compiler.projectUserInput(
                text = inputText,
                character = record.promptCharacter,
                persona = record.persona,
                preset = capturedPreset,
                runtimeState = record.runtimeState,
                history = historyBefore,
                conversationId = record.id,
                generationId = generationId,
                modelId = connection.selectedModel,
            ) as TextExpansionResult.Success
            val userMessage = ConversationMessage(
                id = idGenerator(),
                role = MessageRole.USER,
                content = projected.text,
                sourceText = inputText,
                authorName = record.persona.name,
                createdAtEpochMillis = now(),
            )
            val displayed = withContext(projectionDispatcher) {
                compiler.projectDisplayText(
                    text = userMessage.content,
                    role = MessageRole.USER,
                    character = record.promptCharacter,
                    persona = record.persona,
                    preset = capturedPreset,
                    runtimeState = projected.runtimeState,
                    history = historyBefore,
                    conversationId = record.id,
                    generationId = generationId,
                    modelId = connection.selectedModel,
                ) as TextExpansionResult.Success
            }
            displayCache[userMessage.id] = displayed.text
            val userTurn = ConversationTurn(
                id = idGenerator(),
                role = MessageRole.USER,
                variants = listOf(
                    MessageVariant(
                        id = idGenerator(),
                        message = userMessage,
                        turnGuidance = state.turnGuidance.takeUnless(String::isBlank).orEmpty(),
                        runtimeStateBefore = runtimeBeforeInput,
                        projectionRuntimeStateBefore = runtimeBeforeInput,
                        runtimeStateAfter = projected.runtimeState,
                    ),
                ),
            )
            record = record.copy(turns = record.turns + userTurn, runtimeState = projected.runtimeState)
                .withDraft("", guidance = "")
            syncRecord(message = null, retryAvailable = false)
            withContext(NonCancellable) { persistNow() }
            generate(connection, generationId, appendAssistantTurn = true, preset = capturedPreset, interceptor = interceptor)
        }
    }

    fun retry() {
        val state = _uiState.value
        val connection = state.selectedConnection ?: return
        if (!state.retryAvailable || record.turns.lastOrNull()?.role != MessageRole.USER || waitForEra(action = ::retry)) return
        val capturedPreset = presetSource.captureActive()
        val interceptor = captureInterceptor(capturedPreset)
        launchChatOperation {
            generate(connection, idGenerator(), appendAssistantTurn = true, preset = capturedPreset, interceptor = interceptor)
        }
    }

    fun regenerate() {
        generateAlternative(::regenerate)
    }

    fun rewrite(messageId: String, prompt: String, instructions: String = "") {
        if (!_uiState.value.rewriteAvailable) return
        val draft = record.turns.lastOrNull()?.selected?.message ?: return
        if (draft.id != messageId) return
        // 与消息编辑框使用同一份原稿，不带展示替换、推理或 MVU 补写的标签。
        generateAlternative(
            afterEra = { rewrite(messageId, prompt, instructions) },
            rewrite = RewriteRequest(draft.sourceText, prompt, instructions),
        )
    }

    private fun generateAlternative(afterEra: () -> Unit, rewrite: RewriteRequest? = null) {
        val connection = _uiState.value.selectedConnection ?: return
        val turns = record.turns
        if (turns.lastOrNull()?.role != MessageRole.ASSISTANT ||
            turns.getOrNull(turns.lastIndex - 1)?.role != MessageRole.USER || waitForEra(action = afterEra)) return
        val capturedPreset = presetSource.captureActive()
        val interceptor = captureInterceptor(capturedPreset)
        launchChatOperation {
            generate(connection, idGenerator(), appendAssistantTurn = false, preset = capturedPreset, interceptor = interceptor, rewrite = rewrite)
        }
    }

    fun branchFromMessage(messageId: String, onOpened: (String) -> Unit) {
        if (waitForEra { branchFromMessage(messageId, onOpened) }) return
        val index = record.turns.indexOfFirst { it.selected.message.id == messageId }
        val selected = record.turns.getOrNull(index)?.selected ?: return
        if (selected.status == PersistedMessageStatus.STREAMING || selected.message.role == MessageRole.SYSTEM) return
        launchChatOperation(generates = false) {
            openBranch(idGenerator(), index, null, onOpened)
            refreshDisplayCache()
        }
    }

    private suspend fun openBranch(childId: String, index: Int, replacement: MessageVariant?, onOpened: (String) -> Unit) =
        withContext(NonCancellable) {
            persistNow()
            val parent = record
            val turns = parent.turns.take(index + 1).mapIndexed { position, turn ->
                val v = if (position == index) replacement ?: turn.selected else turn.selected
                val copy = v.copy(id = idGenerator(), message = v.message.copy(id = idGenerator()),
                    nativeOperations = v.nativeOperations.map { it.copy(id = idGenerator()) })
                ConversationTurn(idGenerator(), turn.role, listOf(copy))
            }
            val head = replacement?.runtimeStateAfter ?: if (index == parent.turns.lastIndex) parent.runtimeState
                else parent.turns[index].selected.nativeHead() ?: parent.turns[index + 1].selected.runtimeStateBefore
                    ?: turns.asReversed().firstNotNullOfOrNull { it.selected.nativeHead() } ?: ConversationRuntimeState()
            val timestamp = now()
            val child = parent.copy(id = childId, turns = turns, runtimeState = head, draft = "", draftGuidance = "", choiceDraft = null,
                nativeDraftOrigin = null, draftSeq = 0, commitRevision = 0,
                createdAtEpochMillis = timestamp, updatedAtEpochMillis = timestamp)
            val excerpt = replacement?.message?.content ?: displayCache[parent.turns[index].selected.message.id]
                ?: turns.last().selected.message.content
            record = conversationRepository?.fork(parent, child, index, replacement != null, excerpt) ?: child
            if (generationJob != null) replies.movedToBranch(childId)
            floorInterceptor = null
            persistedRecord = record
            epoch++
            savedEraSelection.value = null
            displayCache.clear()
            displayReasoningCache.clear()
            syncRecord(retryAvailable = turns.last().role == MessageRole.USER, message = null, trace = null)
            onOpened(childId)
        }

    fun editMessage(messageId: String, sourceText: String, mode: MessageEditMode, onOpened: (String) -> Unit = {}) {
        val state = _uiState.value
        if (sourceText.isBlank() || waitForEra { editMessage(messageId, sourceText, mode, onOpened) }) return
        val turnIndex = record.turns.indexOfFirst { it.selected.message.id == messageId }
        if (turnIndex < 0) return
        val turn = record.turns[turnIndex]
        val selected = turn.selected
        if (selected.status == PersistedMessageStatus.STREAMING || turn.role == MessageRole.SYSTEM) return
        val capturedPreset = presetSource.captureActive()
        val interceptor = captureInterceptor(capturedPreset)
        val connection = state.selectedConnection
        val shouldGenerate = mode != MessageEditMode.TEXT_ONLY && turn.role == MessageRole.USER && connection != null
        launchChatOperation(generates = shouldGenerate) {
            val childId = if (mode == MessageEditMode.BRANCH) idGenerator() else null
            val generationId = idGenerator()
            val prefix = record.turns.take(turnIndex)
            val historyBefore = prefix.promptVariants().map { it.message }.toList()
            val runtimeBefore = selected.runtimeStateBefore ?: prefix.promptCheckpoint()
            val modelId = connection?.selectedModel ?: selected.model.orEmpty()
            val editedVariant = when (turn.role) {
                MessageRole.USER -> {
                    val projected = compiler.projectUserInput(
                        text = sourceText,
                        character = record.promptCharacter,
                        persona = record.persona,
                        preset = capturedPreset,
                        runtimeState = runtimeBefore,
                        history = historyBefore,
                        conversationId = childId ?: record.id,
                        generationId = generationId,
                        modelId = modelId,
                    ) as TextExpansionResult.Success
                    if (mode == MessageEditMode.TEXT_ONLY) {
                        selected.copy(
                            message = selected.message.copy(content = projected.text, sourceText = sourceText),
                            edited = true,
                        )
                    } else {
                        selected.copy(
                            message = selected.message.copy(
                                content = projected.text,
                                sourceText = sourceText,
                                reasoning = emptyList(),
                                adapterId = null,
                            ),
                            status = PersistedMessageStatus.COMPLETE,
                            presetId = null,
                            presetName = null,
                            presetContentSha256 = null,
                            adapterId = null,
                            model = null,
                            finishReason = null,
                            replyIssue = null,
                            inputTokens = null,
                            outputTokens = null,
                            totalTokens = null,
                            cachedTokens = null,
                            cacheWriteTokens = null,
                            requestUsages = emptyList(),
                            reasoningTokens = null,
                            generationPlan = null,
                            edited = true,
                            runtimeStateBefore = runtimeBefore,
                            projectionRuntimeStateBefore = runtimeBefore,
                            runtimeStateAfter = projected.runtimeState,
                            nativeOperations = emptyList(),
                            browserHead = null,
                            browserDisplayChanges = emptyMap(),
                            browserExtra = JsonObject(emptyMap()),
                            browserVariables = JsonObject(emptyMap()),
                            browserOwnVariables = false,
                        )
                    }
                }
                MessageRole.ASSISTANT -> {
                    val projectionRuntime = selected.projectionRuntimeStateBefore
                        ?: selected.generationPlan?.runtimeState
                        ?: runtimeBefore
                    fun project(text: String) = compiler.projectAssistantOutput(
                        rawText = text,
                        rawReasoning = emptyList(),
                        character = record.promptCharacter,
                        persona = record.persona,
                        preset = capturedPreset,
                        runtimeState = projectionRuntime,
                        history = historyBefore,
                        conversationId = childId ?: record.id,
                        generationId = generationId,
                        modelId = modelId,
                    )
                    var projected = project(sourceText)
                    var projectedRuntime = projected.runtimeState
                    if (mode != MessageEditMode.TEXT_ONLY) {
                        applyMvuUpdate(sourceText, projectedRuntime, selected.openingSourceIndex != null)?.let { result ->
                            projected = project(result.processedText)
                            projectedRuntime = result.applyTo(projected.runtimeState)
                        }
                    }
                    if (mode == MessageEditMode.TEXT_ONLY) {
                        selected.copy(
                            message = selected.message.copy(
                                content = projected.storageText,
                                sourceText = sourceText,
                            ),
                            edited = true,
                        )
                    } else {
                        selected.copy(
                            message = selected.message.copy(
                                content = projected.storageText,
                                sourceText = sourceText,
                                stateConfirmation = null,
                                reasoning = emptyList(),
                                adapterId = null,
                            ),
                            status = PersistedMessageStatus.COMPLETE,
                            presetId = capturedPreset.id,
                            presetName = capturedPreset.name,
                            presetContentSha256 = capturedPreset.contentSha256,
                            adapterId = null,
                            model = null,
                            finishReason = null,
                            replyIssue = null,
                            inputTokens = null,
                            outputTokens = null,
                            totalTokens = null,
                            cachedTokens = null,
                            cacheWriteTokens = null,
                            requestUsages = emptyList(),
                            reasoningTokens = null,
                            generationPlan = null,
                            edited = true,
                            runtimeStateBefore = runtimeBefore,
                            projectionRuntimeStateBefore = projectionRuntime,
                            runtimeStateAfter = projectedRuntime,
                            playerChoiceCommits = emptyList(),
                            nativeOperations = emptyList(),
                            browserHead = null,
                            browserDisplayChanges = emptyMap(),
                            browserExtra = JsonObject(emptyMap()),
                            browserVariables = JsonObject(emptyMap()),
                            browserOwnVariables = false,
                        )
                    }
                }
                MessageRole.SYSTEM -> return@launchChatOperation
            }
            if (childId != null) {
                openBranch(childId, turnIndex, editedVariant, onOpened)
                if (turn.role == MessageRole.USER && connection == null)
                    syncRecord(message = "分支已保存，请配置模型后重试这一轮")
            } else {
                val rewind = mode == MessageEditMode.RESTART
                record = if (rewind) {
                    val editedTurn = turn.copy(variants = listOf(editedVariant), selectedVariantIndex = 0)
                    record.copy(turns = record.turns.take(turnIndex) + editedTurn,
                        runtimeState = editedVariant.runtimeStateAfter ?: runtimeBefore).reconcileChoiceDraft()
                } else {
                    val editedTurn = turn.copy(variants = turn.variants.mapIndexed { index, variant ->
                        if (index == turn.selectedVariantIndex) editedVariant else variant
                    })
                    record.copy(turns = record.turns.mapIndexed { index, original ->
                        if (index == turnIndex) editedTurn else original
                    })
                }
                if (rewind) {
                    val retained = record.turns.flatMap { it.variants }.mapTo(hashSetOf()) { it.message.id }
                    displayCache.keys.retainAll(retained)
                    displayReasoningCache.keys.retainAll(retained)
                }
                displayCache.remove(messageId)
                displayReasoningCache.remove(messageId)
                try { withContext(NonCancellable) { persistNow() } } catch (error: Exception) {
                    record = conversationRepository?.get(record.id) ?: record
                    throw error
                }
                val needsModel = rewind && turn.role == MessageRole.USER && connection == null
                syncRecord(retryAvailable = if (rewind) needsModel else state.retryAvailable,
                    message = if (needsModel) "已回到这条消息，配置模型后可重试这一轮" else null,
                    trace = if (rewind) null else state.lastTrace)
            }
            refreshDisplayCache()
            if (shouldGenerate) {
                generate(checkNotNull(connection), idGenerator(), appendAssistantTurn = true, preset = capturedPreset, interceptor = interceptor)
            }
        }
    }

    fun previousVariant() = selectVariant(-1)

    fun nextVariant() = selectVariant(1)

    fun cancel() {
        val job = generationJob ?: return
        if (_uiState.value.generationPhase != GenerationPhase.ACTIVE) return
        _uiState.update { it.copy(generationPhase = GenerationPhase.STOPPING) }
        job.cancel()
    }

    private var browserRegexRefreshJob: Job? = null

    private fun scheduleBrowserRegexRefresh() {
        browserRegexRefreshJob?.cancel()
        browserRegexRefreshJob = scope.launch {
            // Match the helper's trailing refresh: the saved write returns first so
            // author callbacks may finish (for example select an opening) before reload.
            delay(1000)
            browserHostMutex.withLock {
                refreshDisplayCache()
                syncRecord()
            }
        }
    }

    suspend fun invokeBrowser(actor: BrowserActor, revision: String, method: String, args: JsonObject): JsonObject {
        if (method == "floor.settings") {
            // Local panel state only. No prompt or model data is returned to the frame.
            val script = sessionPreset.floorScript
            if (script != null && _uiState.value.readOnlyReason == null &&
                actor.scriptId == script.id && revision.startsWith(record.id + ":") &&
                args["sha256"] == JsonPrimitive(script.sha256) &&
                args["presetId"] == JsonPrimitive(currentPreset.id)) {
                floorInterceptor = FloorInterceptor.capture(script, args)
            }
            return buildJsonObject { put("value", JsonNull) }
        }
        _uiState.value.readOnlyReason?.let { error(it) }
        // The bridge can queue behind a preset.write. Reject a request made during
        // that save even if the lock would only become available after a failure.
        fun checkPresetReady() {
            if (method == "chat.send" || method == "generation.generate") {
                require(!presetSaving && !_uiState.value.presetSaving) { "预设正在保存，请稍后重试" }
            }
        }
        checkPresetReady()
        if (method == "generation.stop") {
            BrowserConversation.authorize(record, actor, BrowserConversation.revision(record))
            require(args.keys.all { it == "id" }) { "未支持的停止参数" }
            val requested = args["id"]?.jsonPrimitive?.contentOrNull
            if (requested == null || requested == browserGenerationId) cancel()
            return buildJsonObject { put("snapshot", BrowserConversation.snapshot(record)); put("value", JsonNull) }
        }
        return browserHostMutex.withLock {
            checkPresetReady()
            if (method == "preset.write") {
                BrowserConversation.authorize(record, actor, revision)
                val repository = presetRepository ?: error("当前环境没有预设库")
                val receipt = repository.writeFromBrowser(args)
                return@withLock buildJsonObject { put("value", receipt) }
            }
            if (method == "era.settled") return@withLock finishEraWrite(actor, args)
            require(!_uiState.value.busy) { "会话正在处理其他操作" }
            // A player may type while the framework writes to a floor. Those operations
            // depend on the committed history but do not use or overwrite a draft.
            val eraWrite = actor.scriptId != null && actor.scriptId == _uiState.value.eraScriptId &&
                (method == "messages.set" || method == "variables.replace")
            val currentRevision = BrowserConversation.revision(record)
            val writeRevision = if (eraWrite && revision.substringBeforeLast(':') == currentRevision.substringBeforeLast(':'))
                currentRevision else revision
            BrowserConversation.authorize(record, actor, writeRevision)
            if (eraWrite && args["type"] == JsonPrimitive("chat") && args["data"] != record.runtimeState.browserChatVariables) {
                savedEraSelection.value = null
            }
            if (method == "chat.send") {
                require(replies.generatingId.value == null) { "另一场对话正在生成回复" }
                require(args.isEmpty() && record.draft.isNotBlank()) { "发送需要非空草稿" }
                require(_uiState.value.selectedConnection != null) { "请先配置模型" }
                send()
                return@withLock buildJsonObject { put("snapshot", BrowserConversation.snapshot(record)); put("value", JsonNull) }
            }
            val result = try {
                if (method == "generation.generate" || method == "generation.raw") {
                    val id = args["generation_id"]?.jsonPrimitive?.contentOrNull ?: idGenerator()
                    withGeneration(id, args["should_stream"]?.jsonPrimitive?.booleanOrNull == true) {
                        try {
                            executeBrowserCommand(actor, revision, method, args)
                        } catch (cancelled: CancellationException) {
                            setBrowserGenerationStatus("cancelled")
                            throw cancelled
                        } catch (error: Exception) {
                            setBrowserGenerationStatus("error")
                            throw error
                        }
                    }
                } else {
                    _uiState.update { it.copy(browserOperationRunning = true) }
                    try {
                        executeBrowserCommand(actor, writeRevision, method, args)
                    } finally {
                        _uiState.update { it.copy(browserOperationRunning = false) }
                    }
                }
            } finally {
                syncRecord()
                applyPendingDraft()
            }
            browserCommandResult(method, args, result)
        }
    }

    private suspend fun finishEraWrite(actor: BrowserActor, args: JsonObject): JsonObject {
        val state = _uiState.value
        val selection = eraSelection(state)
        require(selection != null && actor.scriptId == selection.script && actor.turnId == null) { "当前脚本没有 ERA 写入归属" }
        val meta = record.runtimeState.browserChatVariables["ERAMetaData"] as? JsonObject
        val key = (meta?.get("SelectedMks") as? JsonArray)?.getOrNull(record.turns.lastIndex)
        // A replay or a result from a retired candidate cannot unlock the next generation.
        if (state.busy || args["variant"] != JsonPrimitive(selection.variant) || key !is JsonPrimitive ||
            !key.isString || key != args["mk"]) return JsonObject(emptyMap())
        val changes = args.getValue("changes").jsonObject
        require(changes.size <= 4096 && changes.toString().length <= 1024 * 1024) { "楼层显示文字超过限制" }
        val text = changes.mapValues { (_, value) -> value.jsonPrimitive.also { require(it.isString) }.content }
        val turn = record.turns.last()
        if (turn.selected.browserDisplayChanges != text) {
            _uiState.update { it.copy(browserOperationRunning = true) }
            try {
                val variants = turn.variants.toMutableList()
                variants[turn.selectedVariantIndex] = turn.selected.copy(browserDisplayChanges = text)
                withContext(NonCancellable) {
                    record = try { commit(record.copy(turns = record.turns.dropLast(1) + turn.copy(variants = variants))) }
                    catch (error: Exception) { throw BrowserPersistenceException(error) }
                    syncRecord()
                }
            } finally {
                _uiState.update { it.copy(browserOperationRunning = false) }
                applyPendingDraft()
            }
        }
        val result = browserCommandResult("era.settled", args, JsonNull)
        savedEraSelection.value = selection
        return result
    }

    private suspend fun executeBrowserCommand(actor: BrowserActor, revision: String, method: String, args: JsonObject): JsonElement {
        val preset = if (method == "generation.generate") presetSource.captureActive() else null
        var result: JsonElement = JsonNull
        try { persistNow() } catch (error: Exception) {
            if (error is CancellationException) throw error
            record = conversationRepository?.get(record.id) ?: record
            throw BrowserPersistenceException(error)
        }
        currentCoroutineContext().ensureActive()
        BrowserConversation.authorize(record, actor, revision)
        when (method) {
            "resources.reprepare" -> {
                require(actor.id == "native-resource-preparation" && args.isEmpty()) { "资源更新只能从原生界面操作" }
                result = JsonPrimitive(requireNotNull(browserEnvironment).resources.reprepare(record.id, record.character.sourceSha256))
            }
            "worldbook.entries.read" -> result = BrowserConversation.readWorldBookEntries(record, args)
            "generation.generate", "generation.raw" -> {
                result = JsonPrimitive(generateBrowserText(method, args, preset))
                setBrowserGenerationStatus("complete")
            }
            else -> {
                val proposed = BrowserConversation.apply(record, actor, method, args)
                val regexChanged = method == "regex.replace" && proposed.character.regexScripts != record.character.regexScripts
                withContext(NonCancellable) {
                    record = try { commit(proposed) }
                    catch (error: Exception) { throw BrowserPersistenceException(error) }
                    if (method != "regex.replace" && (!method.startsWith("messages.") || args["refresh"]?.jsonPrimitive?.content != "none")) refreshDisplayCache()
                    if (regexChanged) scheduleBrowserRegexRefresh()
                    syncRecord()
                }
            }
        }
        return result
    }

    private fun browserCommandResult(method: String, args: JsonObject, result: JsonElement): JsonObject = buildJsonObject {
        val snapshot = BrowserConversation.snapshot(record)
        val display = _uiState.value.messages.associateBy { it.message.id }
        put("snapshot", JsonObject(snapshot + ("messages" to JsonArray(snapshot.getValue("messages").jsonArray.map { raw ->
            val message = raw.jsonObject
            val projected = display[message.getValue("id").jsonPrimitive.content]
            JsonObject(message + mapOf("display" to JsonPrimitive(projected?.displayContent ?: message.getValue("message").jsonPrimitive.content),
                "reasoning" to JsonArray(projected?.displayReasoning.orEmpty().map(::JsonPrimitive))))
        }))))
        put("value", result)
        if (method.startsWith("messages.")) putJsonObject("refresh") {
            put("mode", args["refresh"] ?: JsonPrimitive("affected"))
            put("messageIds", if (method == "messages.set") JsonArray(args.getValue("messages").jsonArray.map {
                val index = it.jsonObject.getValue("message_id").jsonPrimitive.int
                JsonPrimitive(if (index < 0) record.turns.size + index else index)
            }) else JsonArray(emptyList()))
        }
    }

    private fun setBrowserGenerationStatus(status: String) {
        _uiState.update { it.copy(browserGeneration = JsonObject(it.browserGeneration + ("status" to JsonPrimitive(status)))) }
    }

    private suspend fun generateBrowserText(method: String, args: JsonObject, preset: PresetAsset?): String {
        val allowed = if (method == "generation.raw") setOf("ordered_prompts", "should_stream", "generation_id")
            else setOf("user_input", "should_stream", "generation_id", "max_chat_history")
        require(args.keys.all { it in allowed }) { "生成参数超出 player-web-1 范围" }
        args["should_stream"]?.let { require(it.jsonPrimitive.booleanOrNull != null) { "should_stream 必须为布尔值" } }
        val connection = requireNotNull(_uiState.value.selectedConnection) { "请先配置模型" }
        val globalBooks = if (method == "generation.raw") GlobalWorldBookSnapshot() else globalWorldBooks()
        val limits = connection.effectiveTokenLimits()
        val plan = if (method == "generation.raw") {
            val prompts = args["ordered_prompts"] as? JsonArray ?: error("缺少 ordered_prompts")
            require(prompts.isNotEmpty() && prompts.size <= 128) { "提示词数量超出范围" }
            val messages = prompts.map { value ->
                val prompt = value as? JsonObject ?: error("首版 raw 生成只支持显式 role/content 提示词")
                require(prompt.keys == setOf("role", "content")) { "提示词字段不受支持" }
                val role = when (prompt["role"]?.jsonPrimitive?.content) { "system" -> MessageRole.SYSTEM; "user" -> MessageRole.USER; "assistant" -> MessageRole.ASSISTANT; else -> error("无效 role") }
                val text = prompt["content"]?.jsonPrimitive?.takeIf { it.isString }?.content ?: error("content 必须为字符串")
                require(text.length <= 262_144) { "提示词超过限制" }
                PreparedMessage(role, text, PromptOrigin("browser-auxiliary", listOf(browserGenerationId.orEmpty())))
            }
            GenerationPlan(messages = messages, maxOutputTokens = minOf(2048L, limits.outputTokens ?: 2048L).toInt(),
                assistantPrefill = "", presetId = "browser-raw",
                presetName = "网页辅助生成", presetContentSha256 = "", diagnostics = emptyList(), trace = emptyList(), runtimeState = record.runtimeState)
        } else {
            require(args["user_input"] == null || (args["user_input"] as? JsonPrimitive)?.isString == true) { "user_input 必须为字符串" }
            val input = args["user_input"]?.jsonPrimitive?.content.orEmpty()
            require(input.length <= 262_144) { "生成输入超过限制" }
            val countValue = args["max_chat_history"]
            require(countValue == null || countValue == JsonPrimitive("all") || (countValue as? JsonPrimitive)?.intOrNull != null) { "max_chat_history 必须为非负整数或 all" }
            val count = countValue?.jsonPrimitive?.intOrNull
            require(count == null || count >= 0) { "max_chat_history 必须为非负整数" }
            val savedHistory = record.promptMessages().let { if (count == null) it else it.takeLast(count) }
            val history = if (input.isBlank()) savedHistory else
                savedHistory + ConversationMessage(idGenerator(), MessageRole.USER, input, record.persona.name)
            val compileInput = globalBooks.apply(NormalGenerationInput(
                character = record.character, persona = record.persona, history = history, preset = requireNotNull(preset),
                worldBookState = record.worldBookState,
                ejsSnapshot = record.ejsSnapshot(savedHistory, record.runtimeState, "quiet"),
                runtimeState = record.runtimeState, conversationId = record.id, generationId = browserGenerationId.orEmpty(),
                modelId = connection.selectedModel, modelContextTokens = limits.contextTokens?.toIntSafe(),
                modelOutputTokens = limits.outputTokens?.toIntSafe(),
            ))
            val compiled = withContext(projectionDispatcher) {
                ejsRuntime.compile(compiler, compileInput.withPresetScripts(connection, "quiet"), mutableMapOf())
            }
            when (compiled) {
                is CompilationResult.Success -> compiled.plan
                is CompilationResult.Failure -> error(compiled.diagnostics.firstOrNull { it.severity == DiagnosticSeverity.ERROR }?.message ?: "辅助生成编排失败")
            }
        }
        val text = StringBuilder()
        var issue: ReplyIssue? = ReplyIssue.MISSING_END
        currentCoroutineContext().ensureActive()
        // Establish a durable starting point without committing this attempt's macros or timers.
        withContext(NonCancellable) {
            record = try { commit(record) }
            catch (error: Exception) { throw BrowserPersistenceException(error) }
            syncRecord()
        }
        currentCoroutineContext().ensureActive()
        val stream = generator.stream(connection, plan)
        val output = preset?.sPreset?.outputPreprocessing?.let {
            stream.preprocessSPresetOutput(it, connection.spresetSource(), connection.selectedModel)
        } ?: stream
        output.collect { event -> when (event) {
            is GenerationEvent.ToolCalls -> throw GatewayException.Protocol("收到未启用转正文的工具调用，未执行")
            is GenerationEvent.TextDelta -> {
                if (event.replace) text.setLength(0)
                require(text.length + event.text.length <= 2 * 1024 * 1024) { "生成正文超过限制" }
                text.append(event.text)
                _uiState.update { it.copy(browserGeneration = JsonObject(it.browserGeneration + ("text" to JsonPrimitive(text.toString())))) }
            }
            is GenerationEvent.Finished -> if (event.reason != null) issue = replyIssue(event.reason)
            else -> Unit
        } }
        currentCoroutineContext().ensureActive()
        require(issue == null) { issue?.label() ?: "辅助生成未完整结束" }
        if (preset != null && text.isNotBlank()) {
            withContext(NonCancellable) {
                record = try { commit(BrowserConversation.withRuntime(record, plan.runtimeState)) }
                catch (error: Exception) { throw BrowserPersistenceException(error) }
                syncRecord()
            }
        }
        return text.toString()
    }

    fun selectModel(connectionId: String, modelId: String) {
        val state = _uiState.value
        if (state.busy || state.readyConnections.none { it.id == connectionId && modelId in it.commonModels }) return
        if (state.selectedConnectionId == connectionId && state.selectedConnection?.selectedModel == modelId) return
        _uiState.update { it.copy(switchingModel = true) }
        scope.launch {
            try {
                repository.selectModel(connectionId, modelId)
                // DataStore can publish the committed pair after the next tap on Send.
                _uiState.update { current ->
                    current.copy(
                        readyConnections = current.readyConnections.map {
                            if (it.id == connectionId) it.copy(selectedModel = modelId) else it
                        },
                        selectedConnectionId = connectionId, switchingModel = false, message = null,
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                _uiState.update { it.copy(switchingModel = false, message = error.userMessage()) }
            }
        }
    }

    fun resetConversation() {
        if (_uiState.value.readOnlyReason != null || _uiState.value.busy) return
        _uiState.update { it.copy(loadingConversation = true) }
        scope.launch {
            try {
                persistenceJob?.cancelAndJoin()
                val previous = record
                val reset = fallbackRecord(
                    io.github.zvensmoluya.tavernplayer.content.CharacterAsset(
                        id = record.character.assetId,
                        sourceSha256 = record.character.sourceSha256,
                        name = record.character.name,
                        nickname = record.character.promptName.takeIf { it != record.character.name },
                        description = record.character.description,
                        personality = record.character.personality,
                        scenario = record.character.scenario,
                        firstMessage = record.character.firstMessage,
                        alternateFirstMessages = record.character.alternateFirstMessages,
                        rawMessageExamples = record.character.rawMessageExamples,
                        systemPrompt = record.character.systemPrompt,
                        postHistoryInstructions = record.character.postHistoryInstructions,
                        creatorNotes = record.character.creatorNotes,
                        creator = record.character.creator,
                        characterVersion = record.character.characterVersion,
                        depthPrompt = record.character.depthPrompt,
                        worldBooks = record.character.worldBooks,
                        regexScripts = record.character.regexScripts,
                        assets = record.character.assets,
                    ),
                    record.persona,
                    presetSource.captureActive(),
                ).copy(id = previous.id, createdAtEpochMillis = previous.createdAtEpochMillis, character = previous.character, executionMode = previous.executionMode)
                record = mvuRuntime.initialize(reset, currentPreset, compiler)
                displayCache.clear()
                displayReasoningCache.clear()
                val state = _uiState.value
                publishedRecord = record
                _uiState.value = record.toUiState(
                    loadingConnections = state.loadingConnections,
                    activePreset = sessionPreset,
                    readyConnections = state.readyConnections,
                    selectedConnectionId = state.selectedConnectionId,
                    displayContents = displayCache,
                    displayReasoning = displayReasoningCache,
                ).copy(loadingConversation = true, presetSaving = presetSaving)
                persistNow()
                refreshDisplayCache()
            } catch (error: Exception) {
                _uiState.update { it.copy(message = "对话未重置：${error.userMessage()}") }
            } finally {
                _uiState.update { it.copy(loadingConversation = false) }
            }
        }
    }

    private suspend fun generate(
        connection: StoredConnection,
        generationId: String,
        appendAssistantTurn: Boolean,
        preset: PresetAsset,
        interceptor: FloorInterceptor?,
        rewrite: RewriteRequest? = null,
    ) {
        val tools = QuickJsSPresetTools(loadToolHost)
        try {
            generateReply(connection, generationId, appendAssistantTurn, preset, tools, rewrite, interceptor)
        } finally {
            tools.close()
        }
    }

    private suspend fun generateReply(
        connection: StoredConnection,
        generationId: String,
        appendAssistantTurn: Boolean,
        preset: PresetAsset,
        tools: QuickJsSPresetTools,
        rewrite: RewriteRequest?,
        interceptor: FloorInterceptor?,
    ) {
        currentCoroutineContext().ensureActive()
        val globalBooks = globalWorldBooks()
        record = mvuRuntime.initialize(record, preset, compiler)
        _uiState.update { it.copy(preparingTurn = false) }
        val evaluationInstant = Instant.ofEpochMilli(now())
        val evaluationZoneId = ZoneId.systemDefault()
        val requestRecord = if (appendAssistantTurn) record else record.copy(turns = record.turns.dropLast(1))
        // 只取对应玩家发言的提示。改写原稿单独交给编排，不进入历史和变量快照。
        val player = requestRecord.turns.lastOrNull()?.takeIf { it.role == MessageRole.USER }?.selected
        // Script-created replies can lack a before-state. Reuse the same visible prefix for
        // macros, world books, EJS and tools, never the discarded candidate's current head.
        val runtimeBeforeGeneration = if (appendAssistantTurn) record.runtimeState
            else record.turns.last().selected.runtimeStateBefore ?: requestRecord.turns.promptCheckpoint()
        val generationType = if (appendAssistantTurn) "normal" else "regenerate"
        val history = requestRecord.promptMessages()
        mvuRuntime.validateCheckpoint(record.character, runtimeBeforeGeneration)
        val modelTokenLimits = connection.effectiveTokenLimits()
        val lastVisibleTurn = record.turns.lastOrNull()
        val generationInput = globalBooks.apply(NormalGenerationInput(
            character = record.character,
            worldBookState = record.worldBookState,
            persona = record.persona,
            history = history,
            ejsSnapshot = requestRecord.ejsSnapshot(history, runtimeBeforeGeneration, generationType),
            turnGuidance = player?.takeUnless { it.browserHidden }?.turnGuidance.orEmpty(),
            rewrite = rewrite,
            diceToolEnabled = record.diceToolEnabled,
            preset = preset,
            runtimeState = runtimeBeforeGeneration.copy(lastGenerationType = generationType),
            conversationId = record.id,
            generationId = generationId,
            modelId = connection.selectedModel,
            modelContextTokens = modelTokenLimits.contextTokens?.toIntSafe(),
            modelOutputTokens = modelTokenLimits.outputTokens?.toIntSafe(),
            firstDisplayedMessageId = 0,
            lastSwipeId = lastVisibleTurn?.variants?.size ?: 1,
            currentSwipeId = lastVisibleTurn?.selectedVariantIndex?.plus(1) ?: 1,
            allChatLastMessageId = record.turns.lastIndex.takeIf { it >= 0 },
            evaluationInstant = evaluationInstant,
            evaluationZoneId = evaluationZoneId,
        ))
        // Prepare bindings once for all EJS passes in this generation.
        val preparedInput = generationInput.withPresetScripts(connection, generationInput.runtimeState.lastGenerationType)
        val baseInput = tools.prepare(preparedInput, requestRecord, compiler)
        val compilation = withContext(projectionDispatcher) {
            ejsRuntime.compile(compiler, baseInput, mutableMapOf())
        }
        if (compilation is CompilationResult.Failure) {
            showCompilationFailure(
                compilation.diagnostics,
                compilation.trace,
                retryAvailable = appendAssistantTurn,
            )
            return
        }
        val compiled = (compilation as CompilationResult.Success).plan
        val processed = if (interceptor == null) compiled else try {
            withContext(projectionDispatcher) {
                interceptor.prepare(compiled, connection.protocol, connection.selectedModel, connection.spresetSource())
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            val failure = CompilationDiagnostic(DiagnosticSeverity.ERROR, "FLOOR_INTERCEPTOR_FAILED",
                "预设面板无法处理本轮请求，未发送。可关闭面板中的反截断和文本插入后重试")
            showCompilationFailure(compiled.diagnostics + failure, compiled.trace, appendAssistantTurn)
            return
        }
        val finalPlan = withContext(projectionDispatcher) {
            processed.withReplyOutput(connection, preset.sPreset.outputPreprocessing.enabled)
        }
        currentCoroutineContext().ensureActive()
        val adapterId = connection.protocol.name
        val assistantMessage = ConversationMessage(
            id = idGenerator(),
            role = MessageRole.ASSISTANT,
            content = "",
            sourceText = "",
            authorName = record.character.promptName,
            adapterId = adapterId,
            createdAtEpochMillis = now(),
        )
        val variant = MessageVariant(
            id = idGenerator(),
            message = assistantMessage,
            status = PersistedMessageStatus.STREAMING,
            presetId = finalPlan.presetId,
            presetName = finalPlan.presetName,
            presetContentSha256 = finalPlan.presetContentSha256,
            adapterId = adapterId,
            model = connection.selectedModel,
            generationPlan = finalPlan.requestSnapshot(),
            separateCacheCounts = connection.protocol == ModelProtocol.ANTHROPIC_MESSAGES,
            runtimeStateBefore = runtimeBeforeGeneration,
            projectionRuntimeStateBefore = finalPlan.runtimeState,
            runtimeStateAfter = runtimeBeforeGeneration,
        )
        record = if (appendAssistantTurn) {
            record.copy(
                turns = record.turns + ConversationTurn(idGenerator(), MessageRole.ASSISTANT, listOf(variant)),
            )
        } else {
            val last = record.turns.last()
            record.copy(
                turns = record.turns.dropLast(1) + last.copy(
                    variants = last.variants + variant,
                    selectedVariantIndex = last.variants.size,
                ),
            )
        }
        rawAssistant = ""
        rawStateConfirmation = null
        rawReasoning.clear()
        displayCache[assistantMessage.id] = ""
        displayReasoningCache[assistantMessage.id] = emptyList()
        syncRecord(
            streamingModelName = connection.modelDisplayName(),
            retryAvailable = false,
            message = null,
            trace = GenerationTraceState(
                plan = variant.generationPlan,
                replyMessageId = assistantMessage.id,
                compileDiagnostics = finalPlan.diagnostics,
                compileTrace = finalPlan.trace,
            ),
        )
        val priorSelection = if (appendAssistantTurn) null else lastVisibleTurn?.selectedVariantIndex
        val activeJournal = StreamJournal(generationId)
        try {
            withContext(NonCancellable) {
                persistNow()
                conversationRepository?.startStream(generationId, record, variant.id,
                    StreamContext(generationId, preset, connection.selectedModel, evaluationInstant.toString(), evaluationZoneId.id,
                        priorSelection = priorSelection))
                journal = activeJournal
            }
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            removeVariant(variant.id, priorSelection)
            pendingCommit = record to null
            reportStorageFailure(error)
            throw error
        }
        streamFinishReason = null
        lastPreviewAt = 0
        suspend fun finish(cancelled: Boolean? = null, error: Exception? = null) {
            previewJob?.cancelAndJoin()
            previewJob = null
            persistNow() // Preserve raw input before executing terminal projection or MVU.
            deferPublication = true
            val issue = replyIssue(streamFinishReason, error)
            val success = cancelled == null && issue == null
            val changes = tools.proposal?.takeIf { success }
            val output = reprojectAssistantOutput(variant.id, generationId, connection, preset, evaluationInstant, evaluationZoneId, history,
                changes?.runtimeState, incomplete = !success)
            val silent = success && tools.stealthCompleted && record.findVariant(variant.id)?.message?.content.isNullOrBlank()
            if (silent) {
                // No assistant text or tool invocation belongs in the transcript. Attach
                // local edits to the remaining head so reopening cannot replay the action.
                removeVariant(variant.id, priorSelection)
                if (changes != null) {
                    val kept = if (priorSelection == null) emptyList() else listOf(record.turns.last())
                    record = BrowserConversation.withRuntime(record.copy(turns = changes.turns + kept,
                        character = changes.character, worldBookState = changes.worldBookState), changes.runtimeState)
                }
                updateTrace { copy(replyMessageId = null) }
            } else if (success) {
                val mvu = if (rawAssistant.isNotBlank()) applyMvuUpdate(rawAssistant, output) else null
                val runtime = if (mvu == null) output else reprojectAssistantOutput(variant.id, generationId, connection,
                    preset, evaluationInstant, evaluationZoneId, history, changes?.runtimeState, mvu = mvu)
                finishIfStreamEnded(variant.id, priorSelection, runtime)
                updateVariant(variant.id) { it.copy(finishReason = streamFinishReason) }
                if (changes != null && record.findVariant(variant.id)?.status == PersistedMessageStatus.COMPLETE) {
                    check(changes.id == record.id && record.turns.last().selected.id == variant.id)
                    record = record.copy(turns = changes.turns + record.turns.last(), character = changes.character,
                        worldBookState = changes.worldBookState)
                }
            } else finishFailure(variant.id, cancelled == true, issue, error, priorSelection)
            record = commit(record, finishStream = generationId)
            replyResult = when (record.findVariant(variant.id)?.status) {
                PersistedMessageStatus.COMPLETE -> ReplyResult.COMPLETE
                PersistedMessageStatus.PARTIAL -> ReplyResult.PARTIAL
                else -> if (silent) ReplyResult.COMPLETE else ReplyResult.FAILED
            }
            journal = null
            deferPublication = false
            syncRecord()
        }
        try {
            currentCoroutineContext().ensureActive()
            var mappedRequest: MappedContext? = null
            var originalRows = compiled.messages
            suspend fun saveRequest(call: NativeToolCallRecord? = null, continuation: PreparedMessage? = null) {
                val preview = mappedRequest
                mappedRequest = null
                val planBefore = checkNotNull(record.findVariant(variant.id)?.generationPlan)
                val confirmed = if (preview == null) planBefore else withContext(projectionDispatcher) {
                    preview.snapshot(confirmed = true)
                }
                val updatedPlan = confirmed.copy(nativeToolCall = call ?: planBefore.nativeToolCall)
                    .withContinuationDetails(continuation)
                updateVariant(variant.id) { it.copy(generationPlan = updatedPlan) }
                // The journal omits request bodies. Commit the plan before starting a follow-up.
                record = commit(record)
                updateTrace { copy(plan = updatedPlan) }
            }
            val reply = generator.streamMainReply(connection, finalPlan, generationId, projectionDispatcher,
                executeBoundTool = { name, args -> tools.execute(name, args, finalPlan.runtimeState) },
            ) { call, continuation ->
                if (!call.followUpStarted) {
                    previewJob?.cancelAndJoin()
                    previewJob = null
                    // The first response's signature belongs only to the tool exchange.
                    rawReasoning.forEach { it.signature = null }
                    rawStateConfirmation = null
                    activeJournal.endToolStep()
                    persistNow()
                }
                saveRequest(call, continuation)
                val label = when {
                    call.name == PlayerDiceTool.definition.name -> "掷出 ${call.result.jsonObject.getValue("total").jsonPrimitive.int} 点"
                    else -> call.displayName.ifBlank { call.name }.take(40)
                }
                _uiState.update { it.copy(toolProgress = if (call.followUpStarted)
                    "$label · 正在续写（第 2 次请求）" else "$label · 正在准备续写") }
            }
            val output = finalPlan.replyTextFunction?.let { reply.restoreToolReply(it) }
                ?: reply.preprocessSPresetOutput(preset.sPreset.outputPreprocessing, connection.spresetSource(), connection.selectedModel)
            // Author/tool edits are staged until completion. Each preview sees the same visible history.
            val preview = { requestPreview(variant.id, generationId, connection, preset, evaluationInstant, evaluationZoneId, history) }
            output.collect { event ->
                if (event is GenerationEvent.ToolCalls) throw GatewayException.Protocol("收到未启用转正文的工具调用，未执行")
                if (event is GenerationEvent.RequestPrepared) {
                    val pending = withContext(projectionDispatcher) {
                        val mapping = MappedContext(finalPlan, event.preview, originalRows)
                        originalRows = emptyList()
                        mappedRequest = mapping
                        mapping.snapshot(confirmed = false)
                    }
                    updateTrace { copy(plan = pending) }
                } else if (event !is GenerationEvent.Diagnostic && mappedRequest != null) saveRequest()
                activeJournal.receive(event)
                applyEvent(variant.id, event, preview)
                schedulePersist()
                if (activeJournal.pendingChars >= 64 * 1024 || activeJournal.pending.size >= 256) persistNow()
            }
            currentCoroutineContext().ensureActive()
            _uiState.update { it.copy(generationPhase = GenerationPhase.FINISHING) }
            withContext(NonCancellable) { finish() }
        } catch (cancelled: CancellationException) {
            if (storageFailure == null) withContext(NonCancellable) {
                try { finish(cancelled = true) } catch (error: Exception) { reportStorageFailure(error) }
            }
        } catch (error: Exception) {
            _uiState.update { it.copy(generationPhase = GenerationPhase.FINISHING) }
            if (storageFailure == null) {
                try { withContext(NonCancellable) { finish(cancelled = false, error = error) } } catch (failure: Exception) { reportStorageFailure(failure) }
            }
        } finally {
            deferPublication = false
            withContext(NonCancellable) {
                previewJob?.cancelAndJoin()
                previewJob = null
                if (storageFailure == null) try {
                    persistNow()
                    refreshDisplayCache()
                } catch (error: Exception) { reportStorageFailure(error) }
            }
            assistantBuffer.setLength(0)
            rawReasoning.clear()
            rawStateConfirmation = null
            if (storageFailure == null) {
                scope.launch {
                    delay(1000)
                    if (!_uiState.value.busy && replies.generatingId.value == null) {
                        runCatching { conversationRepository?.collectUnusedBlobs(onlyIfDue = true) }
                    }
                }
            }
        }
    }

    private fun reportStorageFailure(error: Exception) {
        storageFailure = error
        _uiState.update { it.copy(storageFailed = true, message = "对话保存失败，可重试保存：${error.userMessage()}") }
    }

    private fun applyEvent(
        variantId: String,
        event: GenerationEvent,
        preview: () -> Unit,
    ) {
        when (event) {
            is GenerationEvent.RequestPrepared -> updateTrace { copy(providerPreview = event.preview) }
            is GenerationEvent.ToolCalls, is GenerationEvent.ToolArgumentDelta ->
                error("Unconsumed tool calls cannot enter conversation history")
            is GenerationEvent.TextDelta -> {
                if (event.replace) assistantBuffer.setLength(0)
                assistantBuffer.append(event.text)
                preview()
                schedulePersist()
            }
            GenerationEvent.ReasoningStarted -> {
                if (rawReasoning.lastOrNull()?.let { it.text.isEmpty() && it.signature == null } != true) {
                    rawReasoning += BufferedReasoning()
                    updateVariant(variantId) { variant ->
                        variant.copy(message = variant.message.copy(reasoning = variant.message.reasoning + ReasoningBlock()))
                    }
                }
                schedulePersist()
            }
            is GenerationEvent.ReasoningDelta -> {
                if (rawReasoning.isEmpty()) rawReasoning += BufferedReasoning()
                val lastIndex = rawReasoning.lastIndex
                rawReasoning[lastIndex].text.append(event.text)
                preview()
                schedulePersist()
            }
            is GenerationEvent.ReasoningSignature -> {
                if (rawReasoning.isEmpty()) rawReasoning += BufferedReasoning()
                val current = rawReasoning.last()
                if (current.signature == null) {
                    current.signature = event.signature
                } else {
                    rawReasoning += BufferedReasoning(signature = event.signature)
                }
                updateVariant(variantId) { variant ->
                    val reasoning = rawReasoning.mapIndexed { index, raw ->
                        variant.message.reasoning.getOrNull(index)?.copy(signature = raw.signature)
                            ?: ReasoningBlock(signature = raw.signature)
                    }
                    variant.copy(message = variant.message.copy(reasoning = reasoning))
                }
                schedulePersist()
            }
            GenerationEvent.ReasoningFinished -> Unit
            is GenerationEvent.Usage -> {
                updateVariant(variantId) { it.copy(inputTokens = event.value.inputTokens, outputTokens = event.value.outputTokens,
                    totalTokens = event.value.totalTokens, cachedTokens = event.value.cachedTokens,
                    cacheWriteTokens = event.value.cacheWriteTokens, reasoningTokens = event.value.reasoningTokens,
                    requestUsages = event.requests) }
                updateTrace { copy(usage = event.value, requestUsages = event.requests) }
            }
            is GenerationEvent.AssistantStateConfirmed -> {
                rawStateConfirmation = event.envelope
                preview()
                schedulePersist()
            }
            is GenerationEvent.Finished -> {
                if (streamFinishReason == null && event.reason != null) {
                    streamFinishReason = event.reason
                    updateTrace { copy(finishReason = event.reason) }
                }
            }
            is GenerationEvent.Diagnostic -> updateTrace {
                copy(streamDiagnostics = (streamDiagnostics + event.summary).takeLast(30))
            }
        }
    }

    private fun requestPreview(variantId: String, generationId: String, connection: StoredConnection,
        preset: PresetAsset, evaluationInstant: Instant, evaluationZoneId: ZoneId, history: List<ConversationMessage>) {
        if (previewJob?.isActive == true) return
        val active = journal ?: return
        previewJob = scope.launch {
            try {
                while (journal === active && active.projectedThrough < active.seq) {
                    val waitMillis = ((50_000_000L - (System.nanoTime() - lastPreviewAt)) / 1_000_000).coerceAtLeast(0)
                    if (waitMillis > 0) delay(waitMillis)
                    val through = active.seq
                    reprojectAssistantOutput(variantId, generationId, connection, preset, evaluationInstant, evaluationZoneId, history,
                        incomplete = true)
                    active.projectedThrough = through
                    lastPreviewAt = System.nanoTime()
                }
            } catch (cancelled: CancellationException) { throw cancelled
            } catch (error: Exception) {
                // Final projection runs in the generation job and reports a deterministic failure.
                updateTrace { copy(streamDiagnostics = (streamDiagnostics + "预览投影失败：${error.userMessage()}").takeLast(30)) }
            } finally { previewJob = null }
        }
    }

    private suspend fun applyMvuUpdate(
        source: String, previous: ConversationRuntimeState, opening: Boolean = false,
    ): MvuMessageResult? {
        val result = mvuRuntime.update(record.character, source, previous, opening, record.persona) ?: return null
        val diagnostics = result.diagnostics.filter { it.level in setOf("error", "warn", "warning") }
            .map { "MVU: ${it.text}" }
        if (diagnostics.isNotEmpty()) updateTrace {
            copy(streamDiagnostics = (streamDiagnostics + diagnostics).takeLast(30))
        }
        return result.messages.single()
    }

    private suspend fun reprojectAssistantOutput(
        variantId: String,
        generationId: String,
        connection: StoredConnection,
        preset: PresetAsset,
        evaluationInstant: Instant,
        evaluationZoneId: ZoneId,
        history: List<ConversationMessage>,
        toolRuntime: ConversationRuntimeState? = null,
        incomplete: Boolean = false,
        mvu: MvuMessageResult? = null,
    ): ConversationRuntimeState {
        val source = rawAssistant
        val blocks = rawReasoning.map { ReasoningBlock(it.text.toString(), it.signature) }
        val confirmation = rawStateConfirmation
        val snapshot = record
        val projectionRuntime = toolRuntime ?: record.findVariant(variantId)?.projectionRuntimeStateBefore ?: record.runtimeState
        val projection = withContext(projectionDispatcher) {
            compiler.projectAssistantOutput(
                rawText = mvu?.processedText ?: source,
                rawReasoning = blocks.map { it.text },
                character = snapshot.promptCharacter,
                persona = snapshot.persona,
                preset = preset,
                runtimeState = projectionRuntime,
                history = history,
                conversationId = snapshot.id,
                generationId = generationId,
                modelId = connection.selectedModel,
                evaluationInstant = evaluationInstant,
                evaluationZoneId = evaluationZoneId,
                incomplete = incomplete,
            )
        }
        val messageId = record.findVariant(variantId)?.message?.id
        if (messageId != null) {
            displayCache[messageId] = projection.displayText
            displayReasoningCache[messageId] = projection.displayReasoning
        }
        updateVariant(variantId) { variant ->
            val reasoning = projection.storageReasoning.mapIndexed { index, text ->
                ReasoningBlock(text = text, signature = blocks.getOrNull(index)?.signature)
            }
            val plan = variant.generationPlan?.let { plan ->
                plan.copy(
                    diagnostics = (plan.diagnostics + projection.diagnostics)
                        .distinctBy { Triple(it.code, it.sourceId, it.message) },
                )
            }
            variant.copy(
                message = variant.message.copy(
                    content = projection.storageText,
                    sourceText = source,
                    stateConfirmation = confirmation,
                    reasoning = reasoning,
                ),
                generationPlan = plan,
            )
        }
        if (projection.diagnostics.isNotEmpty()) {
            updateTrace {
                copy(
                    compileDiagnostics = (compileDiagnostics + projection.diagnostics)
                        .distinctBy { Triple(it.code, it.sourceId, it.message) },
                )
            }
        }
        // A preview may be saved with a tool result. Only a complete reply may commit its output state.
        return mvu?.applyTo(projection.runtimeState) ?: projection.runtimeState
    }

    private fun finishIfStreamEnded(variantId: String, priorSelection: Int?, runtime: ConversationRuntimeState) {
        val variant = record.findVariant(variantId) ?: return
        if (variant.message.content.isBlank()) {
            if (variant.generationPlan?.nativeToolCall != null) {
                finishFailure(variantId, false, ReplyIssue.PROCESSING, null, priorSelection)
                return
            }
            removeVariant(variantId, priorSelection)
            _uiState.update { it.copy(retryAvailable = priorSelection == null, message = "模型没有返回正文") }
            updateTrace { copy(error = "模型没有返回正文", replyMessageId = null) }
        } else {
            record = record.copy(runtimeState = runtime)
            updateVariant(variantId) {
                if (it.status == PersistedMessageStatus.STREAMING) {
                    it.copy(status = PersistedMessageStatus.COMPLETE, runtimeStateAfter = record.runtimeState)
                } else {
                    it
                }
            }
            _uiState.update { it.copy(retryAvailable = false, regenerateAvailable = true) }
        }
    }

    private fun finishFailure(variantId: String, cancelled: Boolean, issue: ReplyIssue?, error: Exception?, priorSelection: Int?) {
        val variant = record.findVariant(variantId) ?: return
        val hasPartial = variant.hasRetainedOutput(keepReasoning = cancelled)
        if (hasPartial) {
            // A retained fragment consumes this turn's prompt. Incomplete output macros,
            // MVU and staged tool edits never become the new checkpoint.
            record = record.copy(runtimeState = variant.projectionRuntimeStateBefore ?: record.runtimeState)
            updateVariant(variantId) {
                it.copy(
                    status = if (cancelled) PersistedMessageStatus.CANCELLED else PersistedMessageStatus.PARTIAL,
                    replyIssue = issue.takeUnless { cancelled },
                    finishReason = streamFinishReason,
                    runtimeStateAfter = record.runtimeState,
                )
            }
        } else {
            removeVariant(variantId, priorSelection)
        }
        val userMessage = if (cancelled) "已停止生成" else error?.userMessage() ?: issue?.label() ?: "生成失败"
        _uiState.update { it.copy(retryAvailable = record.turns.lastOrNull()?.role == MessageRole.USER,
            message = userMessage.takeUnless { hasPartial && !cancelled }) }
        val diagnostic = when (error) {
            is GatewayException.Network -> "$userMessage (${error.diagnostic})"
            else -> userMessage
        }
        updateTrace { copy(error = diagnostic,
            replyMessageId = replyMessageId.takeIf { hasPartial }) }
    }

    private fun selectVariant(delta: Int) {
        if (_uiState.value.readOnlyReason != null) return
        if (waitForEra { selectVariant(delta) }) return
        val lastIndex = record.turns.indexOfLast { it.role == MessageRole.ASSISTANT }
        if (lastIndex < 0) return
        val turn = record.turns[lastIndex]
        val next = (turn.selectedVariantIndex + delta).coerceIn(0, turn.variants.lastIndex)
        if (next == turn.selectedVariantIndex) return
        val selected = turn.variants[next]
        val proposed = record.copy(
            turns = record.turns.mapIndexed { index, item -> if (index == lastIndex) item.copy(selectedVariantIndex = next) else item },
            runtimeState = selected.nativeHead() ?: record.runtimeState,
        )
        _uiState.update { it.copy(browserOperationRunning = true) }
        scope.launch {
            try {
                persistNow()
                withContext(NonCancellable) {
                    record = commit(proposed)
                    refreshDisplayCache()
                    syncRecord(trace = record.persistedTrace())
                }
            } catch (error: Exception) {
                _uiState.update { it.copy(message = "候选未切换：${error.userMessage()}") }
            } finally {
                _uiState.update { it.copy(browserOperationRunning = false) }
                applyPendingDraft()
            }
        }
    }

    private fun updateVariant(id: String, transform: (MessageVariant) -> MessageVariant) {
        val index = record.turns.indexOfLast { turn -> turn.variants.any { it.id == id } }
        if (index < 0) return
        val turn = record.turns[index]
        val position = turn.variants.indexOfFirst { it.id == id }
        val variant = transform(turn.variants[position])
        if (variant === turn.variants[position]) return
        val variants = turn.variants.toMutableList().also { it[position] = variant }
        val tailOnly = index == record.turns.lastIndex && publishedRecord === record
        record = record.copy(turns = record.turns.toMutableList().also { it[index] = turn.copy(variants = variants) })
        syncRecord(tailOnly = tailOnly)
    }

    private fun removeVariant(id: String, priorSelection: Int?) {
        record = record.copy(
            turns = record.turns.mapNotNull { turn ->
                if (turn.variants.none { it.id == id }) return@mapNotNull turn
                val variants = turn.variants.filterNot { it.id == id }
                variants.takeIf(List<MessageVariant>::isNotEmpty)?.let {
                    turn.copy(variants = it, selectedVariantIndex = priorSelection ?: turn.selectedVariantIndex.coerceAtMost(it.lastIndex))
                }
            },
        )
        syncRecord()
    }

    private fun syncRecord(
        retryAvailable: Boolean = _uiState.value.retryAvailable,
        message: String? = _uiState.value.message,
        trace: GenerationTraceState? = _uiState.value.lastTrace,
        streamingModelName: String? = _uiState.value.streamingModelName,
        tailOnly: Boolean = false,
    ) {
        if (deferPublication) return
        val current = _uiState.value
        if (savedEraSelection.value?.variant != record.turns.lastOrNull()?.selected?.id) savedEraSelection.value = null
        _uiState.value = record.toUiState(
            loadingConnections = current.loadingConnections,
            activePreset = sessionPreset,
            readyConnections = current.readyConnections,
            selectedConnectionId = current.selectedConnectionId,
            retryAvailable = retryAvailable,
            message = message,
            lastTrace = trace,
            unchangedPrefix = current.takeIf { tailOnly },
            displayContents = displayCache,
            displayReasoning = displayReasoningCache,
        ).copy(readOnlyReason = current.readOnlyReason, loadingConversation = current.loadingConversation,
            switchingModel = current.switchingModel, streamingModelName = streamingModelName,
            worldBookSaving = current.worldBookSaving, worldBookMessage = current.worldBookMessage,
            generationPhase = current.generationPhase, editingMessage = current.editingMessage,
            preparingTurn = current.preparingTurn, presetSaving = presetSaving,
            toolProgress = current.toolProgress,
            anotherGenerating = replies.generatingId.value?.let { it != record.id } == true,
            browserOperationRunning = current.browserOperationRunning, browserGeneration = current.browserGeneration, storageFailed = storageFailure != null)
        publishedRecord = record
    }

    private fun showCompilationFailure(
        diagnostics: List<CompilationDiagnostic>,
        trace: List<CompilationTraceEntry>,
        retryAvailable: Boolean,
    ) {
        _uiState.update {
            it.copy(
                message = diagnostics.firstOrNull { item -> item.severity == DiagnosticSeverity.ERROR }?.message
                    ?: "Prompt 编排失败",
                retryAvailable = retryAvailable,
                lastTrace = GenerationTraceState(
                    compileDiagnostics = diagnostics,
                    compileTrace = trace,
                ),
            )
        }
        scope.launch { refreshDisplayCache() }
    }

    private fun abortBeforeStreaming(message: String) {
        _uiState.update { state ->
            state.copy(
                retryAvailable = record.turns.lastOrNull()?.role == MessageRole.USER,
                message = message,
            )
        }
        scope.launch { refreshDisplayCache() }
    }

    private fun schedulePresetRefresh() {
        // Never make the library collector wait for a previous preset to finish the history.
        val revision = ++displayRevision
        presetRefresh?.cancel()
        presetRefresh = scope.launch {
            // An in-flight request keeps its captured preset. Its terminal projection usually
            // consumes the new choice already, unless the choice changed during that projection.
            uiState.first { it.generationPhase == GenerationPhase.IDLE }
            presetRefreshMutex.withLock {
                if (revision == displayRevision) refreshDisplayCache(revision)
            }
        }
    }

    private suspend fun refreshDisplayCache(revision: Long = ++displayRevision) {
        val preset = currentPreset
        val snapshot = record
        val messages = snapshot.selectedMessages()
        val modelId = _uiState.value.selectedConnection?.selectedModel.orEmpty()
        val rendered = withContext(projectionDispatcher) {
            val character = snapshot.promptCharacter
            messages.mapIndexed { index, message ->
                ensureActive()
                if (revision != displayRevision) return@withContext null
                // 消息变量宏按当前楼层选中候选自己的变量取值；没有来源时沿用原路径。
                val messageVariables = snapshot.turns[index].selected.displayVariables()
                val content = compiler.projectDisplayText(
                    text = message.content,
                    role = message.role,
                    character = character,
                    persona = snapshot.persona,
                    preset = preset,
                    runtimeState = snapshot.runtimeState,
                    history = messages,
                    conversationId = snapshot.id,
                    generationId = "${snapshot.id}-display",
                    modelId = modelId,
                    depth = messages.lastIndex - index,
                    messageVariables = messageVariables,
                    incomplete = snapshot.turns[index].selected.status != PersistedMessageStatus.COMPLETE,
                ) as TextExpansionResult.Success
                val reasoning = message.reasoning.map { block ->
                    ensureActive()
                    if (revision != displayRevision) return@withContext null
                    (compiler.projectReasoningText(
                        text = block.text,
                        projection = RegexProjection.DISPLAY,
                        character = character,
                        persona = snapshot.persona,
                        preset = preset,
                        runtimeState = snapshot.runtimeState,
                        history = messages,
                        conversationId = snapshot.id,
                        generationId = "${snapshot.id}-display",
                        modelId = modelId,
                        depth = messages.lastIndex - index,
                        messageVariables = messageVariables,
                    ) as TextExpansionResult.Success).text
                }
                RenderedMessage(message.id, content.text, reasoning)
            }
        } ?: return
        if (revision != displayRevision || record.id != snapshot.id) return
        if (record.turns !== snapshot.turns && record.selectedMessages() != messages) return
        rendered.forEach { message ->
            displayCache[message.id] = message.content
            displayReasoningCache[message.id] = message.reasoning
        }
        syncRecord()
    }

    private suspend fun commit(proposed: ConversationRecord, finishStream: String? = null, retry: Boolean = false): ConversationRecord = withContext(NonCancellable) { commitMutex.withLock {
        if (!retry) storageFailure?.let { throw it }
        val basisEpoch = epoch
        val before = persistedRecord?.takeIf { it.id == proposed.id }
        val candidate = proposed.copy(commitRevision = before?.commitRevision ?: proposed.commitRevision,
            draftSeq = if (before != null && (before.draft != proposed.draft || before.draftGuidance != proposed.draftGuidance ||
                before.choiceDraft != proposed.choiceDraft ||
                before.nativeDraftOrigin != proposed.nativeDraftOrigin)) maxOf(proposed.draftSeq, before.draftSeq + 1) else proposed.draftSeq)
        try {
            val saved = conversationRepository?.save(candidate, before, finishStream = finishStream)
                ?: candidate.copy(commitRevision = candidate.commitRevision + 1)
            check(epoch == basisEpoch) { "会话在提交期间已切换" }
            persistedRecord = saved
            pendingCommit = null
            storageFailure = null
            if (record.id == saved.id && record.draftSeq > candidate.draftSeq) saved.copy(draft = record.draft, draftGuidance = record.draftGuidance,
                draftSeq = record.draftSeq, choiceDraft = record.choiceDraft, nativeDraftOrigin = record.nativeDraftOrigin) else saved
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            pendingCommit = candidate to finishStream
            storageFailure = error
            _uiState.update { it.copy(storageFailed = true, message = "对话保存失败，可重试保存：${error.userMessage()}") }
            throw error
        }
    } }

    private fun schedulePersist() {
        if (conversationRepository == null || closing || storageFailure != null) return
        persistenceDirty = true
        if (persistenceJob?.isActive == true) return
        persistenceJob = scope.launch {
            try {
                delay(STREAM_PERSIST_INTERVAL_MILLIS)
                persistenceDirty = false
                saveProgress()
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                storageFailure = error
                _uiState.update { it.copy(storageFailed = true, message = "对话保存失败，可重试保存") }
                generationJob?.cancel()
            } finally {
                persistenceJob = null
                if (persistenceDirty && storageFailure == null) schedulePersist()
            }
        }
    }

    private val progressMutex = Mutex()

    private suspend fun saveProgress() = withContext(NonCancellable) { progressMutex.withLock {
        val active = journal
        if (active != null) {
            val batch = active.pending.toList()
            val through = batch.lastOrNull()?.seq ?: active.seq
            conversationRepository?.appendStream(active.id, batch, active.projectedThrough)
            active.persisted(through)
            if (record.draftSeq != persistedRecord?.draftSeq) conversationRepository?.saveDraft(record)
            return@withLock
        }
        val before = persistedRecord
        if (before != null && record.diceToolEnabled == before.diceToolEnabled &&
            record.presetToolsAuthorization == before.presetToolsAuthorization &&
            record.turns === before.turns && record.character === before.character &&
            record.runtimeState === before.runtimeState && record.worldBookState === before.worldBookState && record.persona === before.persona) {
            conversationRepository?.saveDraft(record)
        } else { record = commit(record); syncRecord() }
    } }

    private suspend fun persistNow() {
        storageFailure?.let { throw it }
        val scheduled = persistenceJob
        persistenceJob = null
        scheduled?.cancelAndJoin()
        persistenceDirty = false
        saveProgress()
    }

    fun retrySave() {
        if (storageFailure == null || closing || retryingSave) return
        retryingSave = true
        scope.launch {
            try {
                val pending = pendingCommit
                if (pending != null) {
                    record = commit(pending.first, pending.second, retry = true)
                    if (pending.second != null) journal = null
                } else {
                    storageFailure = null
                    saveProgress()
                }
                if (journal != null) {
                    saveProgress()
                    record = conversationRepository?.open(record.id) ?: recoverConversation(record, emptyList(), compiler)
                    persistedRecord = record
                    journal = null
                }
                conversationRepository?.saveDraft(record)
                // Terminal saves already decided whether a retry is appropriate (including stealth tools).
                val retry = if (pending?.second != null) _uiState.value.retryAvailable
                    else record.turns.lastOrNull()?.role == MessageRole.USER
                syncRecord(message = "对话已保存", retryAvailable = retry)
            } catch (error: Exception) {
                storageFailure = error
                _uiState.update { it.copy(storageFailed = true, message = "保存仍未完成，请重试") }
            } finally { retryingSave = false }
        }
    }

    /** Repository owners can await the last save before closing the database. */
    fun close(): Job {
        val lifetime = scope.coroutineContext[Job]!!
        if (closing) return lifetime
        closing = true
        val jobs = lifetime.children.toList() + listOfNotNull(generationJob)
        jobs.forEach { it.cancel() }
        scope.launch {
            try {
                jobs.forEach { it.join() }
                if (persistedRecord != null && storageFailure == null) persistNow()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                android.util.Log.e("ConversationSession", "Failed to save conversation on close", error)
            } finally { scope.coroutineContext[Job]!!.cancel() }
        }
        return lifetime
    }

    private fun updateTrace(transform: GenerationTraceState.() -> GenerationTraceState) {
        _uiState.update { state -> state.lastTrace?.let { state.copy(lastTrace = it.transform()) } ?: state }
    }

    private fun fallbackRecord(
        characterAsset: CharacterAsset,
        persona: Persona,
        preset: PresetAsset,
    ): ConversationRecord {
        val snapshot = characterAsset.snapshot().copy(nativeAdaptation = null,
            browserProgram = io.github.zvensmoluya.tavernplayer.content.BrowserProgramReader.character(characterAsset))
        val timestamp = now()
        val initialRuntime = ConversationRuntimeState()
        val variants = (listOf(snapshot.firstMessage) + snapshot.alternateFirstMessages).mapIndexedNotNull { index, greeting ->
            if (greeting.isBlank()) return@mapIndexedNotNull null
            val expanded = compiler.projectAssistantText(
                text = greeting,
                projection = RegexProjection.STORAGE,
                character = snapshot,
                persona = persona,
                preset = preset,
                runtimeState = initialRuntime,
                history = emptyList(),
                conversationId = "fallback",
                generationId = "fallback-opening-$index",
                modelId = "",
            ) as TextExpansionResult.Success
            MessageVariant(
                id = idGenerator(),
                message = ConversationMessage(
                    idGenerator(),
                    MessageRole.ASSISTANT,
                    expanded.text,
                    snapshot.promptName,
                    sourceText = greeting,
                    createdAtEpochMillis = timestamp,
                ),
                presetId = preset.id,
                presetName = preset.name,
                presetContentSha256 = preset.contentSha256,
                runtimeStateBefore = initialRuntime,
                projectionRuntimeStateBefore = initialRuntime,
                runtimeStateAfter = expanded.runtimeState,
                openingSourceIndex = index,
            )
        }
        return ConversationRecord(
            id = "fallback",
            executionMode = ConversationExecutionMode.BROWSER,
            character = snapshot,
            persona = persona,
            turns = variants.takeIf(List<MessageVariant>::isNotEmpty)?.let {
                listOf(ConversationTurn(idGenerator(), MessageRole.ASSISTANT, it))
            }.orEmpty(),
            runtimeState = variants.firstOrNull()?.runtimeStateAfter ?: initialRuntime,
            createdAtEpochMillis = timestamp,
            updatedAtEpochMillis = timestamp,
        )
    }

    companion object {
        private val READY_STATUSES = setOf(CredentialStatus.READY, CredentialStatus.NOT_REQUIRED)
        private const val STREAM_PERSIST_INTERVAL_MILLIS = 500L
    }
}

private fun ConversationRecord.selectedMessages(): List<ConversationMessage> = turns.map { it.selected.message }

/**
 * 候选自己的变量来源：显式变量或该候选的最新 MVU 检查点。
 * 没有来源（MVU-less / 只有 legacy state read）时返回 null，展示投影保持旧路径。
 */
private fun MessageVariant.displayVariables(): JsonObject? =
    if (browserOwnVariables || nativeHead()?.mvuState != null) BrowserConversation.variables(this) else null

private fun ConversationRecord.findVariant(id: String): MessageVariant? = turns.asReversed().asSequence()
    .flatMap { it.variants.asSequence() }
    .firstOrNull { it.id == id }

// Keep the bridge and the menu on the same preset, even while old messages are being
// reformatted. Script parsing and hashing are independent of drafts and stream updates.
private class SessionPreset(val asset: PresetAsset, val library: JsonObject?) {
    val toolCount by lazy { asset.sPreset.toolBindings.values.count { it.valid && it.enabled } }
    val toolKey by lazy { asset.toolKey() }
    fun authorized(record: ConversationRecord) = toolKey.isNotEmpty() && record.presetToolsAuthorization == toolKey
    private val program = runCatching { BrowserProgramReader.preset(asset.source) }
        .getOrElse { BrowserProgram(diagnostics = listOf("当前预设的脚本格式无法装载")) }
    private val encodedProgram = Json.encodeToJsonElement(BrowserProgram.serializer(), program)
    val floorScript = FloorInterceptor.detect(program)
    // Reasoning goes through storage rules before display rules in projectReasoningText.
    private val displayRules = asset.regexScripts.filter {
        !it.disabled && (it.markdownOnly || (!it.promptOnly && RegexPlacement.REASONING in it.placements))
    }

    fun changesDisplay(previous: SessionPreset): Boolean =
        asset.controlSettings.showThoughts != previous.asset.controlSettings.showThoughts ||
            displayRules != previous.displayRules

    fun browserFields(character: CharacterSnapshot): JsonObject = buildJsonObject {
        library?.let { put("presetLibrary", it) }
        put("presetId", asset.id)
        put("presetHash", asset.contentSha256)
        put("presetProgram", encodedProgram)
        put("floorScriptId", floorScript?.id)
        val era = listOfNotNull(character.browserProgram, program).firstNotNullOfOrNull { source ->
            source.sources.firstOrNull { it.enabled && it.id !in source.blockedSourceIds &&
                it.sha256 == "a0768dd0c855dac07cc6e2da51abfdff733d8e2745dcec2f37ef392035b438ed" }
        }
        put("era146ScriptId", era?.id)
    }
}

private fun ConversationTurn.toMessageState(
    displayContents: Map<String, String>,
    displayReasoning: Map<String, List<String>>,
): ChatMessageState {
    val variant = selected
    val presetId = variant.presetId
    val adapterId = variant.adapterId
    val model = variant.model
    return ChatMessageState(
        message = variant.message,
        displayContent = displayContents[variant.message.id] ?: variant.message.content,
        displayReasoning = displayReasoning[variant.message.id] ?: variant.message.reasoning.map(ReasoningBlock::text),
        status = variant.status.toUiStatus(),
        replyNotice = variant.replyIssue?.label(),
        metadata = if (presetId != null && adapterId != null && model != null) {
            AssistantGenerationMetadata(
                presetId = presetId,
                presetName = variant.presetName ?: variant.generationPlan?.presetName.orEmpty(),
                presetContentSha256 = variant.presetContentSha256
                    ?: variant.generationPlan?.presetContentSha256.orEmpty(),
                adapterId = adapterId,
                model = model,
                usage = variant.recordedUsage(),
                finishReason = variant.finishReason,
            )
        } else null,
        variantIndex = selectedVariantIndex,
        variantCount = variants.size,
        edited = variant.edited,
        turnId = this.id,
        hidden = variant.browserHidden,
        displayChanges = variant.browserDisplayChanges,
        turnGuidance = variant.turnGuidance,
    )
}

private fun <T> List<T>.replacingLast(value: T): List<T> = toMutableList().also { it[lastIndex] = value }

private fun ConversationRecord.toUiState(
    loadingConnections: Boolean,
    activePreset: SessionPreset,
    readyConnections: List<StoredConnection> = emptyList(),
    selectedConnectionId: String? = null,
    retryAvailable: Boolean = false,
    message: String? = null,
    lastTrace: GenerationTraceState? = null,
    displayContents: Map<String, String> = emptyMap(),
    displayReasoning: Map<String, List<String>> = emptyMap(),
    unchangedPrefix: ChatUiState? = null,
): ChatUiState = ChatUiState(
    executionMode = executionMode,
    messagePrefixKey = unchangedPrefix?.messagePrefixKey ?: Any(),
    browserSnapshot = if (unchangedPrefix != null) {
        val snapshot = unchangedPrefix.browserSnapshot
        val messages = snapshot.getValue("messages").jsonArray
        val tail = BrowserConversation.message(turns.lastIndex, turns.last())
        JsonObject(snapshot + ("messages" to JsonArray(messages.replacingLast(tail))))
    } else buildJsonObject {
        BrowserConversation.snapshot(this@toUiState).forEach { (key, value) -> put(key, value) }
        put("program", Json.encodeToJsonElement(BrowserProgram.serializer(), character.browserProgram ?: BrowserProgram()))
        activePreset.browserFields(character).forEach { (key, value) -> put(key, value) }
    },
    conversationId = id,
    character = character,
    worldBookState = worldBookState,
    persona = persona,
    messages = unchangedPrefix?.messages?.replacingLast(turns.last().toMessageState(displayContents, displayReasoning))
        ?: turns.map { it.toMessageState(displayContents, displayReasoning) },
    input = draft,
    turnGuidance = draftGuidance,
    readyConnections = readyConnections,
    selectedConnectionId = selectedConnectionId,
    activePresetId = activePreset.asset.id,
    activePresetName = activePreset.asset.name,
    diceToolEnabled = diceToolEnabled,
    diceToolPaused = diceToolEnabled && activePreset.asset.sPreset.consumesToolCalls,
    presetToolCount = activePreset.toolCount, presetToolKey = activePreset.toolKey,
    presetToolsEnabled = activePreset.authorized(this),
    presetToolsPaused = activePreset.authorized(this) && activePreset.asset.sPreset.consumesToolCalls,
    loadingConnections = loadingConnections,
    retryAvailable = retryAvailable,
    regenerateAvailable = turns.lastOrNull()?.role == MessageRole.ASSISTANT &&
        turns.getOrNull(turns.lastIndex - 1)?.role == MessageRole.USER,
    variantNavigationAvailable = turns.lastOrNull()?.let { it.role == MessageRole.ASSISTANT && it.variants.size > 1 } == true,
    message = message,
    lastTrace = lastTrace?.takeIf { trace -> trace.replyMessageId == null ||
        trace.replyMessageId == turns.lastOrNull { it.role == MessageRole.ASSISTANT }?.selected?.message?.id
    } ?: persistedTrace(),
    conversationState = runtimeState.conversationState.values,
)

private data class RenderedMessage(
    val id: String,
    val content: String,
    val reasoning: List<String>,
)

private fun ConversationRecord.persistedTrace(): GenerationTraceState? {
    val variant = turns.lastOrNull { it.role == MessageRole.ASSISTANT }
        ?.selected
        ?.takeIf { it.generationPlan != null }
        ?: return null
    val plan = variant.generationPlan ?: return null
    return GenerationTraceState(
        plan = plan,
        replyMessageId = variant.message.id,
        compileDiagnostics = plan.diagnostics,
        compileTrace = plan.trace,
        usage = variant.recordedUsage(),
        requestUsages = variant.requestUsages,
        finishReason = variant.finishReason,
        error = variant.replyIssue?.label(),
    )
}

private fun PersistedMessageStatus.toUiStatus(): ChatMessageStatus = when (this) {
    PersistedMessageStatus.COMPLETE -> ChatMessageStatus.COMPLETE
    PersistedMessageStatus.PARTIAL -> ChatMessageStatus.PARTIAL
    PersistedMessageStatus.STREAMING -> ChatMessageStatus.STREAMING
    PersistedMessageStatus.INTERRUPTED -> ChatMessageStatus.INTERRUPTED
    PersistedMessageStatus.CANCELLED -> ChatMessageStatus.CANCELLED
    PersistedMessageStatus.ERROR -> ChatMessageStatus.ERROR
}

internal fun MessageVariant.recordedUsage(): GenerationUsage {
    if (adapterId == ModelProtocol.ANTHROPIC_MESSAGES.name && !separateCacheCounts) {
        // A historical combined cache count contributes to input but cannot establish a hit.
        // Old tool continuations summed even partly reported requests, so the totals are unknown.
        if (generationPlan?.nativeToolCall?.followUpConfirmed == true) return GenerationUsage()
        val input = inputTokens?.plus(cachedTokens ?: 0L)
        return GenerationUsage(input, outputTokens, input?.let { outputTokens?.plus(it) })
    }
    return GenerationUsage(inputTokens, outputTokens, totalTokens, cachedTokens, reasoningTokens, cacheWriteTokens)
}

private fun Long.toIntSafe(): Int? = takeIf { it in 1..Int.MAX_VALUE }?.toInt()

internal fun Throwable.userMessage(): String = when (this) {
    is GatewayException if isContextLimit -> ReplyIssue.CONTEXT_LIMIT.label()
    is GatewayException.Authentication -> credentialFailureText(null)
    is GatewayException.AuthenticationFailure -> credentialFailureText(status)
    is GatewayException.RateLimited -> "请求过于频繁，请稍后再试"
    is GatewayException.Network -> when (cause) {
        is java.io.InterruptedIOException -> "模型请求超时"
        is java.net.UnknownHostException -> "无法解析模型服务地址"
        is javax.net.ssl.SSLException -> "与模型服务的安全连接失败"
        is java.net.ConnectException -> "无法连接到模型服务"
        else -> "与模型服务的连接中断"
    }
    is GatewayException.ResponseTooLarge -> "模型响应超过大小限制"
    is GatewayException.Security -> "API 地址未获授权"
    is GatewayException.Configuration -> message ?: "当前模型无法表达这次请求"
    is GatewayException.HttpFailure ->
        io.github.zvensmoluya.tavernplayer.connections.providerHttpFailureText(status, diagnostic)
    is GatewayException.Protocol -> diagnostic
    else -> "生成失败"
}

private val EMPTY_CHARACTER = io.github.zvensmoluya.tavernplayer.content.CharacterAsset(
    id = "loading",
    name = "",
).snapshot()

internal fun List<ConversationTurn>.promptVariants(): Sequence<MessageVariant> = asSequence().map { it.selected }.filterNot {
    it.browserHidden || (it.generationPlan?.nativeToolCall != null && it.message.content.isBlank())
}

internal fun List<ConversationTurn>.promptCheckpoint(): ConversationRuntimeState =
    asReversed().promptVariants().firstNotNullOfOrNull { it.nativeHead() } ?: ConversationRuntimeState()

internal fun ConversationRecord.promptMessages(): List<ConversationMessage> = turns.promptVariants().map { it.message }.toList()
