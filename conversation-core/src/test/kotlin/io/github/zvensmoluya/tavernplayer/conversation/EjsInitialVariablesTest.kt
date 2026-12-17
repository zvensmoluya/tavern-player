package io.github.zvensmoluya.tavernplayer.conversation

import io.github.zvensmoluya.tavernplayer.content.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class EjsInitialVariablesTest {
    private val base = WorldBookEntryDefinition("first", constant = true, comment = "[InitialVariables] defaults",
        content = """{"state":{"count":1,"items":[1,2],"keep":true},"color":"blue"}""")
    private val second = WorldBookEntryDefinition("second", content = """
        @@initial_variables
        state:
          count: 2
          items: [3]
          rank: null
        color: red
    """.trimIndent())
    private val book = WorldBookDefinition("book", entries = listOf(base, second))
    private val empty = WorldBookActivationOverrides()

    @Test fun jsonAndYamlDefaultsMergeObjectsButReplaceArraysAndNeverBecomeMessages() {
        val diagnostics = mutableListOf<CompilationDiagnostic>()
        val initial = ejsInitialVariables(listOf(book), empty, book.ejsReferences(), diagnostics) { _, it -> it.content }
        assertEquals(Json.parseToJsonElement(
            """{"state":{"count":2,"items":[3],"keep":true,"rank":null},"color":"red"}"""), initial)
        val world = prepareEjsWorld(listOf(book), empty, emptyMap(), book.ejsReferences(), diagnostics, mutableListOf(),
            browser = true) { _, _ -> error("Initializers ran again") }
        assertTrue(world.books.single().entries.isEmpty())
        assertTrue(diagnostics.isEmpty())
        prepareEjsWorld(listOf(book), empty, mapOf("book" to setOf(base.id)), book.ejsReferences(),
            diagnostics, mutableListOf(), browser = true) { _, _ -> error("Forced execution") }
        assertEquals("FORCED_WORLD_BOOK_EMPTY", diagnostics.single().code)
    }

    @Test fun disabledAndEditedInitializersCannotModifyDefaults() {
        val diagnostics = mutableListOf<CompilationDiagnostic>()
        val changed = book.copy(entries = listOf(base.copy(content = """{"other":true}"""), second))
        val initial = ejsInitialVariables(listOf(changed), WorldBookActivationOverrides(
            entries = mapOf("book" to mapOf(second.id to false))), book.ejsReferences(), diagnostics) { _, _ ->
            error("Disabled or edited initializer executed")
        }
        assertTrue(initial.isEmpty())
        assertEquals("EJS_UNREGISTERED_SOURCE", diagnostics.single().code)
        assertTrue(ejsInitialVariables(listOf(book), WorldBookActivationOverrides(books = mapOf("book" to false)),
            book.ejsReferences(), diagnostics) { _, _ -> error("Disabled book executed") }.isEmpty())
    }

    @Test fun invalidInitializersAreIsolatedAndNeverEchoSource() {
        val invalid = listOf(
            "[1,2]", "secret", "state: !!java.lang.String secret", "state: .inf",
            "state: &a [secret]\nother: *a", "a: 1\na: 2", "state: {__proto__: secret}",
            "state: " + "[".repeat(70) + "]".repeat(70),
        ).mapIndexed { i, text -> base.copy(id = "invalid$i", content = text) }
        val mixed = book.copy(entries = invalid + base)
        val diagnostics = mutableListOf<CompilationDiagnostic>()
        val initial = ejsInitialVariables(listOf(mixed), empty, mixed.ejsReferences(), diagnostics) { _, it -> it.content }
        assertEquals(Json.parseToJsonElement(base.content), initial)
        assertEquals(invalid.size, diagnostics.count { it.code == "EJS_INVALID_INITIAL_VARIABLES" })
        assertFalse(diagnostics.any { "secret" in it.message })
    }

    @Test fun initializersRunBeforeConditionsAndOnlySupplyThisGeneration() {
        val conditional = WorldBookEntryDefinition("condition", content = "@@if variables.level\n@@activate\nFOUND")
        val template = second.copy(content = "@@initial_variables\nname: '{{user}}'\nlevel: <%= 3 %>")
        val asset = CharacterAsset("card", name = "Guide", worldBooks = listOf(book.copy(entries = listOf(conditional, template))))
        val calls = mutableListOf<String>()
        val input = NormalGenerationInput(
            character = asset.snapshot().copy(browserProgram = BrowserProgramReader.character(asset)),
            persona = Persona("u", "Traveler"),
            history = listOf(ConversationMessage("1", MessageRole.USER, "begin", "Traveler")),
            preset = BuiltInPresets.default, modelContextTokens = 32768, modelOutputTokens = 512,
            ejsRenderer = {
                calls += it.template
                when (it.template) {
                    "name: 'Traveler'\nlevel: <%= 3 %>" -> EjsResult("name: 'Traveler'\nlevel: 3")
                    "<%- !!(variables.level) %>" -> {
                        assertEquals(JsonPrimitive("Traveler"), it.initialVariables["name"])
                        assertEquals(JsonPrimitive(3), it.initialVariables["level"])
                        EjsResult("true")
                    }
                    else -> error("Unknown template")
                }
            })
        val plan = when (val result = PromptCompiler().compile(input)) {
            is CompilationResult.Success -> result.plan
            is CompilationResult.Failure -> error(result.diagnostics.toString())
        }
        assertEquals(2, calls.size)
        assertTrue(plan.messages.any { "FOUND" in it.content })
        assertFalse(plan.messages.any { "level: 3" in it.content || "@@initial_variables" in it.content })
        assertTrue(plan.runtimeState.browserChatVariables.isEmpty())
        assertTrue(plan.runtimeState.localVariables.isEmpty())
    }
}
