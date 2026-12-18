package io.github.zvensmoluya.tavernplayer.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.zvensmoluya.tavernplayer.characters.CharacterLibraryUiState
import io.github.zvensmoluya.tavernplayer.conversation.DEFAULT_REWRITE_PROMPT
import io.github.zvensmoluya.tavernplayer.conversation.Persona
import io.github.zvensmoluya.tavernplayer.conversation.sanitizeCardText
import io.github.zvensmoluya.tavernplayer.ui.*
import io.github.zvensmoluya.tavernplayer.ui.theme.ReadingAppearance
import io.github.zvensmoluya.tavernplayer.ui.theme.ReadingThemeSheet
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal val homeTabs = listOf(AppSurface.CONVERSATIONS, AppSurface.CHARACTER_LIBRARY, AppSurface.MODELS, AppSurface.MY)

@Composable
internal fun HomeScaffold(surface: AppSurface, showNavigation: Boolean = true, onNavigate: (AppSurface) -> Unit, content: @Composable () -> Unit) {
    Scaffold(contentWindowInsets = WindowInsets(0), bottomBar = {
        if (showNavigation && surface in homeTabs) {
            Column(Modifier.testTag("homeNavigation")) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
                NavigationBar(containerColor = MaterialTheme.colorScheme.background, tonalElevation = 0.dp) {
                    homeTabs.forEach { tab ->
                        val (label, icon) = when (tab) {
                            AppSurface.CONVERSATIONS -> "对话" to PlayerSymbol.CHAT
                            AppSurface.CHARACTER_LIBRARY -> "角色" to PlayerSymbol.CHARACTERS
                            AppSurface.MODELS -> "模型" to PlayerSymbol.MODEL
                            else -> "我的" to PlayerSymbol.PERSON
                        }
                        NavigationBarItem(selected = surface == tab, onClick = { onNavigate(tab) },
                            icon = { PlayerIcon(icon) }, label = { Text(label) },
                            colors = NavigationBarItemDefaults.colors(
                                indicatorColor = MaterialTheme.colorScheme.primaryContainer,
                                selectedIconColor = MaterialTheme.colorScheme.primary,
                                selectedTextColor = MaterialTheme.colorScheme.primary,
                            ),
                            modifier = Modifier.testTag("tab-${tab.name}"))
                    }
                }
            }
        }
    }) { padding ->
        Box(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)) { content() }
    }
}

@Composable
internal fun ConversationLibraryScreen(
    state: CharacterLibraryUiState,
    avatarPath: (String) -> String?,
    onOpenConversation: (String) -> Unit,
    onOpenCharacters: () -> Unit,
    onRename: (String) -> Unit = {},
    generatingId: String? = null,
) {
    val characters = remember(state.characters) { state.characters.associateBy { it.id } }
    // Do not group by character: one row is one independently saved story.
    val byId = remember(state.conversations) { state.conversations.associateBy { it.id } }
    val conversations = remember(state.conversations) {
        state.conversations.sortedWith(compareByDescending<io.github.zvensmoluya.tavernplayer.conversation.storage.ConversationSummary> { it.updatedAtEpochMillis }.thenBy { it.id })
    }
    Scaffold(topBar = {
        Column {
            LibraryHeader("对话", if (conversations.isEmpty()) "从一次相遇开始" else "${conversations.size} 场对话 · 继续上次的故事") {
                IconButton(onClick = onOpenCharacters) { PlayerIcon(PlayerSymbol.ADD, "选择角色开始新对话") }
            }
            if (state.openingConversation) LinearProgressIndicator(Modifier.fillMaxWidth())
            state.message?.let { Text(it, Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 8.dp).testTag("conversationNotice"),
                color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
    }) { padding ->
        LazyColumn(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).testTag("conversationList"),
            contentPadding = PaddingValues(bottom = 24.dp)) {
            if (conversations.isEmpty()) item {
                LibraryEmptyState(PlayerSymbol.CHAT, "还没有对话", "选一位角色，开启故事。之后都可以在这里接着聊。") {
                    Button(onClick = onOpenCharacters) { Text("去看看角色") }
                }
            }
            items(conversations, key = { it.id }) { conversation ->
                val character = characters[conversation.assetId]
                val name = character?.name ?: "已保存的角色"
                val preview = remember(conversation.preview) {
                    sanitizeCardText(conversation.preview).replace(Regex("\\s+"), " ").trim().ifBlank { "打开查看对话" }
                }
                Row(Modifier.fillMaxWidth().testTag("recent-${conversation.id}")
                    .clickable(enabled = !state.busy) { onOpenConversation(conversation.id) }
                    .padding(horizontal = 20.dp, vertical = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
                    CharacterPortrait(avatarPath(conversation.assetId), name, Modifier.size(58.dp))
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        Text(conversation.displayTitle(name), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        val generating = generatingId == conversation.id
                        Text(if (generating) "正在生成回复…" else preview, style = MaterialTheme.typography.bodyMedium,
                            color = if (generating) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2, overflow = TextOverflow.Ellipsis)
                        val count = "${conversation.turnCount} 条消息"
                        val root = conversation.branch?.rootId?.let(byId::get)
                        Text(if (root != null) "$name · ${root.displayTitle(name)}" else if (conversation.title == null) count else "$name · 第 ${conversation.number} 场 · $count",
                            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    Column(horizontalAlignment = Alignment.End) {
                        Text(conversationTime(conversation.updatedAtEpochMillis), style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        IconButton(onClick = { onRename(conversation.id) }, modifier = Modifier.testTag("rename-${conversation.id}")) {
                            PlayerIcon(PlayerSymbol.EDIT, "更换对话名", Modifier.size(18.dp))
                        }
                    }
                }
                HorizontalDivider(Modifier.padding(start = 92.dp, end = 20.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
            }
        }
    }
}

@Composable
internal fun MyScreen(persona: Persona, onOpenPersona: () -> Unit, onOpenPresets: () -> Unit, onOpenWorldBooks: () -> Unit,
    showChatAvatars: Boolean, onShowChatAvatars: (Boolean) -> Unit,
    appearance: ReadingAppearance, saveAppearance: suspend (ReadingAppearance) -> Unit,
    readRewritePrompt: suspend () -> String, saveRewritePrompt: suspend (String) -> Unit,
    notifications: ReplyNotifications? = null) {
    var showTheme by rememberSaveable { mutableStateOf(false) }
    var showRewritePrompt by rememberSaveable { mutableStateOf(false) }
    Scaffold(topBar = { LibraryHeader("我的", "你的身份与故事偏好") }) { padding ->
        LazyColumn(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding),
            contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)) {
            item {
                Card(onClick = onOpenPersona, modifier = Modifier.fillMaxWidth().testTag("openPersona"),
                    shape = RoundedCornerShape(22.dp), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)) {
                    Row(Modifier.padding(20.dp), horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
                        io.github.zvensmoluya.tavernplayer.personas.PersonaAvatar(persona.avatar, persona.name, Modifier.size(60.dp))
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(persona.name, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold,
                                maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Text("编辑我的身份", style = MaterialTheme.typography.bodyMedium)
                        }
                        PlayerIcon(PlayerSymbol.CHEVRON)
                    }
                }
            }
            item {
                SettingsEntry("预设", "管理写作指导与生成偏好", PlayerSymbol.PRESET, "openPresetsFromMy", onOpenPresets)
            }
            item {
                SettingsEntry("世界书库", "管理可以跨角色使用的世界书", PlayerSymbol.BOOK, "openGlobalWorldBooks", onOpenWorldBooks)
            }
            item {
                SettingsEntry("重写提示词", "设置所有对话共用的重写要求", PlayerSymbol.EDIT, "openRewritePrompt") { showRewritePrompt = true }
            }
            item {
                SettingsEntry("主题配色", appearance.theme.title, PlayerSymbol.THEME, "openReadingTheme") { showTheme = true }
            }
            item {
                Row(Modifier.fillMaxWidth().toggleable(value = showChatAvatars, role = Role.Switch,
                    onValueChange = onShowChatAvatars).padding(horizontal = 18.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text("显示聊天头像", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    Switch(checked = showChatAvatars, onCheckedChange = null)
                }
            }
            if (notifications != null) item { ReplyNotificationSetting(notifications) }
            item { Text("Tavern Player", Modifier.fillMaxWidth().padding(top = 24.dp),
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
    }
    if (showTheme) ReadingThemeSheet(appearance, saveAppearance, onDismiss = { showTheme = false })
    if (showRewritePrompt) RewritePromptDialog(readRewritePrompt, saveRewritePrompt) { showRewritePrompt = false }
}

@Composable
private fun RewritePromptDialog(read: suspend () -> String, save: suspend (String) -> Unit, onDismiss: () -> Unit) {
    var draft by rememberSaveable { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) {
        if (draft == null) try {
            draft = read()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            error = "读取失败，请关闭后重试。"
        }
    }
    AlertDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        title = { Text("重写提示词") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("仅在重写时使用。原稿会自动附上，每次还可以单独补充修改要求。")
                val value = draft
                OutlinedTextField(
                    value = value.orEmpty(), onValueChange = { draft = it; error = null },
                    modifier = Modifier.fillMaxWidth().testTag("rewritePromptInput"),
                    enabled = value != null && !saving, isError = value?.isBlank() == true, minLines = 5, maxLines = 10,
                )
                if (value?.isBlank() == true) Text("请填写提示词或恢复默认。", color = MaterialTheme.colorScheme.error)
                TextButton(onClick = { draft = DEFAULT_REWRITE_PROMPT; error = null },
                    enabled = value != null && !saving && value != DEFAULT_REWRITE_PROMPT) { Text("恢复默认") }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !saving) { Text("取消") } },
        confirmButton = {
            TextButton(enabled = !saving && !draft.isNullOrBlank(), onClick = {
                val prompt = draft ?: return@TextButton
                saving = true
                scope.launch {
                    try {
                        save(prompt)
                        onDismiss()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        error = "保存失败，请重试。"
                    } finally {
                        saving = false
                    }
                }
            }) { Text(if (saving) "正在保存…" else "保存") }
        },
    )
}

@Composable
private fun ReplyNotificationSetting(notifications: ReplyNotifications) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var allowed by remember { mutableStateOf(notifications.allowed()) }
    var denied by rememberSaveable { mutableStateOf(false) }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) allowed = notifications.allowed()
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        allowed = notifications.allowed()
        denied = !granted
        if (granted) notifications.enable(true)
    }
    val checked = notifications.enabled && allowed
    Row(Modifier.fillMaxWidth().testTag("backgroundReplyNotifications")
        .toggleable(value = checked, role = Role.Switch, onValueChange = { enable ->
            when {
                !enable -> notifications.enable(false)
                Build.VERSION.SDK_INT >= 33 && !denied &&
                    context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED ->
                    permission.launch(Manifest.permission.POST_NOTIFICATIONS)
                !allowed -> context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
                else -> notifications.enable(true)
            }
        }).padding(horizontal = 18.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("后台回复通知", style = MaterialTheme.typography.titleMedium)
            Text(if (!allowed && (denied || notifications.enabled)) "通知已被系统关闭，点此打开设置"
                else "仅在后台提醒，不显示角色名和对话内容", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, onCheckedChange = null)
    }
}

@Composable
private fun SettingsEntry(title: String, subtitle: String, symbol: PlayerSymbol, tag: String, onClick: () -> Unit) {
    Surface(onClick = onClick, modifier = Modifier.fillMaxWidth().testTag(tag), shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surface, contentColor = MaterialTheme.colorScheme.onSurface) {
        Row(Modifier.padding(18.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            PlayerIcon(symbol)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            PlayerIcon(PlayerSymbol.CHEVRON)
        }
    }
}

private fun conversationTime(time: Long): String {
    val date = Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault())
    val today = java.time.LocalDate.now()
    return when (date.toLocalDate()) {
        today -> date.format(DateTimeFormatter.ofPattern("HH:mm"))
        today.minusDays(1) -> "昨天"
        else -> date.format(DateTimeFormatter.ofPattern(if (date.year == today.year) "MM-dd" else "yyyy-MM-dd"))
    }
}
