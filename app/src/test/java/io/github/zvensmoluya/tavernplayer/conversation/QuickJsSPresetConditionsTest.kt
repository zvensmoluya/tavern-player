package io.github.zvensmoluya.tavernplayer.conversation

import io.github.zvensmoluya.tavernplayer.content.BuiltInPresets
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class QuickJsSPresetConditionsTest {
    private fun condition(id: String, code: String, enabled: Boolean = true) = PromptDefinition(
        id, content = "edited", raw = buildJsonObject {
            put("identifier", "stale")
            put("content", "original")
            put("spreset_condition_enabled", enabled)
            put("spreset_condition_script", code)
        },
    )

    private fun input(vararg prompts: PromptDefinition) = NormalGenerationInput(
        character = DemoConversationContent.character.snapshot(),
        persona = DemoConversationContent.persona,
        history = listOf(ConversationMessage("u", MessageRole.USER, "It's \"rainy\".\n", "Player")),
        preset = BuiltInPresets.default.copy(
            prompts = prompts.toList(),
            promptOrder = prompts.map { PromptOrderEntry(it.identifier, enabled = false) },
        ),
        modelId = "Gemini-test",
        runtimeState = ConversationRuntimeState(lastGenerationType = "regenerate"),
    )

    @Test fun conditionsReceiveCurrentValuesAndOverrideOrderForThisGenerationOnly() = runBlocking {
        val rule = condition("rule", """
            async ({entry, model, provider, source, type, chat}) => {
                console.log('never forwarded');
                return await Promise.resolve(
                    type === 'regenerate' && source === 'makersuite' && model === 'Gemini-test' &&
                    provider.adapter === 'gemini' && provider.model === model && provider.source === source &&
                    entry.identifier === 'rule' && entry.content === 'edited' &&
                    chat[0].name === 'Player' && chat[0].is_user && !chat[0].is_system &&
                    chat[0].mes === "It's \"rainy\".\n"
                );
            };;
        """.trimIndent())
        val input = input(rule, condition("off", "(", enabled = false))
        val runtime = QuickJsSPresetConditions()
        val result = runtime.evaluate(input, "MakerSuite")
        assertEquals(SPresetEntryDecisions(mapOf("rule" to true)), result)
        val normal = runtime.evaluate(input, "makersuite", "normal")
        assertEquals(mapOf("rule" to false), normal.enabled)
        fun compiled(decisions: SPresetEntryDecisions) =
            (PromptCompiler().compile(input.copy(spresetDecisions = decisions)) as CompilationResult.Success).plan
        assertTrue(compiled(result).messages.any { it.content == "edited" })
        assertFalse(compiled(normal).messages.any { it.content == "edited" })
        assertTrue(input.preset.promptOrder.none { it.enabled })
        assertEquals(SPresetEntryDecisions(), runtime.evaluate(input(), "custom"))
    }

    @Test fun untrustedCodeCannotAffectTheNextEntryOrObtainHostObjects() = runBlocking {
        val input = input(
            condition("changed", """({entry, chat}) => {
                chat.length = 0; entry.identifier = "other"; globalThis.shared = 1;
                Object.prototype.polluted = 1;
                return true;
            }"""),
            condition("other", "() => false"),
            condition("clean", """({chat, provider}) => chat.length === 1 && !globalThis.shared &&
                !provider.polluted && typeof fetch === 'undefined' && typeof Android === 'undefined' &&
                typeof window === 'undefined' && typeof playerReadWorldInfo === 'undefined'"""),
        )
        val result = QuickJsSPresetConditions().evaluate(input, "custom")
        assertEquals(SPresetEntryDecisions(mapOf("changed" to true, "other" to false, "clean" to true)), result)
    }

    @Test fun errorsAndTimeoutsDisableOnlyThatEntryAndNeverLeakThrownText() = runBlocking {
        val input = input(
            condition("nonboolean", "() => 'false'"),
            condition("empty", ""),
            condition("syntax", "invalid )"),
            condition("exception", "() => { throw new Error('private chat text'); }"),
            condition("loop", "() => { while (true) {} }"),
            condition("pending", "async () => await new Promise(() => {})"),
            condition("valid", "function() { return true; }"),
        )
        val result = withTimeout(5000) { QuickJsSPresetConditions(100).evaluate(input, "custom") }
        assertEquals(input.preset.prompts.dropLast(1).map { it.identifier }, result.diagnostics.map { it.sourceId })
        assertTrue(result.diagnostics.all { it.code == "SPRESET_CONDITION_FAILED" })
        assertFalse(result.diagnostics.toString().contains("private chat text"))
        assertEquals(input.preset.prompts.associate { it.identifier to (it.identifier == "valid") }, result.enabled)
    }

    @Test fun oversizeChatIsNotSilentlyTruncatedForConditions() = runBlocking {
        val input = input(condition("rule", "() => true")).copy(
            history = listOf(ConversationMessage("u", MessageRole.USER, "a".repeat(2 * 1024 * 1024), "Player")),
        )
        val result = QuickJsSPresetConditions().evaluate(input, "custom")
        assertEquals(mapOf("rule" to false), result.enabled)
        assertEquals("rule", result.diagnostics.single().sourceId)
    }
}
