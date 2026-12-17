package io.github.zvensmoluya.tavernplayer.conversation

import io.github.zvensmoluya.tavernplayer.content.PresetImportResult
import io.github.zvensmoluya.tavernplayer.content.PresetImporter
import io.github.zvensmoluya.tavernplayer.content.PresetToolDefinition
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class SPresetToolBindingsTest {
    private val tool = PresetToolDefinition("check", "Test a rule", buildJsonObject { put("type", "object") })

    private fun input(consume: Boolean = false): NormalGenerationInput {
        val binding = """{"code":"return {};","enabled":true,"valid":true}"""
        val source = """
            {"extensions":{"SPreset":{
                "ToolBindings":{
                    "second":$binding, "first":$binding, "off":$binding, "unused":$binding,
                    "disabled":{"code":"return {};","enabled":false,"valid":true},
                    "invalid":{"code":"return {};","enabled":true,"valid":false}
                },
                "OutputPreprocessing":{"enabled":true,"consumeToolCalls":$consume},
                "FinalRequestProcessing":{"enabled":true,"script":"x => x"}
             }},
             "new_chat_prompt":"",
             "prompts":[
                {"identifier":"first","content":"Policy"},
                {"identifier":"second","content":"Condition","spreset_condition_enabled":true},
                {"identifier":"off"},{"identifier":"unused"},{"identifier":"disabled"},{"identifier":"invalid"},
                {"identifier":"chatHistory","marker":true}
             ],
             "prompt_order":[
                 {"character_id":100000,"order":[{"identifier":"off","enabled":true}]},
                 {"character_id":100001,"order":[
                     {"identifier":"first","enabled":true},{"identifier":"second","enabled":false},
                     {"identifier":"off","enabled":false},{"identifier":"disabled","enabled":true},
                     {"identifier":"invalid","enabled":true},{"identifier":"chatHistory","enabled":true}
                 ]}
             ]}
        """
        return NormalGenerationInput(
            character = CharacterAsset("test", "Guide").snapshot(), persona = Persona("user", "Player"),
            history = listOf(ConversationMessage("u", MessageRole.USER, "Go", "Player")),
            preset = (PresetImporter().import(source.encodeToByteArray()) as PresetImportResult.Ready).preset,
            spresetDecisions = SPresetEntryDecisions(mapOf("second" to true)),
            spresetFinalRequest = SPresetFinalRequest { request ->
                assertTrue(request.tools.isEmpty())
                assertNull(request.toolChoice)
                request
            },
        )
    }

    private fun compile(input: NormalGenerationInput) =
        (PromptCompiler().compile(input) as CompilationResult.Success).plan

    @Test fun selectionUsesEffectiveGlobalOrderButRegistersInBindingOrder() {
        val request = input()
        assertEquals(listOf("second", "first"), request.activeToolBindings().keys.toList())
        for (decisions in listOf(SPresetEntryDecisions(), SPresetEntryDecisions(mapOf("second" to false)))) {
            val gated = request.copy(spresetDecisions = decisions)
            assertEquals(listOf("first"), gated.activeToolBindings().keys.toList())
            assertFalse(compile(gated).messages.any { "Condition" in it.content })
        }
        val plan = compile(request)
        assertTrue(plan.messages.any { "Condition" in it.content })
        assertFalse(plan.nativeToolsEnabled)
        assertTrue(plan.tools.isEmpty())
    }

    @Test fun onlyAuthorizedDefinitionsReachTheModelAfterScriptsAndWithinBudget() {
        val request = input()
        val warning = CompilationDiagnostic(DiagnosticSeverity.WARNING, "TOOL_TEST", "Test")
        val reserved = tool.copy(name = PlayerDiceTool.definition.name)
        val enabled = request.copy(boundTools = listOf(tool, reserved), toolDiagnostics = listOf(warning))
        val plan = compile(enabled)
        assertEquals(listOf(tool), plan.tools)
        assertEquals("auto", plan.toolChoice)
        assertTrue(plan.nativeToolsEnabled)
        assertTrue(warning in plan.diagnostics)
        val total = plan.tokenAccounting!!.inputTokens
        assertTrue(total > compile(request).tokenAccounting!!.inputTokens)
        assertTrue(PromptCompiler().compile(enabled.copy(maxInputTokens = total - 1)) is CompilationResult.Failure)
        val dice = compile(enabled.copy(diceToolEnabled = true))
        assertEquals(listOf(PlayerDiceTool.definition, tool), dice.tools)
        assertTrue(dice.tokenAccounting!!.inputTokens > total)
    }

    @Test fun outputConversionExcludesEvenStaleBoundTools() {
        val request = input(consume = true).copy(boundTools = listOf(tool))
        assertTrue(request.activeToolBindings().isEmpty())
        val plan = compile(request)
        assertFalse(plan.nativeToolsEnabled)
        assertTrue(plan.tools.isEmpty())
    }

    @Test fun resultsAreJsonValuesAndHistoryNeverRestoresExecution() {
        val record = NativeToolCallRecord("g", "call", "check", JsonObject(emptyMap()), JsonPrimitive("ok"),
            displayName = "Check", formattedMessage = "Done")
        val plan = compile(input().copy(boundTools = listOf(tool))).copy(nativeToolCall = record)
        val restored = Json.decodeFromString<GenerationPlan>(Json.encodeToString(plan))
        assertEquals(record, restored.nativeToolCall)
        assertFalse(restored.nativeToolsEnabled)
        val old = Json.decodeFromString<NativeToolCallRecord>("""
            {"generationId":"g","callId":"c","name":"player_roll_dice","arguments":{},"result":{"total":6}}
        """)
        assertEquals(JsonPrimitive(6), old.result.jsonObject["total"])
        assertEquals("", old.formattedMessage)
    }
}
