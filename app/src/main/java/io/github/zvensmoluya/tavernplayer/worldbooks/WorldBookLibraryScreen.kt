package io.github.zvensmoluya.tavernplayer.worldbooks

import android.provider.OpenableColumns
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import io.github.zvensmoluya.tavernplayer.characters.LibraryBookRow
import io.github.zvensmoluya.tavernplayer.characters.ReaderColors
import io.github.zvensmoluya.tavernplayer.characters.ReaderEmptyState
import io.github.zvensmoluya.tavernplayer.characters.ReaderTopBar
import io.github.zvensmoluya.tavernplayer.ui.PlayerIcon
import io.github.zvensmoluya.tavernplayer.ui.PlayerSymbol
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import io.github.zvensmoluya.tavernplayer.characters.WorldBookReaderScreen
import kotlinx.coroutines.*

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WorldBookLibraryScreen(repository: WorldBookRepository, onBack: () -> Unit) {
    val books by repository.library.collectAsState()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var ready by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var deleting by remember { mutableStateOf<GlobalWorldBook?>(null) }
    var menuId by remember { mutableStateOf<String?>(null) }
    var diagnosticBook by remember { mutableStateOf<GlobalWorldBook?>(null) }
    val notices = remember { SnackbarHostState() }
    val listState = rememberLazyListState()
    var importedId by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(importedId, books) {
        if (importedId != null) {
            val index = books.indexOfFirst { it.book.id == importedId }
            if (index >= 0) {
                listState.scrollToItem(index)
                importedId = null
            }
        }
    }
    fun work(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        message = null
        scope.launch {
            try { action() } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { message = error.message ?: "操作失败，请重试" }
            finally { busy = false }
        }
    }
    LaunchedEffect(repository) {
        try { repository.initialize(); ready = true }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Exception) { message = error.message ?: "书库读取失败" }
    }
    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) work {
            val asset = withContext(Dispatchers.IO) {
                val name = context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                    if (it.moveToFirst()) it.getString(0) else null
                } ?: "世界书.json"
                val bytes = requireNotNull(context.contentResolver.openInputStream(uri)).use { stream ->
                    val output = java.io.ByteArrayOutputStream()
                    val buffer = ByteArray(8192)
                    while (true) {
                        val count = stream.read(buffer)
                        if (count < 0) break
                        require(output.size() + count <= 32 * 1024 * 1024) { "世界书超过 32 MiB" }
                        output.write(buffer, 0, count)
                    }
                    output.toByteArray()
                }
                repository.import(bytes, name)
            }
            importedId = asset.book.id
            scope.launch { notices.showSnackbar("已导入「${asset.book.name}」") }
        }
    }
    val asset = books.firstOrNull { it.book.id == selected }
    if (asset != null) {
        WorldBookReaderScreen(readerId = asset.book.id, characterName = asset.book.name,
            books = listOf(asset.book), onBack = { if (!busy) selected = null }, sessionState = asset.state,
            busy = busy, message = message, global = true,
            onEntryMode = { book, entry, mode -> work { repository.setMode(book, entry, mode) } },
            onEntryContent = { book, entry, content, saved -> work { repository.setContent(book, entry, content); saved() } })
        return
    }
    BackHandler { if (!busy) onBack() }
    Scaffold(containerColor = ReaderColors.Paper, contentColor = ReaderColors.Ink,
        snackbarHost = { SnackbarHost(notices) },
        topBar = { ReaderTopBar("世界书库", if (ready) "${books.size} 本藏书" else null, onBack, !busy, "返回") {
            TextButton(enabled = ready && !busy, modifier = Modifier.padding(end = 8.dp),
                onClick = { importer.launch(arrayOf("application/json", "text/json", "application/octet-stream")) }) {
                PlayerIcon(PlayerSymbol.ADD, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(4.dp))
                Text("导入", color = ReaderColors.Accent)
            }
        } }) { padding ->
        Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.TopCenter) {
            LazyColumn(Modifier.widthIn(max = 720.dp).fillMaxSize().testTag("globalWorldBookLibrary"), state = listState,
                contentPadding = PaddingValues(start = 24.dp, end = 24.dp, bottom = 32.dp)) {
                message?.let { item { Text(it, color = MaterialTheme.colorScheme.error) } }
                if (!ready) item {
                    if (message == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                    else TextButton(onClick = { work { repository.initialize(); ready = true } }, enabled = !busy) { Text("重试") }
                }
                if (ready && books.isEmpty()) item { ReaderEmptyState("暂无藏书") }
                items(books, key = { it.book.id }) { book ->
                    LibraryBookRow(book.book.name, "${book.book.entries.size} 条" + if (book.enabled) " · 所有对话已启用" else "",
                        enabled = !busy, onClick = { selected = book.book.id; message = null }) {
                        Box {
                            IconButton(enabled = !busy, onClick = { menuId = book.book.id }) { PlayerIcon(PlayerSymbol.MORE, "${book.book.name}的操作") }
                            DropdownMenu(expanded = menuId == book.book.id, onDismissRequest = { menuId = null }) {
                                DropdownMenuItem(text = { Text("所有对话启用") }, trailingIcon = {
                                    Checkbox(checked = book.enabled, onCheckedChange = null)
                                }, modifier = Modifier.testTag("globalWorldBookEnabled-${book.book.id}"), onClick = {
                                    menuId = null; work { repository.setEnabled(book.book.id, !book.enabled) }
                                })
                                DropdownMenuItem(text = { Text("复制一本") }, onClick = { menuId = null; work { repository.duplicate(book.book.id) } })
                                if (book.diagnostics.isNotEmpty()) DropdownMenuItem(text = { Text("兼容性提示") },
                                    onClick = { menuId = null; diagnosticBook = book })
                                HorizontalDivider()
                                DropdownMenuItem(text = { Text("删除", color = MaterialTheme.colorScheme.error) },
                                    onClick = { menuId = null; deleting = book })
                            }
                        }
                    }
                }
            }
        }
    }
    diagnosticBook?.let { book -> AlertDialog(onDismissRequest = { diagnosticBook = null }, title = { Text("兼容性提示") },
        text = { LazyColumn { items(book.diagnostics) { Text(it.message) } } },
        confirmButton = { TextButton(onClick = { diagnosticBook = null }) { Text("关闭") } }) }
    deleting?.let { book -> AlertDialog(onDismissRequest = { deleting = null }, title = { Text("删除世界书？") },
        text = { Text("「${book.book.name}」将从书库删除。") },
        confirmButton = { TextButton(onClick = { deleting = null; work { repository.delete(book.book.id) } }) { Text("删除") } },
        dismissButton = { TextButton(onClick = { deleting = null }) { Text("取消") } }) }
}
