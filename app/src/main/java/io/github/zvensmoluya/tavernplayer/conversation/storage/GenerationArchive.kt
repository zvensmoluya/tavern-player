package io.github.zvensmoluya.tavernplayer.conversation.storage

import io.github.zvensmoluya.tavernplayer.conversation.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import java.util.zip.InflaterInputStream

/**
 * Immutable pages belong to a single generation, with equal bytes shared by content_blob.
 * References are local indices into this snapshot, never into the editable chat or a parent.
 */
internal object GenerationArchive {
    const val MESSAGES = "messages-v2"
    const val TRACE = "trace-v2"
    const val SENT = "sent-v2"
    const val STRUCTURE = "structure-v2"
    private const val PAGE_SIZE = 64
    private const val MAX_PAGE_CHARS = 128 * 1024
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun write(dao: ConversationDao, id: String, plan: GenerationPlan, old: GenerationPlan?) {
        val changed = plan.messages !== old?.messages
        if (changed) {
            dao.deletePlanParts(id, "message")
            dao.deletePlanParts(id, "injection")
            dao.deletePlanParts(id, MESSAGES)
            // Align history independently of a changing number of system messages.
            var start = 0
            while (start < plan.messages.size) {
                val history = plan.messages[start].origin.stage == "chat-history"
                var end = start
                var chars = 0L
                while (end < plan.messages.size && end - start < PAGE_SIZE) {
                    val next = plan.messages[end]
                    if ((next.origin.stage == "chat-history") != history) break
                    val size = next.content.length + next.reasoning.sumOf { it.text.length.toLong() }
                    if (end > start && chars + size > MAX_PAGE_CHARS) break
                    chars += size
                    end++
                }
                // Keep a stable binary tail as messages are appended instead of copying a
                // nearly full history page into every successive request.
                if (history) end = start + Integer.highestOneBit(end - start)
                page(dao, id, MESSAGES, start, plan.messages.subList(start, end))
                start = end
            }
        }
        if (changed || plan.trace !== old.trace) {
            dao.deletePlanParts(id, "trace")
            dao.deletePlanParts(id, TRACE)
            val history = plan.messages.withIndex().filter { it.value.origin.stage == "chat-history" }
                .associate { it.value.origin.sourceIds to it.index }
            var final = 0
            val trace = plan.trace.map { entry ->
                val index = when (entry.stage) {
                    "final-message" -> final++
                    "chat-history" -> history[entry.sourceIds]
                    else -> null
                }
                val message = index?.let(plan.messages::getOrNull)
                if (index != null && message != null && entry.content == message.content &&
                    entry.role == message.role && entry.sourceIds == message.origin.sourceIds) {
                    SavedTrace(index, entry.stage, entry.decision)
                } else SavedTrace(original = entry)
            }
            pages(dao, id, TRACE, trace) { it.original?.content?.length ?: 0 }
        }
        if (changed || plan.sentStructure !== old.sentStructure) {
            dao.deletePlanParts(id, "sent-structure")
            dao.deletePlanParts(id, STRUCTURE)
            // A read_context result can contain the entire chat. Keep a local reference
            // only if the actual wire preview contains this same, unmodified tool result.
            val results: Map<String, Pair<Int, Int>> = if (plan.sentStructure.isEmpty()) emptyMap() else buildMap {
                plan.messages.forEachIndexed { index, row ->
                    row.injection?.toolResults?.forEachIndexed { result, item ->
                        put(item.content.toString(), index to result)
                    }
                }
            }
            val structure = plan.sentStructure.map { item ->
                val match = results[item.text]
                if (match == null) SavedStructure(item.title, text = item.text)
                else SavedStructure(item.title, message = match.first, result = match.second)
            }
            pages(dao, id, STRUCTURE, structure) { it.text?.length ?: 0 }
        }
        if (changed || plan.sentPassages !== old.sentPassages) {
            dao.deletePlanParts(id, "sent")
            dao.deletePlanParts(id, SENT)
            val texts = plan.messages.withIndex().associate { it.value.content to it.index }
            val passages = plan.sentPassages.map { passage ->
                val index = texts[passage.text]
                if (index == null) SavedPassage(passage.title, text = passage.text)
                else SavedPassage(passage.title, index)
            }
            pages(dao, id, SENT, passages) { it.text?.length ?: 0 }
        }
    }

    @Serializable private data class SavedTrace(
        val index: Int? = null, val stage: String = "", val decision: String = "",
        val original: CompilationTraceEntry? = null,
    )

    @Serializable private data class SavedStructure(
        val title: String, val message: Int? = null, val result: Int? = null, val text: String? = null,
    )

    @Serializable private data class SavedPassage(val title: String, val index: Int? = null, val text: String? = null)

    private inline fun <reified T> pages(dao: ConversationDao, id: String, kind: String, items: List<T>, size: (T) -> Int) {
        var start = 0
        while (start < items.size) {
            var end = start
            var chars = 0L
            while (end < items.size && end - start < PAGE_SIZE) {
                val length = size(items[end])
                if (end > start && chars + length > MAX_PAGE_CHARS) break
                chars += length
                end++
            }
            page(dao, id, kind, start, items.subList(start, end))
            start = end
        }
    }

    private inline fun <reified T> page(dao: ConversationDao, id: String, kind: String, start: Int, items: List<T>) {
        val bytes = json.encodeToString(items).encodeToByteArray()
        val deflater = Deflater(Deflater.BEST_SPEED)
        val output = ByteArrayOutputStream()
        try {
            DeflaterOutputStream(output, deflater).use { it.write(bytes) }
        } finally {
            deflater.end()
        }
        val packed = output.toByteArray()
        val key = "page2:" + RoomConversationStore.sha256(packed)
        dao.put(BlobRow(key, packed))
        dao.put(PlanPartRow(id, kind, start, bytes.size.toString(), key))
    }

    fun read(base: GenerationPlan, parts: List<PlanPartRow>, bytes: (String) -> ByteArray): GenerationPlan {
        val messages = decode<PreparedMessage>(parts, MESSAGES, bytes) ?: base.messages
        val trace = decode<SavedTrace>(parts, TRACE, bytes)?.map { entry ->
            entry.original ?: messages[requireNotNull(entry.index)].let {
                CompilationTraceEntry(entry.stage, it.origin.sourceIds, entry.decision, it.role, it.content)
            }
        } ?: base.trace
        val sent = decode<SavedPassage>(parts, SENT, bytes)?.map { passage ->
            ContextPassage(passage.title, passage.text ?: messages[requireNotNull(passage.index)].content)
        } ?: base.sentPassages
        val structure = decode<SavedStructure>(parts, STRUCTURE, bytes)?.map { item ->
            val content = item.text ?: requireNotNull(messages[requireNotNull(item.message)].injection)
                .toolResults[requireNotNull(item.result)].content.toString()
            ContextPassage(item.title, content)
        } ?: base.sentStructure
        return base.copy(messages = messages, trace = trace, sentPassages = sent, sentStructure = structure)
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

internal fun GenerationPlan.forDeferredRead(variantId: String) = copy(
    messages = emptyList(), trace = emptyList(), diagnostics = emptyList(), tools = emptyList(),
    sentPassages = emptyList(), contextNotes = emptyList(), sentStructure = emptyList(),
    deferredPartsVariantId = variantId,
)
