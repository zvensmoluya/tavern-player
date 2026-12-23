package io.github.zvensmoluya.tavernplayer.playmate

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.zvensmoluya.tavernplayer.connections.StoredConnection
import io.github.zvensmoluya.tavernplayer.connections.modelDisplayName
import io.github.zvensmoluya.tavernplayer.conversation.Persona
import io.github.zvensmoluya.tavernplayer.ui.PlayerIcon
import io.github.zvensmoluya.tavernplayer.ui.PlayerSymbol
import io.github.zvensmoluya.tavernplayer.ui.ScrollableBottomSheet

internal fun PlaymateSettings.readingRange() = recent?.let { "最近 $it 楼" } ?: "全部剧情"

private enum class Edit(val title: String) {
    CHARACTER("选择玩伴"), PERSONA("我的场外身份"), MODEL("玩伴模型"), RANGE("剧情范围"), SHORTCUTS("快捷消息"),
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PlaymateSettingsScreen(
    settings: PlaymateSettings,
    characters: List<PlaymateOption>,
    connections: List<StoredConnection>,
    defaultPersona: Persona,
    presetName: String,
    onChange: (PlaymateSettings) -> Unit,
    onPresets: () -> Unit,
    onBack: () -> Unit,
) {
    val scroll = rememberScrollState()
    var editor by rememberSaveable { mutableStateOf<PlaymateText?>(null) }
    editor?.let { page ->
        PlaymateTextEditor(page, settings, onSave = onChange, onClose = { editor = null })
        return
    }
    val builtin = PlaymateOption("", settings.whiteName)
    val options = remember(characters, builtin) { listOf(builtin) + characters.filter { it.id.isNotEmpty() } }
    val selected = options.firstOrNull { it.id == settings.characterId.orEmpty() }
    val model = connections.firstOrNull { it.id == settings.connectionId }
    val modelSummary = when {
        settings.connectionId == null -> "跟随主模型"
        model == null || settings.modelId == null || settings.modelId !in model.commonModels -> "原模型已不可用，请重新选择"
        else -> "${model.modelDisplayName(settings.modelId)} · ${model.name}"
    }
    val colors = MaterialTheme.colorScheme
    var edit by rememberSaveable { mutableStateOf<Edit?>(null) }
    Scaffold(topBar = {
        TopAppBar(title = { Text("玩伴") }, navigationIcon = {
            IconButton(onClick = onBack) { PlayerIcon(PlayerSymbol.BACK, "返回") }
        })
    }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)
            .verticalScroll(scroll).padding(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Surface(color = colors.primaryContainer, shape = MaterialTheme.shapes.extraLarge) {
                Column(Modifier.fillMaxWidth().testTag("playmateEnable")
                    .toggleable(settings.enabled, role = Role.Switch) { onChange(settings.copy(enabled = it)) }
                    .padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        PlaymateAvatar(selected ?: builtin, Modifier.size(46.dp))
                        Text("启用玩伴", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                        Switch(checked = settings.enabled, onCheckedChange = null)
                    }
                    Text("在聊天输入栏点头像，找玩伴一起看剧情、想回复。只有发消息时才会调用玩伴模型。",
                        style = MaterialTheme.typography.bodyMedium)
                }
            }
            if (settings.enabled) {
                Surface(color = colors.surfaceContainerLow, shape = MaterialTheme.shapes.large) {
                    Column {
                        Setting("玩伴角色", selected?.name ?: "原角色已不可用，请重新选择", PlayerSymbol.CHARACTERS) {
                            edit = Edit.CHARACTER
                        }
                        Setting(PlaymateText.WHITE.title,
                            if (settings.characterId == null) "修改名字和性格" else "切回${settings.whiteName}后生效",
                            PlayerSymbol.EDIT) { editor = PlaymateText.WHITE }
                        Setting(Edit.PERSONA.title, settings.persona?.name ?: "跟随默认身份 · ${defaultPersona.name}",
                            PlayerSymbol.PERSON) { edit = Edit.PERSONA }
                    }
                }
                Surface(color = colors.surfaceContainerLow, shape = MaterialTheme.shapes.large) {
                    Column {
                        Setting(Edit.MODEL.title, modelSummary, PlayerSymbol.MODEL) { edit = Edit.MODEL }
                        Setting("玩伴预设", presetName, PlayerSymbol.PRESET, onPresets)
                        Setting(PlaymateText.CHAT.title, "所有玩伴共用，切换预设后保留", PlayerSymbol.EDIT) {
                            editor = PlaymateText.CHAT
                        }
                    }
                }
                Surface(color = colors.surfaceContainerLow, shape = MaterialTheme.shapes.large) {
                    Column {
                        Setting(Edit.RANGE.title, settings.readingRange(), PlayerSymbol.BOOK) { edit = Edit.RANGE }
                        Setting(Edit.SHORTCUTS.title, "${settings.shareShortcut} · ${settings.adviceShortcut}",
                            PlayerSymbol.CHAT) { edit = Edit.SHORTCUTS }
                    }
                }
                Text("设置用于所有对话。发送时，玩家和角色的发言、选中的世界书条目及玩伴聊天记录会发给所选模型服务。",
                    Modifier.padding(horizontal = 8.dp), color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
    val dismiss = { edit = null }
    fun save(value: PlaymateSettings) {
        onChange(value)
        dismiss()
    }
    when (val dialog = edit) {
        null -> Unit
        Edit.CHARACTER -> CharacterPicker(options, settings.characterId, dismiss) {
            save(settings.copy(characterId = it))
        }
        Edit.MODEL -> ModelPicker(connections, settings, dismiss) { connection, modelId ->
            save(settings.copy(connectionId = connection, modelId = modelId))
        }
        else -> EditDialog(dialog, settings, defaultPersona, dismiss, ::save)
    }
}

@Composable
private fun Setting(title: String, value: String, icon: PlayerSymbol, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
        PlayerIcon(icon)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(value, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        PlayerIcon(PlayerSymbol.CHEVRON, modifier = Modifier.size(18.dp))
    }
}

@Composable
private fun Choice(name: String, caption: String?, selected: Boolean, onClick: () -> Unit, character: PlaymateOption? = null) {
    Row(Modifier.fillMaxWidth().selectable(selected, role = Role.RadioButton, onClick = onClick)
        .heightIn(min = 52.dp).padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        if (character != null) PlaymateAvatar(character, Modifier.size(40.dp))
        Column(Modifier.weight(1f)) {
            Text(name, color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
            if (caption != null) Text(caption, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (selected) PlayerIcon(PlayerSymbol.CHECK, "已选择", Modifier.size(18.dp))
    }
}

@Composable
private fun CharacterPicker(options: List<PlaymateOption>, selectedId: String?, onDismiss: () -> Unit, select: (String?) -> Unit) {
    var query by rememberSaveable { mutableStateOf("") }
    val visible = remember(options, query) { options.filter { it.name.contains(query.trim(), ignoreCase = true) } }
    ScrollableBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(Edit.CHARACTER.title, style = MaterialTheme.typography.titleLarge)
            Text("每场对话按玩伴分别保存聊天和分享的资料，换回来就能接着聊。",
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (options.size > 6) OutlinedTextField(value = query, onValueChange = { query = it },
                modifier = Modifier.fillMaxWidth(), singleLine = true, placeholder = { Text("搜索角色") },
                leadingIcon = { PlayerIcon(PlayerSymbol.SEARCH) })
            LazyColumn(Modifier.weight(1f, fill = false)) {
                if (visible.isEmpty()) item { Text("没有匹配的角色") }
                items(visible, key = { it.id }) { option ->
                    Choice(option.name, if (option.id.isEmpty()) "内置玩伴" else null, option.id == selectedId.orEmpty(),
                        onClick = { select(option.id.ifEmpty { null }) }, character = option)
                }
            }
        }
    }
}

@Composable
private fun ModelPicker(
    connections: List<StoredConnection>, settings: PlaymateSettings, onDismiss: () -> Unit, select: (String?, String?) -> Unit,
) {
    ScrollableBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(Edit.MODEL.title, style = MaterialTheme.typography.titleLarge)
            Text("剧情和玩伴聊天将发给所选连接。可在「模型」页添加常用模型。",
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            LazyColumn(Modifier.weight(1f, fill = false)) {
                item { Choice("跟随主模型", null, settings.connectionId == null, onClick = { select(null, null) }) }
                connections.forEach { connection ->
                    item {
                        Text(connection.name, Modifier.padding(top = 12.dp), color = MaterialTheme.colorScheme.primary,
                            style = MaterialTheme.typography.labelLarge)
                    }
                    items(connection.commonModels) { id ->
                        val name = connection.modelDisplayName(id)
                        Choice(name, id.takeIf { it != name }, connection.id == settings.connectionId && id == settings.modelId,
                            onClick = { select(connection.id, id) })
                    }
                }
            }
        }
    }
}

@Composable
private fun EditDialog(
    edit: Edit, settings: PlaymateSettings, defaultPersona: Persona, onDismiss: () -> Unit, save: (PlaymateSettings) -> Unit,
) {
    val persona = settings.persona ?: defaultPersona
    var name by rememberSaveable { mutableStateOf(persona.name) }
    var description by rememberSaveable { mutableStateOf(persona.description) }
    var recent by rememberSaveable { mutableStateOf(settings.recent?.toString().orEmpty()) }
    var share by rememberSaveable { mutableStateOf(settings.shareShortcut) }
    var advice by rememberSaveable { mutableStateOf(settings.adviceShortcut) }
    val valid = when (edit) {
        Edit.PERSONA -> name.isNotBlank()
        Edit.RANGE -> recent.isEmpty() || (recent.toIntOrNull() ?: 0) > 0
        else -> share.isNotBlank() && advice.isNotBlank()
    }
    ScrollableBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 12.dp)) {
            Text(edit.title, style = MaterialTheme.typography.titleLarge)
            Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                when (edit) {
                    Edit.PERSONA -> {
                        Text("玩伴如何称呼和了解你。只用于玩伴聊天。")
                        OutlinedTextField(name, { name = it }, label = { Text("名字") }, singleLine = true)
                        OutlinedTextField(description, { description = it }, label = { Text("描述（可选）") },
                            minLines = 3, maxLines = 6)
                        TextButton(onClick = { save(settings.copy(persona = null)) }) { Text("跟随默认身份") }
                    }
                    Edit.RANGE -> {
                        Text("按双方的发言条数计算，留空表示全部。超出模型容量时，优先保留最近的剧情。")
                        OutlinedTextField(recent, { recent = it }, singleLine = true, isError = !valid,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            label = { Text("最近多少楼") }, placeholder = { Text("全部剧情") },
                            modifier = Modifier.testTag("playmateRecent"))
                        TextButton(onClick = { recent = "" }) { Text("全部剧情") }
                    }
                    Edit.SHORTCUTS -> {
                        Text("点一下直接发送，不会覆盖正在输入的草稿。")
                        OutlinedTextField(share, { share = it }, label = { Text("第一条") }, singleLine = true)
                        OutlinedTextField(advice, { advice = it }, label = { Text("第二条") }, singleLine = true)
                        TextButton(onClick = {
                            share = PlaymateSettings().shareShortcut
                            advice = PlaymateSettings().adviceShortcut
                        }) { Text("恢复默认") }
                    }
                    else -> Unit
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = onDismiss) { Text("取消") }
                Button(enabled = valid, onClick = {
                    save(when (edit) {
                        Edit.PERSONA -> settings.copy(persona = Persona("playmate", name.trim(), description = description))
                        Edit.RANGE -> settings.copy(recent = recent.toIntOrNull())
                        else -> settings.copy(shareShortcut = share.trim(), adviceShortcut = advice.trim())
                    })
                }) { Text("保存") }
            }
        }
    }
}
