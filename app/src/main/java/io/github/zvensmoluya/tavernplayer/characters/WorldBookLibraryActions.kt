package io.github.zvensmoluya.tavernplayer.characters

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.zvensmoluya.tavernplayer.content.CharacterAsset
import io.github.zvensmoluya.tavernplayer.content.WorldBookDefinition
import io.github.zvensmoluya.tavernplayer.conversation.BorrowedWorldBook
import io.github.zvensmoluya.tavernplayer.worldbooks.GlobalWorldBook
import io.github.zvensmoluya.tavernplayer.worldbooks.WorldBookRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun SaveCharacterBookAction(character: CharacterAsset, library: WorldBookRepository) {
    if (character.worldBooks.isEmpty()) return
    var choosing by rememberSaveable { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var message by rememberSaveable { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    fun save(book: WorldBookDefinition) {
        if (busy) return
        choosing = false
        busy = true
        scope.launch {
            try {
                val saved = library.saveFromCharacter(character, book.id)
                message = "已存入书库 · ${saved.book.name}"
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { message = error.message ?: "存入书库失败，请重试" }
            finally { busy = false }
        }
    }
    Column(Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
        OutlinedButton(enabled = !busy, onClick = {
            character.worldBooks.singleOrNull()?.let(::save) ?: run { choosing = true }
        }) { Text(if (busy) "正在保存…" else "存入书库") }
        message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    }
    if (choosing) AlertDialog(onDismissRequest = { choosing = false }, title = { Text("选择要存入的世界书") },
        text = {
            LazyColumn { items(character.worldBooks, key = { it.id }) { book ->
                TextButton(onClick = { save(book) }) { Text(book.name.ifBlank { "${character.name}的世界书" }) }
            } }
        }, confirmButton = { TextButton(onClick = { choosing = false }) { Text("取消") } })
}

@Composable
internal fun BorrowedBookActions(
    library: WorldBookRepository, borrowed: List<BorrowedWorldBook>, busy: Boolean,
    onAdd: (GlobalWorldBook, () -> Unit) -> Unit, onRemove: (String) -> Unit, message: String?,
) {
    var choosing by rememberSaveable { mutableStateOf(false) }
    var removing by rememberSaveable { mutableStateOf<String?>(null) }
    Column(Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
        OutlinedButton(enabled = !busy, onClick = { choosing = true }) { Text("从书库添加") }
        borrowed.forEach { copy ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("书库 · ${copy.book.name}", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                TextButton(enabled = !busy, onClick = { removing = copy.book.id }) { Text("移除") }
            }
        }
    }
    borrowed.find { it.book.id == removing }?.let { copy ->
        AlertDialog(onDismissRequest = { removing = null }, title = { Text("从本次对话移除？") },
            text = { Text("「${copy.book.name}」在本次对话中的修改将被移除。如果这本书已在所有对话启用，下一轮将使用书库版本。") },
            confirmButton = { TextButton(enabled = !busy, onClick = { removing = null; onRemove(copy.book.id) }) { Text("移除") } },
            dismissButton = { TextButton(onClick = { removing = null }) { Text("取消") } })
    }
    if (!choosing) return
    val books by library.library.collectAsState()
    var ready by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    LaunchedEffect(library, attempt) {
        error = null
        try { library.initialize(); ready = true }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { error = failure.message ?: "书库读取失败" }
    }
    AlertDialog(onDismissRequest = { if (!busy) choosing = false }, title = { Text("从书库添加") },
        text = {
            Column {
                message?.let { ReaderMessage(it) }
                when {
                    error != null -> { Text(error.orEmpty()); TextButton(onClick = { attempt++ }) { Text("重试") } }
                    !ready -> Text("正在读取书库…")
                    books.isEmpty() -> Text("书库还是空的。可从角色详情存入世界书，或在书库中导入文件。")
                    else -> LazyColumn(Modifier.heightIn(max = 420.dp)) {
                        item { Text("添加后可在本次对话单独修改。", style = MaterialTheme.typography.bodySmall) }
                        items(books, key = { it.book.id }) { asset ->
                            val added = borrowed.any { it.libraryId == asset.book.id }
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
                                    Text(asset.book.name)
                                    Text("${asset.book.entries.size} 项" + if (asset.enabled) " · 所有对话已启用" else "",
                                        style = MaterialTheme.typography.bodySmall)
                                }
                                TextButton(enabled = !busy && !added, onClick = { onAdd(asset) { choosing = false } }) {
                                    Text(if (added) "已添加" else "添加")
                                }
                            }
                        }
                    }
                }
            }
        }, confirmButton = { TextButton(enabled = !busy, onClick = { choosing = false }) { Text("关闭") } })
}
