package io.github.zvensmoluya.tavernplayer.conversation.ejs

import com.dokar.quickjs.QuickJsInterruptedException
import io.github.zvensmoluya.tavernplayer.conversation.*
import io.github.zvensmoluya.tavernplayer.content.*
import java.io.File
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class QuickJsEjsRuntimeTest {
    private val assets = File(requireNotNull(System.getProperty("mvuProbeAssets")))
    private fun bundle() = File(assets.parentFile, "app-assets/ejs/runtime.js").readText()

    @Test fun originalControlFlowAndHostSemanticsRunOnRealQuickJs() = runBlocking {
        EjsRuntimeContract.verify(bundle())
    }

    @Test fun worldInfoReadsEffectiveTextAndMissingTitlesThroughPromptCompilation() = runBlocking {
        val controller = WorldBookEntryDefinition("controller", constant = true,
            content = """<%- await getwi(null, "Stage") %>|<%- await getWorldInfo("Missing") %>END""")
        val stage = WorldBookEntryDefinition("stage", comment = "Stage", enabled = false, content = "Original stage")
        val book = WorldBookDefinition("book", entries = listOf(controller, stage))
        val character = DemoConversationContent.character.copy(worldBooks = listOf(book))
        val snapshot = character.snapshot().copy(browserProgram = BrowserProgramReader.character(character))
        val input = NormalGenerationInput(snapshot, DemoConversationContent.persona,
            listOf(ConversationMessage("u", MessageRole.USER, "Continue.", "Traveler")), BuiltInPresets.default,
            modelContextTokens = 32768, modelOutputTokens = 1024)
        val runtime = QuickJsEjsRuntime(loadBundle = { bundle() })
        val cache = mutableMapOf<EjsTemplateRequest, EjsResult>()
        suspend fun compile(override: WorldBookEntryOverride): CompilationResult {
            val state = ConversationWorldBookState(playerOverrides = mapOf(book.id to mapOf(stage.id to override)))
            return runtime.compile(PromptCompiler(), input.copy(worldBookState = state), cache)
        }
        for ((override, expected) in listOf(
            WorldBookEntryOverride() to "Original stage|END",
            WorldBookEntryOverride(content = "Edited stage") to "Edited stage|END",
            WorldBookEntryOverride(mode = WorldBookEntryMode.DISABLED) to "|END",
        )) {
            val result = compile(override)
            assertTrue(result.toString(), result is CompilationResult.Success)
            val plan = (result as CompilationResult.Success).plan
            assertTrue(plan.messages.any { expected in it.content })
            assertFalse(stage.id in plan.activatedWorldBookEntries)
        }
        assertTrue(compile(WorldBookEntryOverride(content = "<%= 1 %>")) is CompilationResult.Failure)
    }

    @Test fun loopingAndSuspendedTemplatesAreInterruptedAndNextRenderIsFresh() = runBlocking {
        val runtime = QuickJsEjsRuntime(loadBundle = { bundle() }, timeoutMillis = 200)
        for (template in listOf("<% while (true) {} %>", "<% await new Promise(() => {}) %>")) {
            try { runtime.render(EjsRuntimeContract.request(template)); fail("Expected interruption") }
            catch (_: QuickJsInterruptedException) { }
            catch (_: TimeoutCancellationException) { }
        }
        assertEquals("ok", runtime.render(EjsRuntimeContract.request("<%= 'ok' %>")))
    }

    @Test fun cancellationPropagatesAndFailedTemplatesNeverBecomePrompts() = runBlocking {
        val runtime = QuickJsEjsRuntime(loadBundle = { bundle() }, timeoutMillis = 2_000)
        val started = CompletableDeferred<Unit>()
        val job = launch(Dispatchers.Default) {
            started.complete(Unit)
            runtime.render(EjsRuntimeContract.request("<% await new Promise(() => {}) %>"))
            fail("Cancelled render returned")
        }
        started.await()
        delay(100)
        withTimeout(3_000) { job.cancelAndJoin() }
        assertTrue(job.isCancelled)
        val fakeInput = NormalGenerationInput(DemoConversationContent.character.snapshot(), DemoConversationContent.persona,
            emptyList(), DemoConversationContent.preset)
        for (template in listOf("<% setvar('x', 1) %>", "<%- include('file') %>", "<% broken( %>")) {
            val request = EjsRuntimeContract.request(template)
            val planner = object : GenerationPlanner {
                override fun compile(input: NormalGenerationInput): CompilationResult {
                    input.ejsRenderer(request)
                    error("Invalid template returned")
                }
            }
            val result = runtime.compile(planner, fakeInput, mutableMapOf()) as CompilationResult.Failure
            assertEquals("EJS_EVALUATION_FAILED", result.diagnostics.single().code)
        }
    }

    @Test fun reportsInitialAndOnDemandInputLimitsWithoutExposingCardText() = runBlocking {
        var loaded = 0
        val runtime = QuickJsEjsRuntime(loadBundle = { loaded++; bundle() })
        val input = NormalGenerationInput(DemoConversationContent.character.snapshot(), DemoConversationContent.persona,
            emptyList(), DemoConversationContent.preset)
        suspend fun failure(request: EjsTemplateRequest, expected: String, previous: Int = 0) {
            val planner = object : GenerationPlanner {
                override fun compile(input: NormalGenerationInput): CompilationResult {
                    input.ejsRenderer(request)
                    error("Oversize input returned")
                }
            }
            val cache = (0 until previous).associate { request.copy(sourceId = it.toString()) to EjsResult("x") }.toMutableMap()
            val result = runtime.compile(planner, input, cache) as CompilationResult.Failure
            val issue = result.diagnostics.single()
            assertEquals(request.sourceId, issue.sourceId)
            assertEquals(issue.message, expected, issue.code)
            assertFalse(issue.message.contains("PRIVATE"))
            if (expected == "EJS_INPUT_LIMIT") assertTrue(issue.message.contains("2097152"))
        }
        val request = EjsRuntimeContract.request("<%= getvar('a', {scope:'message', withMsg:{id:0}}) %>")
        val big = "PRIVATE".repeat(300_000)
        failure(request.copy(history = listOf(EjsHistoryMessage("user", big))), "EJS_INPUT_LIMIT")
        failure(request, "EJS_EVALUATION_LIMIT", previous = 128)
        assertEquals(0, loaded)
        val vars = buildJsonObject { put("a", big) }
        failure(request.copy(history = listOf(EjsHistoryMessage("user", "hi", vars))), "EJS_INPUT_LIMIT")
        val entry = EjsWorldInfo("book", "Stage", 1, false, big)
        failure(EjsRuntimeContract.request("<%- await getwi('Stage') %>").copy(worldInfo = listOf(entry)), "EJS_INPUT_LIMIT")
        failure(EjsRuntimeContract.request("<%= 'x'.repeat(262145) %>"), "EJS_OUTPUT_LIMIT")
        assertEquals(3, loaded)
    }

    @Test fun evaluationPassesReuseOnlyIdenticalInputsWithinTheGeneration() = runBlocking {
        var calls = 0
        val runtime = QuickJsEjsRuntime(loadBundle = { calls++; bundle() })
        val request = EjsRuntimeContract.request("<%= getvar('stat_data.score') %>")
        var score = 2
        val planner = object : GenerationPlanner {
            override fun compile(input: NormalGenerationInput): CompilationResult {
                val current = request.copy(variables = buildJsonObject { putJsonObject("stat_data") { put("score", score) } })
                assertEquals(score.toString(), input.ejsRenderer(current).text)
                return CompilationResult.Failure(emptyList())
            }
        }
        val input = NormalGenerationInput(DemoConversationContent.character.snapshot(), DemoConversationContent.persona,
            emptyList(), DemoConversationContent.preset)
        val cache = mutableMapOf<EjsTemplateRequest, EjsResult>()
        runtime.compile(planner, input, cache)
        runtime.compile(planner, input, cache)
        assertEquals(1, calls)
        score = 4
        runtime.compile(planner, input, cache)
        assertEquals(2, calls)
        runtime.compile(planner, input, mutableMapOf())
        assertEquals(3, calls)
    }

    @Test fun auditedOriginalTemplatesMatchPinnedUpstreamReference() = runBlocking {
        val file = File(assets, "ejs/c04-cases.json")
        org.junit.Assume.assumeTrue("Optional C-04 reference cases not prepared", file.isFile)
        val cases = Json.parseToJsonElement(file.readText()).jsonArray
        val runtime = QuickJsEjsRuntime(loadBundle = { bundle() })
        for (case in cases) {
            val value = case.jsonObject
            val request = Json.decodeFromJsonElement<EjsTemplateRequest>(value.getValue("request"))
            assertEquals(value.getValue("id").jsonPrimitive.content, value.getValue("expected").jsonPrimitive.content, runtime.render(request))
        }
        assertTrue(cases.size >= 20)
    }

    @Test fun originalCardInstallsTemplateReferencesAndBuildsActualPrompt() = runBlocking {
        val file = File(assets, "ejs/c04-card.png")
        org.junit.Assume.assumeTrue("Optional audited C-04 original not prepared", file.isFile)
        val original = (CharacterCardImporter().import(file.readBytes(), "c04-card.png") as CharacterImportResult.Ready).character
        val preparer = io.github.zvensmoluya.tavernplayer.conversation.web.BrowserProgramPreparer {
            File(System.getProperty("webRuntimeAssets"), "programs.js").readText()
        }
        val program = preparer.prepare(BrowserProgramReader.character(original))
        assertEquals(4, program.ejsTemplates.size)
        val snapshot = original.snapshot().copy(browserProgram = program)
        val initial = Json.parseToJsonElement(File(assets, "ejs/c04-cases.json").readText()).jsonArray.first().jsonObject
            .getValue("request").jsonObject.getValue("variables").jsonObject
        val input = NormalGenerationInput(snapshot, Persona("p", "Traveler"),
            listOf(ConversationMessage("u", MessageRole.USER, "Continue.", "Traveler")), BuiltInPresets.default,
            runtimeState = ConversationRuntimeState(mvuState = MvuStateSnapshot("a".repeat(64), "b".repeat(64), initial)),
            modelContextTokens = 128)
        val runtime = QuickJsEjsRuntime(loadBundle = { bundle() })
        val result = runtime.compile(PromptCompiler(), input, mutableMapOf())
        assertTrue(result.toString(), result is CompilationResult.Success)
        val plan = (result as CompilationResult.Success).plan
        assertEquals(4, plan.trace.count { it.stage == "ejs" })
        assertFalse(plan.messages.any { "<%" in it.content || "\uE000ejs-" in it.content })
        assertEquals(input.runtimeState.mvuState, plan.runtimeState.mvuState)
        assertEquals(4, snapshot.worldBooks.flatMap { it.entries }.count { "<%" in it.content })
    }
}
