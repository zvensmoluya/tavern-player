package io.github.zvensmoluya.tavernplayer.playmate

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.zvensmoluya.tavernplayer.R
import io.github.zvensmoluya.tavernplayer.conversation.GenerationContextScreen
import io.github.zvensmoluya.tavernplayer.conversation.GenerationTraceState
import io.github.zvensmoluya.tavernplayer.conversation.SafeMarkdownText
import io.github.zvensmoluya.tavernplayer.ui.CharacterPortrait
import io.github.zvensmoluya.tavernplayer.ui.PlayerIcon
import io.github.zvensmoluya.tavernplayer.ui.PlayerSymbol
import io.github.zvensmoluya.tavernplayer.ui.ScrollableBottomSheet

@Composable
internal fun PlaymateAvatar(character: PlaymateOption, modifier: Modifier) {
    val circle = modifier.clip(CircleShape)
    when {
        character.id.isEmpty() -> Image(painterResource(R.mipmap.ic_launcher_artwork), null, circle,
            contentScale = ContentScale.Crop)
        character.avatarPath != null -> CharacterPortrait(character.avatarPath, character.name, circle)
        else -> Box(circle.background(MaterialTheme.colorScheme.primaryContainer), contentAlignment = Alignment.Center) {
            Text(character.name.take(1), color = MaterialTheme.colorScheme.onPrimaryContainer, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
internal fun PlaymateButton(character: PlaymateOption, running: Boolean, unread: Boolean, onClick: () -> Unit) {
    IconButton(onClick = onClick, modifier = Modifier.testTag("openPlaymate").semantics {
        contentDescription = "打开玩伴，${character.name}"
        if (running) stateDescription = "正在回复" else if (unread) stateDescription = "有新回复"
    }) {
        Box(contentAlignment = Alignment.Center) {
            PlaymateAvatar(character, Modifier.size(34.dp))
            if (running) CircularProgressIndicator(Modifier.size(40.dp), strokeWidth = 2.dp)
            else if (unread) Badge(Modifier.align(Alignment.TopEnd), containerColor = MaterialTheme.colorScheme.primary)
        }
    }
}

@Composable
internal fun PlaymateSheet(
    character: PlaymateOption,
    settings: PlaymateSettings,
    modelName: String,
    presetName: String,
    lines: List<PlaymateLine>,
    running: Boolean,
    ready: Boolean,
    error: String?,
    entries: List<PlaymateEntry>,
    shared: Set<String>,
    draft: String,
    onDraft: (String) -> Unit,
    onSend: (String) -> Unit,
    onStop: () -> Unit,
    onClear: () -> Unit,
    onShare: (Set<String>) -> Unit,
    onSettings: () -> Unit,
    onDismiss: () -> Unit,
    onRetrySave: (() -> Unit)? = null,
    onShortcut: (String) -> Unit = onSend,
    trace: GenerationTraceState? = null,
) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    var books by rememberSaveable(character.id) { mutableStateOf(false) }
    var confirmClear by rememberSaveable(character.id) { mutableStateOf(false) }
    var contextOpen by rememberSaveable(character.id, trace != null) { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    val canWrite = ready && onRetrySave == null
    LaunchedEffect(canWrite) {
        if (!canWrite) { books = false; confirmClear = false }
    }
    ScrollableBottomSheet(onDismissRequest = onDismiss, containerColor = colors.surface) {
        // 控制内容高度，避免半展开时把底部输入栏留在屏幕外。
        BoxWithConstraints {
            val keyboard = WindowInsets.ime.getBottom(LocalDensity.current) > 0
            val compact = maxHeight < 340.dp
            val mayExpand = maxHeight > 540.dp && !keyboard
            Column(Modifier.fillMaxWidth().fillMaxHeight(if (!mayExpand || expanded) 1f else .65f)
                .padding(bottom = 8.dp).testTag("playmateSheet")) {
                ChatHeading(character, modelName, presetName, onSettings, onDismiss,
                    mayExpand, expanded, onExpand = { expanded = !expanded },
                    hasContext = trace != null, onContext = { contextOpen = true },
                    canClear = canWrite && (lines.isNotEmpty() || trace != null) && !running, onClear = { confirmClear = true })
                Row(
                    Modifier.fillMaxWidth().testTag("playmateBooks").clickable(enabled = canWrite) { books = true }
                        .heightIn(min = 44.dp).padding(horizontal = 18.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    PlayerIcon(PlayerSymbol.BOOK, modifier = Modifier.size(18.dp))
                    Text("${settings.readingRange()} · 角色世界书 ${shared.size} 条",
                        style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant,
                        maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    PlayerIcon(PlayerSymbol.CHEVRON, modifier = Modifier.size(16.dp))
                }
                HorizontalDivider(color = colors.outlineVariant)
                key(character.id) {
                    ChatTranscript(character.name, lines, ready, running, error, Modifier.weight(1f).fillMaxWidth())
                }
                if (onRetrySave != null) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("玩伴聊天尚未保存", Modifier.weight(1f), color = colors.error, style = MaterialTheme.typography.bodyMedium)
                        TextButton(onClick = onRetrySave, modifier = Modifier.testTag("playmateRetrySave")) { Text("重试保存") }
                    }
                } else if (!compact && !running) {
                    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 14.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(settings.shareShortcut, settings.adviceShortcut).forEachIndexed { index, shortcut ->
                            SuggestionChip(onClick = { onShortcut(shortcut) }, enabled = ready && shortcut.isNotBlank(),
                                modifier = Modifier.testTag("playmateShortcut$index"), label = { Text(shortcut) })
                        }
                    }
                }
                Row(Modifier.padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(value = draft, onValueChange = onDraft,
                        modifier = Modifier.weight(1f).testTag("playmateInput"), enabled = ready,
                        placeholder = { Text("跟${character.name}聊聊", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        shape = MaterialTheme.shapes.medium, maxLines = if (compact) 1 else 4)
                    if (running) OutlinedButton(onClick = onStop, modifier = Modifier.testTag("playmateStop"),
                        shape = MaterialTheme.shapes.medium, contentPadding = PaddingValues(horizontal = 16.dp)) {
                        Text("停止")
                    } else Button(onClick = { onSend(draft) }, enabled = canWrite && draft.isNotBlank(),
                        modifier = Modifier.testTag("playmateSend"), shape = MaterialTheme.shapes.medium,
                        contentPadding = PaddingValues(horizontal = 16.dp)) {
                        Text("发送")
                    }
                }
            }
        }
        if (books) ShareEntries(entries, shared, { onShare(it); books = false }, { books = false })
        if (contextOpen && trace != null) {
            GenerationContextScreen(trace, null, { null }, onDismiss = { contextOpen = false }, playmate = true)
        }
        if (confirmClear) AlertDialog(
            onDismissRequest = { confirmClear = false }, title = { Text("清空玩伴聊天？") },
            text = { Text("将清空本场对话中和${character.name}的聊天记录、草稿和上一次玩伴请求，保留主剧情和已分享的条目。此操作无法撤销。") },
            dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("取消") } },
            confirmButton = {
                TextButton(onClick = { confirmClear = false; onClear() }, enabled = canWrite && !running,
                    modifier = Modifier.testTag("confirmClearPlaymate")) { Text("清空", color = colors.error) }
            },
        )
    }
}

@Composable
private fun ChatHeading(
    character: PlaymateOption, modelName: String, presetName: String, onSettings: () -> Unit, onDismiss: () -> Unit,
    mayExpand: Boolean, expanded: Boolean, onExpand: () -> Unit, canClear: Boolean, onClear: () -> Unit,
    hasContext: Boolean, onContext: () -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(start = 14.dp, end = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).clickable(onClickLabel = "玩伴设置", onClick = onSettings).heightIn(min = 48.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            PlaymateAvatar(character, Modifier.size(38.dp))
            Column(Modifier.weight(1f)) {
                Text(character.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text("$modelName · $presetName", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        if (mayExpand) IconButton(onClick = onExpand) {
            if (expanded) PlayerIcon(PlayerSymbol.CHEVRON, "收起玩伴聊天", Modifier.rotate(90f))
            else PlayerIcon(PlayerSymbol.EXPAND, "展开玩伴聊天")
        }
        Box {
            IconButton(onClick = { menu = true }, modifier = Modifier.testTag("playmateMore")) {
                PlayerIcon(PlayerSymbol.MORE, "玩伴选项")
            }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(text = { Text("玩伴设置") }, onClick = { menu = false; onSettings() })
                DropdownMenuItem(text = { Text("玩伴上下文") }, enabled = hasContext, onClick = { menu = false; onContext() })
                DropdownMenuItem(text = { Text("清空玩伴聊天") }, enabled = canClear, onClick = { menu = false; onClear() })
            }
        }
        IconButton(onClick = onDismiss) { PlayerIcon(PlayerSymbol.CLOSE, "关闭玩伴聊天") }
    }
}

@Composable
private fun ChatTranscript(name: String, lines: List<PlaymateLine>, ready: Boolean, running: Boolean, error: String?, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    val waiting = running && lines.lastOrNull()?.user != false
    val list = rememberLazyListState()
    // 新的一条从开头读。流式追加文字不改变位置，方便随时回看和选字。
    LaunchedEffect(lines.size, waiting, error) {
        if (error != null || waiting) list.scrollToItem(lines.size)
        else if (lines.isNotEmpty()) list.scrollToItem(lines.lastIndex)
    }
    if (ready && !running && lines.isEmpty() && error == null) {
        Box(modifier.padding(horizontal = 24.dp), contentAlignment = Alignment.Center) {
            Text("和${name}聊聊刚才的剧情吧", color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
        }
        return
    }
    LazyColumn(modifier.testTag("playmateTranscript"), state = list, contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        items(lines.size) { index ->
            val line = lines[index]
            if (line.text.isNotEmpty()) {
                SelectionContainer {
                    if (line.user) Row(Modifier.fillMaxWidth().padding(start = 36.dp), horizontalArrangement = Arrangement.End) {
                        Text(line.text, Modifier.background(colors.surfaceContainerHigh, MaterialTheme.shapes.medium)
                            .padding(horizontal = 14.dp, vertical = 9.dp))
                    } else SafeMarkdownText(line.text)
                }
            }
        }
        if (error != null) item { Text(error, color = colors.error) }
        else if (!ready || waiting) item {
            Text(if (!ready) "正在读取聊天…" else "$name 正在回复…",
                color = colors.primary, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
private fun ShareEntries(entries: List<PlaymateEntry>, shared: Set<String>, onDone: (Set<String>) -> Unit, onClose: () -> Unit) {
    var selected by rememberSaveable(shared) { mutableStateOf(shared.toSet()) }
    var query by rememberSaveable { mutableStateOf("") }
    var preview by rememberSaveable { mutableStateOf<String?>(null) }
    val filtered = remember(entries, query) {
        val q = query.trim()
        if (q.isEmpty()) entries else entries.filter { it.title.contains(q, true) || it.text.contains(q, true) }
    }
    ScrollableBottomSheet(onDismissRequest = onClose, containerColor = MaterialTheme.colorScheme.surface) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("分享角色世界书", style = MaterialTheme.typography.titleLarge)
            Text("选中的内容会随下次聊天发给玩伴模型。取消分享后，之前聊过的内容仍保留在记录里。",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (entries.isNotEmpty()) {
                OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth(), singleLine = true,
                    placeholder = { Text("搜索标题或正文") }, leadingIcon = { PlayerIcon(PlayerSymbol.SEARCH) })
            }
            LazyColumn(Modifier.weight(1f, fill = false).testTag("playmateEntries")) {
                if (filtered.isEmpty()) item { Text(if (entries.isEmpty()) "没有可分享的条目" else "没有匹配的条目") }
                items(filtered.size, key = { filtered[it].id }) { index ->
                    val entry = filtered[index]
                    val checked = entry.id in selected
                    Row(Modifier.fillMaxWidth().testTag("share-${entry.id}").toggleable(checked, role = Role.Checkbox) {
                        selected = if (it) selected + entry.id else selected - entry.id
                    }.padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Checkbox(checked, onCheckedChange = null)
                        Column(Modifier.weight(1f)) {
                            Text(entry.title, style = MaterialTheme.typography.titleSmall)
                            Text(entry.text, style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                        IconButton(onClick = { preview = entry.id }) {
                            PlayerIcon(PlayerSymbol.EXPAND, "查看全文，${entry.title}", Modifier.size(18.dp))
                        }
                    }
                }
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                val compact = Modifier.defaultMinSize(minWidth = 48.dp)
                Row(Modifier.weight(1f).horizontalScroll(rememberScrollState())) {
                    TextButton(onClick = { selected = selected + filtered.map { it.id } }, enabled = filtered.isNotEmpty(), modifier = compact) {
                        Text(if (query.isBlank()) "全选" else "全选结果")
                    }
                    TextButton(onClick = { selected = emptySet() }, enabled = selected.isNotEmpty(), modifier = compact) { Text("清空") }
                }
                TextButton(onClick = onClose, modifier = compact) { Text("取消") }
                Button(onClick = { onDone(selected) }, modifier = Modifier.testTag("applyPlaymateBooks"),
                    contentPadding = PaddingValues(horizontal = 12.dp)) {
                    Text("完成 (${selected.size})")
                }
            }
            entries.find { it.id == preview }?.let { entry ->
                AlertDialog(
                    onDismissRequest = { preview = null },
                    title = { Text(entry.title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                    text = { Text(entry.text, Modifier.verticalScroll(rememberScrollState())) },
                    confirmButton = { TextButton(onClick = { preview = null }) { Text("返回") } },
                )
            }
        }
    }
}
