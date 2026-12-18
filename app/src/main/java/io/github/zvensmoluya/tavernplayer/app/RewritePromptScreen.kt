package io.github.zvensmoluya.tavernplayer.app

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.zvensmoluya.tavernplayer.conversation.DEFAULT_REWRITE_PROMPT
import io.github.zvensmoluya.tavernplayer.ui.PlayerIcon
import io.github.zvensmoluya.tavernplayer.ui.PlayerSymbol
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun RewritePromptScreen(read: suspend () -> String, save: suspend (String) -> Unit, onBack: () -> Unit) {
    var saved by remember { mutableStateOf<String?>(null) }
    var edit by rememberSaveable { mutableStateOf<String?>(null) }
    var beforeReset by rememberSaveable { mutableStateOf<String?>(null) }
    var confirmDiscard by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()
    val draft = edit ?: saved.orEmpty()
    val dirty = edit != null && draft != saved
    val colors = MaterialTheme.colorScheme
    val keyboardVisible = WindowInsets.ime.getBottom(LocalDensity.current) > 0

    LaunchedEffect(attempt) {
        error = null
        try {
            saved = read()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            error = "无法读取提示词"
        }
    }
    fun close() {
        edit = null
        beforeReset = null
        onBack()
    }
    fun back() {
        if (saving) return
        if (dirty) confirmDiscard = true else close()
    }
    BackHandler(onBack = ::back)
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("改写提示词") },
                navigationIcon = {
                    IconButton(onClick = ::back, enabled = !saving) { PlayerIcon(PlayerSymbol.BACK, "返回") }
                },
                actions = {
                    TextButton(enabled = saved != null && dirty && draft.isNotBlank() && !saving, onClick = {
                        saving = true
                        error = null
                        scope.launch {
                            try {
                                save(draft)
                                close()
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                error = "保存失败，请重试。"
                            } finally {
                                saving = false
                            }
                        }
                    }) { Text(if (saving) "保存中…" else "保存") }
                },
            )
        },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).imePadding(), contentAlignment = Alignment.TopCenter) {
            if (saved == null) {
                if (error == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                else Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(error.orEmpty())
                    TextButton(onClick = { attempt++ }) { Text("重试") }
                }
                return@Box
            }
            Column(Modifier.widthIn(max = 720.dp).fillMaxSize().padding(horizontal = 24.dp)) {
                if (!keyboardVisible) Text(
                    "这段要求用于所有对话的「改写」。原稿会自动附上，临时要求可在改写时填写。",
                    style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp, bottom = 18.dp),
                )
                HorizontalDivider(color = colors.outlineVariant)
                val style = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface, fontSize = 17.sp, lineHeight = 29.sp)
                BasicTextField(
                    value = draft, onValueChange = { edit = it; beforeReset = null; error = null },
                    modifier = Modifier.fillMaxWidth().weight(1f).padding(vertical = 16.dp)
                        .semantics { contentDescription = "改写提示词正文" }.testTag("rewritePromptInput"),
                    textStyle = style, cursorBrush = SolidColor(colors.primary), readOnly = saving,
                    decorationBox = { inner ->
                        Box(Modifier.fillMaxSize()) {
                            if (draft.isEmpty()) Text("写下希望模型如何修改原稿…", style = style, color = colors.onSurfaceVariant)
                            inner()
                        }
                    },
                )
                val warning = error ?: if (draft.isBlank()) "请填写提示词或恢复默认。" else null
                if (warning != null) Text(warning, style = MaterialTheme.typography.bodySmall, color = colors.error,
                    modifier = Modifier.padding(bottom = 8.dp))
                HorizontalDivider(color = colors.outlineVariant)
                Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(
                        enabled = !saving && (draft != DEFAULT_REWRITE_PROMPT || beforeReset != null),
                        contentPadding = PaddingValues(end = 12.dp),
                        onClick = {
                            error = null
                            val previous = beforeReset
                            beforeReset = if (previous == null) draft else null
                            edit = previous ?: DEFAULT_REWRITE_PROMPT
                        },
                    ) { Text(if (beforeReset == null) "恢复默认" else "撤销恢复") }
                    Spacer(Modifier.weight(1f))
                    val source = if (draft == DEFAULT_REWRITE_PROMPT) "默认" else "自定义"
                    Text(if (dirty) "$source · 未保存" else source, style = MaterialTheme.typography.labelMedium,
                        color = if (dirty) colors.primary else colors.onSurfaceVariant)
                }
            }
        }
    }
    if (confirmDiscard) AlertDialog(
        onDismissRequest = { confirmDiscard = false },
        title = { Text("放弃未保存的修改？") },
        confirmButton = { TextButton(onClick = { confirmDiscard = false; close() }) { Text("放弃修改") } },
        dismissButton = { TextButton(onClick = { confirmDiscard = false }) { Text("继续编辑") } },
    )
}
