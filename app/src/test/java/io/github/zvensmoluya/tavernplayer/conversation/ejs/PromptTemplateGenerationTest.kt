package io.github.zvensmoluya.tavernplayer.conversation.ejs

import io.github.zvensmoluya.tavernplayer.content.*
import io.github.zvensmoluya.tavernplayer.content.CharacterAsset
import io.github.zvensmoluya.tavernplayer.conversation.*
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.*
import org.junit.Test

class PromptTemplateGenerationTest {
    private val compiler = PromptCompiler()
    private val runtime = QuickJsEjsRuntime(loadBundle = {
        File(File(requireNotNull(System.getProperty("mvuProbeAssets"))).parentFile, "app-assets/ejs/runtime.js").readText()
    })
    private fun input(vararg prompts: Pair<String, String>, entries: List<WorldBookEntryDefinition> = emptyList()): NormalGenerationInput {
        val asset = CharacterAsset(id = "card", name = "A", worldBooks = listOf(WorldBookDefinition("b", entries = entries)))
        val definitions = prompts.map { PromptDefinition(it.first, content = it.second) } +
            PromptDefinition("chatHistory", marker = true)
        val preset = BuiltInPresets.default.copy(
            prompts = definitions, promptOrder = definitions.map { PromptOrderEntry(it.identifier) },
            controlSettings = PresetControlSettings(newChatPrompt = ""),
        )
        return NormalGenerationInput(
            asset.snapshot().copy(browserProgram = BrowserProgramReader.character(asset)), Persona("player", "U"),
            listOf(ConversationMessage("u", MessageRole.USER, "gate", "U")), preset,
            modelContextTokens = 32768, modelOutputTokens = 512,
        )
    }

    private suspend fun compile(input: NormalGenerationInput) = when (val result = runtime.compile(compiler, input, mutableMapOf())) {
        is CompilationResult.Success -> result.plan
        is CompilationResult.Failure -> error(result.diagnostics.toString())
    }

    @Test fun orderedTemplatesAreIsolatedAndRespectOverridesAndCallerData() = runBlocking {
        val base = input("main" to "BASE<%= 20 + 1 %>", "charDescription" to "", "scenario" to "",
            "charPersonality" to "", "off" to "<% throw Error() %>", "literal" to "<%- getChatMessage(-1) %>",
            "empty" to "<% if(false) { %>NO<% } %>", "macro" to "{{description}}")
        val untrusted = "{{setvar::trap::1}}"
        val history = "<% throw new Error('chat') %>"
        val value = base.copy(
            history = listOf(ConversationMessage("u", MessageRole.USER, history, "U")),
            character = base.character.copy(
                systemPrompt = "OVERRIDE {{ original }} <%= userName %>",
                description = "<% const n=1 %>D<%= n %>", personality = "<% const n=2 %>P<%= n %>",
                scenario = "<% const n=3 %>S<%= n %>",
            ),
            preset = base.preset.copy(
                promptOrder = base.preset.promptOrder.map { it.copy(enabled = it.identifier != "off") },
                controlSettings = base.preset.controlSettings.copy(squashSystemMessages = true,
                    assistantPrefill = "<%= getvar('literal') %>"),
            ),
            runtimeState = base.runtimeState.copy(browserChatVariables = buildJsonObject {
                put("literal", JsonPrimitive(untrusted))
            }),
        )
        val result = compile(value)
        assertEquals("OVERRIDE BASE21 U\n\nD1\n\nS3\n\nP2\n\n$history\n\nD1", result.messages.first().content)
        assertEquals(history, result.messages.last().content)
        assertEquals(untrusted, result.assistantPrefill)
        assertFalse("trap" in result.runtimeState.localVariables)
        val edited = compile(value.copy(worldBookState = ConversationWorldBookState(
            characterSettingOverrides = mapOf(CharacterSetting.DESCRIPTION to "<% throw Error() %>"))))
        assertTrue(edited.messages.none { "D1" in it.content || "throw Error()" in it.content })
        assertTrue(edited.diagnostics.any { it.code == "STALE_EJS_TEMPLATE" })
    }

    @Test fun onlySelectedTemplatesRunAndOnlySelectedControlsHaveEffects() = runBlocking {
        val base = input("rule" to "<% if (lastUserMessage === 'gate') { %>Welcome<% } %>", "static" to "Keep")
        val preset = base.preset.copy(
            prompts = base.preset.prompts.map { prompt ->
                if (prompt.identifier != "rule") prompt else prompt.copy(raw = buildJsonObject {
                    put("spreset_condition_enabled", JsonPrimitive(true))
                })
            },
            promptOrder = base.preset.promptOrder.filterNot { it.identifier == "chatHistory" },
            controlSettings = PresetControlSettings(newChatPrompt = "<% throw Error('unused') %>"),
        )
        for (enabled in listOf(false, true)) {
            val cache = mutableMapOf<EjsTemplateRequest, EjsResult>()
            val request = base.copy(preset = preset, spresetDecisions = SPresetEntryDecisions(mapOf("rule" to enabled)))
            val result = runtime.compile(compiler, request, cache) as CompilationResult.Success
            assertEquals(enabled, result.plan.messages.any { "Welcome" in it.content })
            assertEquals(if (enabled) listOf("prompt:rule") else emptyList<String>(), cache.keys.map { it.sourceId })
        }
    }

    @Test fun loreResolvesTheActualOutletAtSelectionRegardlessOfBookBudget() = runBlocking {
        val entry = WorldBookEntryDefinition("lore", constant = true,
            content = "<% injectPrompt('lore', 'X') %><%- getPromptsInjected('lore') %>")
        val base = input("worldInfoBefore" to "", "later" to "<% injectPrompt('lore', 'too late') %>",
            entries = listOf(entry))
        val book = base.character.worldBooks.single().copy(tokenBudget = 3)
        val result = compile(base.copy(character = base.character.copy(worldBooks = listOf(book))))
        assertTrue(result.messages.any { "X" in it.content })
        assertTrue(result.messages.none { "too late" in it.content })
    }

    @Test fun injectsAndSharesDataOnlyForThisPass() = runBlocking {
        fun entry(id: String, content: String, tag: String = "") = WorldBookEntryDefinition(id,
            comment = tag, content = content, constant = true)
        val base = input(
            "outlet" to "Items=<%- getPromptsInjected('items') %>",
            "active" to "<% injectPrompt('items', 'last', 50); define('npc.rank', 5) %>",
            "done" to "<%= npc.rank + bonus %>",
            entries = listOf(
                entry("init", "ready: true\nlevel: 3", "[InitialVariables]"),
                entry("prep", "@@if variables.ready\n@@generate_before\n<% define('bonus', variables.level) %>Start"),
                entry("end", "<% injectPrompt('items', 'first', 2); injectPrompt('items','last',50) %>End<%= generateBuffer.includes('gate') %>",
                    "[GENERATE:AFTER]"),
                entry("pos", "<%= npc.rank %>", "@INJECT target=user,at=before"),
            ),
        )
        val result = compile(base)
        assertEquals(listOf("Start", "Items=first\nlast", "8", "5", "gate", "Endtrue"), result.messages.map { it.content })
        assertTrue(result.messages.none { '\uE000' in it.content })
        assertTrue(result.runtimeState.browserChatVariables.isEmpty())
        val clean = compile(input("check" to "<%= typeof npc %>|<%= hasPromptsInjected('items') %>"))
        assertEquals("undefined|false", clean.messages.first().content)
    }

    @Test fun rejectsCyclesFailuresAndGeneratedCode() = runBlocking {
        suspend fun fails(source: String, code: String, user: String = "U") {
            val result = runtime.compile(compiler, input("test" to source).copy(persona = Persona("id", user)), mutableMapOf())
            assertTrue((result as CompilationResult.Failure).diagnostics.any { it.code == code })
        }
        fails("<% throw Error() %>", "EJS_EVALUATION_FAILED")
        fails("<% injectPrompt('loop',getPromptsInjected('loop')) %><%- getPromptsInjected('loop') %>", "EJS_INVALID_OUTLET")
        fails("<%= 1 %> {{user}}", "EJS_CODE_TRANSFORMED", "<%= 2 %>")
    }

    @Test fun loreStillSuppliesTextAndDefinitionsWhenBookBudgetIsTiny() = runBlocking {
        val entry = WorldBookEntryDefinition("lore", constant = true, content = "<% define('value',1) %>retained")
        val base = input("test" to "<% if(false) { %>" + "discard ".repeat(1000) + "<% } %><%= typeof value %>",
            entries = listOf(entry))
        val book = base.character.worldBooks.single().copy(tokenBudget = 1)
        val result = compile(base.copy(character = base.character.copy(worldBooks = listOf(book)), modelContextTokens = 48))
        assertTrue(result.messages.any { "retained" in it.content })
        assertTrue(result.messages.any { "number" in it.content })
        assertTrue(result.messages.none { "discard" in it.content })
    }
}
