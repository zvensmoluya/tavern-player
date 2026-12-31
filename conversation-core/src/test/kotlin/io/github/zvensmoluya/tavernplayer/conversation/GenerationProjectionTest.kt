package io.github.zvensmoluya.tavernplayer.conversation

import io.github.zvensmoluya.tavernplayer.content.BuiltInPresets
import io.github.zvensmoluya.tavernplayer.content.RegexDefinition
import io.github.zvensmoluya.tavernplayer.content.RegexPlacement
import io.github.zvensmoluya.tavernplayer.content.WorldBookDefinition
import io.github.zvensmoluya.tavernplayer.content.WorldBookEntryDefinition
import io.github.zvensmoluya.tavernplayer.content.WorldBookPosition
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class GenerationProjectionTest {
    private val input = NormalGenerationInput(
        CharacterAsset("card", "Guide").snapshot(), Persona("p", "Reader"),
        listOf(ConversationMessage("u", MessageRole.USER, "go", "Reader")), BuiltInPresets.default,
    )

    private fun NormalGenerationInput.withEntries(vararg entries: WorldBookEntryDefinition) =
        copy(character = character.copy(worldBooks = listOf(WorldBookDefinition("book", entries = entries.toList()))))

    private fun plan(input: NormalGenerationInput) = when (val compilation = PromptCompiler().compile(input)) {
        is CompilationResult.Success -> compilation.plan
        is CompilationResult.Failure -> error(compilation.diagnostics.toString())
    }

    private val state = """{"score":5,"city":{"name":"harbor"}}"""
    private fun withState(root: String = state) = input.copy(runtimeState = ConversationRuntimeState(
        mvuState = MvuStateSnapshot("bundle", "program", Json.parseToJsonElement("""{"stat_data":$root}""").jsonObject),
    ))
    private val rootEntry = WorldBookEntryDefinition("root", constant = true,
        content = "state={{get_message_variable::stat_data}}", position = WorldBookPosition.AT_DEPTH, depth = 0)

    @Test fun `full MVU macros retain author placements without adding or pinning messages`() {
        val yaml = rootEntry.copy(id = "yaml", content = "variables:\n  {{format_message_variable::stat_data}}",
            position = WorldBookPosition.BEFORE_CHARACTER)
        val padded = rootEntry.copy(content = "  \n${rootEntry.content}\n\n")
        for (entries in listOf(listOf(rootEntry), listOf(padded), listOf(yaml), listOf(yaml, rootEntry))) {
            val request = withState().withEntries(*entries.toTypedArray())
            val result = plan(request)
            assertFalse(result.messages.any { it.origin.stage == "mvu-state" })
            assertEquals(entries.size, result.messages.count { "harbor" in it.content })
            assertFalse(result.messages.any { it.required && "harbor" in it.content })
            assertEquals(entries.size, result.worldBookEvidence.size)
            assertTrue(result.worldBookEvidence.all { e -> e.messageIndices.any { e.text in result.messages[it].content } })
            if (rootEntry in entries) assertTrue(result.messages.last().content.contains("state=$state"))
            if (yaml in entries) assertTrue(result.messages.any { "  score: 5\n  city:\n    name: harbor" in it.content })
        }
    }

    @Test fun `stored MVU state alone never adds messages when the entry is absent or disabled`() {
        val base = withState()
        val before = rootEntry.copy(position = WorldBookPosition.BEFORE_CHARACTER)
        val disabled = input.preset.copy(promptOrder = input.preset.promptOrder.map {
            if (it.identifier == "worldInfoBefore") it.copy(enabled = false) else it
        })
        val playerDisabled = ConversationWorldBookState(playerOverrides = mapOf(
            "book" to mapOf("root" to WorldBookEntryOverride(mode = WorldBookEntryMode.DISABLED))))
        val requests = listOf(
            base,
            base.withEntries(rootEntry).copy(worldBookState = playerDisabled),
            base.withEntries(rootEntry.copy(content = "{{if false}}{{get_message_variable::stat_data}}{{/if}}")),
            base.withEntries(rootEntry.copy(probability = 0)),
            base.withEntries(before).copy(preset = disabled),
        )
        for (request in requests) {
            val result = plan(request)
            assertEquals(plan(request.copy(runtimeState = input.runtimeState)).messages, result.messages)
            assertEquals(base.runtimeState.mvuState, result.runtimeState.mvuState)
        }
    }

    @Test fun `partial reads and world book regex edits do not bring back omitted MVU values`() {
        val partial = plan(withState().withEntries(rootEntry.copy(content = "score={{get_message_variable::stat_data.score}}")))
        assertEquals("score=5", partial.messages.last().content)
        assertFalse(partial.messages.any { "harbor" in it.content })

        val rule = RegexDefinition("edit", "edit", "harbor", "elsewhere",
            placements = setOf(RegexPlacement.WORLD_INFO), promptOnly = true)
        val base = withState().withEntries(rootEntry)
        val changed = plan(base.copy(character = base.character.copy(regexScripts = listOf(rule))))
        assertTrue("elsewhere" in changed.messages.last().content)
        assertFalse(changed.messages.any { "harbor" in it.content })
    }

    @Test fun `private fields stay in the checkpoint and out of the preset script and final messages`() {
        val config = Json.parseToJsonElement("""
            {"extensions":{"SPreset":{"FinalRequestProcessing":{"enabled":true,"script":"x => x"}}}}
        """.trimIndent()).jsonObject
        val request = withState("""{"nested":{"${'$'}private":"hidden","score":1}}""")
            .withEntries(rootEntry.copy(content = "{{if true}}${rootEntry.content}{{/if}}"))
            .copy(preset = input.preset.copy(source = config))
        val result = plan(request.copy(spresetFinalRequest = SPresetFinalRequest { draft ->
            assertEquals("""state={"nested":{"score":1}}""", draft.messages.last().content)
            assertFalse(draft.messages.any { "hidden" in it.content || it.origin.stage == "mvu-state" })
            draft.copy(messages = draft.messages.dropLast(1))
        }))
        assertFalse(result.messages.any { "hidden" in it.content || "score" in it.content || it.origin.stage == "mvu-state" })
        assertEquals(request.runtimeState.mvuState, result.runtimeState.mvuState)
    }

    @Test fun `history and prompt regex writes are visible in this turn without becoming new checkpoint changes`() {
        val rule = RegexDefinition("replay", "replay", "pattern", "replay {{incvar::seen}} {{lastUserMessage}}",
            placements = setOf(RegexPlacement.AI_OUTPUT), promptOnly = true, maxDepth = 1)
        val source = input.withEntries(rootEntry.copy(content =
            "seen={{getvar::seen}} live={{getvar::live}} gone={{hasvar::keep}} saved={{incvar::saved}}"))
        val request = source.copy(
            character = source.character.copy(regexScripts = listOf(rule)),
            history = listOf(ConversationMessage("old", MessageRole.ASSISTANT,
                "pattern live {{incvar::live}} {{lastUserMessage}}{{deletevar::keep}}", "Guide")) + input.history,
            runtimeState = ConversationRuntimeState(localVariables = mapOf("keep" to MacroValue("original"))),
        )
        val first = plan(request)
        val second = plan(request.copy(runtimeState = first.runtimeState,
            history = request.history.dropLast(1) + input.history.single().copy(content = "again")))
        for ((index, answer) in listOf(first, second).withIndex()) {
            val latest = listOf("go", "again")[index]
            assertTrue(answer.messages.any { "replay 1 $latest live 1 $latest" in it.content })
            assertTrue(answer.messages.any { "seen=1 live=1 gone=false saved=${index + 1}" in it.content })
            assertEquals(setOf("keep", "saved"), answer.runtimeState.localVariables.keys)
            assertEquals("original", answer.runtimeState.localVariables.getValue("keep").text)
            assertEquals((index + 1).toString(), answer.runtimeState.localVariables.getValue("saved").text)
        }
        val deeper = plan(request.copy(history = request.history + input.history.single().copy(id = "later")))
        assertTrue(deeper.messages.any { "pattern live 1" in it.content })
    }

    @Test fun `EJS passes reuse the exact history projection only inside a single preparation`() {
        var calls = 0
        val runner = object : RegexExecutionStrategy {
            override fun <T> execute(timeoutMillis: Long, block: () -> T): RegexExecutionResult<T> {
                calls++
                return ImmediateRegexExecutionStrategy.execute(timeoutMillis, block)
            }
        }
        val compiler = PromptCompiler(regexEngine = CharacterRegexEngine(executionStrategy = runner))
        val rule = RegexDefinition("r", "r", "go", "projected {{incvar::count}}",
            placements = setOf(RegexPlacement.USER_INPUT), promptOnly = true)
        val captured = mutableListOf<List<EjsHistoryMessage>>()
        val cache = mutableMapOf<EjsTemplateRequest, EjsResult>()
        val request = input.copy(character = input.character.copy(description = "<%= 1 %>", personality = "<%= 2 %>",
            scenario = "<%= 3 %>", regexScripts = listOf(rule)), ejsRenderer = {
                captured += it.history
                cache[it] ?: throw EjsRenderRequired(it)
            })
        val resume = compiler.prepare(request)
        val plans = mutableListOf<GenerationPlan>()
        repeat(4) {
            try {
                plans += (resume() as CompilationResult.Success).plan
            } catch (required: EjsRenderRequired) {
                cache[required.request] = EjsResult("ready")
            }
        }
        assertEquals(3, cache.size)
        assertEquals(1, calls)
        assertTrue(captured.all { it === captured.first() })
        val result = plans.single()
        assertEquals(1, result.trace.count { it.stage == "chat-history" })
        assertTrue(result.messages.any { "projected 1" in it.content })
        assertTrue(result.runtimeState.localVariables.isEmpty())
        compiler.compile(request)
        assertEquals(2, calls)
    }

    @Test fun `a resolved history range gets its own projection even inside one EJS preparation`() {
        val seen = mutableListOf<List<EjsHistoryMessage>>()
        val resume = PromptCompiler().prepare(input.copy(
            character = input.character.copy(description = "<%= 1 %>"),
            history = listOf(input.history.single().copy(content = "start={{firstIncludedMessageId}}")),
            ejsRenderer = {
                seen += it.history
                EjsResult("ready")
            },
        ))
        repeat(2) {
            val plan = (resume() as CompilationResult.Success).plan
            assertTrue(plan.messages.any { it.origin.stage == "chat-history" && it.content == "start=0" })
        }
        assertEquals(listOf("start=", "start=0", "start=", "start=0"), seen.map { it.single().content })
        assertSame(seen[0], seen[2])
        assertSame(seen[1], seen[3])
    }
}
