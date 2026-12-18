package io.github.zvensmoluya.tavernplayer.conversation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import io.github.zvensmoluya.tavernplayer.connections.ConnectionRepository
import io.github.zvensmoluya.tavernplayer.content.CharacterAsset
import io.github.zvensmoluya.tavernplayer.presets.ActivePresetSource
import io.github.zvensmoluya.tavernplayer.conversation.mvu.MvuConversationRuntime
import io.github.zvensmoluya.tavernplayer.conversation.ejs.QuickJsEjsRuntime
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import java.util.UUID

internal data class CreatedBranch(val parent: String, val turn: String, val child: String, val focusInput: Boolean)

/** Lifecycle and UI adapter. ConversationSession is the sole owner of mutable conversation state. */
class ChatViewModel(
    repository: ConnectionRepository,
    compiler: PromptCompiler,
    generator: ConversationGenerator,
    conversationRepository: ConversationRepository? = null,
    presetSource: ActivePresetSource,
    characterAsset: CharacterAsset = DemoConversationContent.character,
    persona: Persona = DemoConversationContent.persona,
    idGenerator: () -> String = { UUID.randomUUID().toString() },
    now: () -> Long = System::currentTimeMillis,
    projectionDispatcher: CoroutineDispatcher = Dispatchers.Default,
    mvuRuntime: MvuConversationRuntime = MvuConversationRuntime(),
    ejsRuntime: QuickJsEjsRuntime = QuickJsEjsRuntime(),
    val browserEnvironment: io.github.zvensmoluya.tavernplayer.conversation.web.BrowserEnvironment? = null,
    globalWorldBooks: suspend () -> GlobalWorldBookSnapshot = { GlobalWorldBookSnapshot() },
    val replies: ReplyTracker = ReplyTracker(),
) : ViewModel() {
    private val newSession = {
        ConversationSession(repository, compiler, generator, conversationRepository, presetSource,
            characterAsset, persona, idGenerator, now, projectionDispatcher, mvuRuntime, ejsRuntime,
            browserEnvironment, globalWorldBooks, replies)
    }
    private var session = newSession()
    private var retained: ConversationSession? = null
    private val visible = MutableStateFlow(session.uiState.value)
    val uiState = visible.asStateFlow()
    private var observation = observe(session)

    private fun observe(source: ConversationSession) = viewModelScope.launch {
        source.uiState.collect { visible.value = it }
    }
    private val pendingBranch = kotlinx.coroutines.flow.MutableStateFlow<CreatedBranch?>(null)
    internal val createdBranch: kotlinx.coroutines.flow.StateFlow<CreatedBranch?> = pendingBranch
    internal fun consumeBranch(branch: CreatedBranch) { pendingBranch.compareAndSet(branch, null) }

    private fun branchOpened(messageId: String, focusInput: Boolean): (String) -> Unit {
        val source = uiState.value
        val parent = source.conversationId
        val turn = source.messages.find { it.message.id == messageId }?.turnId
        return { child ->
            if (parent != null && turn != null) pendingBranch.value = CreatedBranch(parent, turn, child, focusInput)
        }
    }
    fun loadConversation(conversationId: String) {
        val current = session.uiState.value
        if (current.conversationId == conversationId || !current.canLeave) return
        // Keep at most two sessions. Never reopen a live journal as a crashed stream.
        val other = retained
        if (current.running || other?.uiState?.value?.conversationId == conversationId) {
            val next = other ?: newSession()
            observation.cancel()
            retained = session
            session = next
            observation = observe(next)
        }
        if (session.uiState.value.conversationId != conversationId) session.loadConversation(conversationId)
    }
    suspend fun readSavedPlan(variantId: String) = session.readSavedPlan(variantId)
    fun updateInput(value: String) = session.updateInput(value)
    fun updateTurnGuidance(value: String) = session.updateTurnGuidance(value)
    fun setDiceToolEnabled(enabled: Boolean) = session.setDiceToolEnabled(enabled)
    fun setPresetToolsEnabled(key: String, enabled: Boolean) = session.setPresetToolsEnabled(key, enabled)
    fun setWorldBookEntryMode(bookId: String, entryId: String, mode: WorldBookEntryMode?) = session.setWorldBookEntryMode(bookId, entryId, mode)
    fun setWorldBookEntryContent(bookId: String, entryId: String, content: String, onSaved: () -> Unit = {}) = session.setWorldBookEntryContent(bookId, entryId, content, onSaved)
    fun setCharacterSetting(field: CharacterSetting, content: String, onSaved: () -> Unit) = session.setCharacterSetting(field, content, onSaved)
    fun borrowWorldBook(asset: io.github.zvensmoluya.tavernplayer.worldbooks.GlobalWorldBook, onSaved: () -> Unit) = session.borrowWorldBook(asset, onSaved)
    fun removeBorrowedBook(bookId: String) = session.removeBorrowedBook(bookId)
    fun send() = session.send()
    fun retry() = session.retry()
    fun regenerate() = session.regenerate()
    fun rewrite(messageId: String, prompt: String, instructions: String = "") =
        session.rewrite(messageId, prompt, instructions)
    fun editMessage(messageId: String, sourceText: String, mode: MessageEditMode) {
        if (mode == MessageEditMode.BRANCH) session.editMessage(messageId, sourceText, mode, branchOpened(messageId, false))
        else session.editMessage(messageId, sourceText, mode)
    }
    fun branchFromMessage(messageId: String) = session.branchFromMessage(messageId, branchOpened(messageId, true))
    fun previousVariant() = session.previousVariant()
    fun nextVariant() = session.nextVariant()
    fun cancel() = session.cancel()
    suspend fun invokeBrowser(actor: BrowserActor, revision: String, method: String, args: JsonObject) = session.invokeBrowser(actor, revision, method, args)
    fun selectModel(connectionId: String, modelId: String) = session.selectModel(connectionId, modelId)
    fun resetConversation() = session.resetConversation()
    fun retrySave() = session.retrySave()
    override fun onCleared() {
        session.close()
        retained?.close()
    }
    class Factory(
        private val repository: ConnectionRepository,
        private val compiler: PromptCompiler,
        private val generator: ConversationGenerator,
        private val conversationRepository: ConversationRepository? = null,
        private val presetSource: ActivePresetSource,
        private val mvuRuntime: MvuConversationRuntime = MvuConversationRuntime(),
        private val ejsRuntime: QuickJsEjsRuntime = QuickJsEjsRuntime(),
        private val browserEnvironment: io.github.zvensmoluya.tavernplayer.conversation.web.BrowserEnvironment? = null,
        private val globalWorldBooks: suspend () -> GlobalWorldBookSnapshot = { GlobalWorldBookSnapshot() },
        private val replies: ReplyTracker = ReplyTracker(),
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T =
            ChatViewModel(repository, compiler, generator, conversationRepository, presetSource, mvuRuntime = mvuRuntime, ejsRuntime = ejsRuntime, browserEnvironment = browserEnvironment, globalWorldBooks = globalWorldBooks, replies = replies) as T
    }

}
