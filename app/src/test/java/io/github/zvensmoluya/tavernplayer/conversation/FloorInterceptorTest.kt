package io.github.zvensmoluya.tavernplayer.conversation

import io.github.zvensmoluya.modelgateway.AuthScheme
import io.github.zvensmoluya.modelgateway.GeneratedToolCall
import io.github.zvensmoluya.modelgateway.ModelProtocol
import io.github.zvensmoluya.modelgateway.responses.toJson
import io.github.zvensmoluya.tavernplayer.connections.ModelCache
import io.github.zvensmoluya.tavernplayer.connections.StoredConnection
import io.github.zvensmoluya.tavernplayer.content.*
import java.io.File
import kotlinx.coroutines.flow.flowOf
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
        maxOutputTokens = 512, declaredContextTokens = 8192, assistantPrefill = "", presetId = "p",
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
        val chat = adapter.prepare(plan, ModelProtocol.OPENAI_CHAT_COMPLETIONS, "test", "openai")
        assertFalse(FloorInterceptor.applied(chat))
        val busy = adapter.prepare(plan.copy(nativeToolsEnabled = true), connection.protocol, "test", "openai")
        assertTrue(busy.nativeToolsEnabled)
        assertFalse(FloorInterceptor.applied(busy))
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
        ).preprocessSPresetOutput(FloorInterceptor.output).toList().filterIsInstance<GenerationEvent.TextDelta>()
        assertEquals("Story", reply("output_everything_here", "completed").single().text)
        assertTrue(reply("read_everything_here", "completed").isEmpty())
        assertTrue(reply("output_everything_here", "max_output_tokens").isEmpty())
    }

    @Test fun originalProgramBuildsResponsesRequest() = runBlocking {
        val file = File("../source").listFiles().orEmpty().firstOrNull {
            it.extension == "json" && it.length() < 32 * 1024 * 1024 &&
                BrowserProgramReader.sha256(it.readText()) == "efbf48b25b2f11a872f0f1254c57e2c1681428b98cc593b9afb30dc0c4888e45"
        }
        assumeNotNull(file)
        val preset = (PresetImporter().import(file!!.readBytes()) as PresetImportResult.Ready).preset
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
        assertTrue(GenerationRequestMapper.map(connection, actual).conservativeInputTokens() > 0)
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
