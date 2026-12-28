package io.github.zvensmoluya.tavernplayer.presets

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import io.github.zvensmoluya.tavernplayer.content.PresetAsset
import io.github.zvensmoluya.tavernplayer.content.PresetGenerationParameter
import io.github.zvensmoluya.tavernplayer.content.PresetPromptDefinition
import io.github.zvensmoluya.tavernplayer.content.PresetReasoningEffort
import io.github.zvensmoluya.tavernplayer.content.PresetRemovalPlan
import io.github.zvensmoluya.tavernplayer.content.PresetVerbosity
import io.github.zvensmoluya.tavernplayer.content.RegexDefinition
import io.github.zvensmoluya.tavernplayer.content.remove
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class PresetRemovalUndo(val previous: PresetAsset, val wasDirty: Boolean, val count: Int)

data class PresetUiState(
    val presets: List<PresetAsset> = emptyList(),
    val activePresetId: String = "",
    val selectedPresetId: String? = null,
    val draft: PresetAsset? = null,
    val dirty: Boolean = false,
    val busy: Boolean = false,
    val pendingActivationId: String? = null,
    val activationError: String? = null,
    val message: String? = null,
    val removalUndo: PresetRemovalUndo? = null,
) {
    val activePreset: PresetAsset?
        get() = presets.firstOrNull { it.id == activePresetId }
}

class PresetViewModel(
    private val repository: PresetRepository,
) : ViewModel() {
    private val _uiState = MutableStateFlow(repository.library.value.let { initial ->
        PresetUiState(presets = initial.presets, activePresetId = initial.activePresetId)
    })
    val uiState: StateFlow<PresetUiState> = _uiState.asStateFlow()

    init {
        viewModelScope.launch {
            repository.library.collect { library ->
                _uiState.update { current ->
                    val selected = current.selectedPresetId?.takeIf { id -> library.presets.any { it.id == id } }
                    val refreshedDraft = when {
                        selected == null -> null
                        current.dirty || current.presets === library.presets -> current.draft
                        else -> library.presets.firstOrNull { it.id == selected }?.snapshot()
                    }
                    current.copy(
                        presets = library.presets,
                        activePresetId = library.activePresetId,
                        selectedPresetId = selected,
                        draft = refreshedDraft,
                        dirty = current.dirty && refreshedDraft != null,
                        removalUndo = current.removalUndo.takeIf { refreshedDraft === current.draft },
                    )
                }
            }
        }
    }

    fun openEditor(presetId: String) {
        _uiState.update { state ->
            if (state.busy || state.dirty) return@update state
            val draft = repository.get(presetId) ?: return@update state.copy(message = "预设不存在")
            state.copy(selectedPresetId = draft.id, draft = draft, message = null, removalUndo = null)
        }
    }

    fun clearMessage() {
        _uiState.update { it.copy(message = null, activationError = null) }
    }

    fun clearActivationError() {
        _uiState.update { state ->
            state.copy(activationError = null, message = state.message.takeUnless { it == state.activationError })
        }
    }

    fun activate(presetId: String) {
        val state = _uiState.value
        val switching = state.pendingActivationId != null
        if (!switching && (state.busy || presetId == repository.library.value.activePresetId)) return

        _uiState.update { it.copy(busy = true, pendingActivationId = presetId, activationError = null, message = null) }
        if (switching) return

        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            repository.changingActive { applyPendingActivation() }
        }
    }

    // Finish the atomic write already in progress, then apply only the latest tap.
    // Selecting the previously active preset while writing is also a new request.
    private suspend fun applyPendingActivation() {
        while (true) {
            val target = _uiState.value.pendingActivationId ?: return
            val error = runCatching { repository.activate(target) }.exceptionOrNull()
            if (error is CancellationException) throw error
            if (_uiState.value.pendingActivationId != target) continue
            _uiState.update { current ->
                val ready = current.copy(busy = false, pendingActivationId = null)
                if (error == null) return@update ready
                val message = "切换预设失败，${error.displayMessage()}"
                ready.copy(message = message, activationError = message)
            }
            return
        }
    }

    fun cancelEditor() {
        _uiState.update { it.copy(selectedPresetId = null, draft = null, dirty = false, message = null, removalUndo = null) }
    }

    fun updateDraft(transform: (PresetAsset) -> PresetAsset) {
        _uiState.update { state ->
            val draft = state.draft ?: return@update state
            state.copy(draft = transform(draft), dirty = true, message = null, removalUndo = null)
        }
    }

    // The preview was prepared off the UI thread. Never replace a different revision of the draft.
    fun applyRemoval(original: PresetAsset, plan: PresetRemovalPlan) {
        _uiState.update { state ->
            if (state.busy || state.draft !== original || plan.isEmpty) return@update state
            state.copy(
                draft = original.remove(plan),
                dirty = true,
                removalUndo = PresetRemovalUndo(original, state.dirty, plan.count),
                message = null,
            )
        }
    }

    fun undoRemoval() {
        _uiState.update { state ->
            val undo = state.removalUndo?.takeUnless { state.busy } ?: return@update state
            state.copy(draft = undo.previous, dirty = undo.wasDirty, removalUndo = null, message = null)
        }
    }

    fun updatePrompt(identifier: String, transform: (PresetPromptDefinition) -> PresetPromptDefinition) {
        updateDraft { draft ->
            draft.copy(prompts = draft.prompts.map { if (it.identifier == identifier) transform(it) else it })
        }
    }

    fun setPromptEnabled(identifier: String, enabled: Boolean) {
        updateDraft { draft ->
            draft.copy(
                promptOrder = draft.promptOrder.map {
                    if (it.identifier == identifier) it.copy(enabled = enabled) else it
                },
            )
        }
    }

    fun updateRegex(id: String, transform: (RegexDefinition) -> RegexDefinition) {
        updateDraft { draft ->
            draft.copy(regexScripts = draft.regexScripts.map { if (it.id == id) transform(it) else it })
        }
    }

    fun setGenerationParameterEnabled(parameter: PresetGenerationParameter, enabled: Boolean) {
        updateDraft { draft ->
            var settings = draft.generationSettings.withEnabled(parameter, enabled)
            if (enabled) {
                settings = when (parameter) {
                    PresetGenerationParameter.OUTPUT_LIMIT -> settings
                    PresetGenerationParameter.TEMPERATURE -> if (settings.temperature == null) {
                        settings.copy(temperature = 1.0)
                    } else settings
                    PresetGenerationParameter.TOP_P -> if (settings.topP == null) {
                        settings.copy(topP = 1.0)
                    } else settings
                    PresetGenerationParameter.TOP_K -> if (settings.topK?.let { it <= 0 } != false) {
                        settings.copy(topK = 40)
                    } else settings
                    PresetGenerationParameter.TOP_A -> if (settings.topA == null) {
                        settings.copy(topA = 0.0)
                    } else settings
                    PresetGenerationParameter.MIN_P -> if (settings.minP == null) {
                        settings.copy(minP = 0.0)
                    } else settings
                    PresetGenerationParameter.REPETITION_PENALTY -> if (settings.repetitionPenalty == null) {
                        settings.copy(repetitionPenalty = 1.0)
                    } else settings
                    PresetGenerationParameter.FREQUENCY_PENALTY -> if (settings.frequencyPenalty == null) {
                        settings.copy(frequencyPenalty = 0.0)
                    } else settings
                    PresetGenerationParameter.PRESENCE_PENALTY -> if (settings.presencePenalty == null) {
                        settings.copy(presencePenalty = 0.0)
                    } else settings
                    PresetGenerationParameter.SEED -> if (settings.seed == null) settings.copy(seed = 0) else settings
                    PresetGenerationParameter.REASONING_EFFORT -> {
                        if (settings.reasoningEffort == PresetReasoningEffort.AUTO) {
                            settings.copy(reasoningEffort = PresetReasoningEffort.MEDIUM)
                        } else settings
                    }
                    PresetGenerationParameter.VERBOSITY -> if (settings.verbosity == PresetVerbosity.AUTO) {
                        settings.copy(verbosity = PresetVerbosity.MEDIUM)
                    } else settings
                }
            }
            draft.copy(generationSettings = settings)
        }
    }

    fun save() {
        save(closeEditor = false)
    }

    fun saveAndClose() {
        save(closeEditor = true)
    }

    private fun save(closeEditor: Boolean) {
        val draft = _uiState.value.draft ?: return
        writePreset("已保存", keepEditor = !closeEditor) { repository.save(draft) }
    }

    fun saveAs(name: String) {
        val draft = _uiState.value.draft ?: return
        writePreset("已另存并启用", keepEditor = true) { repository.saveAs(draft, name) }
    }

    fun saveAs(preset: PresetAsset, name: String) {
        writePreset("已另存并启用") { repository.saveAs(preset, name) }
    }

    fun copyForPlaymate(preset: PresetAsset) {
        writePreset("已复制并启用") { repository.copyForPlaymate(preset) }
    }

    fun rename(presetId: String, name: String) {
        writePreset("已重命名为") { repository.rename(presetId, name) }
    }

    fun restorePreset(presetId: String) {
        writePreset("已恢复初始设置") { repository.restorePreset(presetId) }
    }

    fun delete(presetId: String) {
        writePreset("已删除") { repository.delete(presetId) }
    }

    private fun writePreset(message: String, keepEditor: Boolean = false, write: suspend () -> PresetAsset) {
        if (_uiState.value.busy) return
        _uiState.update { it.copy(busy = true, message = null) }
        viewModelScope.launch {
            runCatching { write() }
                .onSuccess { saved ->
                    _uiState.update { state ->
                        val draft = saved.takeIf { keepEditor && state.draft != null }
                        state.copy(
                            selectedPresetId = draft?.id,
                            draft = draft,
                            removalUndo = null,
                            dirty = false,
                            busy = false,
                            message = "$message ${saved.name}",
                        )
                    }
                }
                .onFailure { error -> _uiState.update { it.copy(busy = false, message = error.displayMessage()) } }
        }
    }

    fun restoreInitial() {
        val draft = _uiState.value.draft ?: return
        runCatching { repository.initialVersion(draft.id) }
            .onSuccess { restored ->
                _uiState.update { it.copy(draft = restored, dirty = true, removalUndo = null, message = "已恢复初始设置，保存后生效") }
            }
            .onFailure { error -> _uiState.update { it.copy(message = error.displayMessage()) } }
    }

    internal fun importPreset(load: suspend () -> Pair<ByteArray, String>) {
        if (_uiState.value.busy) return
        _uiState.update { it.copy(busy = true, message = null) }
        viewModelScope.launch {
            val message = try {
                val (bytes, fileName) = load()
                when (val result = repository.importPreset(bytes, fileName)) {
                    is PresetLibraryImportResult.Rejected -> result.diagnostics.firstOrNull()?.message ?: "无法导入预设"
                    is PresetLibraryImportResult.Saved -> if (result.duplicate) {
                        "预设已存在，已启用 ${result.preset.name}"
                    } else {
                        "已导入并启用 ${result.preset.name}"
                    }
                }
            } catch (cancelled: CancellationException) {
                _uiState.update { it.copy(busy = false) }
                throw cancelled
            } catch (error: Throwable) {
                error.displayMessage()
            }
            _uiState.update { it.copy(busy = false, message = message) }
        }
    }

    fun reportMessage(message: String) {
        _uiState.update { it.copy(message = message) }
    }

    class Factory(private val repository: PresetRepository) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T = PresetViewModel(repository) as T
    }
}

internal fun Throwable.displayMessage(): String = when (this) {
    is OutOfMemoryError -> "应用可用内存不足，请重启应用后重试"
    is CancellationException -> throw this
    else -> message?.takeIf(String::isNotBlank) ?: "预设操作失败"
}
