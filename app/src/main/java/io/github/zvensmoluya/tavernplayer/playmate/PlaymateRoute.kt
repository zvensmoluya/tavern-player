package io.github.zvensmoluya.tavernplayer.playmate

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.github.zvensmoluya.tavernplayer.characters.CharacterLibraryUiState
import io.github.zvensmoluya.tavernplayer.connections.StoredConnection
import io.github.zvensmoluya.tavernplayer.connections.modelDisplayName
import io.github.zvensmoluya.tavernplayer.conversation.ChatUiState
import io.github.zvensmoluya.tavernplayer.presets.PlaymatePresetRoute
import io.github.zvensmoluya.tavernplayer.presets.PresetRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
private fun rememberPresets(model: PlaymateViewModel): PresetRepository? {
    val repository by produceState<PresetRepository?>(null, model) {
        value = withContext(Dispatchers.IO) { model.presets }
    }
    return repository
}

@Composable
internal fun PlaymateSettingsRoute(
    model: PlaymateViewModel,
    library: CharacterLibraryUiState,
    connections: List<StoredConnection>,
    onBack: () -> Unit,
) {
    var presetsOpen by rememberSaveable { mutableStateOf(false) }
    val repository = rememberPresets(model)
    val settings = model.settings
    BackHandler { onBack() }
    if (repository == null || settings == null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        return
    }
    if (presetsOpen) {
        PlaymatePresetRoute(repository, model.mainPresets) { presetsOpen = false }
        return
    }
    val preset by repository.activePreset.collectAsState()
    val characters = remember(library.characters, library.covers) {
        library.characters.map { PlaymateOption(it.id, it.name, library.avatarPath(it.id)) }
    }
    PlaymateSettingsScreen(settings, characters, connections, library.persona, preset.name, model::configure,
        onPresets = { presetsOpen = true }, onBack = onBack)
    model.saveError?.let { error ->
        AlertDialog(onDismissRequest = onBack, text = { Text(error) },
            confirmButton = { TextButton(onClick = { model.configure(settings) }) { Text("保存当前设置") } },
            dismissButton = { TextButton(onClick = onBack) { Text("返回") } })
    }
}

@Composable
internal fun PlaymateLauncher(model: PlaymateViewModel, library: CharacterLibraryUiState, chat: ChatUiState) {
    val settings = model.settings ?: return
    val id = chat.conversationId ?: return
    var showSettings by rememberSaveable(id) { mutableStateOf(false) }
    var opened by rememberSaveable(id) { mutableStateOf(false) }
    if (showSettings) {
        // Keep the scene WebView and the player's draft mounted underneath the settings.
        Dialog(onDismissRequest = { showSettings = false },
            properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
            Surface(Modifier.fillMaxSize()) {
                PlaymateSettingsRoute(model, library, chat.readyConnections) { showSettings = false }
            }
        }
    }
    if (!settings.enabled) {
        LaunchedEffect(Unit) { opened = false }
        return
    }
    val characterId = settings.characterId
    val option = remember(library.characters, library.covers, characterId, settings.whiteName) {
        if (characterId == null) PlaymateOption("", settings.whiteName)
        else PlaymateOption(characterId, library.characters.find { it.id == characterId }?.name ?: "角色不可用",
            library.avatarPath(characterId))
    }
    val thread = remember(model, id, characterId) { model.thread(PlaymateKey(id, characterId)) }
    val focus = LocalFocusManager.current
    PlaymateButton(option, thread.running, thread.unread) { focus.clearFocus(); opened = true }
    if (!opened || showSettings) return
    DisposableEffect(thread) {
        thread.open()
        onDispose { thread.visible = false }
    }
    val repository = rememberPresets(model)
    val preset = repository?.activePreset?.collectAsState()?.value
    val connection = settings.connection(chat)
    val entries = remember(chat.character, chat.worldBookState) { shareableEntries(chat.character, chat.worldBookState) }
    val shared = remember(entries, thread.shared) { thread.shared.intersect(entries.map { it.id }.toSet()) }
    PlaymateSheet(
        character = option, settings = settings,
        modelName = connection?.let { "${it.modelDisplayName()} · ${it.name}" } ?: "未连接模型",
        presetName = preset?.name.orEmpty(),
        lines = thread.lines, running = thread.running, ready = thread.ready && preset != null,
        error = thread.error, entries = entries, shared = shared,
        draft = thread.draft, onDraft = { thread.draft = it },
        onSend = { model.send(thread, chat, library, entries, it, typed = true) },
        onShortcut = { model.send(thread, chat, library, entries, it, typed = false) },
        onStop = thread::stop, onClear = thread::clear, onShare = thread::share,
        onSettings = { showSettings = true }, onDismiss = { opened = false },
        onRetrySave = if (thread.unsaved) thread::retrySave else null,
        trace = thread.lastTrace,
    )
}
