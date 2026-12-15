package io.github.zvensmoluya.tavernplayer.conversation.reading

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.github.zvensmoluya.tavernplayer.conversation.ChatMessageState
import io.github.zvensmoluya.tavernplayer.ui.CharacterPortrait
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
    coverPath: String? = null,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var original by remember { mutableStateOf<ReadingBook?>(null) }
    var alias by rememberSaveable { mutableStateOf("") }
    // An alias can redact text, but not lettering or faces in an illustration.
    var includeCover by rememberSaveable(coverPath, alias.isNotBlank()) { mutableStateOf(alias.isBlank()) }
    var otherNames by rememberSaveable { mutableStateOf("") }
    var editingName by rememberSaveable { mutableStateOf(false) }
    var format by rememberSaveable { mutableStateOf(ReadingFormat.DOCX) }
    var repliesOnly by rememberSaveable { mutableStateOf(false) }
    var editedTitle by rememberSaveable { mutableStateOf<String?>(null) }
    var editingTitle by rememberSaveable { mutableStateOf(false) }
    var filling by rememberSaveable { mutableStateOf<Int?>(null) }
    var additions by rememberSaveable { mutableStateOf(mapOf<String, String>()) }
    var choosingFormat by rememberSaveable { mutableStateOf(false) }
    var feedback by remember { mutableStateOf<String?>(null) }
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(feedback) {
        if (original == null) return@LaunchedEffect
        feedback?.let {
            snackbar.showSnackbar(it)
            feedback = null
        }
    }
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
    val source = remember(original, additions) {
        original?.let { book ->
            if (additions.isEmpty()) book else book.copy(entries = book.entries.map { entry ->
                val text = additions[entry.messageId]
                if (text == null || entry.paragraphs.isNotEmpty()) entry
                else entry.copy(paragraphs = text.split(Regex("\n{2,}")).map { listOf(ReadingRun(it)) })
            })
        }
    }
    val bookTitle = editedTitle ?: if (repliesOnly) "$character · 正文" else title
    val full = if (source == null) null else key(persona, alias, otherNames, bookTitle, additions) {
        val draft = remember(source) { source.copy(title = bookTitle) }
        val prepared by produceState<ReadingBook?>(null, draft) {
            value = withContext(Dispatchers.Default) { draft.withPlayerName(persona, alias, otherNames) }
        }
        prepared
    }
    val preview = remember(full, first, last, repliesOnly) {
        full?.let { ReadingSelection(it, first, last, repliesOnly) }
    }
    val selection = preview?.output?.takeIf { it.entries.isNotEmpty() }
    val enabled = !busy && selection != null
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
        val image = coverPath.takeIf { includeCover && format == ReadingFormat.EPUB }
        busy = true
        feedback = null
        scope.launch {
            try {
                val file = withContext(Dispatchers.IO) { selected.cachedFile(context, format, image) }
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
            Column(Modifier.safeDrawingPadding()) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onClose, enabled = !busy) { PlayerIcon(PlayerSymbol.BACK, "返回") }
                    Text("导出对话", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                    TextButton(onClick = { export(ReadingFormat.EPUB, open = true) }, enabled = enabled) {
                        PlayerIcon(PlayerSymbol.BOOK, "用阅读器打开", Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("阅读器")
                    }
                    TextButton(enabled = enabled, onClick = {
                        if (selection != null) {
                            try {
                                context.getSystemService(ClipboardManager::class.java)
                                    .setPrimaryClip(ClipData.newPlainText(selection.title, selection.plainText()))
                                feedback = "已复制 ${selection.entries.size} 条消息"
                            } catch (_: RuntimeException) { feedback = "无法复制，可保存为 TXT 或截取较短的片段" }
                        }
                    }) { Text("复制文本") }
                }
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (preview != null) {
                    ReadingPreview(
                        preview = preview, repliesOnly = repliesOnly, alias = alias, enabled = !busy,
                        trimmed = first > 0 || last != Int.MAX_VALUE,
                        onMode = { repliesOnly = it; feedback = null },
                        onName = { editingName = true }, onTitle = { editingTitle = true },
                        onTrim = { from, to -> first = from; last = to; feedback = null },
                        additions = additions.keys, onFill = { filling = it }, snackbar = snackbar,
                    )
                    HorizontalDivider()
                    Row(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        Row(Modifier.weight(1f).clickable(enabled = !busy) { choosingFormat = true }.heightIn(min = 48.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text("文件格式", style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Text("${format.label} · $format", style = MaterialTheme.typography.titleSmall)
                            }
                            PlayerIcon(PlayerSymbol.CHEVRON, "选择格式", Modifier.size(18.dp))
                        }
                        Button(onClick = { export(format) }, enabled = enabled, modifier = Modifier.heightIn(min = 46.dp)) {
                            Text("保存文件")
                        }
                    }
                } else {
                    if (original == null && feedback != null) {
                        Text(feedback.orEmpty(), Modifier.padding(18.dp))
                    } else LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            }
        }
    }
    if (choosingFormat) {
        ScrollableBottomSheet(onDismissRequest = { choosingFormat = false }) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 16.dp)) {
                Text("选择格式", Modifier.padding(horizontal = 16.dp, vertical = 8.dp), style = MaterialTheme.typography.titleLarge)
                ReadingFormat.entries.forEach { option ->
                    ListItem(
                        headlineContent = { Text("${option.label} · $option") },
                        supportingContent = { Text(option.description) },
                        trailingContent = { if (option == format) PlayerIcon(PlayerSymbol.CHECK, "已选") },
                        modifier = Modifier.clickable {
                            format = option
                            choosingFormat = false
                            feedback = null
                        },
                    )
                }
                if (coverPath != null) {
                    HorizontalDivider(Modifier.padding(horizontal = 16.dp))
                    ListItem(
                        leadingContent = { CharacterPortrait(coverPath, character, Modifier.size(42.dp, 56.dp)) },
                        headlineContent = { Text("EPUB 用角色卡面作封面") },
                        supportingContent = {
                            Text(if (alias.isNotBlank()) "化名无法替换图片里的文字" else "关闭后使用文字封面")
                        },
                        trailingContent = { Switch(checked = includeCover, onCheckedChange = null) },
                        modifier = Modifier.toggleable(includeCover, role = Role.Switch) { includeCover = it },
                    )
                }
            }
        }
    }
    if (editingTitle) ExportTextDialog("导出标题", bookTitle, singleLine = true, onDismiss = { editingTitle = false }) {
        editedTitle = it
        editingTitle = false
        feedback = null
    }
    val index = filling
    if (index != null && source != null && index in source.entries.indices) {
        val id = source.entries[index].messageId
        ExportTextDialog("补写第 ${index + 1} 条", additions[id].orEmpty(), singleLine = false, onDismiss = { filling = null }) { text ->
            additions = if (text.isEmpty()) additions - id else additions + (id to text)
            filling = null
            feedback = null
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
private fun ExportTextDialog(title: String, initial: String, singleLine: Boolean, onDismiss: () -> Unit, onApply: (String) -> Unit) {
    var text by rememberSaveable { mutableStateOf(initial) }
    AlertDialog(onDismissRequest = onDismiss, title = { Text(title) }, text = {
        OutlinedTextField(value = text, onValueChange = { text = it }, modifier = Modifier.fillMaxWidth(),
            singleLine = singleLine, minLines = if (singleLine) 1 else 4, maxLines = if (singleLine) 1 else 10,
            supportingText = { Text("只用于本次导出，不更改对话") })
    }, confirmButton = {
        TextButton(enabled = text.isNotBlank() || (!singleLine && initial.isNotEmpty()), onClick = { onApply(text.trim()) }) {
            Text(if (text.isBlank() && !singleLine && initial.isNotEmpty()) "清除补写" else "应用到预览")
        }
    }, dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } })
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
