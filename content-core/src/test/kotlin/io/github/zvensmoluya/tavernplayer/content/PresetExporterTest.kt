package io.github.zvensmoluya.tavernplayer.content

import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PresetExporterTest {
    @Test
    fun fingerprintSortsNestedObjectsAndPreservesArrayOrderEscapesAndNumberSpellings() {
        val source = Json.parseToJsonElement(
            """{"z":"中🌙\\\"\t\r\n\b\f\u0001\u001f","a\n":[{"z":1.00,"a":1e+3},true,null,false,[],{}]}""",
        )
        val canonical = """{"a\n":[{"a":1e+3,"z":1.00},true,null,false,[],{}],"z":"中🌙\\\"\t\r\n\b\f\u0001\u001f"}"""
        assertEquals(sha256(canonical), PresetExporter.fingerprint(source))
    }

    @Test
    fun largeScriptIsWrittenInChunksWithoutChangingBytesOrClosingTheStream() {
        val controls = (0..31).joinToString("") { it.toChar().toString() }
        val script = "x".repeat(8190) + "🌙" + "一段正文 \\\"\n".repeat(32_768) + controls
        val extensions = JsonObject(mapOf("script" to JsonPrimitive(script)))
        assertEquals(sha256(extensions.toString()), PresetExporter.fingerprint(extensions))

        val initial = BuiltInPresets.default
        val preset = initial.copy(source = JsonObject(initial.source + ("extensions" to extensions)))
        val merged = PresetExporter.exportToJson(preset)
        val expected = merged.toString().encodeToByteArray()
        val stream = object : ByteArrayOutputStream() {
            var closed = false
            var writes = 0
            override fun close() { closed = true }
            override fun write(bytes: ByteArray, off: Int, len: Int) {
                writes++
                super.write(bytes, off, len)
            }
        }

        PresetExporter.export(preset, stream)

        assertFalse(stream.closed)
        assertTrue(stream.writes > 1)
        assertArrayEquals(expected, stream.toByteArray())
        assertArrayEquals(expected, PresetExporter.export(preset))
        assertEquals(PresetExporter.fingerprint(merged), PresetExporter.fingerprint(preset))
    }

    private fun sha256(text: String): String = MessageDigest.getInstance("SHA-256")
        .digest(text.encodeToByteArray())
        .joinToString("") { "%02x".format(it) }
}
