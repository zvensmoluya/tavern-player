package io.github.zvensmoluya.tavernplayer.conversation

import io.github.zvensmoluya.modelgateway.AuthScheme
import io.github.zvensmoluya.modelgateway.ModelProtocol
import io.github.zvensmoluya.tavernplayer.connections.ModelCache
import io.github.zvensmoluya.tavernplayer.connections.StoredConnection
import io.github.zvensmoluya.tavernplayer.content.PresetGenerationParameter
import io.github.zvensmoluya.tavernplayer.content.PresetGenerationSettings
import io.github.zvensmoluya.tavernplayer.content.PresetImportResult
import io.github.zvensmoluya.tavernplayer.content.PresetImporter
import io.github.zvensmoluya.tavernplayer.content.PresetReasoningEffort
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class QuickJsSPresetFinalRequestTest {
    private val row = PreparedMessage(MessageRole.USER, "hello", PromptOrigin("chat-history", listOf("u")))
    private val input = SPresetRequest(listOf(row), PresetGenerationSettings(), 512, listOf("END"), null)
    private fun processor(script: String) = QuickJsSPresetFinalRequest(script, "openai", "gpt-4o", "normal", "A", "U")

    @Test fun asyncReplacementPreservesProtectedRowsAndReusesConsecutiveProbes() {
        val script = processor("""
            async ({request, model, source, provider, stream, preview}) => {
                if (model !== "gpt-4o" || provider.model !== model || source !== "openai" || !stream || preview ||
                    typeof fetch !== "undefined" || typeof Android !== "undefined") throw Error();
                return {...request, top_p: 0.4, seed: 7, stop: "done",
                    messages: [...request.messages, {role: "assistant", content: "draft"}]};
            }
        """)
        val draft = input.copy(messages = listOf(row.copy(required = true)))
        val result = script.process(draft)
        assertSame(result, script.process(draft))
        assertEquals(0.4, result.settings.topP)
        assertEquals(7, result.settings.seed)
        assertEquals(listOf("done"), result.stop)
        assertSame(draft.messages[0], result.messages.first())
        assertEquals("draft", result.messages.last().content)
    }

    @Test fun onlyDeclarativeFunctionsWithAnOutputConsumerCanBeRequested() {
        val declaration = """
            ({request:r}) => {
                r.tools = [{type:'function',function:{name:'write',parameters:{type:'object'}}}];
                r.tool_choice = {type:'function',function:{name:'write'}};
            }
        """
        val processor = processor(declaration)
        val result = processor.process(input.copy(consumeToolCalls = true))
        assertEquals("write", result.tools.single().name)
        assertEquals("write", result.toolChoice)
        assertEquals(result, processor("({request:r}) => r").process(result))
        assertThrows(SPresetRequestFailure::class.java) { processor.process(input) }
        for (bad in listOf("r.tools = [{type:'web_search'}]", "r.tool_choice = 'undeclared'",
            "r.tools.push(r.tools[0])", "r.tools[0].function.action = 'run'")) {
            val script = processor("({request:r}) => { $bad }")
            assertThrows(SPresetRequestFailure::class.java) { script.process(result) }
        }
    }

    @Test fun rejectsTransportChangesInvalidTypesAndTampering() {
        val protected = input.copy(messages = listOf(row.copy(required = true)),
            settings = input.settings.withEnabled(PresetGenerationParameter.SEED, false))
        for (edit in listOf(
            "r.stream=false", "r.model='other'", "r.chat_completion_source='other'", "r.headers={}",
            "r.seed=7", "r.max_tokens=513", "r.temperature='fast'", "r.stop=[1]", "r.messages[0].content='x'",
            "r.custom_prompt_post_processing='unknown'", "return null", "throw Error('secret')",
        )) {
            val error = assertThrows(edit, SPresetRequestFailure::class.java) {
                processor("({request:r}) => { $edit }").process(protected)
            }
            assertFalse(error.toString().contains("secret"))
        }
    }

    private fun compile(script: String, budget: Int? = null): CompilationResult {
        val source = """
            {"extensions":{"SPreset":{
               "ChatSquash":{"squashed_post_script_enable":true,"squashed_post_script":"m => { m[0].content += '!'; }"},
               "ForcedPostProcessing":{"enabled":true,"mode":"merge"},
               "FinalRequestProcessing":{"enabled":true,"script":${JsonPrimitive(script)}}}},
             "temperature":1.0,"openai_max_tokens":512,"reasoning_effort":"high",
             "new_chat_prompt":"","prompts":[{"identifier":"chatHistory","marker":true}],
             "prompt_order":[{"character_id":100001,"order":[{"identifier":"chatHistory"}]}]}
        """
        val preset = (PresetImporter().import(source.toByteArray()) as PresetImportResult.Ready).preset
        return PromptCompiler().compile(NormalGenerationInput(
            character = CharacterAsset("card", "A").snapshot(), persona = Persona("player", "U"),
            history = listOf(ConversationMessage("u", MessageRole.USER, "hello", "U")),
            preset = preset, modelId = "gpt-4o", maxInputTokens = budget,
            spresetPostScript = QuickJsSPresetPostScript(preset.sPreset.chatSquash.squashedPostScript),
            spresetFinalRequest = processor(preset.sPreset.finalRequestProcessing.script),
        ))
    }

    @Test fun importedProcessorsRunInOrderAndReachChatAdapter() {
        val result = compile("""
            ({request:r}) => {
                if (r.messages[0].content !== 'hello!' || r.custom_prompt_post_processing !== 'merge') throw Error();
                r.messages.push({role:'user',content:'next'});
                r.temperature = 0.3; r.max_tokens = 100; r.stop = ['done']; r.reasoning_effort = 'low';
            }
        """)
        assertTrue(result.toString(), result is CompilationResult.Success)
        val plan = (result as CompilationResult.Success).plan
        assertEquals("hello!\n\nnext", plan.messages.single().content)
        assertEquals(PresetReasoningEffort.HIGH, plan.presetReasoningEffort)
        assertEquals(PresetReasoningEffort.LOW, plan.generationSettings.effectiveReasoningEffort)
        val connection = StoredConnection(
            id = "id", name = "name", templateId = "test", protocol = ModelProtocol.OPENAI_CHAT_COMPLETIONS,
            apiAddress = "https://example.com", streamEndpoint = "https://example.com/stream", catalogEndpoint = null,
            authScheme = AuthScheme.NONE, credentialRef = null, approvedOrigins = emptySet(),
            selectedModel = "gpt-4o", modelCache = ModelCache(),
        )
        val mapped = GenerationRequestMapper.map(connection, plan) as PreparedGenerationRequest.Chat
        assertEquals("hello!\n\nnext", mapped.preview.messages.single().content)
        assertEquals(mapOf("reasoning_effort" to "low"), mapped.preview.reasoning?.parameters)
        assertEquals(0.3, mapped.request.temperature)
        assertEquals(100, mapped.request.maxCompletionTokens)
        assertEquals(listOf("done"), mapped.request.stopSequences)
    }

    @Test fun failuresAbortCompilationAndEditedTextCountsAgainstBudget() {
        val result = compile("() => { throw Error('secret') }") as CompilationResult.Failure
        assertTrue(result.diagnostics.any { it.code == "SPRESET_FINAL_REQUEST_FAILED" })
        assertFalse(result.toString().contains("secret"))
        val overflow = compile("({request:r}) => { r.messages[0].content = 'x'.repeat(500); }", 20)
        assertTrue((overflow as CompilationResult.Failure).diagnostics.any { it.code == "MANDATORY_CONTEXT_OVERFLOW" })
    }
}
