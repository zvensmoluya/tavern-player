package io.github.zvensmoluya.tavernplayer.conversation.web

import kotlinx.serialization.json.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowserSessionDeltaTest {
    private val items = buildJsonObject {
        put("a", "x".repeat(120_000))
        put("b", "B")
    }

    private fun snapshot(version: Long, id: String, entries: JsonObject = items) = buildJsonObject {
        put("presetId", id)
        putJsonObject("presetLibrary") {
            put("version", version)
            put("activeId", id)
            put("items", entries)
        }
        putJsonArray("messages") { add(version) }
    }

    private fun delta(previous: JsonObject, next: JsonObject) = buildJsonObject {
        putSnapshotChanges(previous, next)
    }

    @Test fun programMetadataOmitsOnlyScriptTextAndKeepsOriginalSourcesForFrames() {
        val body = "x".repeat(120_000)
        val program = buildJsonObject {
            putJsonArray("sources") {
                addJsonObject {
                    put("id", "preset:s")
                    put("content", body)
                    put("sha256", "hash")
                    put("enabled", true)
                    put("declaredId", "s")
                    putJsonObject("data") { put("content", "nested") }
                    putJsonArray("buttons") { addJsonObject { put("name", "Run") } }
                }
                addJsonObject { put("content", body); put("enabled", false) }
            }
            putJsonArray("diagnostics") { add("diagnostic") }
        }
        val view = BrowserProgramView(program)
        val metadata = view.metadata.jsonObject
        assertTrue(metadata.toString().length < 500)
        assertEquals(program["diagnostics"], metadata["diagnostics"])
        view.sources.forEachIndexed { index, source ->
            assertEquals(body, source.jsonObject["content"]?.jsonPrimitive?.content)
            assertEquals(JsonObject(source.jsonObject - "content"), metadata.getValue("sources").jsonArray[index])
        }
        assertEquals(JsonNull, BrowserProgramView(JsonNull).metadata)
    }

    @Test fun selectionOmitsSharedLibraryAndKeepsOtherChanges() {
        val packet = delta(snapshot(1, "a"), snapshot(2, "b"))
        assertTrue(packet.toString().length < 200)
        assertEquals(buildJsonObject { put("version", 2); put("activeId", "b") }, packet["presetSelection"])
        assertEquals(buildJsonObject { put("presetId", "b") }, packet["changes"])
    }

    @Test fun coalescedSwitchBackStillAdvancesTheVersion() {
        val before = snapshot(1, "a")
        assertFalse(delta(before, before).containsKey("presetSelection"))
        val packet = delta(before, snapshot(3, "a"))
        assertEquals(JsonPrimitive(3), packet.getValue("presetSelection").jsonObject["version"])
        assertTrue(packet.getValue("changes").jsonObject.isEmpty())
    }

    @Test fun absentOrChangedItemsRequireTheFullLibrary() {
        val next = snapshot(3, "b", JsonObject(items + ("b" to JsonPrimitive("edited"))))
        for (before in listOf(buildJsonObject {}, snapshot(1, "a"))) {
            val packet = delta(before, next)
            assertFalse(packet.containsKey("presetSelection"))
            assertEquals(next["presetLibrary"], packet.getValue("changes").jsonObject["presetLibrary"])
        }
    }
}
