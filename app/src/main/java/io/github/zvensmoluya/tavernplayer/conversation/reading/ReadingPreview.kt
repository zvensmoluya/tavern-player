package io.github.zvensmoluya.tavernplayer.conversation.reading

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.zvensmoluya.tavernplayer.ui.PlayerIcon
import io.github.zvensmoluya.tavernplayer.ui.PlayerSymbol
import kotlinx.coroutines.launch

@Composable
internal fun ColumnScope.ReadingPreview(
    preview: ReadingSelection,
    repliesOnly: Boolean,
    alias: String,
    enabled: Boolean,
    trimmed: Boolean,
    onMode: (Boolean) -> Unit,
    onName: () -> Unit,
    onTitle: () -> Unit,
    onTrim: (Int, Int) -> Unit,
    additions: Set<String>,
    onFill: (Int) -> Unit,
    snackbar: SnackbarHostState,
) {
    val colors = MaterialTheme.colorScheme
    val book = preview.output
    val state = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val count = preview.entries.size
    val atEnd by remember(state, count) {
        derivedStateOf { state.canScrollBackward && !state.canScrollForward }
    }
    var trimming by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(repliesOnly, preview.indices) { state.scrollToItem(0) }

    Row(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.weight(1f).selectableGroup().background(colors.surfaceContainerHigh, CircleShape).padding(3.dp)) {
            listOf(false, true).forEach { replies ->
                val active = replies == repliesOnly
                Box(Modifier.weight(1f).clip(CircleShape)
                    .background(if (active) colors.surface else colors.surfaceContainerHigh)
                    .selectable(selected = active, enabled = enabled, role = Role.Tab) {
                        if (!active) { trimming = false; onMode(replies) }
                    }.heightIn(min = 38.dp), contentAlignment = Alignment.Center) {
                    Text(if (replies) "仅角色回复" else "完整对话", style = MaterialTheme.typography.labelLarge,
                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (active) colors.primary else colors.onSurfaceVariant)
                }
            }
        }
        TextButton(onClick = onName, enabled = enabled, modifier = Modifier.widthIn(max = 112.dp)) {
            Text(if (alias.isEmpty()) "替换名字" else "化名 · $alias", maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }

    HorizontalDivider()
    Row(Modifier.fillMaxWidth().padding(horizontal = 18.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("${book.entries.size} 条 · ${preview.characters} 字", Modifier.weight(1f),
            style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
        if (trimmed) TextButton(enabled = enabled, onClick = {
            trimming = false
            onTrim(0, Int.MAX_VALUE)
        }) { Text("恢复全文") }
        if (count > 1) TextButton(enabled = enabled, onClick = { trimming = !trimming }) {
            Text(if (trimming) "完成截取" else "截取片段")
        }
        if (state.canScrollForward || state.canScrollBackward) {
            TextButton(onClick = { scope.launch { state.scrollToItem(if (atEnd) 0 else count + 1) } }) {
                Text(if (atEnd) "看开头" else "看末尾")
            }
        }
    }
    Box(Modifier.weight(1f).fillMaxWidth()) {
        LazyColumn(Modifier.fillMaxSize(), state = state,
            contentPadding = PaddingValues(start = 22.dp, end = 22.dp, top = 8.dp, bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(if (repliesOnly) 14.dp else 24.dp)) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(Modifier.fillMaxWidth().clickable(enabled = enabled, onClick = onTitle).heightIn(min = 48.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text(book.title, Modifier.weight(1f), style = MaterialTheme.typography.headlineSmall,
                            fontFamily = FontFamily.Serif, fontWeight = FontWeight.SemiBold)
                        PlayerIcon(PlayerSymbol.EDIT, "修改导出标题", Modifier.size(18.dp))
                    }
                    if (count == 0) {
                        Text(if (repliesOnly) "这里还没有角色回复" else "这里还没有可导出的消息")
                    } else if (preview.skipped > 0) {
                        TextButton(onClick = { scope.launch {
                            state.scrollToItem(preview.entries.indexOfFirst { it.paragraphs.isEmpty() } + 1)
                        } }) { Text("${preview.skipped} 条没有可读文字，导出时跳过 · 查看") }
                    }
                }
            }
            itemsIndexed(preview.entries) { index, entry ->
                val source = preview.indices[index]
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (trimming && count > 1) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text("第 ${source + 1} 条", Modifier.weight(1f), style = MaterialTheme.typography.labelMedium)
                            TextButton(enabled = enabled && index > 0,
                                onClick = { onTrim(source, preview.indices.last()) }) { Text("从这条开始") }
                            TextButton(enabled = enabled && index < count - 1,
                                onClick = { onTrim(preview.indices.first(), source) }) { Text("到这条结束") }
                        }
                    }
                    if (entry.speaker.isNotBlank()) {
                        Text(entry.speaker, style = MaterialTheme.typography.labelLarge,
                            color = if (entry.player) colors.onSurfaceVariant else colors.primary,
                            fontWeight = FontWeight.SemiBold)
                    }
                    if (entry.messageId in additions) {
                        TextButton(enabled = enabled, onClick = { onFill(source) }) { Text("修改补写") }
                    } else if (entry.paragraphs.isEmpty()) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text("第 ${source + 1} 条 · 无可读文字", Modifier.weight(1f),
                                style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                            TextButton(enabled = enabled, onClick = { onFill(source) }) { Text("补写正文") }
                        }
                    }
                    entry.paragraphs.forEach { runs ->
                        Text(remember(runs) {
                            buildAnnotatedString {
                                runs.forEach { run ->
                                    withStyle(SpanStyle(
                                        fontWeight = if (run.bold) FontWeight.Bold else null,
                                        fontStyle = if (run.italic) FontStyle.Italic else null,
                                    )) { append(run.text) }
                                }
                            }
                        }, fontFamily = FontFamily.Serif, fontSize = 17.sp, lineHeight = 29.sp)
                    }
                }
            }
            item { Spacer(Modifier.height(1.dp)) }
        }
        SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter))
    }
}
