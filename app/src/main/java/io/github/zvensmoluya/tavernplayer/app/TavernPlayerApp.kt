package io.github.zvensmoluya.tavernplayer.app

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import io.github.zvensmoluya.tavernplayer.characters.CharacterDetailScreen
import io.github.zvensmoluya.tavernplayer.characters.CharacterCover
import io.github.zvensmoluya.tavernplayer.characters.CharacterCoverMenu
import io.github.zvensmoluya.tavernplayer.characters.CharacterLibraryRoute
import io.github.zvensmoluya.tavernplayer.characters.CharacterLibraryViewModel
import io.github.zvensmoluya.tavernplayer.characters.WorldBookReaderScreen
import io.github.zvensmoluya.tavernplayer.connections.ModelConnectionsRoute
import io.github.zvensmoluya.tavernplayer.connections.ModelConnectionsViewModel
import io.github.zvensmoluya.tavernplayer.conversation.BranchLinks
import io.github.zvensmoluya.tavernplayer.conversation.storage.ConversationSummary
import io.github.zvensmoluya.tavernplayer.conversation.ChatRoute
import io.github.zvensmoluya.tavernplayer.conversation.ChatUiState
import io.github.zvensmoluya.tavernplayer.conversation.ChatViewModel
import io.github.zvensmoluya.tavernplayer.conversation.ConversationTitleDialog
import io.github.zvensmoluya.tavernplayer.personas.PersonaRoute
import io.github.zvensmoluya.tavernplayer.personas.PersonaViewModel
import io.github.zvensmoluya.tavernplayer.playmate.PlaymateLauncher
import io.github.zvensmoluya.tavernplayer.playmate.PlaymateSettingsRoute
import io.github.zvensmoluya.tavernplayer.playmate.PlaymateViewModel
import io.github.zvensmoluya.tavernplayer.presets.PresetRoute
import io.github.zvensmoluya.tavernplayer.presets.PresetViewModel
import io.github.zvensmoluya.tavernplayer.ui.theme.ReadingAppearance

@Composable
fun TavernPlayerApp(
    chatViewModel: () -> ChatViewModel,
    connectionsViewModel: () -> ModelConnectionsViewModel,
    characterLibraryViewModel: CharacterLibraryViewModel,
    presetViewModel: () -> PresetViewModel,
    personaViewModel: () -> PersonaViewModel,
    worldBookRepository: (() -> io.github.zvensmoluya.tavernplayer.worldbooks.WorldBookRepository)? = null,
    appearance: ReadingAppearance,
    saveAppearance: suspend (ReadingAppearance) -> Unit,
    notifications: ReplyNotifications? = null,
    playmates: (() -> PlaymateViewModel)? = null,
    storage: (() -> io.github.zvensmoluya.tavernplayer.conversation.ConversationRepository)? = null,
) {
    val libraryState by characterLibraryViewModel.uiState.collectAsState()
    val generatingId = notifications?.tracker?.generatingId?.collectAsState()?.value
    var surface by rememberSaveable { mutableStateOf(AppSurface.CONVERSATIONS) }
    var returnFromChat by rememberSaveable { mutableStateOf(AppSurface.CONVERSATIONS) }
    var activeConversationId by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingOpeningId by rememberSaveable { mutableStateOf<String?>(null) }
    var chatTrail by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    var chatAnchor by rememberSaveable { mutableStateOf<String?>(null) }
    var focusInput by rememberSaveable { mutableStateOf(false) }
    fun visitChat(id: String, anchor: String?, returnTurn: String, focus: Boolean) {
        val from = activeConversationId ?: return
        chatTrail = ArrayList(chatTrail + listOf(from, returnTurn))
        chatAnchor = anchor
        focusInput = focus
        activeConversationId = id
    }
    var renameId by rememberSaveable { mutableStateOf<String?>(null) }
    var detailCharacterId by rememberSaveable { mutableStateOf<String?>(null) }
    val screenState = rememberSaveableStateHolder()
    var returnFromModels by rememberSaveable { mutableStateOf(AppSurface.CHARACTER_LIBRARY) }
    var returnFromPresets by rememberSaveable { mutableStateOf(AppSurface.CHARACTER_LIBRARY) }
    var returnFromWorldBooks by rememberSaveable { mutableStateOf(AppSurface.CHARACTER_LIBRARY) }
    fun openWorldBooks() { returnFromWorldBooks = surface; surface = AppSurface.GLOBAL_WORLD_BOOKS }
    var returnFromPersona by rememberSaveable { mutableStateOf(AppSurface.CHARACTER_LIBRARY) }

    fun openModels() {
        returnFromModels = surface
        surface = AppSurface.MODEL_CONFIGURATION
    }

    fun openPresets() {
        returnFromPresets = surface
        surface = AppSurface.PRESET_CENTER
    }

    fun openPersona() {
        returnFromPersona = surface
        personaViewModel().startEditing()
        surface = AppSurface.PERSONA
    }

    LaunchedEffect(notifications?.pendingId, libraryState.initialLoading, libraryState.busy) {
        val id = notifications?.pendingId ?: return@LaunchedEffect
        if (libraryState.initialLoading || libraryState.busy) return@LaunchedEffect
        notifications.consumed()
        notifications.tracker.openReply(id)
        renameId = null
        returnFromChat = AppSurface.CONVERSATIONS
        chatTrail = arrayListOf()
        chatAnchor = null
        focusInput = false
        pendingOpeningId = null
        activeConversationId = id
        surface = AppSurface.CHAT
    }
    LaunchedEffect(libraryState.conversationEntry) {
        libraryState.conversationEntry?.let { entry ->
            returnFromChat = if (surface == AppSurface.CHARACTER_DETAIL) AppSurface.CHARACTER_DETAIL else AppSurface.CONVERSATIONS
            chatTrail = arrayListOf(); chatAnchor = null; focusInput = false
            pendingOpeningId = entry.id.takeIf { entry.startAtOpening }
            activeConversationId = entry.id
            characterLibraryViewModel.consumeOpenConversation()
            surface = AppSurface.CHAT
        }
    }
    LaunchedEffect(libraryState.selectedCharacterId, libraryState.importing) {
        if (
            surface == AppSurface.CHARACTER_LIBRARY &&
            !libraryState.importing &&
            libraryState.selectedCharacterId != null
        ) {
            detailCharacterId = libraryState.selectedCharacterId
            surface = AppSurface.CHARACTER_DETAIL
        }
    }
    val selectedCharacter = libraryState.characters.firstOrNull { it.id == detailCharacterId } ?: libraryState.selectedCharacter
    val displayedSurface = if (libraryState.initialLoading) surface else if (surface == AppSurface.CHAT && activeConversationId == null) {
        AppSurface.CONVERSATIONS
    } else selectAppSurface(surface, selectedCharacter != null)
    fun navigateHome(target: AppSurface) {
        characterLibraryViewModel.selectCharacter(null)
        detailCharacterId = null
        surface = target
    }
    val modelEditorOpen = if (displayedSurface == AppSurface.MODELS) {
        val modelState by connectionsViewModel().uiState.collectAsState()
        modelState.editor != null
    } else false
    BackHandler(enabled = displayedSurface in homeTabs && displayedSurface != AppSurface.CONVERSATIONS && !modelEditorOpen) {
        navigateHome(AppSurface.CONVERSATIONS)
    }
    LaunchedEffect(displayedSurface) {
        if (surface != displayedSurface) surface = displayedSurface
    }

    StorybookStartup(loading = libraryState.initialLoading) {
        HomeScaffold(displayedSurface, showNavigation = !modelEditorOpen, onNavigate = ::navigateHome) {
            screenState.SaveableStateProvider(displayedSurface.name) {
                when (displayedSurface) {
                    AppSurface.CONVERSATIONS -> ConversationLibraryScreen(
                        libraryState, libraryState::avatarPath, characterLibraryViewModel::openConversation,
                        onOpenCharacters = { navigateHome(AppSurface.CHARACTER_LIBRARY) },
                        onRename = { renameId = it },
                        generatingId = generatingId,
                    )
                    AppSurface.MY -> MyScreen(libraryState.persona, ::openPersona, ::openPresets, ::openWorldBooks,
                        libraryState.showChatAvatars, characterLibraryViewModel::setShowChatAvatars, appearance, saveAppearance,
                        onOpenRewritePrompt = { surface = AppSurface.REWRITE_PROMPT }, notifications = notifications, storage = storage,
                        onPlaymate = if (playmates == null) null else ({ surface = AppSurface.PLAYMATE }))
                    AppSurface.PLAYMATE -> {
                        val models by connectionsViewModel().uiState.collectAsState()
                        PlaymateSettingsRoute(requireNotNull(playmates)(), libraryState, models.connections) {
                            surface = AppSurface.MY
                        }
                    }
                    AppSurface.REWRITE_PROMPT -> RewritePromptScreen(
                        read = characterLibraryViewModel::readRewritePrompt,
                        save = characterLibraryViewModel::setRewritePrompt,
                        onBack = { surface = AppSurface.MY },
                    )
                    AppSurface.MODELS -> ModelConnectionsRoute(viewModel = connectionsViewModel())
                    AppSurface.CHARACTER_LIBRARY -> CharacterLibraryRoute(
                        state = libraryState,
                        viewModel = characterLibraryViewModel,
                        onSelectCharacter = { characterId ->
                            characterLibraryViewModel.selectCharacter(characterId)
                            detailCharacterId = characterId
                            surface = AppSurface.CHARACTER_DETAIL
                        },
                    )
                    AppSurface.CHARACTER_DETAIL -> {
                        val character = selectedCharacter
                        if (character != null) {
                            CharacterDetailScreen(
                                character = character,
                                conversations = libraryState.conversationsFor(character.id),
                                generatingId = generatingId,
                                avatarPath = libraryState.avatarPath(character.id),
                                coverMenu = {
                                    CharacterCoverMenu(character.id, character.name, libraryState.covers[character.id] ?: CharacterCover(),
                                        onReplace = { openImage -> characterLibraryViewModel.replaceCover(character.id, openImage) },
                                        onSelect = { custom -> characterLibraryViewModel.selectCover(character.id, custom) })
                                },
                                onBack = {
                                    navigateHome(AppSurface.CHARACTER_LIBRARY)
                                },
                                onNewConversation = { characterLibraryViewModel.createConversation(character.id) },
                                onOpenConversation = characterLibraryViewModel::openConversation,
                                importing = libraryState.busy,
                                onReadWorldBooks = { surface = AppSurface.CHARACTER_WORLD_BOOKS },
                                onOpenResources = { surface = AppSurface.CHARACTER_RESOURCES },
                                message = libraryState.message,
                            )
                        }
                    }
                    AppSurface.CHARACTER_WORLD_BOOKS -> selectedCharacter?.let { character ->
                        WorldBookReaderScreen(character, worldBookRepository?.invoke(), onBack = { surface = AppSurface.CHARACTER_DETAIL })
                    }
                    AppSurface.CHARACTER_RESOURCES -> selectedCharacter?.let { character ->
                        LaunchedEffect(character.id) { characterLibraryViewModel.loadImages(character.id) }
                        io.github.zvensmoluya.tavernplayer.characters.CharacterResourcesScreen(
                            state = libraryState.imageStates[character.id],
                            working = character.id in libraryState.imageWorkingIds,
                            error = libraryState.imageErrors[character.id],
                            onPrepare = { characterLibraryViewModel.prepareImages(character.id) },
                            onCancel = { characterLibraryViewModel.cancelImages(character.id) },
                            onReload = { characterLibraryViewModel.loadImages(character.id) },
                            resolvePath = { characterLibraryViewModel.imagePath(character.id, it) },
                            onBack = { surface = AppSurface.CHARACTER_DETAIL },
                        )
                    }
                    AppSurface.CHAT -> OpenedConversation(
                        conversationId = requireNotNull(activeConversationId),
                        startAtOpening = pendingOpeningId == activeConversationId,
                        onOpeningShown = { pendingOpeningId = null },
                        summaries = libraryState.conversations, anchor = chatAnchor,
                        onVisit = { id, target, from -> visitChat(id, target, from, false) },
                        onCreated = { id, from, focus -> visitChat(id, null, from, focus) },
                        focusInput = focusInput, onFocused = { focusInput = false },
                        viewModel = chatViewModel(),
                        playmate = playmates?.let { provider ->
                            { state -> PlaymateLauncher(provider(), libraryState, state) }
                        },
                        presetViewModel = presetViewModel,
                        showChatAvatars = libraryState.showChatAvatars,
                        readRewritePrompt = characterLibraryViewModel::readRewritePrompt,
                        onRename = { renameId = activeConversationId },
                        onBack = {
                            focusInput = false
                            if (chatTrail.isEmpty()) { activeConversationId = null; surface = returnFromChat }
                            else {
                                activeConversationId = chatTrail[chatTrail.lastIndex - 1]
                                chatAnchor = chatTrail.last()
                                chatTrail = ArrayList(chatTrail.dropLast(2))
                            }
                        },
                        onOpenModels = ::openModels,
                        onOpenPresets = ::openPresets,
                        worldBookLibrary = worldBookRepository?.invoke(),
                    )
                    AppSurface.MODEL_CONFIGURATION -> ModelConnectionsRoute(
                        viewModel = connectionsViewModel(),
                        onBackToChat = { surface = returnFromModels },
                    )
                    AppSurface.PRESET_CENTER -> PresetRoute(
                        viewModel = presetViewModel(),
                        onBack = {
                            presetViewModel().cancelEditor()
                            surface = returnFromPresets
                        },
                    )
                    AppSurface.GLOBAL_WORLD_BOOKS -> worldBookRepository?.let {
                        io.github.zvensmoluya.tavernplayer.worldbooks.WorldBookLibraryScreen(it(), onBack = { surface = returnFromWorldBooks })
                    }
                    AppSurface.PERSONA -> PersonaRoute(
                        viewModel = personaViewModel(),
                        onBack = {
                            personaViewModel().cancelEditing()
                            surface = returnFromPersona
                        },
                    )
                }
            }
        }
    }
    libraryState.conversations.firstOrNull { it.id == renameId }?.let { summary ->
        val name = libraryState.characters.firstOrNull { it.id == summary.assetId }?.name ?: "已保存的角色"
        ConversationTitleDialog(summary.id, summary.displayTitle(name), characterLibraryViewModel::titleSuggestions,
            characterLibraryViewModel::renameConversation, onDismiss = { renameId = null })
    }
}

internal enum class AppSurface {
    CONVERSATIONS,
    MODELS,
    MY,
    CHARACTER_LIBRARY,
    CHARACTER_DETAIL,
    CHARACTER_WORLD_BOOKS,
    CHARACTER_RESOURCES,
    CHAT,
    MODEL_CONFIGURATION,
    PRESET_CENTER,
    GLOBAL_WORLD_BOOKS,
    REWRITE_PROMPT,
    PLAYMATE,
    PERSONA,
}

internal fun selectAppSurface(
    requested: AppSurface,
    hasSelectedCharacter: Boolean,
): AppSurface = when {
    requested == AppSurface.CHARACTER_DETAIL && !hasSelectedCharacter -> AppSurface.CHARACTER_LIBRARY
    requested == AppSurface.CHARACTER_WORLD_BOOKS && !hasSelectedCharacter -> AppSurface.CHARACTER_LIBRARY
    requested == AppSurface.CHARACTER_RESOURCES && !hasSelectedCharacter -> AppSurface.CHARACTER_LIBRARY
    else -> requested
}

/** Never show the previous conversation (or demo content) while a different record is opening. */
@Composable
private fun OpenedConversation(
    conversationId: String,
    startAtOpening: Boolean,
    onOpeningShown: () -> Unit,
    summaries: List<ConversationSummary>,
    anchor: String?,
    onVisit: (String, String, String) -> Unit,
    onCreated: (String, String, Boolean) -> Unit,
    focusInput: Boolean,
    onFocused: () -> Unit,
    viewModel: ChatViewModel,
    playmate: (@Composable (ChatUiState) -> Unit)?,
    presetViewModel: () -> PresetViewModel,
    showChatAvatars: Boolean,
    readRewritePrompt: suspend () -> String,
    onRename: () -> Unit,
    onBack: () -> Unit,
    onOpenModels: () -> Unit,
    onOpenPresets: () -> Unit,
    worldBookLibrary: io.github.zvensmoluya.tavernplayer.worldbooks.WorldBookRepository?,
) {
    val state by viewModel.uiState.collectAsState()
    var requested by remember(conversationId) { mutableStateOf(false) }
    val created by viewModel.createdBranch.collectAsState()
    LaunchedEffect(conversationId, created) {
        val branch = viewModel.createdBranch.value
        if (branch != null) {
            viewModel.consumeBranch(branch)
            if (branch.parent == conversationId) {
                onCreated(branch.child, branch.turn, branch.focusInput)
                return@LaunchedEffect
            }
        }
        if (viewModel.uiState.value.conversationId != conversationId) viewModel.loadConversation(conversationId)
        requested = true
    }
    if (state.conversationId == conversationId && !state.loadingConversation) {
        // Consume the entry once. Returning from settings or recreating the Activity resumes this chat.
        val opening = remember(conversationId) { startAtOpening }
        LaunchedEffect(conversationId) { if (opening) onOpeningShown() }
        val entries by viewModel.replies.replyEntries.collectAsState()
        val replyEntry = entries[conversationId]
        DisposableEffect(viewModel, conversationId) {
            viewModel.replies.showConversation(conversationId)
            onDispose { viewModel.replies.leaveConversation(conversationId) }
        }
        val links = remember(summaries, conversationId, anchor, state.character.name, replyEntry) {
            val current = summaries.find { it.id == conversationId }
            val parent = current?.branch?.parentId?.let { id -> summaries.find { it.id == id } }
            BranchLinks(current, parent?.displayTitle(state.character.name), summaries.filter { it.branch?.parentId == conversationId }, anchor, replyEntry)
        }
        ChatRoute(viewModel, presetViewModel(), links = links, onVisit = onVisit,
            playmate = { playmate?.invoke(state) },
            readRewritePrompt = readRewritePrompt,
            focusInput = focusInput, onFocused = onFocused, startAtOpening = opening,
            conversationTitle = links.current?.displayTitle(state.character.name) ?: state.character.name,
            onBack = onBack, onOpenModels = onOpenModels, onOpenPresets = onOpenPresets, onRename = onRename,
            worldBookLibrary = worldBookLibrary, showChatAvatars = showChatAvatars)
    } else {
        BackHandler { if (!state.loadingConversation) onBack() }
        Column(Modifier.fillMaxSize().safeDrawingPadding().padding(24.dp),
            verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
            if (!requested || state.loadingConversation || created?.parent == conversationId) {
                CircularProgressIndicator()
                Spacer(Modifier.height(16.dp))
                Text("正在打开对话…")
            } else {
                Text(state.message ?: "无法打开这场对话，请重试")
                Button(onClick = { viewModel.loadConversation(conversationId) }) { Text("重试") }
                TextButton(onClick = onBack) { Text("返回") }
            }
        }
    }
}
