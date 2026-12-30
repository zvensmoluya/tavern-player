package io.github.zvensmoluya.tavernplayer.conversation

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class NativeOperationsTest {
    @Test fun browserHeadTakesPrecedenceOverRetainedLegacySnapshots() {
        val initial = ConversationRuntimeState(generationIndex = 1)
        val last = ConversationRuntimeState(generationIndex = 2)
        val browser = ConversationRuntimeState(generationIndex = 3)
        val op = NativeOperationRecord("op", "r", "a", "s", "h", JsonObject(emptyMap()), emptyMap(),
            commits = listOf(NativeOperationCommit("commit", "parent", last)))
        val variant = MessageVariant("v", ConversationMessage("m", MessageRole.USER, "Hello", "User"),
            runtimeStateAfter = initial, nativeOperations = listOf(op))
        assertEquals(initial, variant.copy(nativeOperations = emptyList()).nativeHead())
        assertEquals(last, variant.nativeHead())
        assertEquals(browser, variant.copy(browserHead = browser).nativeHead())
    }

    @Test fun directMvuWritePreservesObjectOrScalarSchemaAndRejectsChanges() {
        for (schema in listOf<JsonElement>(JsonObject(emptyMap()), JsonPrimitive("pinned helper marker"))) {
            val old = MvuStateSnapshot("bundle", "program", buildJsonObject {
                put("schema", schema); put("stat_data", buildJsonObject { put("value", 1) })
            })
            val next = JsonObject(old.data + ("stat_data" to buildJsonObject { put("value", 2) }))
            assertEquals(schema, old.withDirectReplacement(next).data["schema"])
            reject { old.withDirectReplacement(JsonObject(next - "schema")) }
            reject { old.withDirectReplacement(JsonObject(next + ("schema" to JsonPrimitive("changed")))) }
            reject { old.withDirectReplacement(JsonObject(next + ("stat_data" to JsonPrimitive(2)))) }
        }
    }

    private fun reject(block: () -> Unit) {
        try { block(); fail("Expected rejection") } catch (_: IllegalArgumentException) { }
    }
}
