package io.github.zvensmoluya.tavernplayer.conversation

import io.github.zvensmoluya.modelgateway.AuthScheme
import io.github.zvensmoluya.modelgateway.GeneratedToolCall
import io.github.zvensmoluya.modelgateway.ModelProtocol
import io.github.zvensmoluya.modelgateway.responses.toJson
import io.github.zvensmoluya.tavernplayer.connections.ModelCache
import io.github.zvensmoluya.tavernplayer.connections.ReplyOutputMode
import io.github.zvensmoluya.tavernplayer.connections.StoredConnection
import io.github.zvensmoluya.tavernplayer.content.*
import java.io.File
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Assume.assumeNotNull
import org.junit.Test

class FloorInterceptorTest {
    private val plan = GenerationPlan(
        messages = listOf(
            PreparedMessage(MessageRole.SYSTEM, "Instructions", PromptOrigin("system", emptyList())),
            PreparedMessage(MessageRole.USER, "Take the train", PromptOrigin("chat", emptyList()), required = true),
        ),
        maxOutputTokens = 512, assistantPrefill = "", presetId = "p",
        presetName = "Test", diagnostics = emptyList(), trace = emptyList(),
    )
    private val connection = StoredConnection(
        id = "test", name = "test", templateId = "openai-responses", protocol = ModelProtocol.OPENAI_RESPONSES,
        apiAddress = "https://example.com", streamEndpoint = "https://example.com/v1/responses",
        catalogEndpoint = null, authScheme = AuthScheme.NONE, credentialRef = null, approvedOrigins = emptySet(),
        selectedModel = "test", modelCache = ModelCache(),
    )

    private fun settings(enabled: Boolean = true) = buildJsonObject {
        putJsonObject("settings") { put("toolTransport", enabled); put("toolChoiceStrategy", "named") }
    }

    companion object {
        val floorScriptFixture = """
        window.__unicodeFloorInterceptor__ = {
          getStatus: () => ({ settings: {toolTransport: true} }),
          prepareRequest(raw) {
            const read = 'read_everything_here', write = 'output_everything_here';
            const tools = [read, write].map(name => ({type:'function', function:{name}}));
            const messages = [
              {role:'user',content:'Read context'},
              {role:'assistant',tool_calls:[{id:'c',function:{name:read,arguments:'{"section":"full_prompt"}'}}]},
              {role:'tool',tool_call_id:'c',content:JSON.stringify({messages:JSON.parse(raw).messages})}
            ];
            return {request:{messages, tools, tool_choice:{type:'function',function:{name:write}},
              model:'changed', max_output_tokens:1}};
          }
        };
        """.trimIndent()
    }

    private fun script(text: String = floorScriptFixture) =
        BrowserScriptSource("preset:alt", "/test", text, BrowserProgramReader.sha256(text), true)

    private val withEntry = plan.copy(
        messages = listOf(
            plan.messages.first().copy(sources = listOf(ContextSource(0, "世界书 · 片段"))),
            // A copy in history must never prove that the system entry survived mapping.
            plan.messages.last().copy(content = "Instructions"),
        ),
        worldBookInjections = mapOf("book" to mapOf("entry" to WorldBookInjectionStatus.INCLUDED)),
        worldBookEvidence = listOf(WorldBookEvidence("book", "entry", "Instructions", "世界书 · 片段", listOf(0))),
    )

    private fun GenerationPlan.status() = worldBookInjections!!.getValue("book").getValue("entry")

    @Test fun waitsForAResponseAndMatchesTheCorrectRowAcrossProtocols() {
        assertEquals(WorldBookInjectionStatus.UNCONFIRMED, withEntry.requestSnapshot().status())
        for (protocol in ModelProtocol.entries) {
            val preview = GenerationRequestMapper.map(connection.copy(protocol = protocol), withEntry).preview
            val pending = withEntry.requestSnapshot(preview)
            assertTrue(pending.sentPassages.isEmpty())
            assertEquals(WorldBookInjectionStatus.UNCONFIRMED, pending.status())
            val sent = withEntry.requestSnapshot(preview, confirmed = true)
            assertEquals(protocol.name, WorldBookInjectionStatus.INCLUDED, sent.status())
            assertTrue(sent.worldBookEvidence.isEmpty())
            val mismatch = preview.copy(systemInstruction = "rewritten")
            val uncertain = withEntry.requestSnapshot(mismatch, confirmed = true)
            assertEquals(WorldBookInjectionStatus.UNCONFIRMED, uncertain.status())
            assertTrue(uncertain.contextNotes.last().text.contains("无法核对来源"))
        }
    }

    @Test fun verifiesNestedContextBothForConnectionAndPanelAndProtectsRequiredRows() = runBlocking {
        fun snapshot(source: GenerationPlan) = MappedContext(source,
            GenerationRequestMapper.map(connection, source).preview, withEntry.messages).snapshot(confirmed = true)
        val read = withEntry.withReplyOutput(connection.copy(replyOutputMode = ReplyOutputMode.READ_WRITE), false)
        val wrapped = FloorInterceptor.capture(script(), settings())!!
            .prepare(withEntry, connection.protocol, "test", "openai")
        for (request in listOf(read, wrapped)) {
            val sent = snapshot(request)
            assertEquals(WorldBookInjectionStatus.INCLUDED, sent.status())
            assertEquals(2, sent.sentPassages.count { it.title.startsWith("工具读取") && it.text == "Instructions" })
            assertTrue(ContextPassage("工具读取 · 世界书 · 片段", "Instructions") in sent.sentPassages)
        }
        val altered = script(floorScriptFixture.replace("JSON.parse(raw).messages",
            "JSON.parse(raw).messages.map((row,i)=>i?row:{...row,content:''})"))
        val adapter = FloorInterceptor.capture(altered, settings())!!
        val missing = snapshot(adapter.prepare(withEntry, connection.protocol, "test", "openai"))
        assertEquals(WorldBookInjectionStatus.NOT_INCLUDED, missing.status())
        assertFalse(missing.sentPassages.any { "世界书 · 片段" in it.title })
        assertTrue(missing.contextNotes.last().text.contains("未找到条目原文"))
        val required = withEntry.copy(messages = withEntry.messages.map { it.copy(required = true) })
        val error = runCatching { adapter.prepare(required, connection.protocol, "test", "openai") }.exceptionOrNull()
        assertTrue(error is IllegalArgumentException)
    }

    @Test fun recognizesReusableCodeAndSkipsInactiveOrAmbiguousPrograms() {
        val edited = script("// Repackaged\n$floorScriptFixture")
        fun detect(vararg scripts: BrowserScriptSource) = FloorInterceptor.detect(BrowserProgram(sources = scripts.toList()))
        assertEquals(edited, detect(edited))
        assertNull(detect(edited.copy(enabled = false)))
        assertNull(detect(edited, script()))
        assertNull(detect(script("window.fetch = () => {};")))
        assertNull(FloorInterceptor.capture(edited, settings(false)))
        assertFalse(FloorInterceptor.capture(edited, settings())!!.matches(script()))
    }

    @Test fun mapsOnlyResponsesAndNeverCompetesWithExistingTools() = runBlocking {
        val adapter = FloorInterceptor.capture(script(), settings())!!
        checkRequest(adapter.prepare(plan, connection.protocol, "test", "openai"))
        val target = connection.copy(streamEndpoint = "https://api.deepseek.com/responses")
        val panel = adapter.prepare(plan, target.protocol, "test", "deepseek")
        val mapped = GenerationRequestMapper.map(target, panel) as PreparedGenerationRequest.Responses
        val inputs = mapped.request.toJson().getValue("input").jsonArray.takeLast(3)
        assertEquals(listOf("reasoning", "function_call", "function_call_output"),
            inputs.map { it.jsonObject.getValue("type").jsonPrimitive.content })
        assertEquals(JsonPrimitive("read_everything_here"), inputs[1].jsonObject["name"])
        val chat = adapter.prepare(plan, ModelProtocol.OPENAI_CHAT_COMPLETIONS, "test", "openai")
        assertFalse(FloorInterceptor.applied(chat))
        val busy = adapter.prepare(plan.copy(nativeToolsEnabled = true), connection.protocol, "test", "openai")
        assertTrue(busy.nativeToolsEnabled)
        assertFalse(FloorInterceptor.applied(busy))
    }

    @Test fun textOnlyPreservesRequestControlsAndRejectsUnsafeChanges() {
        val args = buildJsonObject {
            putJsonObject("settings") { put("toolTransport", false); put("textLibraryPromptEnabled", true) }
        }
        fun prepare(edit: String, source: GenerationPlan = plan): GenerationPlan = runBlocking {
            val fixture = """
                window.__unicodeFloorInterceptor__ = {
                    getStatus: () => ({ settings: {toolTransport: false} }),
                    tools: ['read_everything_here', 'output_everything_here'],
                    prepareRequest(raw) {
                        const request = JSON.parse(raw);
                        $edit
                        return {request};
                    }
                };
            """.trimIndent()
            FloorInterceptor.capture(script(fixture), args)!!.prepare(source, connection.protocol, "test", "openai")
        }
        val result = prepare("request.messages[0].content = 'Intro ' + request.messages[0].content; request.max_output_tokens = 1;")
        assertEquals("floor-text", result.trace.last().stage)
        assertFalse(FloorInterceptor.applied(result))
        assertEquals("Intro Instructions", result.messages.first().content)
        assertEquals(plan.messages.last(), result.messages.last())
        assertEquals(plan.maxOutputTokens, result.maxOutputTokens)
        val prefixed = prepare("request.messages[0].content = 'Intro ' + request.messages[0].content;", withEntry)
        val sent = prefixed.requestSnapshot(GenerationRequestMapper.map(connection, prefixed).preview, confirmed = true)
        assertEquals(WorldBookInjectionStatus.INCLUDED, sent.status())
        assertEquals(ContextPassage("世界书 · 片段", "Instructions"), sent.sentPassages[1])
        val altered = prepare("request.messages[0].content = 'replaced';", withEntry)
        val changed = altered.requestSnapshot(GenerationRequestMapper.map(connection, altered).preview, confirmed = true)
        assertEquals(WorldBookInjectionStatus.UNCONFIRMED, changed.status())
        assertFalse(changed.sentPassages.any { it.title == "世界书 · 片段" })
        for (edit in listOf("request.tools = [];", "request.messages.pop();",
            "request.messages[0].role = 'user';", "request.messages[1].content = 'changed';")) {
            assertThrows(IllegalArgumentException::class.java) { prepare(edit) }
        }
    }

    @Test fun invalidPairAndMissingRequiredContentFailClosed() {
        for (broken in listOf(floorScriptFixture.replace("tool_call_id:'c'", "tool_call_id:'wrong'"),
            floorScriptFixture.replace("JSON.parse(raw).messages", "JSON.parse(raw).messages.slice(0,1)"))) {
            val adapter = FloorInterceptor.capture(script(broken), settings())!!
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking { adapter.prepare(plan, connection.protocol, "test", "openai") }
            }
        }
    }

    @Test fun completeOutputOnlyAndNoReadToolArgumentsInReply() = runBlocking {
        suspend fun reply(name: String, reason: String) = flowOf(
            GenerationEvent.ToolCalls(listOf(GeneratedToolCall("r", name, """{"content":"Story"}"""))),
            GenerationEvent.Finished(reason),
        ).restoreToolReply(FloorInterceptor.WRITE).toList().filterIsInstance<GenerationEvent.TextDelta>()
        assertEquals("Story", reply("output_everything_here", "completed").single().text)
        assertTrue(reply("read_everything_here", "completed").isEmpty())
        assertTrue(reply("output_everything_here", "max_output_tokens").isEmpty())
    }

    @Test fun decodesSplitEscapesAndSurrogatesAndReconcilesFullSnapshot() = runBlocking {
        val args = """ { "content" : "First\n\"quoted\"\\\t\u4e2d\ud83d\ude80" }"""
        val content = "First\n\"quoted\"\\\t中🚀"
        val deltas = args.map { GenerationEvent.ToolArgumentDelta(it.toString()) }
        suspend fun render(final: String) = (deltas + listOf(
            GenerationEvent.ToolCalls(listOf(GeneratedToolCall("r", FloorInterceptor.WRITE, final))),
            GenerationEvent.Finished("completed"),
        )).asFlow().restoreToolReply(FloorInterceptor.WRITE).toList().filterIsInstance<GenerationEvent.TextDelta>()
        val unchanged = render(args)
        assertEquals(content, unchanged.joinToString("") { it.text })
        assertEquals("🚀", unchanged.last().text)
        assertTrue(unchanged.none { it.replace })
        assertEquals(GenerationEvent.TextDelta("!"), render(args.replace("80\"", "80!\"")).last())
        assertEquals(GenerationEvent.TextDelta("Fixed", replace = true), render("""{"content":"Fixed"}""").last())
    }

    @Test fun reportsHowTheReplyArrivedWithoutChangingItsText() = runBlocking {
        val call = GenerationEvent.ToolCalls(listOf(GeneratedToolCall("id", FloorInterceptor.WRITE, """{"content":"Story"}""")))
        suspend fun checkDelivery(expected: String, vararg input: GenerationEvent) {
            val events = (input.toList() + GenerationEvent.Finished("completed")).asFlow()
                .restoreToolReply(FloorInterceptor.WRITE).toList()
            assertEquals("Story", events.filterIsInstance<GenerationEvent.TextDelta>().joinToString("") { it.text })
            assertTrue(expected in events.filterIsInstance<GenerationEvent.Diagnostic>().single().summary)
            assertEquals(GenerationEvent.Finished("completed"), events.last())
        }
        checkDelivery("直接返回", GenerationEvent.TextDelta("Story"))
        checkDelivery("结束时提取", call)
        checkDelivery("参数增量", GenerationEvent.ToolArgumentDelta("""{"content":"Sto"""), call)
    }

    @Test fun interruptedToolStreamKeepsOnlyDecodedContent() = runBlocking {
        suspend fun cut(fragment: String) = flowOf(
            GenerationEvent.ToolArgumentDelta(fragment), GenerationEvent.Finished("max_output_tokens"),
        ).restoreToolReply(FloorInterceptor.WRITE).toList()
        assertEquals(listOf(GenerationEvent.TextDelta("Part"), GenerationEvent.Finished("max_output_tokens")),
            cut("""{"content":"Part\uD83D\uDE"""))
        assertTrue(cut("""{"other":"secret","content":"ignored""").none { it is GenerationEvent.TextDelta })
    }

    private fun originalPreset(): PresetAsset {
        val file = File("../source").listFiles().orEmpty().firstOrNull {
            it.extension == "json" && it.length() < 32 * 1024 * 1024 &&
                BrowserProgramReader.sha256(it.readText()) == "efbf48b25b2f11a872f0f1254c57e2c1681428b98cc593b9afb30dc0c4888e45"
        }
        assumeNotNull(file)
        return (PresetImporter().import(file!!.readBytes()) as PresetImportResult.Ready).preset
    }

    @Test fun originalPresetKeepsStreamingProseUntilInteractivePagesCanLoad() {
        val preset = originalPreset()
        val compiler = PromptCompiler()
        val character = CharacterAsset("card", "A").snapshot()
        val persona = Persona("player", "U")
        val runtime = ConversationRuntimeState()
        fun project(text: String, incomplete: Boolean) = compiler.projectAssistantOutput(
            text, emptyList(), character, persona, preset, runtime, emptyList(),
            "chat", "generation", "model", incomplete = incomplete,
        )
        var text = "<draft>Plan</draft>\n<scene_time>2026-09-17T20:17|星期四|夜|雾</scene_time>\n<now_plot>First"
        for (tail in listOf("", "</now_plot>", "\n<now_plot>Second", "</now_plot>", "\n<action>Wait</action>")) {
            text += tail
            val result = project(text, true)
            assertEquals(text, result.storageText)
            assertTrue("First" in result.displayText)
            assertEquals("Second" in text, "Second" in result.displayText)
            assertFalse("```" in result.displayText)
        }
        val reopened = compiler.projectDisplayText(text, MessageRole.ASSISTANT, character, persona, preset, runtime,
            emptyList(), "chat", "generation", "model", incomplete = true) as TextExpansionResult.Success
        assertTrue("First" in reopened.text && "Second" in reopened.text && "```" !in reopened.text)
        val final = project(text, false)
        assertTrue("<body" in final.displayText && "First" in final.displayText && "Second" in final.displayText)
    }

    @Test fun originalProgramBuildsResponsesRequest() = runBlocking {
        val preset = originalPreset()
        val script = checkNotNull(FloorInterceptor.detect(BrowserProgramReader.preset(preset.source)))
        val adapter = checkNotNull(FloorInterceptor.capture(script, settings()))
        val mapped = adapter.prepare(plan, connection.protocol, connection.selectedModel, "openrouter")
        checkRequest(mapped)
        val changed = FloorInterceptor.capture(script, buildJsonObject {
            putJsonObject("settings") {
                put("toolTransport", true)
                put("toolChoiceStrategy", "required")
                put("textLibraryPromptEnabled", true)
            }
            put("library", """{"systemPromptSlots":["Custom prefix"],"systemPromptSlot":1}""")
        })!!.prepare(plan, connection.protocol, connection.selectedModel, "openrouter")
        assertEquals("required", changed.toolChoice)
        assertTrue("Custom prefix" in changed.messages.last().injection!!.toolResults.single().content.jsonPrimitive.content)
        val input = NormalGenerationInput(
            CharacterAsset("card", "A").snapshot(), Persona("player", "U"),
            listOf(ConversationMessage("a", MessageRole.ASSISTANT, "hello", "A"),
                ConversationMessage("u", MessageRole.USER, "read", "U")), preset,
        )
        val compiled = (PromptCompiler().compile(input) as CompilationResult.Success).plan
        val actual = adapter.prepare(compiled, connection.protocol, connection.selectedModel, "openrouter")
        assertTrue(FloorInterceptor.applied(actual))
        assertTrue(GenerationRequestMapper.map(connection, actual).preview.structuredMessages.isNotEmpty())
        val textOnly = FloorInterceptor.capture(script, buildJsonObject {
            putJsonObject("settings") {
                put("toolTransport", false)
                put("textLibraryPromptEnabled", true)
                put("textLibraryUserInputEnabled", true)
            }
            put("library", """{"systemPromptSlots":["Intro"],"systemPromptSlot":1,"userInputSlots":["Action"],"userInputSlot":1}""")
        })!!
        val enabled = preset.copy(regexScripts = preset.regexScripts.mapIndexed { i, rule ->
            if (i == 5) rule.copy(disabled = false) else rule
        })
        val withMarker = (PromptCompiler().compile(input.copy(preset = enabled)) as CompilationResult.Success).plan
        assertTrue(withMarker.messages.any { "{{LATEST_USER_INPUT}}" in it.content })
        val inserted = textOnly.prepare(withMarker, connection.protocol, connection.selectedModel, "openrouter")
        assertFalse(FloorInterceptor.applied(inserted))
        assertEquals("floor-text", inserted.trace.last().stage)
        assertTrue(inserted.tools.isEmpty())
        assertTrue(inserted.messages.any { it.content.startsWith("Intro\n\n") })
        assertTrue(inserted.messages.any { "Action" in it.content && "read" in it.content })
        assertTrue(inserted.messages.none { "{{LATEST_USER_INPUT}}" in it.content })
        assertEquals(withMarker.messages.map { it.role }, inserted.messages.map { it.role })
        val userOnly = FloorInterceptor.capture(script, buildJsonObject {
            putJsonObject("settings") { put("toolTransport", false); put("textLibraryUserInputEnabled", true) }
            put("library", """{"userInputSlots":["Selected"],"userInputSlot":1}""")
        })!!
        assertSame(plan, userOnly.prepare(plan, connection.protocol, "test", "openrouter"))
        val custom = userOnly.prepare(withMarker, connection.protocol, "test", "openrouter")
        assertTrue(custom.messages.any { "Selected" in it.content })
        assertFalse(FloorInterceptor.applied(custom))
    }

    private fun checkRequest(mapped: GenerationPlan) {
        assertTrue(FloorInterceptor.applied(mapped))
        val request = (GenerationRequestMapper.map(connection, mapped) as PreparedGenerationRequest.Responses).request.toJson()
        assertEquals(JsonPrimitive("test"), request["model"])
        assertEquals("output_everything_here", request["tool_choice"]!!.jsonObject["name"]!!.jsonPrimitive.content)
        assertEquals(2, request["tools"]!!.jsonArray.size)
        assertEquals(JsonPrimitive(512), request["max_output_tokens"])
        val rows = request["input"]!!.jsonArray
        val call = rows[rows.lastIndex - 1].jsonObject
        assertEquals(JsonPrimitive("function_call"), call["type"])
        assertEquals(JsonPrimitive("read_everything_here"), call["name"])
        assertEquals(call["call_id"], rows.last().jsonObject["call_id"])
        val result = Json.parseToJsonElement(rows.last().jsonObject["output"]!!.jsonPrimitive.content)
        assertEquals(SPresetMessages.encode(plan.messages), result.jsonObject["messages"])
    }
}
