package io.github.zvensmoluya.tavernplayer.presets

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.zvensmoluya.tavernplayer.content.PresetAsset
import io.github.zvensmoluya.tavernplayer.content.PresetRemovalPlan
import io.github.zvensmoluya.tavernplayer.content.planRemoval
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal enum class RemovalMode(val label: String) {
    DELETE("删除所选"), KEEP("仅保留所选"), CLEAN("清理已停用");

    fun targets(entries: List<BatchEntry>, selected: Set<String>): Set<String> {
        if (this != CLEAN && entries.none { it.id in selected }) return emptySet()
        return entries.filter {
            when (this) {
                DELETE -> it.id in selected
                KEEP -> it.id !in selected
                CLEAN -> it.status == EntryStatus.DISABLED
            }
        }.mapTo(mutableSetOf()) { it.id }
    }
}

@Composable
internal fun RemoveEntryButton(
    preset: PresetAsset,
    id: String,
    regex: Boolean,
    actions: PresetScreenActions,
    onBack: () -> Unit,
) {
    var deleting by remember(preset, id) { mutableStateOf(false) }
    TextButton(modifier = Modifier.testTag("deleteSingleEntry"), onClick = { deleting = true }) {
        Text("删除", color = MaterialTheme.colorScheme.error)
    }
    if (deleting) {
        PresetRemovalDialog(
            preset, regex, RemovalMode.DELETE, preset.batchEntries(regex), setOf(id), setOf(id),
            onConfirm = { plan ->
                actions.applyRemoval(preset, plan)
                deleting = false
                onBack()
            },
            onDismiss = { deleting = false },
        )
    }
}

@Composable
internal fun PresetRemovalDialog(
    preset: PresetAsset,
    regex: Boolean,
    mode: RemovalMode,
    entries: List<BatchEntry>,
    selected: Set<String>,
    visible: Set<String>,
    onConfirm: (PresetRemovalPlan) -> Unit,
    onDismiss: () -> Unit,
) {
    // A preset may include several megabytes of script data. Build an immutable preview once off
    // the main thread. Only the exact snapshot shown here may be accepted by the editor.
    val preview by produceState<Result<PresetRemovalPlan>?>(null, preset, mode, selected) {
        value = withContext(Dispatchers.Default) {
            runCatching {
                val ids = mode.targets(entries, selected)
                if (regex) preset.planRemoval(regexIds = ids) else preset.planRemoval(promptIds = ids)
            }
        }
    }
    val plan = preview?.getOrNull()
    val category = if (regex) "文本处理规则" else "普通提示词"
    val affected = plan?.let { if (regex) it.regexIds else it.promptIds }.orEmpty()
    val removed = entries.filter { it.id in affected }
    val hidden = removed.count { it.id !in visible }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(mode.label) },
        text = {
            when {
                preview == null -> Text("正在检查删除范围…")
                plan == null -> Text(preview?.exceptionOrNull()?.displayMessage() ?: "无法预览更改")
                plan.isEmpty -> Text(plan.warnings.firstOrNull() ?: "没有可删除的条目")
                else -> LazyColumn(
                    modifier = Modifier.fillMaxWidth().testTag("removalPreview"),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    item {
                        Text(
                            when (mode) {
                                RemovalMode.DELETE -> if (removed.size == 1 && plan.count == 1) {
                                    "从「${preset.name}」删除$category「${removed.single().name}」。"
                                } else "从「${preset.name}」删除选中的 ${plan.count} 项$category。"
                                RemovalMode.KEEP -> "在「${preset.name}」的全部${category}中，仅保留选中的 ${selected.size} 项，删除其余 ${plan.count} 项。"
                                RemovalMode.CLEAN -> "从「${preset.name}」删除全部 ${plan.count} 项已停用的$category。"
                            },
                            style = MaterialTheme.typography.titleSmall,
                        )
                    }
                    if (hidden > 0) item {
                        Text("其中 $hidden 项不在当前搜索或筛选结果中。", color = MaterialTheme.colorScheme.error)
                    }
                    if (regex && entries.size < preset.regexScripts.size) item {
                        Text("ID 重复的规则会保留。")
                    }
                    if (!regex) item {
                        Text(
                            if (mode == RemovalMode.CLEAN) "保留条件控制、未编排的提示词和结构插槽。"
                            else "结构插槽和预设元数据会保留。"
                        )
                    }
                    items(plan.warnings) { Text(it, color = MaterialTheme.colorScheme.error) }
                    item {
                        Text("仅更改草稿，继续编辑前可以撤销。返回预设页保存后生效。「恢复初始设置」会重置整份预设。")
                    }
                    item { HorizontalDivider() }
                    items(removed) { entry ->
                        Text(
                            "${entry.status.label} · ${entry.name}",
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
        },
        confirmButton = {
            if (plan != null && !plan.isEmpty) {
                TextButton(
                    modifier = Modifier.testTag("confirmEntryRemoval"),
                    onClick = { onConfirm(plan) },
                ) { Text("删除 ${plan.count} 项", color = MaterialTheme.colorScheme.error) }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}
