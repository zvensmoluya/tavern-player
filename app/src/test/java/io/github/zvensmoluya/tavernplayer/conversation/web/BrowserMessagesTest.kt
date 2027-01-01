package io.github.zvensmoluya.tavernplayer.conversation.web

import io.github.zvensmoluya.tavernplayer.conversation.ChatMessageState
import io.github.zvensmoluya.tavernplayer.conversation.ChatUiState
import io.github.zvensmoluya.tavernplayer.conversation.ConversationMessage
import io.github.zvensmoluya.tavernplayer.conversation.MessageRole
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class BrowserMessagesTest {
    private fun row(id: String, turn: String = id, content: String = id) = buildJsonObject {
        put("id", id)
        put("turnId", turn)
        put("variantId", "v-$id")
        put("message", content)
    }

    private fun item(id: String, role: MessageRole = MessageRole.ASSISTANT) =
        ChatMessageState(ConversationMessage(id, role, id, "Actor"))

    private fun state(raw: List<JsonObject>, ui: List<ChatMessageState>, key: Any? = null) =
        ChatUiState(conversationId = "test", messages = ui, messagePrefixKey = key,
            browserSnapshot = buildJsonObject { put("messages", JsonArray(raw)) })

    private fun delta(before: ChatUiState, next: ChatUiState) = buildJsonObject {
        BrowserMessages(next).putDelta(this, BrowserMessages(before))
    }

    @Test fun draftAndCoalescedTailPreviewsDoNotReadHistoricalRows() {
        val key = Any()
        var allowTail = false
        fun <T> guarded(last: T) = object : AbstractList<T>() {
            override val size = 5_000
            override fun get(index: Int): T {
                check(allowTail && index == lastIndex) { "Unexpected access at $index" }
                return last
            }
        }
        val before = state(guarded(row("a")), guarded(item("a")), key)
        val draft = before.copy(browserSnapshot = JsonObject(before.browserSnapshot + ("draft" to JsonPrimitive("new"))))
        assertEquals(buildJsonObject { putJsonArray("messages") {} }, delta(before, draft))
        allowTail = true
        val next = state(guarded(row("a", content = "abc")), guarded(item("a").copy(displayContent = "ABC")), key)
        val packet = delta(draft, next)
        val changed = packet.getValue("messages").jsonArray.single().jsonObject
        assertEquals(JsonPrimitive("abc"), changed["message"])
        assertEquals(JsonPrimitive("ABC"), changed["display"])
        assertFalse(packet.containsKey("order"))
        assertFalse(packet.containsKey("turnGuidance"))
    }

    @Test fun presentationAndCandidateChangesAreDeliveredEvenWhenTheTurnIsUnchanged() {
        val key = Any()
        val before = state(listOf(row("a")), listOf(item("a")), key)
        val display = before.copy(messages = listOf(item("a").copy(
            displayContent = "visible", displayReasoning = listOf("thinking"), replyNotice = "partial")))
        val payload = delta(before, display).getValue("messages").jsonArray.single().jsonObject
        assertEquals(JsonPrimitive("visible"), payload["display"])
        assertEquals(JsonPrimitive("partial"), payload["replyNotice"])
        assertEquals(JsonPrimitive("thinking"), payload.getValue("reasoning").jsonArray.single())
        val switched = state(listOf(row("b", "a")), listOf(item("b")), key)
        val packet = delta(display, switched)
        assertEquals(BrowserMessages(switched).all(), packet["messages"])
        assertFalse(packet.containsKey("order"))
        val replaced = state(listOf(row("b")), listOf(item("b")), key)
        assertEquals(buildJsonArray { add("b") }, delta(switched, replaced)["order"])
    }

    @Test fun earlierEditsAndReorderingUseTurnIdsAndGuidanceStaysInTheShell() {
        val user = item("u", MessageRole.USER).copy(turnGuidance = "private")
        val before = state(listOf(row("u"), row("a")), listOf(user, item("a")), Any())
        assertFalse(BrowserMessages(before).all().toString().contains("private"))
        assertEquals(JsonPrimitive("private"), BrowserMessages(before).guidance()["u"])
        val moved = state(listOf(row("a"), row("u", content = "edited")), listOf(item("a"), user), Any())
        val packet = delta(before, moved)
        assertEquals(buildJsonArray { add("a"); add("u") }, packet["order"])
        assertEquals(BrowserMessages(moved).all().last(), packet.getValue("messages").jsonArray.single())
        assertFalse(packet.containsKey("turnGuidance"))
        val cleared = moved.copy(messages = listOf(item("a"), user.copy(turnGuidance = "")))
        val guidance = delta(moved, cleared)
        assertTrue(guidance.getValue("turnGuidance").jsonObject.isEmpty())
        assertTrue(guidance.getValue("messages").jsonArray.isEmpty())
        val removed = delta(cleared, state(emptyList(), emptyList()))
        assertTrue(removed.getValue("order").jsonArray.isEmpty())
        assertTrue(removed.getValue("messages").jsonArray.isEmpty())
    }
}
