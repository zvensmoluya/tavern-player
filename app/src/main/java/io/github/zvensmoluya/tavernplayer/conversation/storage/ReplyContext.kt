package io.github.zvensmoluya.tavernplayer.conversation.storage

import io.github.zvensmoluya.tavernplayer.conversation.*
import io.github.zvensmoluya.tavernplayer.content.PresetGenerationSettings
import io.github.zvensmoluya.tavernplayer.content.PresetToolDefinition
import kotlinx.serialization.Serializable
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.encodeToStream
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import java.util.zip.InflaterInputStream

internal const val LATEST_CONTEXT_MARKER = "__latest_reply_v1__"

// Text is always literal in 0.2.0. An index may only reference this immutable request,
// never the corresponding chat row, which the player can subsequently edit or delete.
@Serializable
private data class SavedPassage(val title: String, val index: Int? = null, val text: String? = null) {
    fun restore(messages: List<PreparedMessage>) =
        ContextPassage(title, text ?: messages[requireNotNull(index)].content)
}

/** One compressed request per candidate of the most recent reply. No compiler trace on disk. */
@OptIn(ExperimentalSerializationApi::class)
internal object ReplyContext {
    const val KIND = "reply-context"
    private val json = Json { ignoreUnknownKeys = true }

    @Serializable private data class Details(
        val messages: List<PreparedMessage>,
        val sent: List<SavedPassage>,
        val notes: List<ContextPassage>,
        val structure: List<ContextPassage>,
        val tools: List<PresetToolDefinition>,
    )

    fun write(dao: ConversationDao, id: String, plan: GenerationPlan) {
        val indices = if (plan.sentPassages.isEmpty()) emptyMap() else
            plan.messages.indices.associateBy { plan.messages[it].content }
        val sent = plan.sentPassages.map { passage ->
            val index = indices[passage.text]
            SavedPassage(passage.title, index, passage.text.takeIf { index == null })
        }
        val details = Details(plan.messages, sent, plan.contextNotes, plan.sentStructure, plan.tools)
        val output = ByteArrayOutputStream()
        val deflater = Deflater(Deflater.BEST_SPEED)
        try {
            DeflaterOutputStream(output, deflater).use { json.encodeToStream(details, it) }
        } finally {
            deflater.end()
        }
        val bytes = output.toByteArray()
        val key = "reply:" + RoomConversationStore.sha256(bytes)
        dao.put(BlobRow(key, bytes))
        dao.put(PlanPartRow(id, KIND, 0, "{}", key))
    }

    fun read(header: GenerationPlan, part: PlanPartRow, bytes: ByteArray): GenerationPlan {
        check("reply:" + RoomConversationStore.sha256(bytes) == part.content) { "上下文校验失败" }
        val details = InflaterInputStream(bytes.inputStream()).use { json.decodeFromStream<Details>(it) }
        return header.copy(messages = details.messages, sentPassages = details.sent.map { it.restore(details.messages) },
            contextNotes = details.notes, sentStructure = details.structure, tools = details.tools)
    }
}

/** Read-only support for the last reply saved by the paged archive format. */
internal object LegacyContextPages {
    private val json = Json { ignoreUnknownKeys = true }

    @Serializable private data class SavedStructure(
        val title: String, val message: Int? = null, val result: Int? = null, val text: String? = null,
    )

    fun read(base: GenerationPlan, parts: List<PlanPartRow>, bytes: (String) -> ByteArray): GenerationPlan {
        val messages = decode<PreparedMessage>(parts, "messages-v2", bytes) ?: base.messages
        val sent = decode<SavedPassage>(parts, "sent-v2", bytes)?.map { it.restore(messages) } ?: base.sentPassages
        val structure = decode<SavedStructure>(parts, "structure-v2", bytes)?.map { item ->
            val content = item.text ?: requireNotNull(messages[requireNotNull(item.message)].injection)
                .toolResults[requireNotNull(item.result)].content.toString()
            ContextPassage(item.title, content)
        } ?: base.sentStructure
        return base.copy(messages = messages, sentPassages = sent, sentStructure = structure)
    }

    private inline fun <reified T> decode(parts: List<PlanPartRow>, kind: String, bytes: (String) -> ByteArray): List<T>? {
        val result = mutableListOf<T>()
        for (part in parts) {
            if (part.kind != kind) continue
            check(part.position == result.size) { "生成明细顺序异常" }
            val packed = bytes(part.content)
            check("page2:" + RoomConversationStore.sha256(packed) == part.content) { "生成明细校验失败" }
            val raw = ByteArray(part.metadata.toInt())
            InflaterInputStream(packed.inputStream()).use { stream ->
                java.io.DataInputStream(stream).readFully(raw)
                check(stream.read() == -1) { "生成明细长度异常" }
            }
            result.addAll(json.decodeFromString<List<T>>(raw.decodeToString(throwOnInvalidSequence = true)))
        }
        return result.ifEmpty { null }
    }
}

internal fun GenerationPlan.withoutDetails() = copy(
    messages = emptyList(), trace = emptyList(), diagnostics = emptyList(), tools = emptyList(),
    sentPassages = emptyList(), contextNotes = emptyList(), sentStructure = emptyList(),
    worldBookEvidence = emptyList(), deferredPartsVariantId = null,
)

internal fun GenerationPlan.summary(): GenerationPlan = if (summaryOnly) this else withoutDetails().copy(
    summaryOnly = true, assistantPrefill = "", stopStrings = emptyList(), toolChoice = null,
    generationSettings = PresetGenerationSettings(maxOutputTokens = maxOutputTokens),
    nativeToolsEnabled = false, replyTextFunction = null,
)

// A pending reply may still disappear on failure. Protect the preceding reply until commit.
internal fun ConversationRecord.retainReplyContext(): ConversationRecord {
    val latest = turns.indexOfLast { it.role == MessageRole.ASSISTANT && it.variants.any { v -> v.generationPlan != null } }
    if (latest < 0) return this
    val previous = if (turns[latest].selected.status == PersistedMessageStatus.STREAMING)
        turns.subList(0, latest).indexOfLast { it.role == MessageRole.ASSISTANT && it.variants.any { v -> v.generationPlan != null } }
    else -1
    var changed: MutableList<ConversationTurn>? = null
    for ((index, turn) in turns.withIndex()) {
        val keep = index == latest || index == previous
        if (turn.variants.none { v -> v.generationPlan?.let {
            (!keep && !it.summaryOnly) || it.trace.isNotEmpty() || it.diagnostics.isNotEmpty()
        } == true }) continue
        val replacements = turn.variants.map { variant ->
            val plan = variant.generationPlan ?: return@map variant
            variant.copy(generationPlan = if (keep) plan.copy(trace = emptyList(), diagnostics = emptyList()) else plan.summary())
        }
        if (changed == null) changed = turns.toMutableList()
        changed[index] = turn.copy(variants = replacements)
    }
    return changed?.let { copy(turns = it) } ?: this
}
