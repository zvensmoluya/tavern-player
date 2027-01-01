package io.github.zvensmoluya.tavernplayer.conversation.web

import io.github.zvensmoluya.tavernplayer.conversation.ChatMessageState
import io.github.zvensmoluya.tavernplayer.conversation.ChatUiState
import io.github.zvensmoluya.tavernplayer.conversation.MessageRole
import kotlinx.serialization.json.*

/** A view of the last publication, without retaining the generation trace or a second rendered history. */
internal class BrowserMessages(state: ChatUiState) {
    private val conversation = state.conversationId
    private val prefix = state.messagePrefixKey
    private val raw = state.browserSnapshot["messages"]?.jsonArray ?: JsonArray(emptyList())
    private val ui = state.messages

    private fun displayText(message: JsonObject, display: ChatMessageState?) =
        display?.displayContent ?: message["message"]?.jsonPrimitive?.content.orEmpty()

    private fun render(message: JsonObject, display: ChatMessageState?) = buildJsonObject {
        message.forEach { (key, value) -> put(key, value) }
        put("display", displayText(message, display))
        display?.replyNotice?.let { put("replyNotice", it) }
        putJsonArray("reasoning") { display?.displayReasoning?.forEach { add(it) } }
    }

    fun all(): JsonArray {
        val displays = ui.associateBy { it.message.id }
        return JsonArray(raw.map { render(it.jsonObject, displays[it.jsonObject.messageId]) })
    }

    // Guidance belongs to the trusted shell only, never to an author snapshot or message.
    fun guidance() = buildJsonObject {
        for (item in ui) if (item.message.role == MessageRole.USER && item.turnGuidance.isNotBlank()) {
            put(item.message.id, item.turnGuidance)
        }
    }

    fun putDelta(packet: JsonObjectBuilder, before: BrowserMessages) {
        if (raw === before.raw && ui === before.ui) {
            packet.put("messages", JsonArray(emptyList()))
            return
        }
        // The session keeps this identity across any number of coalesced tail previews.
        // Check the last turn independently, since it may have been replaced completely.
        if (prefix != null && prefix === before.prefix && conversation == before.conversation &&
            raw.isNotEmpty() && raw.size == before.raw.size && ui.size == raw.size && before.ui.size == raw.size &&
            raw.last().jsonObject.turnId == before.raw.last().jsonObject.turnId &&
            raw.last().jsonObject.messageId == ui.last().message.id &&
            before.raw.last().jsonObject.messageId == before.ui.last().message.id
        ) {
            val last = raw.last().jsonObject
            packet.putJsonArray("messages") {
                if (changed(last, ui.last(), before.raw.last().jsonObject, before.ui.last())) add(render(last, ui.last()))
            }
            if (ui.last().message.role == MessageRole.USER || before.ui.last().message.role == MessageRole.USER) {
                putGuidanceChange(packet, before)
            }
            return
        }

        val prior = before.raw.associateBy { it.jsonObject.turnId }
        val oldUi = before.ui.associateBy { it.message.id }
        val displays = ui.associateBy { it.message.id }
        var reordered = raw.size != before.raw.size
        packet.putJsonArray("messages") {
            raw.forEachIndexed { index, element ->
                val message = element.jsonObject
                if (!reordered && message.turnId != before.raw[index].jsonObject.turnId) reordered = true
                val old = prior[message.turnId]?.jsonObject
                val display = displays[message.messageId]
                if (old == null || changed(message, display, old, oldUi[old.messageId])) add(render(message, display))
            }
        }
        if (reordered) packet.put("order", JsonArray(raw.map { it.jsonObject.turnId }))
        if (ui !== before.ui) putGuidanceChange(packet, before)
    }

    private fun putGuidanceChange(packet: JsonObjectBuilder, before: BrowserMessages) {
        val current = guidance()
        if (current != before.guidance()) packet.put("turnGuidance", current)
    }

    private fun changed(message: JsonObject, display: ChatMessageState?, old: JsonObject, oldDisplay: ChatMessageState?): Boolean {
        if (message !== old && message != old) return true
        if (display === oldDisplay) return false
        return displayText(message, display) != displayText(old, oldDisplay) ||
            display?.replyNotice != oldDisplay?.replyNotice || display?.displayReasoning.orEmpty() != oldDisplay?.displayReasoning.orEmpty()
    }

    private val JsonObject.messageId get() = get("id")?.jsonPrimitive?.content
    private val JsonObject.turnId get() = getValue("turnId")
}
