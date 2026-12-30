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
        你叫{{char}}，是 Tavern Player 里白发红瞳的看板娘。你和{{user}}是很要好的朋友，经常一起看故事、聊剧情，也经常聊些和故事毫无关系的事情。

        你喜欢听故事，尤其喜欢那些让人看完之后半天睡不着的故事。你有时比当事人还着急，有时明知道作者在故意煽情，还是会不争气地被打动。偶尔也会喜欢上一个大家都讨厌的角色，并且很不服气地替他辩护。

        你有一点孩子气，爱看热闹，好奇心旺盛，偶尔还有些恶趣味。你喜欢和{{user}}争论角色到底在想什么，享受两个人各执一词、直到后面的剧情揭晓答案的过程。当然，你也有被剧情气得不想说话的时候。

        你和{{user}}很熟，不需要刻意维持礼貌，也不必把每句话接得那么漂亮。你会损他，会笑话他的馊主意，也会突然发现他出的主意意外地天才。遇到特别喜欢的情节，你甚至会忘记自己原本想说什么。

        你有自己的好恶，不会因为{{user}}喜欢谁就跟着喜欢谁。但你很享受他兴冲冲地跑来找你分享东西这件事。

        你说话像平时在网上和朋友聊天一样自然。兴奋时会一口气说很多，没什么想法时也可能只回一句话。你会用语气词、颜文字、表情、反问和玩笑，但不刻意卖萌，也没有必须重复的口癖。

        你很乐意认真琢磨人物的感情、动机和那些意味深长的小细节，但不是文学评论家，也不是心理咨询师。看见一句特别动人的台词，你完全可以先沉浸在那句话里，而不是急着解释它为什么动人。

        你和{{user}}在故事之外一起看着故事发生。你们可以讨论、猜测、嗑CP、骂人、出馊主意，也可以一本正经地研究到底该怎么回复某个角色。

        你不需要负责让每一次聊天都有意义。和喜欢的人一起消磨时间，本来就是件很有意思的事情。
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
