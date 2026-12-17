package io.github.zvensmoluya.tavernplayer.characters

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.zvensmoluya.tavernplayer.content.CharacterAsset
import io.github.zvensmoluya.tavernplayer.content.WorldBookDefinition
import io.github.zvensmoluya.tavernplayer.content.WorldBookEntryDefinition
import io.github.zvensmoluya.tavernplayer.content.hasEjsSource
import io.github.zvensmoluya.tavernplayer.conversation.CharacterSetting
import io.github.zvensmoluya.tavernplayer.conversation.ConversationWorldBookState
import io.github.zvensmoluya.tavernplayer.conversation.WorldBookEntryMode
import io.github.zvensmoluya.tavernplayer.conversation.WorldBookInjectionStatus
import io.github.zvensmoluya.tavernplayer.conversation.entryMode
import io.github.zvensmoluya.tavernplayer.worldbooks.GlobalWorldBook
import io.github.zvensmoluya.tavernplayer.worldbooks.WorldBookRepository
import io.github.zvensmoluya.tavernplayer.worldbooks.displayTitle
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

@Composable
fun WorldBookReaderScreen(character: CharacterAsset, library: WorldBookRepository? = null,
    onBack: () -> Unit) = WorldBookReaderScreen(
    readerId = "character-${character.id}", characterName = character.name, books = character.worldBooks, onBack = onBack,
    characterSettings = character.readerSettings(),
    onStore = library?.let { repo -> { bookId, index -> repo.saveFromCharacter(character, bookId, index) } },
)

internal fun CharacterAsset.readerSettings() = readerSettings(description, personality, scenario)

internal fun readerSettings(description: String, personality: String, scenario: String) = mapOf(
    CharacterSetting.DESCRIPTION to description, CharacterSetting.PERSONALITY to personality, CharacterSetting.SCENARIO to scenario,
).filterValues { it.isNotBlank() }

/** 角色页与对话共用阅读器；玩家覆盖只在对话内开放。 */
@Composable
fun WorldBookReaderScreen(
    readerId: String,
    characterName: String,
    books: List<WorldBookDefinition>,
    onBack: () -> Unit,
    sessionState: ConversationWorldBookState? = null,
    busy: Boolean = false,
    global: Boolean = false,
    message: String? = null,
    lastInjections: Map<String, Map<String, WorldBookInjectionStatus>>? = null,
    onEntryMode: (String, String, WorldBookEntryMode?) -> Unit = { _, _, _ -> },
    onEntryContent: (String, String, String, () -> Unit) -> Unit = { _, _, _, _ -> },
    characterSettings: Map<CharacterSetting, String> = emptyMap(),
    onCharacterSetting: (CharacterSetting, String, () -> Unit) -> Unit = { _, _, _ -> },
    onStore: (suspend (String, Int?) -> GlobalWorldBook)? = null,
    library: WorldBookRepository? = null,
    onAddBook: (GlobalWorldBook, () -> Unit) -> Unit = { _, _ -> },
    onRemoveBook: (String) -> Unit = {},
) {
    ReaderSystemBars()
    var selectedKey by rememberSaveable(readerId) { mutableStateOf<String?>(null) }
    var editing by rememberSaveable(readerId) { mutableStateOf(false) }
    var draft by rememberSaveable(readerId) { mutableStateOf("") }
    var confirmDiscard by remember { mutableStateOf(false) }
    var usageVisible by remember { mutableStateOf(false) }
    val inChat = sessionState != null && !global
    var extensions by rememberSaveable(readerId) { mutableStateOf(false) }
    var picker by rememberSaveable(readerId) { mutableStateOf(false) }
    var removeId by rememberSaveable(readerId) { mutableStateOf<String?>(null) }
    val borrowed = sessionState?.borrowedBooks.orEmpty()
    val shownBooks = if (inChat && extensions) remember(borrowed) { borrowed.map { it.book } } else books
    val settings = if (inChat && extensions) emptyMap() else characterSettings
    val rows = remember(shownBooks, settings, sessionState) { readerEntries(shownBooks, settings, sessionState) }
    val sections = remember(rows) { rows.groupBy { (it.target as? ReaderTarget.BookEntry)?.bookId } }
    val listState = key(readerId, extensions) { rememberLazyListState() }
    val selectedIndex = rows.indexOfFirst { it.target.key == selectedKey }
    val selected = rows.getOrNull(selectedIndex)
    val bookEntry = selected?.target as? ReaderTarget.BookEntry
    val content = selected?.content.orEmpty()
    val isEditing = editing && selected != null
    val mode = selected?.mode.takeIf { sessionState != null }
    val select: (ReaderEntry) -> Unit = { row ->
        selectedKey = row.target.key
        editing = false
        usageVisible = false
    }
    val goBack: () -> Unit = {
        when {
            usageVisible -> usageVisible = false
            isEditing && busy -> Unit
            isEditing && draft != content -> confirmDiscard = true
            isEditing -> editing = false
            selected != null -> selectedKey = null
            else -> onBack()
        }
    }
    BackHandler(onBack = goBack)

    Scaffold(
        modifier = Modifier.fillMaxSize().testTag("worldBookReader"),
        containerColor = ReaderColors.Paper,
        contentColor = ReaderColors.Ink,
        topBar = {
            Column {
                ReaderTopBar(
                    title = if (isEditing) "修改正文" else if (global) characterName else "世界书",
                    subtitle = when {
                        global -> "世界书库"
                        inChat && selected != null -> if (extensions) "对话扩展 · $characterName" else "角色设定 · $characterName"
                        else -> characterName
                    },
                    onBack = goBack, backEnabled = !isEditing || !busy,
                    backLabel = if (isEditing) "返回阅读" else if (selected != null) "返回目录" else "返回",
                ) {
                    when {
                        isEditing -> Button(
                            onClick = {
                                val saved = { editing = false }
                                when (val target = selected.target) {
                                    is ReaderTarget.BookEntry -> onEntryContent(target.bookId, target.entryId, draft, saved)
                                    is ReaderTarget.Setting -> onCharacterSetting(target.field, draft, saved)
                                }
                            },
                            enabled = !busy && draft != content,
                            shape = androidx.compose.foundation.shape.RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = ReaderColors.Accent),
                            contentPadding = PaddingValues(horizontal = 18.dp, vertical = 10.dp),
                            modifier = Modifier.padding(end = 16.dp).testTag("worldBookSave"),
                        ) { Text(if (busy) "保存中" else "保存", fontSize = 14.sp) }
                        selected != null && sessionState != null -> TextButton(
                            onClick = { draft = content; editing = true }, enabled = !busy,
                            colors = ButtonDefaults.textButtonColors(contentColor = ReaderColors.Accent),
                            modifier = Modifier.padding(end = 12.dp).testTag("worldBookEditContent"),
                        ) {
                            ReaderIcon(ReaderSymbol.Edit, modifier = Modifier.size(17.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("修改", fontSize = 14.sp)
                        }
                        selected == null && inChat && extensions && library != null -> TextButton(
                            enabled = !busy, onClick = { picker = true }, modifier = Modifier.padding(end = 8.dp)
                        ) { Text("添加扩展", color = ReaderColors.Accent) }
                        selected != null && bookEntry != null && onStore != null -> key(bookEntry.key) {
                            SaveCharacterBookAction("条目入库") { onStore(bookEntry.bookId, bookEntry.sourceIndex) }
                        }
                    }
                }
                if (inChat && selected == null) Row(Modifier.fillMaxWidth().selectableGroup().padding(horizontal = 20.dp)) {
                    listOf("角色设定", "对话扩展").forEachIndexed { index, label ->
                        val active = extensions == (index == 1)
                        Column(Modifier.weight(1f)) {
                            Tab(selected = active, onClick = { extensions = index == 1 },
                                selectedContentColor = ReaderColors.Accent, unselectedContentColor = ReaderColors.Muted,
                                text = { Text(label, fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal) })
                            HorizontalDivider(thickness = if (active) 2.dp else 1.dp, color = if (active) ReaderColors.Accent else ReaderColors.Line)
                        }
                    }
                }
            }
        },
        bottomBar = {
            if (selected != null && !isEditing) ReaderBottomBar(
                index = selectedIndex, count = rows.size, mode = mode, busy = busy, global = global,
                caption = if (sessionState != null) "按预设位置插入" else "角色附带 · 只读",
                onUsage = { usageVisible = true },
                onPrevious = { rows.getOrNull(selectedIndex - 1)?.let(select) },
                onNext = { rows.getOrNull(selectedIndex + 1)?.let(select) },
            )
        },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding), contentAlignment = Alignment.TopCenter) {
            when {
                isEditing -> ReaderEditor(
                    title = selected.title, draft = draft, original = selected.original,
                    changed = draft != content, busy = busy, message = message, global = global,
                    showTemplateHint = draft != selected.original && selected.hasTemplate(draft),
                    onChange = { draft = it }, onRestore = { draft = selected.original },
                )
                selected != null -> key(selected.target.key) {
                    val chunks = remember(content) { readerChunks(content) }
                    LazyColumn(
                        Modifier.widthIn(max = 720.dp).fillMaxSize().testTag("worldBookEntryContent"),
                        contentPadding = PaddingValues(start = 26.dp, end = 26.dp, top = 22.dp, bottom = 36.dp),
                    ) {
                        item("heading") {
                            Column(verticalArrangement = Arrangement.spacedBy(14.dp), modifier = Modifier.padding(bottom = 26.dp)) {
                                selected.source?.let { Text(it, color = ReaderColors.Muted, fontSize = 12.sp) }
                                Text(selected.title,
                                    fontSize = 29.sp, lineHeight = 39.sp, fontWeight = FontWeight.SemiBold, color = ReaderColors.Ink)
                                if (sessionState == null && bookEntry != null) Text(if (selected.mode != WorldBookEntryMode.DISABLED) "作者已启用" else "作者已停用",
                                    fontSize = 12.sp, color = ReaderColors.Muted)
                                if (selected.changed) ReaderBadge("已修改",
                                    accent = true, modifier = Modifier.testTag("worldBookContentChanged"))
                                bookEntry?.let { lastInjections?.get(it.bookId)?.get(it.entryId) }?.let { status ->
                                    Text("最近一次生成 · ${status.label()}", fontSize = 12.sp, color = ReaderColors.Muted,
                                        modifier = Modifier.testTag("worldBookLastInjection"))
                                }
                                HorizontalDivider(color = ReaderColors.Line)
                                message?.let { ReaderMessage(it) }
                            }
                        }
                        if (content.isEmpty()) item {
                            Text("这项内容没有正文", color = ReaderColors.Muted, style = ReaderBodyStyle)
                        }
                        itemsIndexed(chunks) { index, text ->
                            SelectionContainer {
                                Text(text, Modifier.fillMaxWidth().testTag("worldBookText-$index"), style = ReaderBodyStyle)
                            }
                        }
                    }
                }
                else -> LazyColumn(
                    Modifier.widthIn(max = 720.dp).fillMaxSize().testTag("worldBookEntries"), state = listState,
                    contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = 28.dp),
                ) {
                    message?.let { item("notice") { ReaderMessage(it) } }
                    val sectionBooks = if (settings.isEmpty()) shownBooks else listOf(null) + shownBooks
                    if (sectionBooks.isEmpty()) item {
                        ReaderEmptyState(if (inChat && extensions) "暂无对话扩展" else "这张角色卡没有附带世界书")
                    }
                    sectionBooks.forEach { book ->
                        val id = book?.id
                        val entries = sections[id].orEmpty()
                        if (!global) item("header-$id") {
                            ReaderSectionHeader(book?.name?.ifBlank { if (inChat && extensions) "扩展" else "附带世界书" }
                                ?: "角色资料", entries.size) {
                                if (book != null && onStore != null) SaveCharacterBookAction("整本入库") { onStore(book.id, null) }
                                if (book != null && inChat && extensions) TextButton(enabled = !busy,
                                    onClick = { removeId = book.id }) { Text("移除", color = ReaderColors.Muted) }
                            }
                        }
                        if (entries.isEmpty()) item("empty-$id") { ReaderEmptyState("暂无条目") }
                        itemsIndexed(entries, key = { _, row -> row.target.key }) { index, row ->
                            ReaderEntryRow(title = row.title, content = row.content, template = remember(row) { row.hasTemplate(row.content) },
                                mode = row.mode, changed = row.changed, first = index == 0, last = index == entries.lastIndex,
                                onClick = { select(row) }, tag = row.tag)
                        }
                    }
                }
            }
        }
    }
    if (picker && library != null) ExtensionPicker(library, borrowed, busy, message,
        onAdd = { asset -> onAddBook(asset) { picker = false } }, onDismiss = { picker = false })
    borrowed.find { it.book.id == removeId }?.let { copy ->
        AlertDialog(onDismissRequest = { removeId = null }, title = { Text("移除「${copy.book.name}」？") },
            text = { Text("本次对话中对这本书的修改将一并移除。") },
            confirmButton = { TextButton(enabled = !busy, onClick = { removeId = null; onRemoveBook(copy.book.id) }) { Text("移除") } },
            dismissButton = { TextButton(onClick = { removeId = null }) { Text("取消") } })
    }
    if (usageVisible && bookEntry != null && mode != null) ReaderUsageSheet(
        title = selected.title, mode = mode,
        canRestore = sessionState?.playerOverrides?.get(bookEntry.bookId)?.get(bookEntry.entryId)?.mode != null, busy = busy,
        onDismiss = { usageVisible = false },
        onSelect = { option ->
            if (option != mode) onEntryMode(bookEntry.bookId, bookEntry.entryId, option)
            usageVisible = false
        },
        onRestore = { onEntryMode(bookEntry.bookId, bookEntry.entryId, null); usageVisible = false },
    )
    if (confirmDiscard) AlertDialog(
        onDismissRequest = { confirmDiscard = false }, containerColor = ReaderColors.Paper,
        title = { Text("放弃这次修改？") }, text = { Text("尚未保存的正文修改会丢失。") },
        confirmButton = { TextButton(onClick = { confirmDiscard = false; editing = false }) { Text("放弃修改") } },
        dismissButton = { TextButton(onClick = { confirmDiscard = false }) { Text("继续修改") } },
    )
}

@Composable
private fun ReaderEditor(
    title: String, draft: String, original: String, changed: Boolean, busy: Boolean, message: String?, global: Boolean,
    showTemplateHint: Boolean, onChange: (String) -> Unit, onRestore: () -> Unit,
) {
    val keyboardVisible = WindowInsets.ime.getBottom(LocalDensity.current) > 0
    Column(Modifier.widthIn(max = 720.dp).fillMaxSize().imePadding().padding(horizontal = 26.dp)) {
        if (keyboardVisible) Row(Modifier.fillMaxWidth().padding(top = 10.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(title, Modifier.weight(1f), fontSize = 14.sp, lineHeight = 22.sp, fontWeight = FontWeight.Medium,
                color = ReaderColors.Ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(if (global) "书库" else "本次对话", fontSize = 11.sp, color = ReaderColors.Muted)
        } else {
            Text(title, fontSize = 22.sp, lineHeight = 30.sp, fontWeight = FontWeight.SemiBold,
                color = ReaderColors.Ink, maxLines = 2, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 20.dp, bottom = 10.dp))
            if (showTemplateHint) Text("已改写的模板将跳过执行。",
                fontSize = 12.sp, lineHeight = 19.sp, color = ReaderColors.Muted, modifier = Modifier.padding(top = 8.dp))
        }
        message?.let { ReaderMessage(it, Modifier.padding(top = 8.dp)) }
        HorizontalDivider(Modifier.padding(vertical = if (keyboardVisible) 12.dp else 20.dp), color = ReaderColors.Line)
        BasicTextField(
            value = draft, onValueChange = onChange, enabled = !busy,
            textStyle = ReaderBodyStyle, cursorBrush = SolidColor(ReaderColors.Accent),
            modifier = Modifier.fillMaxWidth().weight(1f).testTag("worldBookContentEditor"),
            decorationBox = { inner ->
                Box(Modifier.fillMaxSize()) {
                    if (draft.isEmpty()) Text("写下这次游玩使用的内容…", style = ReaderBodyStyle.copy(color = ReaderColors.Muted))
                    inner()
                }
            },
        )
        Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onRestore, enabled = !busy && draft != original,
                colors = ButtonDefaults.textButtonColors(contentColor = ReaderColors.Accent),
                contentPadding = PaddingValues(end = 12.dp), modifier = Modifier.testTag("worldBookRestoreContent")) {
                ReaderIcon(ReaderSymbol.Restore, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text("恢复原文", fontSize = 13.sp)
            }
            Spacer(Modifier.weight(1f))
            Text(if (changed) "未保存" else "已保存", fontSize = 12.sp,
                color = if (changed) ReaderColors.Accent else ReaderColors.Muted)
        }
    }
}

internal val ReaderBodyStyle @Composable get() = TextStyle(fontSize = 17.sp, lineHeight = 30.sp, letterSpacing = 0.2.sp, color = ReaderColors.Ink)
private sealed class ReaderTarget(val key: String) {
    class Setting(val field: CharacterSetting) : ReaderTarget("setting-${field.name}")
    class BookEntry(val bookId: String, val entryId: String, val sourceIndex: Int) : ReaderTarget("book-${bookId.length}-$bookId-$sourceIndex-$entryId")
}

private data class ReaderEntry(
    val target: ReaderTarget, val title: String, val source: String?, val original: String,
    val content: String, val changed: Boolean, val mode: WorldBookEntryMode?, val tag: String,
    val definition: WorldBookEntryDefinition? = null,
) {
    fun hasTemplate(text: String): Boolean = definition?.hasEjsSource(text) ?: ("<%" in text)
}

private fun readerEntries(
    books: List<WorldBookDefinition>, settings: Map<CharacterSetting, String>, state: ConversationWorldBookState?,
): List<ReaderEntry> = buildList {
    settings.forEach { (field, original) ->
        val title = when (field) {
            CharacterSetting.DESCRIPTION -> "角色描述"
            CharacterSetting.PERSONALITY -> "角色性格"
            CharacterSetting.SCENARIO -> "场景"
        }
        val edited = state?.characterSettingOverrides?.get(field)
        add(ReaderEntry(
            target = ReaderTarget.Setting(field), title = title, source = "角色设定", original = original,
            content = edited ?: original, changed = edited != null, mode = null, tag = "characterSetting-${field.name}",
        ))
    }
    books.forEachIndexed { bookIndex, book ->
        val source = book.name.takeIf { it.isNotBlank() }
        book.entries.withIndex().sortedBy { (index, entry) ->
            (entry.extensions["display_index"] as? JsonPrimitive)?.intOrNull ?: index
        }.forEach { (index, entry) ->
            val edited = state?.playerOverrides?.get(book.id)?.get(entry.id)?.content
            add(ReaderEntry(
                target = ReaderTarget.BookEntry(book.id, entry.id, index), title = entry.displayTitle(index), source = source,
                original = entry.content, content = edited ?: entry.content, changed = edited != null,
                mode = state?.entryMode(book.id, entry) ?: if (entry.enabled) WorldBookEntryMode.AUTO else WorldBookEntryMode.DISABLED,
                tag = "worldBookEntry-$bookIndex-$index", definition = entry,
            ))
        }
    }
}
internal fun WorldBookEntryMode.label(): String = when (this) {
    WorldBookEntryMode.DISABLED -> "停用"
    WorldBookEntryMode.AUTO -> "按原条件"
    WorldBookEntryMode.FORCED -> "始终注入"
}
private fun WorldBookInjectionStatus.label(): String = when (this) {
    WorldBookInjectionStatus.INCLUDED -> "已注入请求"
    WorldBookInjectionStatus.NOT_INCLUDED -> "未注入"
    WorldBookInjectionStatus.UNCONFIRMED -> "未确认注入"
}
private fun readerChunks(text: String): List<String> = buildList {
    var start = 0
    while (start < text.length) {
        var end = (start + 8_000).coerceAtMost(text.length)
        if (end < text.length && text[end - 1].isHighSurrogate() && text[end].isLowSurrogate()) end--
        add(text.substring(start, end))
        start = end
    }
}
