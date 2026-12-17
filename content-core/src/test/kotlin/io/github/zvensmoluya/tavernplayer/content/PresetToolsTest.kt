package io.github.zvensmoluya.tavernplayer.content

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class PresetToolsTest {
    private val function = """{"type":"function","function":{"name":"write","description":"Scene","parameters":{"type":"object"}}}"""

    private fun load(tools: String, enabled: Boolean = true): PresetAsset {
        val json = """
            {"tools":[$tools],"tool_choice":{"type":"function","function":{"name":"write"}},
             "extensions":{"SPreset":{"OutputPreprocessing":{"enabled":$enabled,"consumeToolCalls":true}}},
             "prompts":[{"identifier":"main","content":"scene"}],
             "prompt_order":[{"character_id":100001,"order":[{"identifier":"main","enabled":true}]}]}
        """
        return (PresetImporter().import(json.encodeToByteArray()) as PresetImportResult.Ready).preset
    }

    @Test fun declarationNeedsAConsumerAndSurvivesExportEvenIfInactive() {
        val disabled = load(function, false)
        assertTrue(disabled.outputTools.definitions.isEmpty())
        assertTrue(disabled.diagnostics.any { it.code == "UNSUPPORTED_TOOLS_PRESERVED" })
        val enabled = load(function)
        assertFalse(enabled.diagnostics.any { it.code == "UNSUPPORTED_TOOLS_PRESERVED" })
        assertEquals("write", enabled.outputTools.choice)
        assertEquals("write", enabled.outputTools.definitions.single().name)
        assertEquals(enabled.outputTools, PresetTools.parse(enabled.outputTools.toWire()))
        assertEquals(enabled.source["tools"], PresetExporter.exportToJson(disabled)["tools"])
        assertFalse(enabled.copy(diagnostics = disabled.diagnostics).currentCompatibilityDiagnostics().any {
            it.code == "UNSUPPORTED_TOOLS_PRESERVED"
        })
    }

    @Test fun invalidGroupsNeverActivateAPartialOrHostedDeclaration() {
        for (bad in listOf("$function,$function", """$function,{"type":"web_search"}""",
            function.replace("write", "other"), function.replace("object", "array"))) {
            val preset = load(bad)
            assertTrue(preset.outputTools.definitions.isEmpty())
            assertTrue(preset.diagnostics.any { it.code == "INVALID_TOOL_DECLARATIONS" })
            assertEquals(Json.parseToJsonElement("[$bad]"), PresetExporter.exportToJson(preset)["tools"])
        }
    }
}
