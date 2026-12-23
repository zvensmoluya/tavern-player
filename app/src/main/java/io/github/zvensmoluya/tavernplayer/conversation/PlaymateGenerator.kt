package io.github.zvensmoluya.tavernplayer.conversation

import io.github.zvensmoluya.modelgateway.GatewayException
import io.github.zvensmoluya.tavernplayer.connections.StoredConnection
import io.github.zvensmoluya.tavernplayer.content.PresetAsset
import io.github.zvensmoluya.tavernplayer.conversation.ejs.QuickJsEjsRuntime
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Only the caller's visible, selected story text may cross into this independent conversation. */
data class PlaymateRequest(
    val conversationId: String,
    val connection: StoredConnection,
    val preset: PresetAsset,
    val persona: Persona,
    val history: List<ConversationMessage>,
    val story: List<String>,
    val shared: List<String> = emptyList(),
    val character: CharacterSnapshot = PlaymateGenerator.white,
    val runtime: ConversationRuntimeState = ConversationRuntimeState(),
    val readingNote: String = "",
)

data class PlaymateResult(
    val text: String,
    val runtime: ConversationRuntimeState,
    val warning: String? = null,
    val sourceText: String = text,
    val userSourceText: String? = null,
)

/** No main conversation, browser host, global books, MVU, or executable tools are attached. */
class PlaymateGenerator(
    private val generator: ConversationGenerator,
    private val compiler: PromptCompiler = PromptCompiler(),
    private val ejsRuntime: QuickJsEjsRuntime = QuickJsEjsRuntime(),
) {
    suspend fun generate(request: PlaymateRequest, onPreview: (String) -> Unit): PlaymateResult {
        val connection = request.connection
        val (input, plan) = withContext(Dispatchers.Default) {
            val prepared = prepare(request)
            prepared to compile(prepared, connection)
        }
        val raw = StringBuilder()
        var end: String? = null
        var failure: Exception? = null
        var lastPreview: Long? = null
        suspend fun project() = withContext(Dispatchers.Default) {
            compiler.projectAssistantOutput(
                raw.toString(), emptyList(), input.character, input.persona, input.preset,
                plan.runtimeState, input.history, input.conversationId, input.generationId, input.modelId,
                evaluationInstant = input.evaluationInstant, evaluationZoneId = input.evaluationZoneId,
            )
        }
        currentCoroutineContext().ensureActive()
        try {
            generator.stream(connection, plan).preprocessSPresetOutput(
                input.preset.sPreset.outputPreprocessing, connection.spresetSource(), input.modelId,
            ).collect { event ->
                currentCoroutineContext().ensureActive()
                when (event) {
                    is GenerationEvent.TextDelta -> {
                        if (event.replace) raw.setLength(0)
                        raw.append(event.text)
                        val now = System.nanoTime()
                        val previous = lastPreview
                        if (event.replace || previous == null || now - previous >= PREVIEW_INTERVAL_NANOS) {
                            lastPreview = now
                            onPreview(project().displayText)
                        }
                    }
                    is GenerationEvent.Finished -> if (end.isNullOrBlank()) end = event.reason
                    is GenerationEvent.ToolCalls -> throw GatewayException.Protocol("玩伴未启用工具，未执行调用")
                    else -> Unit
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (raw.isBlank()) throw e
            failure = e
        }
        currentCoroutineContext().ensureActive()
        val warning = replyIssue(end, failure)?.label()
        check(raw.isNotBlank()) { warning ?: "玩伴没有返回正文" }
        val reply = project()
        check(reply.displayText.isNotBlank()) { "玩伴回复经处理后没有可见正文，请检查正则和预设。" }
        return PlaymateResult(
            text = reply.displayText,
            runtime = reply.runtimeState,
            warning = warning,
            sourceText = reply.storageText,
            userSourceText = input.history.last().content,
        )
    }

    private suspend fun prepare(request: PlaymateRequest): NormalGenerationInput {
        val question = request.history.lastOrNull()
        require(question != null && question.role == MessageRole.USER && question.content.isNotBlank()) {
            "请先给玩伴发一条消息"
        }
        val limits = request.connection.effectiveTokenLimits()
        val generationId = UUID.randomUUID().toString()
        val character = request.character.copy(nativeAdaptation = null)
        val preset = request.preset.snapshot()
        val previous = request.history.dropLast(1)
        val chatId = "playmate:${request.conversationId}"
        val model = request.connection.selectedModel
        val projection = compiler.projectUserInput(
            question.content, character, request.persona, preset, request.runtime, previous,
            chatId, generationId, model,
        )
        val player = when (projection) {
            is TextExpansionResult.Success -> projection
            is TextExpansionResult.Failure -> error(projection.diagnostic.message)
        }
        return NormalGenerationInput(
            character = character,
            persona = request.persona,
            history = previous + question.copy(content = player.text),
            preset = preset,
            runtimeState = player.runtimeState,
            conversationId = chatId,
            generationId = generationId,
            modelId = model,
            modelContextTokens = limits.contextTokens?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt(),
            modelOutputTokens = limits.outputTokens?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt(),
            playmateReading = PlaymateReading(request.story, request.shared, request.readingNote),
        ).withPresetScripts(request.connection, "normal")
    }

    private suspend fun compile(input: NormalGenerationInput, connection: StoredConnection): GenerationPlan {
        val cache = mutableMapOf<EjsTemplateRequest, EjsResult>()
        var localLimit: Int? = null
        repeat(MAX_PROVIDER_RECLIPS + 1) {
            val compiled = ejsRuntime.compile(compiler, input.copy(maxInputTokens = localLimit), cache)
            val plan = when (compiled) {
                is CompilationResult.Success -> compiled.plan
                is CompilationResult.Failure -> error(
                    compiled.diagnostics.firstOrNull { it.severity == DiagnosticSeverity.ERROR }?.message
                        ?: "玩伴请求编排失败",
                )
            }
            val checked = generator.validateTokens(connection, plan)
            currentCoroutineContext().ensureActive()
            val context = plan.declaredContextTokens ?: return plan
            checkNotNull(checked) { "无法确认玩伴请求的上下文长度" }
            val overflow = checked.inputTokens.toLong() + plan.maxOutputTokens - context
            if (overflow <= 0L) return plan
            val count = checkNotNull(plan.tokenAccounting).inputTokens
            localLimit = (count - overflow - PROVIDER_RECLIP_SAFETY_TOKENS).coerceAtLeast(0).toInt()
        }
        error("玩伴请求超过上下文容量，请减少分享内容或调整玩伴预设。")
    }

    companion object {
        private const val PREVIEW_INTERVAL_NANOS = 50_000_000L
        private const val MAX_PROVIDER_RECLIPS = 3
        private const val PROVIDER_RECLIP_SAFETY_TOKENS = 16

        val white: CharacterSnapshot = CharacterAsset(
            id = "builtin-playmate-white",
            name = "小白",
            description = "白发红瞳的酒馆看板娘。闲下来最喜欢搬个凳子凑到{{user}}旁边，一起看故事。",
            personality = "小白爱看热闹，嘴快，心软。会为一个不起眼的小动作兴奋半天，" +
                "常跟朋友打赌接下来会发生什么，猜错了也肯认。爱拿{{user}}先前嘴硬的话打趣，自己却最先心软。" +
                "朋友难过时她收起玩笑，愿意陪着安静一会儿。她没看到的事只当作猜测。",
        ).snapshot()
    }
}
