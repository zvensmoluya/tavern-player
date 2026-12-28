package io.github.zvensmoluya.tavernplayer.presets

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.zvensmoluya.tavernplayer.content.PresetAsset
import io.github.zvensmoluya.tavernplayer.ui.PlayerIcon
import io.github.zvensmoluya.tavernplayer.ui.PlayerSymbol
import io.github.zvensmoluya.tavernplayer.ui.ScrollableBottomSheet

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PresetCenter(state: PresetUiState, actions: PresetScreenActions, copySources: List<PresetAsset>?) {
    var adding by rememberSaveable { mutableStateOf(false) }
    var copying by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf<String?>(null) }
    val title = if (copySources == null) "预设" else "玩伴预设"
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(state.message) {
        state.message?.let {
            snackbar.showSnackbar(it)
            actions.clearMessage()
        }
    }
    BackHandler(enabled = query != null) { query = null }
    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = { if (query != null) query = null else actions.back() }) {
                        PlayerIcon(PlayerSymbol.BACK, "返回")
                    }
                },
                title = {
                    val search = query
                    if (search == null) Text(title)
                    else PresetSearch(search) { query = it }
                },
                actions = {
                    if (query == null) {
                        IconButton(onClick = { query = "" }) { PlayerIcon(PlayerSymbol.SEARCH, "搜索预设") }
                        IconButton(
                            modifier = Modifier.testTag("addPreset"),
                            enabled = !state.busy,
                            onClick = { adding = true },
                        ) { PlayerIcon(PlayerSymbol.ADD, "添加$title") }
                    } else {
                        IconButton(onClick = { query = null }) { PlayerIcon(PlayerSymbol.CLOSE, "关闭搜索") }
                    }
                },
            )
        },
    ) { padding ->
        val search = query.orEmpty().trim()
        val others = state.presets.filter { it.id != state.activePresetId && it.name.contains(search, ignoreCase = true) }
        Column(Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp)) {
            if (state.busy && state.pendingActivationId == null) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            state.activePreset?.let { preset ->
                Surface(
                    modifier = Modifier.padding(vertical = 8.dp),
                    shape = MaterialTheme.shapes.large,
                    color = MaterialTheme.colorScheme.primaryContainer,
                ) {
                    PresetRow(preset, state, actions)
                }
            }
            LazyColumn(
                modifier = Modifier.fillMaxSize().testTag("presetList"),
                contentPadding = PaddingValues(bottom = 24.dp),
            ) {
                if (others.isNotEmpty()) {
                    item {
                        Text(
                            if (search.isEmpty()) "其他预设  ${others.size}" else "搜索结果  ${others.size}",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(start = 12.dp, top = 16.dp, bottom = 6.dp),
                        )
                    }
                } else if (search.isNotEmpty()) {
                    item { Text("没有其他匹配的预设", Modifier.padding(12.dp)) }
                }
                items(others, key = PresetAsset::id) { preset ->
                    PresetRow(preset, state, actions)
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                }
            }
        }
    }
    if (adding) {
        ScrollableBottomSheet(onDismissRequest = { adding = false }) {
            Column(Modifier.padding(horizontal = 20.dp, vertical = 12.dp)) {
                Text("添加$title", style = MaterialTheme.typography.titleLarge)
                DropdownMenuItem(
                    text = { Text("从文件导入") },
                    modifier = Modifier.testTag("importPreset"),
                    onClick = { adding = false; actions.importFile() },
                )
                DropdownMenuItem(
                    text = { Text("扫描 Tavern Shelf") },
                    modifier = Modifier.testTag("scanPreset"),
                    onClick = { adding = false; actions.scanShelf() },
                )
                if (copySources != null) {
                    DropdownMenuItem(
                        text = { Text("从主笔预设复制") },
                        modifier = Modifier.testTag("copyFromMainPreset"),
                        enabled = copySources.isNotEmpty(),
                        onClick = { adding = false; copying = true },
                    )
                }
            }
        }
    }
    if (copying && copySources != null) {
        AlertDialog(
            onDismissRequest = { copying = false },
            title = { Text("从主笔预设复制") },
            text = {
                LazyColumn {
                    item { Text("玩伴会启用独立副本，主笔预设保持不变。") }
                    items(copySources, key = PresetAsset::id) { source ->
                        TextButton(
                            modifier = Modifier.fillMaxWidth().testTag("copy-preset-${source.id}"),
                            onClick = { copying = false; actions.copyForPlaymate(source) },
                        ) {
                            Text(source.name, modifier = Modifier.weight(1f))
                            Text("复制")
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { copying = false }) { Text("取消") } },
        )
    }
}

@Composable
private fun PresetSearch(query: String, onChange: (String) -> Unit) {
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    BasicTextField(
        value = query,
        onValueChange = onChange,
        singleLine = true,
        modifier = Modifier.fillMaxWidth().focusRequester(focus).testTag("presetSearch"),
        textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface),
        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
        decorationBox = { input ->
            Box {
                if (query.isEmpty()) Text("搜索预设名称", style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                input()
            }
        },
    )
}

@Composable
private fun PresetRow(preset: PresetAsset, state: PresetUiState, actions: PresetScreenActions) {
    val active = state.activePresetId == preset.id
    val switching = state.pendingActivationId != null
    var menu by remember { mutableStateOf(false) }
    var dialog by rememberSaveable(preset.id) { mutableStateOf<PresetDialog?>(null) }
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = if (active) 80.dp else 60.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            Modifier.weight(1f).testTag("preset-${preset.id}")
                .clickable(enabled = !state.busy, onClickLabel = "调整") { actions.openEditor(preset.id) }
                .heightIn(min = 48.dp).padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.Center,
        ) {
            if (active) {
                Text("正在使用", style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(bottom = 4.dp))
            }
            Text(
                preset.name,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = if (active) FontWeight.Bold else FontWeight.Normal,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (!active && preset.builtIn) {
            Text("内置", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (active && !switching) {
            TextButton(enabled = !state.busy, onClick = { actions.openEditor(preset.id) }) { Text("调整") }
        } else {
            TextButton(
                modifier = Modifier.testTag("activate-${preset.id}"),
                enabled = !state.busy || switching,
                onClick = { actions.activate(preset.id) },
            ) { Text(if (state.pendingActivationId == preset.id) "切换中…" else "使用") }
        }
        Box {
            IconButton(
                modifier = Modifier.testTag("more-${preset.id}"),
                enabled = !state.busy,
                onClick = { menu = true },
            ) { PlayerIcon(PlayerSymbol.MORE, "${preset.name}的更多操作") }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(text = { Text("重命名") }, onClick = { menu = false; dialog = PresetDialog.RENAME })
                DropdownMenuItem(text = { Text("另存为") }, onClick = { menu = false; dialog = PresetDialog.SAVE_AS })
                DropdownMenuItem(text = { Text("导出 JSON") }, onClick = { menu = false; actions.export(preset) })
                DropdownMenuItem(text = { Text("恢复初始设置") }, onClick = { menu = false; dialog = PresetDialog.RESTORE })
                if (!preset.builtIn) {
                    DropdownMenuItem(
                        text = { Text("删除", color = MaterialTheme.colorScheme.error) },
                        onClick = { menu = false; dialog = PresetDialog.DELETE },
                    )
                }
            }
        }
    }
    dialog?.let {
        PresetActionDialog(it, preset, active, editing = false, actions = actions) { dialog = null }
    }
}

internal enum class PresetDialog { RENAME, SAVE_AS, RESTORE, DELETE }

@Composable
internal fun PresetActionDialog(
    dialog: PresetDialog,
    preset: PresetAsset,
    active: Boolean,
    editing: Boolean,
    actions: PresetScreenActions,
    dismiss: () -> Unit,
) {
    when (dialog) {
        PresetDialog.RENAME, PresetDialog.SAVE_AS -> {
            val rename = dialog == PresetDialog.RENAME
            var name by rememberSaveable { mutableStateOf(if (rename) preset.name else "${preset.name} 分支") }
            AlertDialog(
                onDismissRequest = dismiss,
                title = { Text(if (rename) "重命名预设" else "另存为新预设") },
                text = {
                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it },
                        label = { Text("新名称") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().testTag("saveAsPresetName"),
                    )
                },
                confirmButton = {
                    TextButton(
                        enabled = name.isNotBlank() && (!rename || name.trim() != preset.name),
                        onClick = {
                            dismiss()
                            when {
                                rename -> actions.rename(preset.id, name)
                                editing -> actions.saveAs(name)
                                else -> actions.saveCopy(preset, name)
                            }
                        },
                    ) { Text(if (rename) "保存" else "创建并使用") }
                },
                dismissButton = { TextButton(onClick = dismiss) { Text("取消") } },
            )
        }
        PresetDialog.RESTORE -> AlertDialog(
            onDismissRequest = dismiss,
            title = { Text("恢复初始设置？") },
            text = {
                Text("「${preset.name}」的提示词、文本处理规则和参数将恢复到初始状态。" +
                    if (editing) "保存后生效。" else "会立即覆盖已保存的修改。")
            },
            confirmButton = {
                TextButton(onClick = {
                    dismiss()
                    if (editing) actions.restoreInitial() else actions.restorePreset(preset.id)
                }) { Text("恢复") }
            },
            dismissButton = { TextButton(onClick = dismiss) { Text("取消") } },
        )
        PresetDialog.DELETE -> AlertDialog(
            onDismissRequest = dismiss,
            title = { Text("删除 ${preset.name}？") },
            text = {
                Text(if (active) "删除后会切换到内置预设，此操作无法撤销。" else "删除后无法撤销。")
            },
            confirmButton = {
                TextButton(
                    modifier = Modifier.testTag("confirmDeletePreset"),
                    onClick = { dismiss(); actions.delete(preset.id) },
                ) { Text("删除") }
            },
            dismissButton = { TextButton(onClick = dismiss) { Text("保留") } },
        )
    }
}
