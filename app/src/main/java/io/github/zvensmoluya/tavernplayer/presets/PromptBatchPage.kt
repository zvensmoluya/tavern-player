package io.github.zvensmoluya.tavernplayer.presets

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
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
import io.github.zvensmoluya.tavernplayer.content.PresetPromptDefinition

private enum class PromptFilter(val label: String) {
    ALL("全部"), ENABLED("已启用"), DISABLED("已停用")
}

// Only change ordinary prompt switches already in the order. The preset owns conditional switches.
internal fun PresetAsset.withPromptSwitches(ids: Set<String>, enabled: Boolean): PresetAsset {
    val editable = quickPromptDefinitions().filterNot { it.spresetConditionEnabled }.mapTo(mutableSetOf()) { it.identifier }
    return copy(promptOrder = promptOrder.map {
        if (it.identifier in ids && it.identifier in editable) it.copy(enabled = enabled) else it
    })
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PromptBatchPage(preset: PresetAsset, actions: PresetScreenActions, onBack: () -> Unit) {
    var query by rememberSaveable { mutableStateOf("") }
    var filter by rememberSaveable { mutableStateOf(PromptFilter.ALL) }
    var selected by rememberSaveable { mutableStateOf(emptyList<String>()) }
    var detailId by rememberSaveable { mutableStateOf<String?>(null) }
    val enabled = remember(preset.promptOrder) { preset.promptOrder.associate { it.identifier to it.enabled } }
    val prompts = remember(preset) { preset.quickPromptDefinitions() }
    val keyword = query.trim()
    val listState = key(keyword, filter) { rememberLazyListState() }
    val detail = detailId?.let { id -> prompts.find { it.identifier == id } }
    if (detail != null) {
        BackHandler { detailId = null }
        PromptDetailPage(detail, editable = true, actions = actions) { detailId = null }
        return
    }
    val matches = remember(prompts, enabled, keyword, filter) {
        prompts.filter { prompt ->
            val show = when (filter) {
                PromptFilter.ALL -> true
                PromptFilter.ENABLED -> !prompt.spresetConditionEnabled && enabled[prompt.identifier] == true
                PromptFilter.DISABLED -> !prompt.spresetConditionEnabled && enabled[prompt.identifier] == false
            }
            show && (prompt.name.contains(keyword, ignoreCase = true) || prompt.content.contains(keyword, ignoreCase = true))
        }
    }
    val visible = remember(matches) { matches.filterNot { it.spresetConditionEnabled }.map { it.identifier } }
    val allSelected = visible.isNotEmpty() && selected.containsAll(visible)
    fun applySelection(enable: Boolean) {
        val ids = selected.toSet()
        actions.updateDraft { it.withPromptSwitches(ids, enable) }
        selected = emptyList()
    }

    Scaffold(
        modifier = Modifier.imePadding(),
        topBar = {
            Column {
                TopAppBar(
                    title = { Text("调整提示词") },
                    navigationIcon = { TextButton(onClick = onBack) { Text("返回") } },
                )
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).testTag("promptSearch"),
                    singleLine = true,
                    label = { Text("搜索名称或正文") },
                )
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    PromptFilter.entries.forEach { entry ->
                        FilterChip(
                            selected = filter == entry,
                            onClick = { filter = entry },
                            label = { Text(entry.label) },
                        )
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
                modifier = Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("已选 ${selected.size} 项")
                    Text("返回预设页保存", style = MaterialTheme.typography.bodySmall)
                }
                TextButton(enabled = selected.isNotEmpty(), onClick = { selected = emptyList() }) { Text("清空选择") }
                TextButton(enabled = selected.isNotEmpty(), onClick = { applySelection(true) }) { Text("启用") }
                TextButton(enabled = selected.isNotEmpty(), onClick = { applySelection(false) }) { Text("停用") }
            }
        },
    ) { padding ->
        LazyColumn(state = listState, modifier = Modifier.fillMaxSize().padding(padding)) {
            if (matches.isEmpty()) item { Text("没有匹配的提示词", Modifier.padding(16.dp)) }
            items(matches, key = { it.identifier }) { prompt ->
                val id = prompt.identifier
                val checked = id in selected
                val conditional = prompt.spresetConditionEnabled
                val status = when {
                    conditional -> "由预设条件控制"
                    enabled[id] == true -> "已启用"
                    else -> "已停用"
                }
                Row(
                    modifier = Modifier.fillMaxWidth().testTag("batch-prompt-$id")
                        .toggleable(checked, enabled = !conditional, role = Role.Checkbox) {
                            selected = if (it) selected + id else selected - id
                        }
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Checkbox(checked = checked, enabled = !conditional, onCheckedChange = null)
                    Column(Modifier.weight(1f)) {
                        Text(prompt.name, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text(
                            remember(prompt.content, keyword) { prompt.excerpt(keyword) },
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
                            Text(status, style = MaterialTheme.typography.labelSmall)
                            Text("详情")
                        }
                    }
                }
            }
        }
    }
}

private fun PresetPromptDefinition.excerpt(keyword: String): String {
    val start = (content.indexOf(keyword, ignoreCase = true) - 10).coerceAtLeast(0)
    val excerpt = content.substring(start, minOf(content.length, start + 140)).replace(Regex("\\s+"), " ")
    return if (start > 0) "…$excerpt" else excerpt
}
