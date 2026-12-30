package io.github.zvensmoluya.tavernplayer.conversation

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.github.zvensmoluya.tavernplayer.connections.cacheSummary
import io.github.zvensmoluya.tavernplayer.connections.tokenSummary
import io.github.zvensmoluya.tavernplayer.presets.label
import java.text.NumberFormat
import java.util.Locale
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

private enum class ContextPage(val label: String) { TEXT("正文"), OMITTED("未加入条目"), TECHNICAL("技术详情") }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun GenerationContextScreen(
    summary: GenerationTraceState, reply: ChatMessageState?,
    readSavedPlan: suspend (String) -> GenerationPlan?, onDismiss: () -> Unit,
    playmate: Boolean = false,
) {
    val variantId = summary.plan?.deferredPartsVariantId
    var details by remember(variantId) { mutableStateOf<GenerationPlan?>(null) }
    var failed by remember(variantId) { mutableStateOf(false) }
    var attempt by remember(variantId) { mutableIntStateOf(0) }
    LaunchedEffect(variantId, attempt) {
        if (variantId != null) {
            failed = false
            try {
                details = readSavedPlan(variantId)
                failed = details == null
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                failed = true
            }
        }
    }
    val plan = details ?: summary.plan
    val trace = details?.let { summary.copy(plan = it, compileTrace = it.trace, compileDiagnostics = it.diagnostics) } ?: summary
    var page by rememberSaveable(summary.replyMessageId, variantId) { mutableStateOf(ContextPage.TEXT) }
    var search by rememberSaveable { mutableStateOf("") }
    val pending = variantId != null && details == null
    val title = when {
        plan?.summaryOnly == true -> "生成摘要"
        pending || plan?.nativeToolCall != null -> "上一轮上下文"
        !plan?.sentPassages.isNullOrEmpty() -> "上一轮发送内容"
        plan != null -> "编排后的内容"
        else -> "本轮未完成编排"
    }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Scaffold(topBar = {
            TopAppBar(title = { Text(if (playmate) "玩伴上下文" else title) }, navigationIcon = {
                TextButton(onClick = onDismiss) { Text("返回") }
            })
        }) { insets ->
            Column(Modifier.fillMaxSize().padding(insets)) {
                plan?.presetName?.takeIf { it.isNotBlank() }?.let { name ->
                    val label = if (playmate) title else "本轮预设"
                    Text("$label · $name", Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
                        style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                reply?.let {
                    val excerpt = it.displayContent.take(120).trim()
                    if (excerpt.isNotEmpty()) Text(
                        (if (it.variantCount > 1) "回复 ${it.variantIndex + 1}/${it.variantCount} · " else "回复 · ") + excerpt,
                        Modifier.padding(horizontal = 20.dp, vertical = 6.dp), style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis,
                    )
                }
                PrimaryTabRow(selectedTabIndex = page.ordinal) {
                    ContextPage.entries.forEach { tab ->
                        Tab(selected = page == tab, onClick = { page = tab }, text = { Text(tab.label) })
                    }
                }
                if (playmate && page == ContextPage.TEXT) {
                    OutlinedTextField(
                        search, { search = it }, singleLine = true, placeholder = { Text("搜索来源或正文") },
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp)
                            .testTag("playmateContextSearch"),
                        trailingIcon = if (search.isEmpty()) null else {
                            { TextButton(onClick = { search = "" }) { Text("清除") } }
                        },
                    )
                }
                key(page, summary.replyMessageId, search) {
                    LazyColumn(Modifier.fillMaxSize().testTag("traceSheet"),
                        contentPadding = PaddingValues(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        when {
                            pending -> item {
                                if (failed) TextButton(onClick = { attempt++ }) { Text("读取失败，点此重试") }
                                else Text("正在读取本轮记录…")
                            }
                            page == ContextPage.TECHNICAL -> technicalDetails(trace)
                            page == ContextPage.OMITTED -> {
                                val notes = plan?.contextNotes.orEmpty()
                                if (notes.isEmpty()) item {
                                    val uncertain = plan?.worldBookInjections?.values?.sumOf { entries ->
                                        entries.values.count { it != WorldBookInjectionStatus.INCLUDED }
                                    }
                                    Text(when {
                                        uncertain == null -> "这轮没有保存条目核对记录。"
                                        uncertain > 0 && plan.summaryOnly -> "这轮有 ${uncertain} 项未加入或无法确认，详细原因已过期。"
                                        uncertain > 0 -> "这轮有 ${uncertain} 项世界书内容未加入或无法确认，旧记录没有保存条目名称和原因。"
                                        else -> "这轮没有记录到未加入或待确认的条目。"
                                    })
                                }
                                items(notes) { note -> TraceBlock(note.title, note.text) }
                            }
                            else -> {
                                if (plan?.summaryOnly == true) item {
                                    Text("这轮只保留了生成摘要。完整请求正文仅保留在每场对话最近一轮回复及其候选中。")
                                } else if (plan == null) item {
                                    Text(trace.compileDiagnostics.firstOrNull { it.severity == DiagnosticSeverity.ERROR }?.message
                                        ?: "这轮没有可读取的请求正文。")
                                } else {
                                    if (plan.sentPassages.isEmpty()) item {
                                        Text("这里展示本轮编排结果。记录中缺少已发送正文的确认。",
                                            style = MaterialTheme.typography.bodySmall)
                                    }
                                    contextText(plan, search.trim())
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun LazyListScope.contextText(plan: GenerationPlan, search: String) {
    plan.nativeToolCall?.let { call ->
        if (call.name != PlayerDiceTool.definition.name) {
            contextPassage(ContextPassage("预设工具 · ${call.displayName.ifBlank { call.name }}", call.formattedMessage))
            return@let
        }
        val result = call.result as? JsonObject ?: return@let
        val count = (result["count"] as? JsonPrimitive)?.intOrNull
        val sides = (result["sides"] as? JsonPrimitive)?.intOrNull
        val total = (result["total"] as? JsonPrimitive)?.intOrNull
        val rolls = (result["rolls"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.intOrNull }
        if (count != null && sides != null && total != null && rolls != null && rolls.size == count) {
            contextPassage(ContextPassage("本机掷骰 · 合计 $total 点", "$count 枚 $sides 面骰 · ${rolls.joinToString("、")}"))
        }
    }
    val passages = plan.sentPassages.ifEmpty { plan.messages.flatMap { it.contextPassages() } }
    val matches = passages.filter { passage ->
        passage.text.isNotBlank() && (search.isEmpty() ||
            passage.title.contains(search, ignoreCase = true) || passage.text.contains(search, ignoreCase = true))
    }
    if (search.isNotEmpty()) item {
        Text(if (matches.isEmpty()) "没有匹配的内容" else "找到 ${matches.size} 段", style = MaterialTheme.typography.bodySmall)
    }
    matches.forEach { contextPassage(it) }
}

private fun LazyListScope.contextPassage(passage: ContextPassage) {
    item { Text(passage.title, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary) }
    // Long card text and tool arguments can exceed the platform's single text layout limits.
    var start = 0
    while (start < passage.text.length) {
        var end = (start + 8000).coerceAtMost(passage.text.length)
        if (end < passage.text.length && passage.text[end - 1].isHighSurrogate() && passage.text[end].isLowSurrogate()) end--
        val from = start
        val until = end
        item {
            SelectionContainer { Text(passage.text.substring(from, until), style = MaterialTheme.typography.bodyLarge) }
        }
        start = end
    }
}

private fun LazyListScope.technicalDetails(trace: GenerationTraceState) {
    trace.plan?.nativeToolCall?.let { call ->
        val dice = call.name == PlayerDiceTool.definition.name
        item("tool-follow-up") {
            TraceBlock(if (dice) "掷骰后的续写请求" else "预设工具后的续写请求", buildString {
                append(when {
                    call.followUpConfirmed -> "已收到模型的续写响应"
                    call.followUpStarted -> "已尝试发送，尚未确认模型收到请求"
                    else -> "未发起额外请求"
                })
                call.followUpMaxOutputTokens?.let { append("\n续写回复上限 · $it Token") }
            })
        }
        // Confirmed follow-ups already include these in the wire structure below.
        if (!dice && (!call.followUpConfirmed || trace.plan.sentStructure.isEmpty())) {
            contextPassage(ContextPassage("本机工具调用 · ${call.name} · ${call.callId}", call.arguments.toString()))
            contextPassage(ContextPassage("本机工具结果", call.result.toString()))
        }
    }
    if (trace.plan != null || trace.providerPreview != null || trace.usage?.reasoningTokens != null) {
        item("reasoning") { ReasoningDetails(trace) }
    }
    trace.compileDiagnostics.forEachIndexed { index, diagnostic ->
        item("diagnostic-$index") {
            TraceBlock(
                title = "${diagnostic.severity}: ${diagnostic.code}",
                content = diagnostic.message,
            )
        }
    }
    trace.plan?.activatedWorldBookEntries?.takeIf(List<String>::isNotEmpty)?.let { entries ->
        item("world-book-activation") {
            TraceBlock("激活的 World Book 条目", entries.joinToString("\n"))
        }
    }
    trace.compileTrace.forEachIndexed { index, entry ->
        item("compile-trace-$index") {
            TraceBlock(
                title = "${entry.stage} · ${entry.decision}",
                content = entry.sourceIds.joinToString().ifBlank { "（无 source id）" },
            )
        }
    }
    trace.plan?.messages?.forEachIndexed { index, message ->
        item("message-$index") {
            TraceBlock(
                title = "${message.role} · ${message.origin.sourceIds.joinToString()}",
                content = message.content,
            )
        }
    }
    trace.providerPreview?.let { preview ->
        item("provider") {
            TraceBlock(
                title = "Provider 映射",
                content = buildString {
                    append("${preview.protocol.displayName()} · ${preview.model}\n")
                    append(
                        "store=false · hostedState=false · maxOutput=" +
                            (preview.maxOutputTokens?.toString() ?: "未携带"),
                    )
                    preview.systemInstruction?.let { append("\n\nsystemInstruction:\n$it") }
                },
            )
        }
        preview.messages.forEachIndexed { index, message ->
            item("provider-message-$index") {
                TraceBlock(
                    title = message.role + if (message.hasThoughtSignature) " · signature present" else "",
                    content = message.content,
                )
            }
        }
    }
    val structure = trace.plan?.sentStructure.orEmpty().ifEmpty { trace.providerPreview?.captureStructure().orEmpty() }
    structure.forEach { contextPassage(it) }
    if (trace.streamDiagnostics.isNotEmpty()) {
        item("stream-diagnostics") {
            TraceBlock("流式诊断", trace.streamDiagnostics.joinToString("\n"))
        }
    }
    trace.usage?.let { usage ->
        item("usage") {
            TraceBlock(if (trace.requestUsages.isEmpty()) "Token 用量" else "Token 用量（含续写）", usage.tokenSummary())
            Text(usage.cacheSummary(), style = MaterialTheme.typography.bodySmall)
        }
        trace.requestUsages.forEachIndexed { index, report ->
            item("usage-$index") {
                TraceBlock(if (index == 0) "首次请求" else "续写请求", report.tokenSummary())
                Text(report.cacheSummary(), style = MaterialTheme.typography.bodySmall)
            }
        }
    }
    trace.finishReason?.let { item("finish") { TraceBlock("Finish reason", it) } }
    trace.error?.let { item("error") { TraceBlock("Error", it) } }

}

@Composable
private fun ReasoningDetails(trace: GenerationTraceState) {
    val plan = trace.plan
    val preset = plan?.presetReasoningEffort
    val effective = plan?.takeUnless { it.summaryOnly }?.generationSettings?.effectiveReasoningEffort
    val request = plan?.sentReasoning ?: trace.providerPreview?.reasoning
    val followUp = plan?.nativeToolCall?.takeIf { it.followUpConfirmed }
    val usage = trace.usage?.reasoningTokens?.let { "${NumberFormat.getIntegerInstance(Locale.CHINA).format(it)} tokens" }
    Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(Modifier.weight(1f)) {
                    ReasoningLabel("预设思考强度")
                    Text(preset?.label ?: "未记录", style = MaterialTheme.typography.titleMedium)
                }
                Column(Modifier.weight(1f)) {
                    ReasoningLabel(if (followUp == null) "思考用量" else "思考用量（含续写）")
                    Text(usage ?: "未报告", style = MaterialTheme.typography.titleMedium)
                }
            }
            if (effective != null && preset != null && effective != preset) {
                Text("预设脚本调整为「${effective.label}」", style = MaterialTheme.typography.bodySmall)
            }
            HorizontalDivider()
            val label = when {
                plan?.summaryOnly == true && plan.sentReasoning == null -> "请求参数（未记录）"
                plan?.sentReasoning == null && plan?.sentPassages.isNullOrEmpty() -> "请求参数（尚未确认发送）"
                followUp != null -> "首次请求参数"
                else -> "实际请求参数"
            }
            ReasoningParameters(label, request)
            if (followUp != null) ReasoningParameters("续写请求参数", followUp.followUpReasoning)
        }
    }
}

@Composable
private fun ReasoningLabel(text: String) {
    Text(text, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
}

@Composable
private fun ReasoningParameters(label: String, request: ReasoningRequest?) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        ReasoningLabel(label)
        val value = when {
            request == null -> "未记录"
            request.parameters.isEmpty() -> "未指定思考强度，跟随模型"
            else -> request.parameters.entries.joinToString("\n") { (name, value) -> "$name = $value" }
        }
        SelectionContainer { Text(value, style = MaterialTheme.typography.bodyMedium) }
        request?.note?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun TraceBlock(title: String, content: String) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(title, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
        Text(content, style = MaterialTheme.typography.bodySmall)
    }
}

private fun io.github.zvensmoluya.modelgateway.ModelProtocol.displayName(): String = when (this) {
    io.github.zvensmoluya.modelgateway.ModelProtocol.OPENAI_RESPONSES -> "OpenAI Responses"
    io.github.zvensmoluya.modelgateway.ModelProtocol.OPENAI_CHAT_COMPLETIONS -> "OpenAI Chat Completions"
    io.github.zvensmoluya.modelgateway.ModelProtocol.ANTHROPIC_MESSAGES -> "Anthropic Messages"
    io.github.zvensmoluya.modelgateway.ModelProtocol.GEMINI_INTERACTIONS -> "Gemini Interactions"
    io.github.zvensmoluya.modelgateway.ModelProtocol.GEMINI_GENERATE_CONTENT -> "Gemini GenerateContent"
}
