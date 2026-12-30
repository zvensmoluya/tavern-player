package io.github.zvensmoluya.tavernplayer.conversation

import io.github.zvensmoluya.tavernplayer.content.CharacterDepthPrompt
import io.github.zvensmoluya.tavernplayer.content.ContentRole
import io.github.zvensmoluya.tavernplayer.content.PresetAsset
import io.github.zvensmoluya.tavernplayer.content.PresetGenerationSettings
import io.github.zvensmoluya.tavernplayer.content.PresetInjectionPosition
import io.github.zvensmoluya.tavernplayer.content.PresetPromptDefinition
import io.github.zvensmoluya.tavernplayer.content.PresetPromptOrderEntry
import io.github.zvensmoluya.tavernplayer.content.PresetReasoningEffort
import io.github.zvensmoluya.tavernplayer.content.PresetToolDefinition
import io.github.zvensmoluya.tavernplayer.content.SPresetMessageInjection
import java.time.Instant
import java.time.ZoneId
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

typealias CharacterAsset = io.github.zvensmoluya.tavernplayer.content.CharacterAsset
typealias CharacterSnapshot = io.github.zvensmoluya.tavernplayer.content.CharacterSnapshot

@Serializable
enum class MessageRole { SYSTEM, USER, ASSISTANT }

typealias InjectionPosition = PresetInjectionPosition
typealias PromptDefinition = PresetPromptDefinition
typealias PromptOrderEntry = PresetPromptOrderEntry
typealias Preset = PresetAsset

@Serializable
data class ExampleMessage(val role: MessageRole, val content: String)

@Serializable
data class DialogueExample(val messages: List<ExampleMessage>)

data class DepthPrompt(
    val content: String,
    val role: MessageRole = MessageRole.SYSTEM,
    val depth: Int = 4,
    val order: Int = 100,
)

@Suppress("FunctionName")
fun CharacterAsset(
    id: String,
    name: String,
    description: String = "",
    personality: String = "",
    scenario: String = "",
    firstMessage: String = "",
    alternateFirstMessages: List<String> = emptyList(),
    examples: List<DialogueExample> = emptyList(),
    systemPrompt: String = "",
    postHistoryInstructions: String = "",
    depthPrompt: DepthPrompt? = null,
): CharacterAsset = io.github.zvensmoluya.tavernplayer.content.CharacterAsset(
    id = id,
    name = name,
    description = description,
    personality = personality,
    scenario = scenario,
    firstMessage = firstMessage,
    alternateFirstMessages = alternateFirstMessages.toList(),
    rawMessageExamples = encodeDialogueExamples(examples),
    systemPrompt = systemPrompt,
    postHistoryInstructions = postHistoryInstructions,
    depthPrompt = depthPrompt?.let {
        CharacterDepthPrompt(it.content, it.role.toContentRole(), it.depth, it.order)
    },
)

val CharacterSnapshot.examples: List<DialogueExample>
    get() = parseDialogueExamples(rawMessageExamples, promptName, "User")

@Serializable
data class Persona(
    val id: String,
    val name: String,
    val avatar: String? = null,
    val description: String = "",
)

@Serializable
data class ReasoningBlock(val text: String = "", val signature: String? = null)

@Serializable
data class ConversationMessage(
    val id: String,
    val role: MessageRole,
    val content: String,
    val authorName: String,
    val sourceText: String = content,
    val stateConfirmation: String? = null,
    val reasoning: List<ReasoningBlock> = emptyList(),
    val adapterId: String? = null,
    val createdAtEpochMillis: Long = 0,
)

@Serializable
data class MacroValue(val text: String, val numeric: Boolean = false)

@Serializable
data class WorldBookEntryRuntimeState(
    val stickyRemaining: Int = 0,
    val cooldownRemaining: Int = 0,
    val lastActivatedTurn: Int? = null,
)

@Serializable
data class WorldBookActivationOverrides(
    val books: Map<String, Boolean> = emptyMap(),
    val entries: Map<String, Map<String, Boolean>> = emptyMap(),
) {
    fun isBookEnabled(bookId: String): Boolean = books[bookId] ?: true

    fun isEntryEnabled(bookId: String, entryId: String, definitionEnabled: Boolean): Boolean =
        isBookEnabled(bookId) && (entries[bookId]?.get(entryId) ?: definitionEnabled)
}

/**
 * 玩家与作者程序在这场对话内对世界书的意图。
 *
 * 属于会话而不是消息候选：切候选或回溯不应回退"我选了哪个变体"。由剧情派生的运行状态
 * （sticky / cooldown / delay）仍然跟随候选检查点，留在 [ConversationRuntimeState] 里。
 */
@Serializable
data class ConversationWorldBookState(
    val activation: WorldBookActivationOverrides = WorldBookActivationOverrides(),
    /** 「必定生效」的书：其中已启用的条目按常开处理，并跳过概率。启停、分组、顺序与位置照常。 */
    val forcedBooks: Set<String> = emptySet(),
    /** 被改写过正文的条目 id → 改写前的原文，用于标明"已改过"并提供恢复。 */
    val editedContent: Map<String, String> = emptyMap(),
    /** 玩家手动调整独立于作者程序；不修改角色资产或会话中的作者原文。 */
    val playerOverrides: Map<String, Map<String, WorldBookEntryOverride>> = emptyMap(),
    val characterSettingOverrides: Map<CharacterSetting, String> = emptyMap(),
    val borrowedBooks: List<BorrowedWorldBook> = emptyList(),
) {
    fun isEdited(entryId: String): Boolean = entryId in editedContent

    fun hasChanges(): Boolean = forcedBooks.isNotEmpty() || activation.books.isNotEmpty() ||
        activation.entries.values.any { it.isNotEmpty() } || editedContent.isNotEmpty() ||
        playerOverrides.isNotEmpty() || characterSettingOverrides.isNotEmpty() || borrowedBooks.isNotEmpty()
}

@Serializable
enum class WorldBookEntryMode { DISABLED, AUTO, FORCED }

@Serializable
data class WorldBookEntryOverride(
    val mode: WorldBookEntryMode? = null,
    /** null 为使用作者内容；空字符串是玩家明确清空正文。 */
    val content: String? = null,
)

@Serializable
data class ConversationStateSnapshot(
    val values: Map<String, JsonElement> = emptyMap(),
)

/** Opaque upstream state, bound to the exact engine bundle and card program that produced it. */
@Serializable
data class MvuStateSnapshot(
    val bundleSha256: String,
    val programSha256: String,
    val data: kotlinx.serialization.json.JsonObject,
)

@Serializable
data class ConversationRuntimeState(
    val localVariables: Map<String, MacroValue> = emptyMap(),
    val worldBookEntries: Map<String, WorldBookEntryRuntimeState> = emptyMap(),
    val conversationState: ConversationStateSnapshot = ConversationStateSnapshot(),
    val setupCommit: ConversationSetupCommit? = null,
    val memories: Map<String, ConversationMemory> = emptyMap(),
    val generationIndex: Int = 0,
    val lastGenerationType: String = "normal",
    val mvuState: MvuStateSnapshot? = null,
    val scriptState: kotlinx.serialization.json.JsonObject? = null,
    val nativeCommitId: String? = null,
    val browserChatVariables: kotlinx.serialization.json.JsonObject = kotlinx.serialization.json.JsonObject(emptyMap()),
    val browserScriptVariables: Map<String, kotlinx.serialization.json.JsonObject> = emptyMap(),
)

@Serializable
data class ConversationMemory(
    val content: String,
    val sourceVariantIds: List<String>,
    val assistantReplyCount: Int,
    val model: String,
    val inputTokens: Long? = null,
    val outputTokens: Long? = null,
)

@Serializable
data class ConversationSetupCommit(val formId: String)

data class NormalGenerationInput(
    val character: CharacterSnapshot,
    val persona: Persona,
    val history: List<ConversationMessage>,
    val preset: Preset,
    val runtimeState: ConversationRuntimeState = ConversationRuntimeState(),
    /** 会话级的世界书意图（启停、必定生效、已改写正文）；与 runtimeState 分开归属。 */
    val worldBookState: ConversationWorldBookState = ConversationWorldBookState(),
    val conversationId: String = "preview",
    val generationId: String = "preview-0",
    val inputText: String = history.lastOrNull { it.role == MessageRole.USER }?.content.orEmpty(),
    val modelId: String = "",
    val modelContextTokens: Int? = null,
    val modelOutputTokens: Int? = null,
    val firstIncludedMessageId: Int? = null,
    val firstDisplayedMessageId: Int? = 0,
    val lastSwipeId: Int = 1,
    val currentSwipeId: Int = 1,
    val allChatLastMessageId: Int? = history.lastIndex.takeIf { it >= 0 },
    val evaluationInstant: Instant = Instant.now(),
    val evaluationZoneId: ZoneId = ZoneId.systemDefault(),
    val chatRangeResolutionPass: Int = 0,
    val ejsRenderer: (EjsTemplateRequest) -> EjsResult = { throw EjsRenderRequired(it) },
    val ejsSnapshot: EjsVariableSnapshot? = null,
    /** Literal placeholders inside templates must be stable across re-clipping of this same generation. */
    internal val literalNonce: String = java.util.UUID.randomUUID().toString(),
    val turnGuidance: String = "",
    val spresetDecisions: SPresetEntryDecisions = SPresetEntryDecisions(),
    val spresetPostScript: SPresetPostScript? = null,
    val spresetFinalRequest: SPresetFinalRequest? = null,
    val diceToolEnabled: Boolean = false,
    /** Evaluated once by the authorized host, reused across compiler passes and token re-clips. */
    val boundTools: List<PresetToolDefinition> = emptyList(),
    val toolDiagnostics: List<CompilationDiagnostic> = emptyList(),
    val rewrite: RewriteRequest? = null,
    /** Read-only story excerpts for a playmate request. Never part of the playmate's own history. */
    val playmateReading: PlaymateReading? = null,
)

@Serializable
data class PromptOrigin(val stage: String, val sourceIds: List<String>)

@Serializable
data class PreparedMessage(
    val role: MessageRole,
    val content: String,
    val origin: PromptOrigin,
    val authorName: String? = null,
    val reasoning: List<ReasoningBlock> = emptyList(),
    val adapterId: String? = null,
    /** 必选内容需要保留正文，不能与结构化消息绑定冲突。 */
    val required: Boolean = false,
    val sources: List<ContextSource> = emptyList(),
    /** An indivisible call/result pair, either a static example or a single live continuation. */
    val injection: SPresetMessageInjection? = null,
    /** Provider-specific ordered content for this continuation only. Never persisted or supplied by scripts. */
    @Transient val toolReplay: JsonArray? = null,
)

@Serializable
enum class DiagnosticSeverity { WARNING, ERROR }

@Serializable
data class CompilationDiagnostic(
    val severity: DiagnosticSeverity,
    val code: String,
    val message: String,
    val sourceId: String? = null,
)

@Serializable
data class CompilationTraceEntry(
    val stage: String,
    val sourceIds: List<String>,
    val decision: String,
    val role: MessageRole? = null,
    val content: String? = null,
)

/** Ephemeral link from the expanded entry to the actual rows that carried it. */
data class WorldBookEvidence(
    val bookId: String,
    val entryId: String,
    val text: String,
    val title: String,
    val messageIndices: List<Int>,
)

@Serializable
data class GenerationPlan(
    val messages: List<PreparedMessage>,
    val maxOutputTokens: Int,
    val assistantPrefill: String,
    val presetId: String,
    val presetName: String,
    val presetContentSha256: String = "",
    val generationSettings: PresetGenerationSettings = PresetGenerationSettings(
        maxOutputTokens = maxOutputTokens,
    ),
    val diagnostics: List<CompilationDiagnostic>,
    val trace: List<CompilationTraceEntry>,
    val runtimeState: ConversationRuntimeState = ConversationRuntimeState(),
    val activatedWorldBookEntries: List<String> = emptyList(),
    /** 基于最终请求正文核对的内容；null 表示旧记录没有这项证据。 */
    val worldBookInjections: Map<String, Map<String, WorldBookInjectionStatus>>? = null,
    @Transient val worldBookEvidence: List<WorldBookEvidence> = emptyList(),
    val contextNotes: List<ContextPassage> = emptyList(),
    val sentPassages: List<ContextPassage> = emptyList(),
    /** Historical candidate. Its prompt was retired and must not be reconstructed from today's settings. */
    val summaryOnly: Boolean = false,
    /** Room retained the request details for this variant. The in-memory lists are unloaded. */
    @Transient val deferredPartsVariantId: String? = null,
    val stopStrings: List<String> = emptyList(),
    val tools: List<PresetToolDefinition> = emptyList(),
    val toolChoice: String? = null,
    /** Only the provider-mapped fields, with signature values redacted. */
    val sentStructure: List<ContextPassage> = emptyList(),
    val nativeToolCall: NativeToolCallRecord? = null,
    /** A saved plan can describe a tool call but can never authorize another one. */
    @Transient val nativeToolsEnabled: Boolean = false,
    /** A display-only Responses function selected locally for this request. Never execute it. */
    @Transient val replyTextFunction: String? = null,
    /** Before any final-request script. Absent in older plans. */
    val presetReasoningEffort: PresetReasoningEffort? = null,
    val sentReasoning: ReasoningRequest? = null,
)

/** Only public control fields, never thought text or signatures. Empty means no effort was sent. */
@Serializable
data class ReasoningRequest(
    val parameters: Map<String, String>,
    val note: String? = null,
)

@Serializable
data class NativeToolCallRecord(
    val generationId: String,
    val callId: String,
    val name: String,
    val arguments: JsonObject,
    val result: JsonElement,
    val followUpStarted: Boolean = false,
    val followUpConfirmed: Boolean = false,
    val followUpMaxOutputTokens: Int? = null,
    val displayName: String = "",
    val formattedMessage: String = "",
    val followUpReasoning: ReasoningRequest? = null,
)

@Serializable
enum class WorldBookInjectionStatus { INCLUDED, NOT_INCLUDED, UNCONFIRMED }

sealed interface CompilationResult {
    data class Success(val plan: GenerationPlan) : CompilationResult
    data class Failure(
        val diagnostics: List<CompilationDiagnostic>,
        val trace: List<CompilationTraceEntry> = emptyList(),
    ) : CompilationResult
}

sealed interface TextExpansionResult {
    data class Success(
        val text: String,
        val runtimeState: ConversationRuntimeState = ConversationRuntimeState(),
        val diagnostics: List<CompilationDiagnostic> = emptyList(),
    ) : TextExpansionResult
    data class Failure(val diagnostic: CompilationDiagnostic) : TextExpansionResult
}

@Serializable
enum class PersistedMessageStatus { COMPLETE, STREAMING, PARTIAL, INTERRUPTED, CANCELLED, ERROR }

@Serializable
enum class ReplyIssue { CONTEXT_LIMIT, OUTPUT_LIMIT, FILTERED, EARLY_END, MISSING_END, TIMEOUT, DISCONNECTED, SIZE_LIMIT, PROTOCOL, PROCESSING }

/** Counts are service reports. A missing metric is distinct from a reported zero. */
@Serializable
data class GenerationUsage(
    val inputTokens: Long? = null,
    val outputTokens: Long? = null,
    val totalTokens: Long? = null,
    val cachedTokens: Long? = null,
    val reasoningTokens: Long? = null,
    val cacheWriteTokens: Long? = null,
)

@Serializable
data class MessageVariant(
    val id: String,
    val message: ConversationMessage,
    val status: PersistedMessageStatus = PersistedMessageStatus.COMPLETE,
    val presetId: String? = null,
    val presetName: String? = null,
    val presetContentSha256: String? = null,
    val adapterId: String? = null,
    val model: String? = null,
    val finishReason: String? = null,
    val inputTokens: Long? = null,
    val outputTokens: Long? = null,
    val totalTokens: Long? = null,
    val cachedTokens: Long? = null,
    val reasoningTokens: Long? = null,
    val cacheWriteTokens: Long? = null,
    val requestUsages: List<GenerationUsage> = emptyList(),
    /** Older Anthropic records combined cache writes with reads and excluded both from input. */
    val separateCacheCounts: Boolean = false,
    val generationPlan: GenerationPlan? = null,
    val edited: Boolean = false,
    val runtimeStateBefore: ConversationRuntimeState? = null,
    val projectionRuntimeStateBefore: ConversationRuntimeState? = null,
    val runtimeStateAfter: ConversationRuntimeState? = null,
    // 原件中的开场位置：0 为 firstMessage，后续为 alternateFirstMessages；普通生成没有此值。
    val openingSourceIndex: Int? = null,
    val playerChoiceCommits: List<ConversationPlayerChoiceCommit> = emptyList(),
    val nativeOperations: List<NativeOperationRecord> = emptyList(),
    val browserVariables: kotlinx.serialization.json.JsonObject = kotlinx.serialization.json.JsonObject(emptyMap()),
    val browserHidden: Boolean = false,
    val browserOwnVariables: Boolean = false,
    val browserExtra: kotlinx.serialization.json.JsonObject = kotlinx.serialization.json.JsonObject(emptyMap()),
    val browserHead: ConversationRuntimeState? = null,
    val browserDisplayChanges: Map<String, String> = emptyMap(),
    val replyIssue: ReplyIssue? = null,
    /** 仅供回看和重做本轮，不能放进 ConversationMessage 或作者页面的消息快照。 */
    val turnGuidance: String = "",
)

@Serializable
data class ConversationTurn(
    val id: String,
    val role: MessageRole,
    val variants: List<MessageVariant>,
    val selectedVariantIndex: Int = 0,
) {
    val selected: MessageVariant
        get() = variants[selectedVariantIndex.coerceIn(0, variants.lastIndex)]
}

@Serializable
enum class ConversationExecutionMode { LEGACY_NATIVE, BROWSER }

@Serializable
data class ConversationRecord(
    val schemaVersion: Int = 3,
    val id: String,
    val character: CharacterSnapshot,
    val persona: Persona,
    val turns: List<ConversationTurn>,
    val runtimeState: ConversationRuntimeState = ConversationRuntimeState(),
    val createdAtEpochMillis: Long,
    val updatedAtEpochMillis: Long,
    val draft: String = "",
    val choiceDraft: ConversationChoiceDraft? = null,
    val nativeDraftOrigin: NativeDraftOrigin? = null,
    /** 玩家与作者程序在这场对话内对世界书的意图；不随消息候选回退。 */
    val worldBookState: ConversationWorldBookState = ConversationWorldBookState(),
    // Missing field in an existing record must retain its original execution path.
    val executionMode: ConversationExecutionMode = ConversationExecutionMode.LEGACY_NATIVE,
    val commitRevision: Long = 0,
    val draftSeq: Long = 0,
    val draftGuidance: String = "",
    val diceToolEnabled: Boolean = false,
    val presetToolsAuthorization: String = "",
)

@Serializable
data class ConversationPlayerChoiceCommit(
    val id: String,
    val choiceId: String,
    val title: String,
    val stateKey: String,
    val previousValue: String,
    val value: String,
    val draft: String,
)

@Serializable
data class ConversationChoiceDraft(val variantId: String, val commitId: String, val text: String)

/** 用户改写草稿后，它成为普通输入；未改写的选择草稿不能悄悄带到另一候选。 */
fun ConversationRecord.withDraft(value: String, guidance: String = draftGuidance): ConversationRecord =
    copy(draft = value, draftGuidance = guidance,
        draftSeq = draftSeq + if (draft == value && draftGuidance == guidance) 0 else 1,
        choiceDraft = choiceDraft?.takeIf { it.text == value }, nativeDraftOrigin = nativeDraftOrigin?.takeIf { it.text == value })

fun ConversationRecord.reconcileChoiceDraft(): ConversationRecord {
    nativeDraftOrigin?.let { origin ->
        if (draft != origin.text) return copy(nativeDraftOrigin = null).reconcileChoiceDraft()
        if (turns.none { it.selected.id == origin.variantId && it.selected.nativeOperations.any { op -> op.id == origin.operationId } })
            return copy(draft = "", nativeDraftOrigin = null).reconcileChoiceDraft()
    }
    val origin = choiceDraft ?: return this
    if (draft != origin.text) return copy(choiceDraft = null)
    val stillSelected = turns.any { turn ->
        turn.selected.id == origin.variantId && turn.selected.playerChoiceCommits.any { it.id == origin.commitId }
    }
    return if (stillSelected) this else copy(draft = "", choiceDraft = null)
}

fun ContentRole.toMessageRole(): MessageRole = when (this) {
    ContentRole.SYSTEM -> MessageRole.SYSTEM
    ContentRole.USER -> MessageRole.USER
    ContentRole.ASSISTANT -> MessageRole.ASSISTANT
}

fun MessageRole.toContentRole(): ContentRole = when (this) {
    MessageRole.SYSTEM -> ContentRole.SYSTEM
    MessageRole.USER -> ContentRole.USER
    MessageRole.ASSISTANT -> ContentRole.ASSISTANT
}

fun parseDialogueExamples(raw: String, characterName: String, userName: String): List<DialogueExample> {
    if (raw.isBlank()) return emptyList()
    val normalized = raw
        .replace("{{char}}", characterName, ignoreCase = true)
        .replace("<char>", characterName, ignoreCase = true)
        .replace("<bot>", characterName, ignoreCase = true)
        .replace("{{user}}", userName, ignoreCase = true)
        .replace("<user>", userName, ignoreCase = true)
    return normalized.split(Regex("(?im)^\\s*<START>\\s*$"))
        .map(String::trim)
        .filter(String::isNotEmpty)
        .mapNotNull { block ->
            val messages = mutableListOf<ExampleMessage>()
            var role: MessageRole? = null
            val content = StringBuilder()
            fun flush() {
                val currentRole = role ?: return
                messages += ExampleMessage(currentRole, content.toString().trim())
                content.clear()
            }
            block.lineSequence().forEach { line ->
                val userPrefix = "$userName:"
                val charPrefix = "$characterName:"
                when {
                    line.startsWith(userPrefix, ignoreCase = true) -> {
                        flush()
                        role = MessageRole.USER
                        content.append(line.substring(userPrefix.length).trimStart())
                    }
                    line.startsWith(charPrefix, ignoreCase = true) -> {
                        flush()
                        role = MessageRole.ASSISTANT
                        content.append(line.substring(charPrefix.length).trimStart())
                    }
                    role != null -> {
                        if (content.isNotEmpty()) content.append('\n')
                        content.append(line)
                    }
                }
            }
            flush()
            messages.takeIf(List<ExampleMessage>::isNotEmpty)?.let(::DialogueExample)
        }
}

private fun encodeDialogueExamples(examples: List<DialogueExample>): String = examples.joinToString("\n") { example ->
    buildString {
        append("<START>\n")
        example.messages.forEach { message ->
            append(if (message.role == MessageRole.USER) "{{user}}: " else "{{char}}: ")
            append(message.content)
            append('\n')
        }
    }.trimEnd()
}
