package io.github.zvensmoluya.tavernplayer.playmate

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.zvensmoluya.tavernplayer.ui.PlayerIcon
import io.github.zvensmoluya.tavernplayer.ui.PlayerSymbol

internal enum class PlaymateText(val title: String) {
    WHITE("内置玩伴人设"), CHAT("聊天要求"),
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PlaymateTextEditor(
    page: PlaymateText,
    settings: PlaymateSettings,
    onSave: (PlaymateSettings) -> Unit,
    onClose: () -> Unit,
) {
    val white = page == PlaymateText.WHITE
    val defaults = remember { PlaymateSettings() }
    val original = if (white) settings.whitePersona else settings.chatInstructions
    val defaultText = if (white) defaults.whitePersona else defaults.chatInstructions
    var name by rememberSaveable { mutableStateOf(settings.whiteName) }
    var body by rememberSaveable { mutableStateOf(original) }
    var beforeReset by rememberSaveable { mutableStateOf<List<String>?>(null) }
    var discard by rememberSaveable { mutableStateOf(false) }
    var writing by remember { mutableStateOf(false) }
    val changed = body != original || (white && name != settings.whiteName)
    val atDefault = body == defaultText && (!white || name == defaults.whiteName)
    val valid = !white || (name.isNotBlank() && body.isNotBlank())
    val colors = MaterialTheme.colorScheme
    val keyboardVisible = WindowInsets.ime.getBottom(LocalDensity.current) > 0
    fun back() {
        if (changed) discard = true else onClose()
    }

    BackHandler(onBack = ::back)
    Scaffold(topBar = {
        TopAppBar(
            title = { Text(page.title) },
            navigationIcon = { IconButton(onClick = ::back) { PlayerIcon(PlayerSymbol.BACK, "返回") } },
            actions = {
                TextButton(enabled = changed && valid, onClick = {
                    onSave(if (white) settings.copy(whiteName = name.trim(), whitePersona = body)
                        else settings.copy(chatInstructions = body.ifBlank { "" }))
                    onClose()
                }) { Text("保存") }
            },
        )
    }) { padding ->
        BoxWithConstraints(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).imePadding(),
            contentAlignment = Alignment.TopCenter) {
            val compact = maxHeight < 240.dp
            val showHint = !keyboardVisible && maxHeight >= 360.dp
            Column(Modifier.widthIn(max = 720.dp).fillMaxSize().padding(horizontal = 24.dp)) {
                if (showHint) {
                    val hint = when {
                        !white -> "这段要求适用于所有玩伴。切换角色和预设后仍然有效。"
                        settings.characterId != null -> "切回内置玩伴后生效。当前使用的角色卡保持原样。"
                        else -> "写下玩伴的性格、说话方式和你们的关系。修改后会沿用之前的聊天记录。"
                    }
                    Text("$hint\n{{char}} 代表玩伴，{{user}} 代表场外的你。", Modifier.padding(top = 8.dp, bottom = 12.dp),
                        style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                }
                if (white && !(compact && writing && keyboardVisible)) {
                    OutlinedTextField(
                        name, { name = it; beforeReset = null }, label = { Text("名字") },
                        modifier = Modifier.fillMaxWidth().testTag("playmateWhiteName"),
                        isError = name.isBlank(), singleLine = true,
                    )
                    if (!compact) Text("人设", Modifier.padding(top = 12.dp, bottom = 6.dp),
                        style = MaterialTheme.typography.labelLarge, color = colors.primary)
                }
                HorizontalDivider(color = colors.outlineVariant)
                val style = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface, fontSize = 17.sp, lineHeight = 29.sp)
                BasicTextField(
                    value = body, onValueChange = { body = it; beforeReset = null },
                    modifier = Modifier.fillMaxWidth().weight(1f).padding(vertical = if (compact) 4.dp else 12.dp)
                        .onFocusChanged { writing = it.isFocused }
                        .semantics { contentDescription = if (white) "人设正文" else "聊天要求正文" }
                        .testTag(if (white) "playmateWhitePersona" else "playmateChatInstructions"),
                    textStyle = style, cursorBrush = SolidColor(colors.primary),
                    decorationBox = { inner ->
                        Box(Modifier.fillMaxSize()) {
                            if (body.isEmpty()) Text(if (white) "描述一下你的玩伴…" else "写下希望玩伴怎样和你聊天…",
                                style = style, color = colors.onSurfaceVariant)
                            inner()
                        }
                    },
                )
                if (!valid || body.isBlank()) {
                    Text(if (white) "请填写名字和人设，或恢复默认。" else "留空后，聊天风格由玩伴预设决定。",
                        Modifier.padding(bottom = 8.dp), style = MaterialTheme.typography.bodySmall,
                        color = if (valid) colors.onSurfaceVariant else colors.error)
                }
                if (compact && keyboardVisible) return@Column
                HorizontalDivider(color = colors.outlineVariant)
                Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(enabled = !atDefault || beforeReset != null, contentPadding = PaddingValues(end = 12.dp),
                        onClick = {
                            val previous = beforeReset
                            beforeReset = if (previous == null) listOf(name, body) else null
                            if (white) name = previous?.first() ?: defaults.whiteName
                            body = previous?.last() ?: defaultText
                        }) { Text(if (beforeReset == null) "恢复默认" else "撤销恢复") }
                    Spacer(Modifier.weight(1f))
                    val source = if (atDefault) "默认" else if (body.isBlank()) "留空" else "自定义"
                    Text(if (changed) "$source · 未保存" else source, style = MaterialTheme.typography.labelMedium,
                        color = if (changed) colors.primary else colors.onSurfaceVariant)
                }
            }
        }
    }
    if (discard) AlertDialog(
        onDismissRequest = { discard = false },
        title = { Text("放弃未保存的修改？") },
        confirmButton = { TextButton(onClick = onClose) { Text("放弃修改") } },
        dismissButton = { TextButton(onClick = { discard = false }) { Text("继续编辑") } },
    )
}
