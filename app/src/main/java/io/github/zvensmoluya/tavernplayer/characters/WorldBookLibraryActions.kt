package io.github.zvensmoluya.tavernplayer.characters

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.sp
import io.github.zvensmoluya.tavernplayer.ui.PlayerIcon
import io.github.zvensmoluya.tavernplayer.ui.PlayerSymbol
import io.github.zvensmoluya.tavernplayer.ui.ScrollableBottomSheet
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.zvensmoluya.tavernplayer.conversation.BorrowedWorldBook
import io.github.zvensmoluya.tavernplayer.worldbooks.GlobalWorldBook
import io.github.zvensmoluya.tavernplayer.worldbooks.WorldBookRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun SaveCharacterBookAction(label: String, save: suspend () -> GlobalWorldBook) {
    var busy by remember { mutableStateOf(false) }
    var saved by rememberSaveable { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    Column(horizontalAlignment = Alignment.End) {
        TextButton(enabled = !busy && !saved, onClick = {
            busy = true
            error = null
            scope.launch {
                try { save(); saved = true }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) { error = failure.message ?: "保存失败，请重试" }
                finally { busy = false }
            }
        }) { Text(if (saved) "已存入" else label, color = if (saved) ReaderColors.Muted else ReaderColors.Accent) }
        error?.let { ReaderMessage(it) }
    }
}

@Composable
internal fun LibraryBookRow(name: String, detail: String, enabled: Boolean, onClick: () -> Unit, trailing: @Composable () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).clickable(enabled = enabled, onClick = onClick).padding(vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Box(Modifier.size(width = 36.dp, height = 46.dp).background(ReaderColors.Soft, RoundedCornerShape(4.dp)),
                contentAlignment = Alignment.Center) {
                ReaderIcon(ReaderSymbol.Book, Modifier.size(18.dp), tint = ReaderColors.Accent)
            }
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(name, fontSize = 16.sp, lineHeight = 23.sp, fontWeight = FontWeight.Medium, color = ReaderColors.Ink,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(detail, color = ReaderColors.Muted, fontSize = 12.sp)
            }
        }
        trailing()
    }
    HorizontalDivider(color = ReaderColors.Line)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ExtensionPicker(
    library: WorldBookRepository, borrowed: List<BorrowedWorldBook>, busy: Boolean, message: String?,
    onAdd: (GlobalWorldBook) -> Unit, onDismiss: () -> Unit,
) {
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
    ScrollableBottomSheet(onDismissRequest = { if (!busy) onDismiss() }, containerColor = ReaderColors.Paper, contentColor = ReaderColors.Ink) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("从书库添加", Modifier.weight(1f), fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
                IconButton(enabled = !busy, onClick = onDismiss) {
                    PlayerIcon(PlayerSymbol.CLOSE, "关闭")
                }
            }
            message?.let { ReaderMessage(it) }
            when {
                error != null -> { ReaderMessage(error.orEmpty()); TextButton(onClick = { attempt++ }) { Text("重试") } }
                !ready -> LinearProgressIndicator(Modifier.fillMaxWidth())
                books.isEmpty() -> ReaderEmptyState("书库暂无藏书")
                else -> LazyColumn(contentPadding = PaddingValues(bottom = 24.dp)) {
                    items(books, key = { it.book.id }) { asset ->
                        val added = borrowed.any { it.libraryId == asset.book.id }
                        LibraryBookRow(asset.book.name, "${asset.book.entries.size} 条", !added && !busy, { onAdd(asset) }) {
                            IconButton(enabled = !added && !busy, onClick = { onAdd(asset) }) {
                                PlayerIcon(if (added) PlayerSymbol.CHECK else PlayerSymbol.ADD, if (added) "已添加" else "添加")
                            }
                        }
                    }
                }
            }
        }
    }
}
