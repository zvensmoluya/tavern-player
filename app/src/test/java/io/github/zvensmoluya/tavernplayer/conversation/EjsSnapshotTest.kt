package io.github.zvensmoluya.tavernplayer.conversation

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class EjsSnapshotTest {
    private fun data(text: String) = Json.parseToJsonElement(text).jsonObject
    private fun variant(id: String, variables: JsonObject? = null) = MessageVariant(
        id, ConversationMessage(id, MessageRole.ASSISTANT, id, "A"),
        browserVariables = variables ?: JsonObject(emptyMap()), browserOwnVariables = variables != null,
    )
    private fun record(vararg variants: MessageVariant) = ConversationRecord(
        id = "chat", character = CharacterAsset("card", "A").snapshot(), persona = Persona("player", "U"),
        turns = variants.map { ConversationTurn(it.id, it.message.role, listOf(it)) },
        createdAtEpochMillis = 0, updatedAtEpochMillis = 0,
    )

    @Test fun `history references only selected visible candidate data and respects explicit empty snapshots`() {
        val saved = data("""{"item":{"n":3}}""")
        val hidden = variant("hidden", data("""{"secret":4}""")).copy(browserHidden = true)
        val initial = record(variant("a", saved), hidden, variant("b"), variant("c", data("{}")), variant("d"))
        val first = initial.turns.first()
        val alternate = first.copy(variants = listOf(variant("other", data("""{"private":true}""")), first.selected),
            selectedVariantIndex = 1)
        val chat = initial.copy(turns = listOf(alternate) + initial.turns.drop(1))
        val snap = chat.ejsSnapshot(chat.promptMessages(), chat.runtimeState, "normal")
        assertEquals(setOf("a", "b", "c", "d"), snap.messages.keys)
        assertEquals(1, snap.messages.getValue("a").swipeId)
        assertSame(saved, snap.messages.getValue("b").variables)
        assertEquals(data("{}"), snap.messages.getValue("d").variables)
        assertEquals(data("{}"), snap.variables)
    }

    @Test fun `missing pre-reply state falls back only to the requested visible prefix`() {
        val chat = record(
            variant("before", data("""{"a":{"nested":1}}""")).copy(
                runtimeStateAfter = ConversationRuntimeState(browserChatVariables = data("""{"stale":1}""")),
                browserHead = ConversationRuntimeState(browserChatVariables = data("""{"a":{"old":true},"keep":2}"""))),
            variant("hidden").copy(browserHidden = true,
                browserHead = ConversationRuntimeState(browserChatVariables = data("""{"secret":3}"""))),
            variant("future", data("""{"secret":1}""")),
        ).copy(runtimeState = ConversationRuntimeState(browserChatVariables = data("""{"secret":2}""")))
        val prefix = chat.turns.dropLast(1)
        val snap = chat.ejsSnapshot(chat.promptMessages().take(1), prefix.promptCheckpoint(), "regenerate")
        assertEquals(data("""{"a":{"nested":1},"keep":2}"""), snap.variables)
        assertEquals(data("""{"a":{"old":true},"keep":2}"""), snap.localVariables)
        assertEquals(setOf("before"), snap.messages.keys)
        assertEquals(data("{}"), chat.ejsSnapshot(emptyList(), emptyList<ConversationTurn>().promptCheckpoint(), "regenerate").variables)
    }

    @Test fun `the generation checkpoint owns MVU even with stale history or an independent message`() {
        val previous = MvuStateSnapshot("b", "p", data("""{"stat_data":{"n":1},"removed":true}"""))
        val state = ConversationRuntimeState(mvuState = previous.copy(data = data("""{"stat_data":{"n":2}}""")),
            browserChatVariables = data("""{"stat_data":{"n":0},"room":1}"""))
        val old = variant("old").copy(runtimeStateAfter = state.copy(mvuState = previous))
        val chat = record(old, variant("side", data("""{"stat_data":{"n":3},"extra":2}""")))
        val past = chat.ejsSnapshot(chat.promptMessages().take(1), state, "normal")
        assertSame(previous.data, past.messages.getValue("old").variables)
        assertEquals(data("""{"stat_data":{"n":2},"room":1}"""), past.variables)
        val current = chat.ejsSnapshot(chat.promptMessages(), state, "quiet")
        assertEquals(data("""{"stat_data":{"n":2},"room":1,"extra":2}"""), current.variables)
        assertSame(state.browserChatVariables, current.localVariables)
    }
}
