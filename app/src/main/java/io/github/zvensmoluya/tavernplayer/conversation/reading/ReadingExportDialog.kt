package io.github.zvensmoluya.tavernplayer.conversation.reading

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.github.zvensmoluya.tavernplayer.conversation.ChatMessageState
import io.github.zvensmoluya.tavernplayer.ui.PlayerIcon
import io.github.zvensmoluya.tavernplayer.ui.PlayerSymbol
import io.github.zvensmoluya.tavernplayer.ui.ScrollableBottomSheet
import java.io.File
import kotlinx.coroutines.*

@Composable
internal fun ReadingExportDialog(
    title: String,
    character: String,
    persona: String,
    messages: List<ChatMessageState>,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var original by remember { mutableStateOf<ReadingBook?>(null) }
    var alias by rememberSaveable { mutableStateOf("") }
    var otherNames by rememberSaveable { mutableStateOf("") }
    var editingName by rememberSaveable { mutableStateOf(false) }
    var choosingFormat by rememberSaveable { mutableStateOf(false) }
    var feedback by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var first by rememberSaveable { mutableIntStateOf(0) }
    var last by rememberSaveable { mutableIntStateOf(Int.MAX_VALUE) }
    var pendingFile by rememberSaveable { mutableStateOf<String?>(null) }

    // Freeze the conversation at opening. Changing the name or trimming never reruns QuickJS.
    LaunchedEffect(Unit) {
        try { original = prepareReadingBook(context, title, character, messages) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { feedback = "预览生成失败，请关闭后重试" }
    }
    val source = original
    val full = if (source == null || alias.isEmpty()) source else key(persona, alias, otherNames) {
        val prepared by produceState<ReadingBook?>(null) {
            value = withContext(Dispatchers.Default) { source.withPlayerName(persona, alias, otherNames) }
        }
        prepared
    }
    val selection = remember(full, first, last) {
        if (full == null || full.entries.isEmpty()) null else {
            val from = first.coerceIn(full.entries.indices)
            val end = last.coerceIn(from, full.entries.lastIndex)
            full.copy(entries = full.entries.subList(from, end + 1))
        }
    }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val file = pendingFile?.let { File(context.cacheDir, "reading/$it") }
        pendingFile = null
        val uri = result.data?.data
        if (file != null && result.resultCode == Activity.RESULT_OK && uri != null) {
            busy = true
            scope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        file.inputStream().use { input ->
                            requireNotNull(context.contentResolver.openOutputStream(uri, "wt")).use { input.copyTo(it) }
                        }
                    }
                    feedback = "${file.extension.uppercase()} 已保存"
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { feedback = "保存失败，请重新选择保存位置" }
                finally { file.delete(); busy = false }
            }
        } else file?.delete()
    }
    fun export(format: ReadingFormat, open: Boolean = false) {
        val selected = selection ?: return
        if (busy) return
        busy = true
        feedback = null
        scope.launch {
            try {
                val file = withContext(Dispatchers.IO) { selected.cachedFile(context, format) }
                try {
                    val name = selected.filename(format)
                    if (open) context.startActivity(readerIntent(context, file, name))
                    else {
                        pendingFile = file.name
                        save.launch(ActivityResultContracts.CreateDocument(format.mime).createIntent(context, name))
                    }
                } catch (error: Exception) {
                    pendingFile = null
                    file.delete()
                    throw error
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: ActivityNotFoundException) {
                feedback = if (open) "找不到阅读器。可以先保存 EPUB，再从阅读器导入。" else "无法打开系统文件选择器"
            } catch (_: Exception) { feedback = "导出失败，请重试" }
            finally { busy = false }
        }
    }
    Dialog(onDismissRequest = { if (!busy) onClose() },
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.safeDrawingPadding().padding(horizontal = 16.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onClose, enabled = !busy) { PlayerIcon(PlayerSymbol.BACK, "返回") }
                    Text("导出预览", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                    TextButton(enabled = !busy && selection != null, onClick = {
                        if (selection != null) {
                            try {
                                context.getSystemService(ClipboardManager::class.java)
                                    .setPrimaryClip(ClipData.newPlainText(selection.title, selection.plainText()))
                                feedback = "已复制 ${selection.entries.size} 条消息"
                            } catch (_: RuntimeException) { feedback = "无法复制，可保存为 TXT 或截取较短的片段" }
                        }
                    }) { Text("复制文本") }
                }
                if ((full == null && feedback == null) || busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (full != null && selection == null) Text("这场对话还没有可导出的正文")
                if (full != null && selection != null) {
                    val start = first.coerceIn(full.entries.indices)
                    key(start, last) {
                        ReadingPreview(selection, start, full.entries.size, alias, !busy,
                            onName = { editingName = true },
                            onTrim = { from, to -> first = from; last = to; feedback = null })
                    }
                    HorizontalDivider()
                    Row(Modifier.fillMaxWidth().padding(top = 10.dp, bottom = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        OutlinedButton(onClick = { export(ReadingFormat.EPUB, open = true) },
                            enabled = !busy, modifier = Modifier.weight(1f), contentPadding = PaddingValues(8.dp)) {
                            Text("用阅读器打开")
                        }
                        Button(onClick = { choosingFormat = true }, enabled = !busy, modifier = Modifier.weight(1f)) {
                            Text("保存为…")
                        }
                    }
                }
                feedback?.let { Text(it, Modifier.padding(vertical = 6.dp), style = MaterialTheme.typography.bodySmall) }
            }
        }
    }
    if (choosingFormat && selection != null) {
        ScrollableBottomSheet(onDismissRequest = { choosingFormat = false }) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 16.dp)) {
                Text("保存文件", Modifier.padding(horizontal = 16.dp, vertical = 8.dp), style = MaterialTheme.typography.titleLarge)
                ReadingFormat.entries.forEach { format ->
                    ListItem(
                        headlineContent = { Text("${format.label} · $format") },
                        supportingContent = { Text(format.description) },
                        trailingContent = { PlayerIcon(PlayerSymbol.CHEVRON) },
                        modifier = Modifier.clickable {
                            choosingFormat = false
                            export(format)
                        },
                    )
                }
            }
        }
    }
    if (editingName && source != null) {
        ReadingNameDialog(source.playerNames(persona), alias, otherNames,
            onDismiss = { editingName = false },
            onApply = { name, others ->
                alias = name
                otherNames = others
                feedback = null
                editingName = false
            })
    }
}

@Composable
private fun ColumnScope.ReadingPreview(
    book: ReadingBook,
    start: Int,
    total: Int,
    alias: String,
    enabled: Boolean,
    onName: () -> Unit,
    onTrim: (Int, Int) -> Unit,
) {
    val state = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val count = book.entries.size
    val whole = count == total
    val atEnd by remember { derivedStateOf { state.firstVisibleItemIndex == count ||
        (state.canScrollBackward && !state.canScrollForward) } }
    val missing = remember(book) {
        book.entries.indices.filter { index ->
            book.entries[index].paragraphs.all { it.singleOrNull()?.text == "〔互动内容〕" }
        }
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(if (whole) "全部 $count 条" else if (count == 1) "第 ${start + 1} 条" else "第 ${start + 1}–${start + count} 条",
            Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
        if (!whole) {
            TextButton(enabled = enabled, onClick = { onTrim(0, Int.MAX_VALUE) }) { Text("恢复全文") }
        } else if (state.canScrollForward || state.canScrollBackward) {
            TextButton(onClick = { scope.launch { state.scrollToItem(if (atEnd) 0 else count) } }) {
                Text(if (atEnd) "看开头" else "看末尾")
            }
        }
        TextButton(onClick = onName, enabled = enabled, modifier = Modifier.widthIn(max = 140.dp)) {
            Text(if (alias.isEmpty()) "替换名字" else "化名 · $alias", maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
    HorizontalDivider()
    LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = state, contentPadding = PaddingValues(vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)) {
        item {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(book.title, style = MaterialTheme.typography.headlineSmall)
                Text("与${book.character}的对话", style = MaterialTheme.typography.bodySmall)
                if (missing.isNotEmpty()) {
                    TextButton(onClick = { scope.launch { state.scrollToItem(missing.first() + 1) } }) {
                        Text("${missing.size} 条互动页未能提取正文 · 查看")
                    }
                }
            }
        }
        itemsIndexed(book.entries) { index, entry ->
            val number = start + index + 1
            var menu by remember { mutableStateOf(false) }
            Column(Modifier.padding(start = if (entry.player) 16.dp else 0.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(entry.speaker, Modifier.weight(1f), style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary)
                    Text("第 $number 条", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (count > 1) Box {
                        IconButton(onClick = { menu = true }, enabled = enabled) {
                            PlayerIcon(PlayerSymbol.MORE, "截取片段，第 $number 条")
                        }
                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                            if (index > 0) DropdownMenuItem(text = { Text("从这条开始") },
                                onClick = { menu = false; onTrim(start + index, start + count - 1) })
                            if (index < count - 1) DropdownMenuItem(text = { Text("到这条结束") },
                                onClick = { menu = false; onTrim(start, start + index) })
                        }
                    }
                }
                entry.paragraphs.forEach { runs ->
                    Text(remember(runs) { buildAnnotatedString {
                        runs.forEach { run -> withStyle(SpanStyle(
                            fontWeight = if (run.bold) FontWeight.Bold else null,
                            fontStyle = if (run.italic) FontStyle.Italic else null,
                        )) { append(run.text) } }
                    } }, style = MaterialTheme.typography.bodyLarge)
                }
            }
        }
    }
}

@Composable
private fun ReadingNameDialog(
    names: List<String>,
    alias: String,
    otherNames: String,
    onDismiss: () -> Unit,
    onApply: (String, String) -> Unit,
) {
    var draft by rememberSaveable { mutableStateOf(alias.ifBlank { if ("玩家" in names) "旅人" else "玩家" }) }
    var others by rememberSaveable { mutableStateOf(otherNames) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("替换名字") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("把「${names.joinToString("、")}」和 {{user}} 换成化名。只影响本次导出的署名、正文、标题和文件名。")
                OutlinedTextField(value = draft, onValueChange = { draft = it }, label = { Text("化名") },
                    singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = others, onValueChange = { others = it },
                    label = { Text("其他称呼（可选）") }, placeholder = { Text("用逗号分隔昵称或旧名") },
                    singleLine = true, modifier = Modifier.fillMaxWidth())
                Text("同名的文字也会被替换，其他写法可能漏掉。分享前请核对预览。", style = MaterialTheme.typography.bodySmall)
                if (alias.isNotBlank()) TextButton(onClick = { onApply("", "") }) { Text("恢复原名") }
            }
        },
        confirmButton = {
            TextButton(onClick = { onApply(draft.trim(), others.trim()) }, enabled = draft.isNotBlank()) { Text("应用到预览") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}
