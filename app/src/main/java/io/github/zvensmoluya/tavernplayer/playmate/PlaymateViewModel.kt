package io.github.zvensmoluya.tavernplayer.playmate

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.zvensmoluya.tavernplayer.characters.CharacterLibraryUiState
import io.github.zvensmoluya.tavernplayer.conversation.ChatUiState
import io.github.zvensmoluya.tavernplayer.conversation.ConversationMessage
import io.github.zvensmoluya.tavernplayer.conversation.MessageRole
import io.github.zvensmoluya.tavernplayer.conversation.PlaymateGenerator
import io.github.zvensmoluya.tavernplayer.conversation.PlaymateRequest
import io.github.zvensmoluya.tavernplayer.presets.PresetRepository
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class PlaymateViewModel internal constructor(
    application: Application,
    mainRepository: () -> PresetRepository,
    generator: () -> PlaymateGenerator,
    filesDir: File = application.filesDir,
) : AndroidViewModel(application) {
    private val store = PlaymateStore(filesDir)
    private val saves = Mutex()
    private val generator by lazy(generator)
    private val threads = mutableMapOf<PlaymateKey, PlaymateThread>()
    internal val mainPresets by lazy(mainRepository)
    internal val presets by lazy { PresetRepository.playmate(filesDir) }
    internal var settings by mutableStateOf<PlaymateSettings?>(null)
        private set
    internal var saveError by mutableStateOf<String?>(null)
        private set

    init {
        viewModelScope.launch {
            settings = try {
                store.settings()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                saveError = "玩伴设置读取失败，暂用默认设置"
                PlaymateSettings()
            }
        }
    }

    internal fun configure(next: PlaymateSettings) {
        settings = next
        if (!next.enabled) threads.values.forEach { it.stop() }
        viewModelScope.launch {
            try {
                saves.withLock { store.save(next) }
                if (settings == next) saveError = null
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                saveError = "玩伴设置未保存，请重试"
            }
        }
    }

    internal fun thread(key: PlaymateKey): PlaymateThread {
        threads.entries.removeAll { (id, thread) -> id != key && thread.canRelease }
        return threads.getOrPut(key) { PlaymateThread(key, store, viewModelScope) }
    }

    internal fun send(
        thread: PlaymateThread,
        chat: ChatUiState,
        library: CharacterLibraryUiState,
        entries: List<PlaymateEntry>,
        text: String,
        typed: Boolean,
    ) {
        val selected = settings ?: return
        if (!selected.enabled || thread.key != PlaymateKey(chat.conversationId ?: return, selected.characterId)) return
        val connection = selected.connection(chat)
        if (connection == null) {
            thread.error = if (selected.connectionId == null) "请先到「模型」配置可用连接" else "原模型不可用，请在玩伴设置里重新选择"
            return
        }
        if (chat.storageFailed || chat.editingMessage || chat.worldBookSaving || chat.switchingModel) {
            thread.error = "请先完成当前剧情的保存或切换"
            return
        }
        val preset = presets.activePreset.value
        val persona = selected.persona ?: library.persona
        thread.send(text, typed, prepare = { record, prompt ->
            val character = selected.characterId?.let { id ->
                checkNotNull(library.characters.find { it.id == id }) { "原角色不可用，请重新选择玩伴" }.snapshot()
            }
            val reading = getApplication<Application>().readForPlaymate(chat.messages, selected.recent, record.position)
            val question = ConversationMessage(
                UUID.randomUUID().toString(), MessageRole.USER, prompt, persona.name,
                createdAtEpochMillis = System.currentTimeMillis(),
            )
            reading to PlaymateRequest(
                conversationId = thread.key.id,
                connection = connection, preset = preset, persona = persona, character = character,
                history = record.messages.map { it.copy(content = it.sourceText) } + question,
                story = reading.story, readingNote = reading.note,
                shared = entries.filter { it.id in record.shared }.map { "${it.title}\n${it.text}" },
                runtime = record.runtime,
                whiteName = selected.whiteName, whitePersona = selected.whitePersona,
                chatInstructions = selected.chatInstructions,
            )
        }, generate = { request, preview ->
            generator.generate(request, onTrace = { thread.lastTrace = it }, onPreview = preview)
        })
    }
}
