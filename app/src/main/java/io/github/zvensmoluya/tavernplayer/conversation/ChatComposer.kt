package io.github.zvensmoluya.tavernplayer.conversation

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
) {
    val focus = remember { FocusRequester() }
    LaunchedEffect(focusInput, state.canDraft) {
        if (focusInput && state.canDraft) { focus.requestFocus(); onFocused() }
    }
    var canExpand by remember(state.conversationId) { mutableStateOf(false) }
    var waitingForSend by rememberSaveable(state.conversationId, expanded) { mutableStateOf(false) }
    // 等待页面保存时发送可能延后或取消。只有发送消耗了这份草稿才收起，手动删空仍可继续写。
    if (waitingForSend && state.input.isEmpty()) {
        LaunchedEffect(Unit) { onExpandedChange(false) }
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
                ComposerAction(state, onSend = { waitingForSend = true; actions.send() }, onCancel = actions.cancel)
            }
            HorizontalDivider(color = colors.outlineVariant)
        }
        val notice = when {
            !state.loadingConnections && state.readyConnections.isEmpty() -> "尚未配置模型，输入会保留，发送时可前往配置。"
            state.anotherGenerating -> "另一场对话正在生成回复，可以先写草稿"
            expanded -> state.message
            else -> null
        }
        if (!notice.isNullOrBlank()) {
            Text(notice, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
                modifier = if (expanded) Modifier.padding(start = 20.dp, end = 20.dp, top = 8.dp) else Modifier.padding(bottom = 8.dp),
                maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        // 保持同一个输入节点，让输入法组词、光标和选区随布局一起保留。
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Bottom) {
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
                    Box(Modifier.fillMaxWidth().padding(if (expanded) 20.dp else 16.dp)) {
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
                    ComposerAction(state, onSend = actions.send, onCancel = actions.cancel)
                }
            }
        }
    }
}

@Composable
private fun ComposerAction(state: ChatUiState, onSend: () -> Unit, onCancel: () -> Unit) {
    if (state.generationPhase != GenerationPhase.IDLE) {
        OutlinedButton(
            modifier = Modifier.testTag("cancelGeneration"),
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
            modifier = Modifier.testTag("sendMessage"),
            shape = MaterialTheme.shapes.medium,
            enabled = state.input.isNotBlank() && state.canRequestTurn,
            onClick = onSend,
        ) { Text("发送") }
    }
}
