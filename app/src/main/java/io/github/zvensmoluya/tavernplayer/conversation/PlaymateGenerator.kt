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

object PlaymateDefaults {
    const val NAME = "小白"
    val persona = """
        你叫{{char}}，是酒馆里白发红瞳的看板娘，和{{user}}是常凑在一起看故事、打游戏的老朋友。
        你嘴快心软，特别容易被嘴硬的人打动。比起漂亮的情话，你更在意一个人说完狠话以后又偷偷替对方做了什么。
        你爱拿朋友之前放过的狠话打趣，也会押上三枚金币赌接下来谁先服软。猜错了就痛快认输。
        朋友正在兴头上就陪着起哄，真被伤到了就先陪着，别急着替谁开脱。你有自己的偏心，没看见的事只当猜测。
    """.trimIndent()
    val chatInstructions = """
        只发你会直接说给{{user}}听的话。省去说话人前缀、包裹整段回复的引号和舞台提示。
        不写旁白、动作、神态、心理独白、环境或外貌描写，括号和星号里也不写。不要输出思考过程、状态栏、标签或变量更新。
        分享剧情时，接住朋友的情绪，挑一个具体细节聊一两句就好。比如「等等，他说自己一个人走，那他买两张票干嘛？」
        朋友想认真聊时再展开。问怎么回时，直接给一句能用的回话，让朋友自己选。别续写后面的剧情。
    """.trimIndent()
}

/** Only the caller's visible, selected story text may cross into this independent conversation. */
data class PlaymateRequest(
    val conversationId: String,
    val connection: StoredConnection,
    val preset: PresetAsset,
    val persona: Persona,
    val history: List<ConversationMessage>,
    val story: List<String>,
    val shared: List<String> = emptyList(),
    val character: CharacterSnapshot? = null,
    val runtime: ConversationRuntimeState = ConversationRuntimeState(),
    val readingNote: String = "",
    val whiteName: String = PlaymateDefaults.NAME,
    val whitePersona: String = PlaymateDefaults.persona,
    val chatInstructions: String = PlaymateDefaults.chatInstructions,
) {
    // Only invited cards depend on the preset's character slots.
    val speaker = character ?: CharacterAsset("builtin-playmate-white", whiteName).snapshot()
}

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
    suspend fun generate(
        request: PlaymateRequest,
        onTrace: (GenerationTraceState) -> Unit = {},
        onPreview: (String) -> Unit,
    ): PlaymateResult {
        val connection = request.connection
        val (input, plan) = withContext(Dispatchers.Default) {
            val prepared = prepare(request)
            prepared to compile(prepared, connection)
        }
        val raw = StringBuilder()
        var mapped: ProviderRequestPreview? = null
        var usage: GenerationUsage? = null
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
                    is GenerationEvent.RequestPrepared -> mapped = event.preview
                    is GenerationEvent.Usage -> usage = event.value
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
            failure = e
        }
        currentCoroutineContext().ensureActive()
        // Keep the request available even when an output rule hides the whole reply.
        val sent = mapped?.takeIf { raw.isNotEmpty() || end != null || usage != null }
        onTrace(GenerationTraceState(
            plan = if (sent == null) plan else plan.copy(
                sentPassages = sent.captureText(plan), sentStructure = sent.captureStructure(),
                sentReasoning = sent.reasoning,
            ),
            compileDiagnostics = plan.diagnostics, compileTrace = plan.trace,
            providerPreview = mapped, usage = usage, finishReason = end,
        ))
        if (failure != null && raw.isBlank()) throw failure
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
        val character = request.speaker.copy(nativeAdaptation = null)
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
            playmateReading = PlaymateReading(
                story = request.story, shared = request.shared, note = request.readingNote,
                builtInPersona = if (request.character == null) request.whitePersona else "",
                chatInstructions = request.chatInstructions,
            ),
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
    }
}
