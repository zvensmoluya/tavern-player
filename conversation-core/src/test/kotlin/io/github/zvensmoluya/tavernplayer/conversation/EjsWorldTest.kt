package io.github.zvensmoluya.tavernplayer.conversation

import io.github.zvensmoluya.tavernplayer.content.*
import org.junit.Assert.*
import org.junit.Test

class EjsWorldTest {
    private fun input(vararg entries: WorldBookEntryDefinition): NormalGenerationInput {
        val book = WorldBookDefinition("book", recursiveScanning = true, entries = entries.toList())
        val asset = CharacterAsset("card", name = "Guide", worldBooks = listOf(book))
        return NormalGenerationInput(
            character = asset.snapshot().copy(browserProgram = BrowserProgramReader.character(asset)),
            persona = Persona("u", "Traveler"),
            history = listOf(ConversationMessage("1", MessageRole.USER, "open gate", "Traveler")),
            preset = BuiltInPresets.default,
            modelContextTokens = 32768,
            modelOutputTokens = 512,
            ejsRenderer = { error("Unexpected execution of " + it.sourceId) },
        )
    }

    private fun plan(input: NormalGenerationInput) = when (val result = PromptCompiler().compile(input)) {
        is CompilationResult.Success -> result.plan
        is CompilationResult.Failure -> error(result.diagnostics.toString())
    }

    @Test fun headersRequireContiguousLinesAndRespectEscapeAndFallback() {
        val source = "@@unknown\r\n@@@activate\r\n@@if getvar('a') > 2\r\n@@if false\r\n\r\n@@private"
        val parsed = source.parseEjsWorldDirectives()
        assertEquals(mapOf("@@activate" to "", "@@if" to "getvar('a') > 2"), parsed.arguments)
        assertEquals("\r\n@@private", parsed.body)
        for (text in listOf("@@@activate\ntext", " @@if false", "plain\n@@if true", "@@other\ntext", "@@other")) {
            assertEquals(text, text.parseEjsWorldDirectives().body)
        }
        assertEquals("", "@@private".parseEjsWorldDirectives().body)
        val entry = WorldBookEntryDefinition("row", content = source)
        assertTrue(entry.hasEjsSource())
        assertFalse(entry.hasEjsSource("ordinary text"))
        assertTrue(entry.copy(keys = listOf("<%= key %>")).hasEjsSource("@@preprocessing\nbody"))
    }

    @Test fun macrosMayChangeTextButNeverEjsTagTypesOrCode() {
        val program = "<%% example %%><%_ if (ok) { _%><%- text -%><% } %>"
        assertTrue(sameEjsCode("{{user}}$program", "U$program"))
        assertTrue(sameEjsCode("<%% literal %>", "<%% changed %>"))
        assertFalse(sameEjsCode(program, program.replace("<%%", "<%")))
        assertFalse(sameEjsCode(program, program.replace("_%>", "%>")))
        assertFalse(sameEjsCode(program, program.replace("text", "run()")))
        assertFalse(sameEjsCode(program, "<%= added %>$program"))
        assertFalse(sameEjsCode("<% unclosed", "<% unclosed"))
        assertFalse(sameEjsCode("<% a %>", "<% a %><%"))
    }

    @Test fun conditionsFilterBeforeActivationAndPrivateTemplatesWaitForKeywordSelection() {
        val accepted = WorldBookEntryDefinition("yes", content = "@@if variables.ready\n@@activate\nACCEPTED")
        val denied = WorldBookEntryDefinition("no", constant = true, content = "@@if false\n<% fail() %>")
        val closed = WorldBookEntryDefinition("off", constant = true, content = "@@activate\n@@dont_activate\nOFF")
        val hidden = WorldBookEntryDefinition("inactive", keys = listOf("missing"), content = "@@private\n<% fail() %>")
        val active = hidden.copy(id = "active", keys = listOf("open"), content = "@@private\n<%= 1 %>")
        val result = plan(input(accepted, denied, closed, hidden, active).copy(ejsRenderer = {
            EjsResult(when (it.template) {
                "<%- !!(variables.ready) %>" -> "true"
                "<%- !!(false) %>" -> "false"
                "<%= 1 %>" -> "ISOLATED"
                else -> error("Unexpected template")
            })
        }))
        assertEquals(setOf("yes", "active"), result.activatedWorldBookEntries.toSet())
        val text = result.messages.joinToString { it.content }
        assertTrue("ACCEPTED" in text && "ISOLATED" in text)
        assertFalse("@@" in text || "<%" in text)
    }

    @Test fun preprocessedTextSeedsRecursionAndIsNeverEvaluatedAgain() {
        val source = WorldBookEntryDefinition("dynamic", content = "@@preprocessing\n{{user}} <%= body %>",
            keys = listOf("<%= first %>"), selective = true, secondaryKeys = listOf("<%= second %>"))
        val target = WorldBookEntryDefinition("next", keys = listOf("beacon"), content = "DISCOVERED")
        val output = "beacon {{setvar::bad::yes}} <%= blocked %>"
        val observed = mutableListOf<String>()
        val result = plan(input(source, target).copy(ejsRenderer = {
            observed += it.template
            EjsResult(when (it.template) {
                "Traveler <%= body %>" -> output
                "<%= first %>" -> "open"
                "<%= second %>" -> "gate"
                else -> error("Untrusted output was reinterpreted")
            })
        }))
        assertEquals(listOf("Traveler <%= body %>", "<%= first %>", "<%= second %>"), observed)
        assertEquals(setOf("dynamic", "next"), result.activatedWorldBookEntries.toSet())
        assertTrue(result.messages.any { output in it.content })
        assertTrue(result.messages.any { "DISCOVERED" in it.content })
        assertFalse("bad" in result.runtimeState.localVariables)
    }

    @Test fun preprocessingCannotTurnMacroValuesIntoCode() {
        val source = WorldBookEntryDefinition("item", comment = "[Preprocessing]", content = "{{user}} <%= original %>")
        val result = PromptCompiler().compile(input(source).copy(persona = Persona("p", "<%= added %>")))
        assertTrue((result as CompilationResult.Failure).diagnostics.any { it.code == "EJS_CODE_TRANSFORMED" })
    }

    @Test fun disabledNeverExecutesAndForcedBypassesAutomaticConditions() {
        val entry = WorldBookEntryDefinition("a", content = "@@if false\n@@dont_activate\nBODY", constant = true)
        fun override(mode: WorldBookEntryMode) = ConversationWorldBookState(
            playerOverrides = mapOf("book" to mapOf("a" to WorldBookEntryOverride(mode))))
        val base = input(entry)
        assertTrue(plan(base.copy(worldBookState = override(WorldBookEntryMode.DISABLED))).activatedWorldBookEntries.isEmpty())
        val wholeBookOff = ConversationWorldBookState(activation = WorldBookActivationOverrides(books = mapOf("book" to false)))
        assertTrue(plan(input(entry.copy(content = "@@if true\nBODY")).copy(worldBookState = wholeBookOff))
            .activatedWorldBookEntries.isEmpty())
        assertTrue(plan(base.copy(worldBookState = override(WorldBookEntryMode.FORCED))).messages.any {
            it.required && "BODY" in it.content && "@@" !in it.content
        })
    }

    @Test fun missingConditionDoesNotActivateAndACommentCanRequestPreprocessing() {
        val missing = WorldBookEntryDefinition("invalid", constant = true, content = "@@if\nBLOCKED")
        val valid = WorldBookEntryDefinition("valid", comment = "[Preprocessing]", keys = listOf("<%= key %>"),
            content = "FOUND")
        val result = plan(input(missing, valid).copy(ejsRenderer = {
            assertEquals("<%= key %>", it.template)
            EjsResult("open")
        }))
        assertTrue(result.diagnostics.any { it.code == "EJS_INVALID_CONDITION" && it.sourceId == "invalid" })
        assertEquals(listOf("valid"), result.activatedWorldBookEntries)
    }

    @Test fun changedOrUnregisteredProgramsCannotRunEvenWhenTheEntryIsForced() {
        val dynamic = WorldBookEntryDefinition("a", content = "@@preprocessing\nTEXT", keys = listOf("<%= original %>"))
        val changed = dynamic.copy(keys = listOf("<%= changed %>"))
        val conditional = dynamic.copy(content = "@@if true\nBLOCKED")
        val hook = dynamic.copy(comment = "[GENERATE:BEFORE]", content = "<%= blocked %>")
        val added = dynamic.copy(content = "<%= added %>", constant = true)
        for (entry in listOf(changed, conditional, hook, added)) {
            val base = input(entry)
            val registration = if (entry == changed) BrowserProgramReader.character(
                CharacterAsset("original", name = "A", worldBooks = listOf(WorldBookDefinition("book", entries = listOf(dynamic)))))
            else BrowserProgram()
            val stale = base.copy(character = base.character.copy(browserProgram = registration))
            val result = plan(stale)
            assertTrue(result.activatedWorldBookEntries.isEmpty())
            assertTrue(result.diagnostics.any { it.code == "EJS_UNREGISTERED_SOURCE" })
            assertFalse(result.messages.any { "<%" in it.content || "BLOCKED" in it.content })
            val forced = ConversationWorldBookState(playerOverrides = mapOf("book" to mapOf(
                "a" to WorldBookEntryOverride(WorldBookEntryMode.FORCED))))
            val failure = PromptCompiler().compile(stale.copy(worldBookState = forced)) as CompilationResult.Failure
            assertTrue(failure.diagnostics.any { it.code == "FORCED_WORLD_BOOK_EMPTY" })
        }
    }

    @Test fun hookProbabilityIsStableAcrossCompilerPassesAndCanBeOverridden() {
        val off = WorldBookEntryDefinition("off", comment = "@INJECT pos=1", probability = 0, content = "@@if fail()\nX")
        val forced = off.copy(id = "forced", comment = "[GENERATE:AFTER]")
        val fixed = off.copy(id = "fixed", comment = "[GENERATE:BEFORE]", useProbability = false, content = "ON")
        val conditional = off.copy(id = "chance", probability = 50, content = "MAYBE")
        val book = WorldBookDefinition("book", entries = listOf(off, forced, fixed, conditional))
        fun draw(id: String): Boolean {
            val world = prepareEjsWorld(listOf(book), WorldBookActivationOverrides(), mapOf("book" to setOf("forced")),
                book.ejsReferences(), mutableListOf(), mutableListOf(), browser = true, generationId = id) { _, _ ->
                error("Conditions should not run for excluded or forced hooks")
            }
            assertEquals("fixed", world.before.single().entry.id)
            assertEquals("forced", world.after.single().entry.id)
            assertTrue(world.after.single().required)
            assertFalse(world.inject.any { it.entry.id == "off" })
            return world.inject.any { it.entry.id == "chance" }
        }
        val first = (1..32).map { draw("generation-$it") }
        assertEquals(setOf(false, true), first.toSet())
        assertEquals(first, (1..32).map { draw("generation-$it") })
    }

    @Test fun specialEntriesNeverFallBackToOrdinaryWorldPrompts() {
        val before = WorldBookEntryDefinition("first", comment = "[GENERATE:BEFORE]", content = "one")
        val late = WorldBookEntryDefinition("second", insertionOrder = 150, content = "@@generate_before\ntwo")
        val after = WorldBookEntryDefinition("last", content = "@@generate_after\nthree")
        val inject = WorldBookEntryDefinition("inject", comment = "@INJECT pos=2", content = "@@if true\nfour")
        val denied = inject.copy(id = "denied", content = "@@if false\n<% fail() %>")
        val unsupported = listOf(
            before.copy(comment = "[GENERATE:0:BEFORE]"), before.copy(comment = "[RENDER:AFTER]"),
            before.copy(comment = "other @INJECT pos=1"),
            after.copy(content = "@@only_preload\n<% fail() %>"), after.copy(content = "@@render_before\nhtml"),
            after.copy(content = "@@generate_after 2\ntext"),
        ).mapIndexed { index, entry -> entry.copy(id = "skip$index") }
        val book = WorldBookDefinition("book", entries = listOf(late, before, after, inject, denied) + unsupported)
        val diagnostics = mutableListOf<CompilationDiagnostic>()
        val world = prepareEjsWorld(listOf(book), WorldBookActivationOverrides(), emptyMap(), book.ejsReferences(),
            diagnostics, mutableListOf(), browser = true) { _, template ->
            when (template) {
                "<%- !!(true) %>" -> "true"
                "<%- !!(false) %>" -> "false"
                else -> error("Dedicated template ran as ordinary content")
            }
        }
        assertTrue(world.books.single().entries.isEmpty())
        assertEquals(listOf("one", "two"), world.before.map { it.entry.content })
        assertEquals("three", world.after.single().entry.content)
        assertEquals("four", world.inject.single().entry.content)
        assertEquals(unsupported.size, diagnostics.count { it.code == "EJS_UNSUPPORTED_WORLD_HOOK" })
    }
}
