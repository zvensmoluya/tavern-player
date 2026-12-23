package io.github.zvensmoluya.tavernplayer.conversation

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.zvensmoluya.tavernplayer.ui.PlayerIcon
import io.github.zvensmoluya.tavernplayer.ui.PlayerSymbol

@Composable
internal fun ChatComposer(
    state: ChatUiState,
    actions: ChatScreenActions,
    focusInput: Boolean,
    onFocused: () -> Unit,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    playmate: (@Composable () -> Unit)? = null,
) {
    val focus = remember { FocusRequester() }
    LaunchedEffect(focusInput, state.canDraft) {
        if (focusInput && state.canDraft) { focus.requestFocus(); onFocused() }
    }
    var canExpand by remember(state.conversationId) { mutableStateOf(false) }
    var editingGuidance by rememberSaveable(state.conversationId) { mutableStateOf(false) }
    var waitingForSend by rememberSaveable(state.conversationId, expanded) { mutableStateOf(false) }
    // 等待页面保存时发送可能延后或取消。只有发送消耗了这份草稿才收起，手动删空仍可继续写。
    if (waitingForSend && state.input.isEmpty() && state.turnGuidance.isEmpty()) {
        LaunchedEffect(Unit) {
            editingGuidance = false
            onExpandedChange(false)
        }
    }
    if (editingGuidance) {
        TurnGuidanceEditor(state.turnGuidance, enabled = state.canDraft,
            onChange = { waitingForSend = false; actions.updateTurnGuidance(it) },
            onDismiss = { editingGuidance = false })
    }
    val colors = MaterialTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val shape = MaterialTheme.shapes.medium
    Column(if (expanded) Modifier.fillMaxSize() else Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)) {
        if (expanded) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { onExpandedChange(false) }, modifier = Modifier.testTag("collapseChatInput")) {
                    PlayerIcon(PlayerSymbol.CHEVRON, modifier = Modifier.size(18.dp).rotate(90f))
                    Text("收起", Modifier.padding(start = 4.dp))
                }
                TurnGuidanceButton(state, expanded = true, modifier = Modifier.weight(1f, fill = false)) { editingGuidance = true }
                ComposerAction(state, onSend = { waitingForSend = true; actions.send() }, onCancel = actions.cancel)
            }
            HorizontalDivider(color = colors.outlineVariant)
        }
        val progress = state.toolProgress?.takeIf { state.running && it.isNotBlank() }
        val notice = when {
            progress != null -> progress
            !state.loadingConnections && state.readyConnections.isEmpty() -> "尚未配置模型，输入会保留，发送时可前往配置。"
            state.anotherGenerating -> "另一场对话正在生成回复，可以先写草稿"
            state.presetSaving && !state.busy -> "正在保存预设，完成后可发送。"
            expanded && !state.message.isNullOrBlank() -> state.message
            state.presetToolsPaused && state.diceToolPaused -> "预设工具和掷骰已暂停 · 工具调用转正文优先"
            state.presetToolsPaused -> "预设工具已暂停 · 工具调用转正文优先"
            state.diceToolPaused -> "掷骰已暂停 · 当前预设优先将工具调用转为正文"
            state.presetToolsEnabled && !state.browserGenerating ->
                (if (state.diceToolEnabled) "预设工具和掷骰已开启" else "预设工具已开启") + " · 每轮可能多一次计费请求"
            state.diceToolEnabled && !state.browserGenerating -> "掷骰已开启 · 掷骰后可能多一次计费请求"
            else -> null
        }
        if (!notice.isNullOrBlank()) {
            val noticePadding = if (expanded) Modifier.padding(start = 20.dp, end = 20.dp, top = 8.dp) else Modifier.padding(bottom = 8.dp)
            Text(notice, style = MaterialTheme.typography.bodySmall,
                color = if (progress != null) colors.primary else colors.onSurfaceVariant,
                modifier = if (progress == null) noticePadding else noticePadding.semantics { liveRegion = LiveRegionMode.Polite },
                maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        // 保持同一个输入节点，让输入法组词、光标和选区随布局一起保留。
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.Bottom) {
            if (!expanded) playmate?.invoke()
            val field = if (expanded) Modifier.fillMaxHeight() else Modifier.heightIn(min = 56.dp)
                .background(colors.surfaceContainerLow, shape)
                .border(if (focused) 2.dp else 1.dp, if (focused) colors.primary else colors.outlineVariant, shape)
            val style = MaterialTheme.typography.bodyLarge
            BasicTextField(
                value = state.input,
                onValueChange = { waitingForSend = false; actions.updateInput(it) },
                modifier = Modifier.weight(1f).then(field).focusRequester(focus).testTag("chatInput"),
                enabled = state.canDraft,
                interactionSource = interaction,
                cursorBrush = SolidColor(colors.primary),
                textStyle = if (expanded) style.copy(fontSize = 17.sp, lineHeight = 28.sp, color = colors.onBackground)
                    else style.copy(color = colors.onSurface),
                maxLines = if (expanded) Int.MAX_VALUE else 5,
                onTextLayout = { if (!expanded) canExpand = it.lineCount >= 3 },
                decorationBox = { inner ->
                    val padding = if (expanded) PaddingValues(20.dp) else PaddingValues(horizontal = 12.dp, vertical = 16.dp)
                    Box(Modifier.fillMaxWidth().padding(padding)) {
                        if (state.input.isEmpty()) {
                            Text(if (state.running) "写下一条消息" else "说点什么", style = style, color = colors.onSurfaceVariant)
                        }
                        inner()
                    }
                },
            )
            if (!expanded) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    if (canExpand) {
                        IconButton(onClick = {
                            if (state.canDraft && !focused) focus.requestFocus()
                            onExpandedChange(true)
                        }, modifier = Modifier.weight(1f, fill = false).testTag("expandChatInput")) {
                            PlayerIcon(PlayerSymbol.EXPAND, "展开输入框")
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                        TurnGuidanceButton(state, expanded = false) { editingGuidance = true }
                        ComposerAction(state, onSend = actions.send, onCancel = actions.cancel, compact = true)
                    }
                }
            }
        }
    }
}

@Composable
private fun TurnGuidanceButton(state: ChatUiState, expanded: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val filled = state.turnGuidance.isNotBlank()
    val colors = MaterialTheme.colorScheme
    TextButton(
        modifier = modifier.defaultMinSize(minWidth = 48.dp).testTag("turnGuidance").semantics {
            contentDescription = "本轮提示"
            stateDescription = if (filled) "已填写" else "未填写"
        },
        enabled = state.canDraft,
        onClick = onClick,
        contentPadding = PaddingValues(horizontal = 8.dp),
        colors = ButtonDefaults.textButtonColors(contentColor = if (filled) colors.primary else colors.onSurfaceVariant),
    ) {
        BadgedBox(badge = {
            if (filled) Badge(Modifier.offset(x = 3.dp, y = (-2).dp), containerColor = colors.primary)
        }) {
            Text(if (expanded) "本轮提示" else "提示", maxLines = 1)
        }
    }
}

@Composable
private fun TurnGuidanceEditor(value: String, enabled: Boolean, onChange: (String) -> Unit, onDismiss: () -> Unit) {
    val focus = remember { FocusRequester() }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("本轮提示") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("随正文发送，只影响本轮回复。重试和重新生成时沿用，发送后可在对话中回看。")
                OutlinedTextField(
                    value = value,
                    onValueChange = onChange,
                    modifier = Modifier.fillMaxWidth().focusRequester(focus).testTag("turnGuidanceInput"),
                    enabled = enabled,
                    placeholder = { Text("例如，放慢节奏，多写一些环境细节") },
                    minLines = 3,
                    maxLines = 6,
                )
                LaunchedEffect(Unit) { if (enabled) focus.requestFocus() }
            }
        },
        dismissButton = {
            TextButton(onClick = { onChange("") }, enabled = enabled && value.isNotEmpty()) { Text("清空") }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("完成") } },
    )
}

@Composable
private fun ComposerAction(state: ChatUiState, onSend: () -> Unit, onCancel: () -> Unit, compact: Boolean = false) {
    val modifier = if (compact) Modifier.defaultMinSize(minWidth = 52.dp) else Modifier
    val padding = if (compact) PaddingValues(horizontal = 12.dp) else ButtonDefaults.ContentPadding
    if (state.generationPhase != GenerationPhase.IDLE) {
        OutlinedButton(
            modifier = modifier.testTag("cancelGeneration"),
            contentPadding = padding,
            shape = MaterialTheme.shapes.medium,
            onClick = onCancel,
            enabled = state.generationPhase == GenerationPhase.ACTIVE,
        ) {
            Text(when (state.generationPhase) {
                GenerationPhase.STOPPING -> "正在停止…"
                GenerationPhase.FINISHING -> "正在保存…"
                else -> "停止"
            })
        }
    } else {
        Button(
            modifier = modifier.testTag("sendMessage"),
            contentPadding = padding,
            shape = MaterialTheme.shapes.medium,
            enabled = state.input.isNotBlank() && state.canRequestTurn,
            onClick = onSend,
        ) { Text("发送") }
    }
}
