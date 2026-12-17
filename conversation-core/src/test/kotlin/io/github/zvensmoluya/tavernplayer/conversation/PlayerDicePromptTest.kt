package io.github.zvensmoluya.tavernplayer.conversation

import io.github.zvensmoluya.tavernplayer.content.PresetImportResult
import io.github.zvensmoluya.tavernplayer.content.PresetImporter
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class PlayerDicePromptTest {
    private fun input(extra: String = ""): NormalGenerationInput {
        val source = """
            {$extra
             "new_chat_prompt":"",
             "prompts":[{"identifier":"chatHistory","marker":true}],
             "prompt_order":[{"character_id":100001,"order":[{"identifier":"chatHistory","enabled":true}]}]}
        """
        return NormalGenerationInput(
            character = CharacterAsset("test", "Guide").snapshot(), persona = Persona("user", "Player"),
            history = listOf(ConversationMessage("u", MessageRole.USER, "Roll a die.", "Player")),
            preset = (PresetImporter().import(source.encodeToByteArray()) as PresetImportResult.Ready).preset,
        )
    }

    private fun compile(input: NormalGenerationInput) =
        (PromptCompiler().compile(input) as CompilationResult.Success).plan

    @Test fun optInAddsOnlyDiceAndChargesTheDeclarationWithoutPersistingPermission() {
        val request = input()
        val off = compile(request)
        assertFalse(off.nativeToolsEnabled)
        assertTrue(off.tools.isEmpty())
        assertNull(off.toolChoice)

        val enabled = request.copy(diceToolEnabled = true)
        val on = compile(enabled)
        assertTrue(on.nativeToolsEnabled)
        assertEquals(listOf(PlayerDiceTool.definition), on.tools)
        assertEquals("auto", on.toolChoice)
        assertEquals(off.messages, on.messages)
        val total = on.tokenAccounting!!.inputTokens
        assertTrue(total > off.tokenAccounting!!.inputTokens)
        assertTrue(PromptCompiler().compile(enabled.copy(maxInputTokens = total - 1)) is CompilationResult.Failure)
        assertFalse(Json.decodeFromString<GenerationPlan>(Json.encodeToString(on)).nativeToolsEnabled)
    }

    @Test fun nativeDeclarationIsAddedAfterThePresetScript() {
        var called = false
        val request = input("""
            "extensions":{"SPreset":{"FinalRequestProcessing":{"enabled":true,"script":"x => x"}}},
        """)
        val plan = compile(request.copy(diceToolEnabled = true, spresetFinalRequest = SPresetFinalRequest {
            called = true
            assertTrue(it.tools.isEmpty())
            assertNull(it.toolChoice)
            it.copy(toolChoice = "none")
        }))
        assertTrue(called)
        assertEquals(listOf(PlayerDiceTool.definition), plan.tools)
        assertEquals("auto", plan.toolChoice)
    }

    @Test fun presetOutputConversionTakesPrecedenceAndExplainsTheConflict() {
        val request = input("""
            "extensions":{"SPreset":{"OutputPreprocessing":{"enabled":true,"consumeToolCalls":true}}},
            "tools":[{"type":"function","function":{"name":"write","parameters":{"type":"object"}}}],
            "tool_choice":"required",
        """)
        val plan = compile(request.copy(diceToolEnabled = true))
        assertFalse(plan.nativeToolsEnabled)
        assertEquals("write", plan.tools.single().name)
        assertEquals("required", plan.toolChoice)
        assertEquals(DiagnosticSeverity.WARNING, plan.diagnostics.single { it.code == "DICE_TOOL_PAUSED" }.severity)
        assertTrue(compile(request).diagnostics.none { it.code == "DICE_TOOL_PAUSED" })
    }
}
