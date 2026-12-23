package io.github.zvensmoluya.tavernplayer.presets

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.zvensmoluya.tavernplayer.content.PresetAsset
import io.github.zvensmoluya.tavernplayer.content.canRemove
import io.github.zvensmoluya.tavernplayer.content.editableRegexes
import io.github.zvensmoluya.tavernplayer.ui.PlayerIcon
import io.github.zvensmoluya.tavernplayer.ui.PlayerSymbol

internal enum class EntryStatus(val label: String) {
    ENABLED("已启用"), DISABLED("已停用"), CONDITIONAL("条件控制"), UNUSED("未编排")
}

internal data class BatchEntry(
    val id: String,
    val name: String,
    val status: EntryStatus,
    val content: String,
    val replacement: String = "",
) {
    fun matches(keyword: String): Boolean = keyword.isEmpty() || name.contains(keyword, true) ||
        content.contains(keyword, true) || replacement.contains(keyword, true)

    fun excerpt(keyword: String): String {
        val text = if (content.contains(keyword, true)) content else replacement.ifEmpty { content }
        val start = (text.indexOf(keyword, ignoreCase = true) - 10).coerceAtLeast(0)
        val excerpt = text.substring(start, minOf(text.length, start + 140)).replace(Regex("\\s+"), " ")
        return if (start > 0) "…$excerpt" else excerpt
    }
}

internal fun PresetAsset.batchEntries(regex: Boolean): List<BatchEntry> {
    if (regex) return editableRegexes().map {
        BatchEntry(it.id, it.name, if (it.disabled) EntryStatus.DISABLED else EntryStatus.ENABLED, it.findRegex, it.replaceString)
    }
    val order = promptOrder.associate { it.identifier to it.enabled }
    val promptsInOrder = quickPromptDefinitions() + prompts.filter { it.identifier !in order }
    return promptsInOrder.filter { it.canRemove }.distinctBy { it.identifier }.map {
        val status = when {
            it.identifier !in order -> EntryStatus.UNUSED
            it.spresetConditionEnabled -> EntryStatus.CONDITIONAL
            order[it.identifier] == true -> EntryStatus.ENABLED
            else -> EntryStatus.DISABLED
        }
        BatchEntry(it.identifier, it.name, status, it.content)
    }
}

// The preset owns conditional switches and unplaced prompts must never be appended to the order.
internal fun PresetAsset.withPromptSwitches(ids: Set<String>, enabled: Boolean): PresetAsset {
    val editable = quickPromptDefinitions().filter { it.canRemove && !it.spresetConditionEnabled }
        .mapTo(mutableSetOf()) { it.identifier }
    return copy(promptOrder = promptOrder.map {
        if (it.identifier in ids && it.identifier in editable) it.copy(enabled = enabled) else it
    })
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PresetBatchPage(
    preset: PresetAsset,
    regex: Boolean,
    undo: PresetRemovalUndo?,
    actions: PresetScreenActions,
    onBack: () -> Unit,
) {
    var query by rememberSaveable { mutableStateOf("") }
    var filter by rememberSaveable { mutableStateOf<EntryStatus?>(null) }
    var selected by rememberSaveable { mutableStateOf(emptyList<String>()) }
    var detailId by rememberSaveable { mutableStateOf<String?>(null) }
    var removal by remember(preset) { mutableStateOf<RemovalMode?>(null) }
    val entries = remember(preset, regex) { preset.batchEntries(regex) }
    val keyword = query.trim()
    val listState = key(keyword, filter) { rememberLazyListState() }
    if (detailId != null) {
        BackHandler { detailId = null }
        if (regex) {
            preset.regexScripts.find { it.id == detailId }?.let {
                RegexDetailPage(preset, it, editable = true, actions = actions) { detailId = null }
                return
            }
        } else {
            preset.prompts.find { it.identifier == detailId }?.let {
                PromptDetailPage(preset, it, editable = true, actions = actions) { detailId = null }
                return
            }
        }
    }
    val matches = remember(entries, keyword, filter) {
        entries.filter { (filter == null || filter == it.status) && it.matches(keyword) }
    }
    val visible = remember(matches) { matches.map { it.id } }
    val allSelected = visible.isNotEmpty() && selected.containsAll(visible)
    // A detail page can remove a selected item. Never interpret a stale ID as the item to keep.
    val ids = selected.toSet().intersect(entries.map { it.id }.toSet())
    val canEnable = entries.any { it.id in ids && it.status == EntryStatus.DISABLED }
    val canDisable = entries.any { it.id in ids && it.status == EntryStatus.ENABLED }
    fun applySelection(enable: Boolean) {
        actions.updateDraft { draft ->
            if (regex) draft.copy(regexScripts = draft.regexScripts.map {
                if (it.id in ids) it.copy(disabled = !enable) else it
            }) else draft.withPromptSwitches(ids, enable)
        }
        selected = emptyList()
    }

    Scaffold(
        modifier = Modifier.imePadding(),
        topBar = {
            Column {
                TopAppBar(
                    title = { Text(if (regex) "调整文本处理" else "调整提示词") },
                    navigationIcon = { TextButton(onClick = onBack) { Text("返回") } },
                    actions = {
                        if (undo != null) {
                            TextButton(
                                modifier = Modifier.testTag("undoRemoval"),
                                onClick = { selected = emptyList(); actions.undoRemoval() },
                            ) { Text("撤销删除") }
                        }
                    },
                )
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)
                        .testTag(if (regex) "regexSearch" else "promptSearch"),
                    singleLine = true,
                    label = { Text(if (regex) "搜索名称、匹配或替换内容" else "搜索名称或正文") },
                )
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        val statuses = if (regex) listOf(EntryStatus.ENABLED, EntryStatus.DISABLED) else EntryStatus.entries
                        (listOf(null) + statuses).forEach { entry ->
                            FilterChip(
                                modifier = Modifier.testTag("batch-filter-${entry?.name ?: "ALL"}"),
                                selected = filter == entry,
                                onClick = { filter = entry },
                                label = { Text(entry?.label ?: "全部") },
                            )
                        }
                    }
                    TextButton(
                        enabled = visible.isNotEmpty(),
                        onClick = {
                            selected = if (allSelected) selected - visible.toSet() else (selected + visible).distinct()
                        },
                    ) { Text(if (allSelected) "取消全选" else "全选") }
                }
            }
        },
        bottomBar = {
            Row(
                modifier = Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("已选 ${ids.size} 项")
                    Text(
                        if (undo != null) "已删 ${undo.count} 项 · 未保存" else "返回预设页保存",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                TextButton(
                    modifier = Modifier.width(48.dp).testTag("batchDelete"),
                    enabled = ids.isNotEmpty(),
                    contentPadding = PaddingValues(2.dp),
                    onClick = { removal = RemovalMode.DELETE },
                ) {
                    if (ids.isEmpty()) Text("删除") else Text("删除", color = MaterialTheme.colorScheme.error)
                }
                TextButton(
                    modifier = Modifier.width(48.dp), contentPadding = PaddingValues(2.dp),
                    enabled = canEnable, onClick = { applySelection(true) },
                ) { Text("启用") }
                TextButton(
                    modifier = Modifier.width(48.dp), contentPadding = PaddingValues(2.dp),
                    enabled = canDisable, onClick = { applySelection(false) },
                ) { Text("停用") }
                Box {
                    var expanded by remember { mutableStateOf(false) }
                    IconButton(
                        modifier = Modifier.testTag("batchMore"),
                        onClick = { expanded = true },
                    ) { PlayerIcon(PlayerSymbol.MORE, "更多") }
                    DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                        DropdownMenuItem(
                            text = { Text("清空选择") },
                            enabled = ids.isNotEmpty(),
                            onClick = { selected = emptyList(); expanded = false },
                        )
                        listOf(RemovalMode.KEEP, RemovalMode.CLEAN).forEach { mode ->
                            DropdownMenuItem(
                                text = { Text(mode.label) },
                                enabled = mode.targets(entries, ids).isNotEmpty(),
                                onClick = { expanded = false; removal = mode },
                            )
                        }
                    }
                }
            }
        },
    ) { padding ->
        LazyColumn(state = listState, modifier = Modifier.fillMaxSize().padding(padding).testTag("batchEntries")) {
            if (regex && entries.size < preset.regexScripts.size) {
                item { Text("ID 重复的规则已保留，不参与批量调整。", Modifier.padding(16.dp)) }
            }
            if (matches.isEmpty()) item { Text("没有匹配的条目", Modifier.padding(16.dp)) }
            items(matches, key = { it.id }) { entry ->
                val id = entry.id
                val checked = id in ids
                Row(
                    modifier = Modifier.fillMaxWidth().testTag(if (regex) "batch-regex-$id" else "batch-prompt-$id")
                        .toggleable(checked, role = Role.Checkbox) {
                            selected = if (it) selected + id else selected - id
                        }
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Checkbox(checked = checked, onCheckedChange = null)
                    Column(Modifier.weight(1f)) {
                        Text(entry.name, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text(
                            remember(entry, keyword) { entry.excerpt(keyword) },
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    TextButton(
                        modifier = Modifier.testTag("batch-details-$id"),
                        onClick = { detailId = id },
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(entry.status.label, style = MaterialTheme.typography.labelSmall)
                            Text("详情")
                        }
                    }
                }
            }
        }
    }
    removal?.let { mode ->
        PresetRemovalDialog(
            preset, regex, mode, entries, ids, visible.toSet(),
            onConfirm = { plan ->
                actions.applyRemoval(preset, plan)
                selected = emptyList()
                removal = null
            },
            onDismiss = { removal = null },
        )
    }
}
