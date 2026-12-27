package io.github.zvensmoluya.tavernplayer.conversation

import androidx.lifecycle.ViewModelStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.zvensmoluya.modelgateway.AuthScheme
import io.github.zvensmoluya.modelgateway.GeneratedToolCall
import io.github.zvensmoluya.modelgateway.ModelProtocol
import io.github.zvensmoluya.modelgateway.chat.ChatCompletionsRequest
import io.github.zvensmoluya.modelgateway.chat.ChatRole
import io.github.zvensmoluya.tavernplayer.connections.*
import io.github.zvensmoluya.tavernplayer.presets.PresetLibraryImportResult
import io.github.zvensmoluya.tavernplayer.presets.PresetRepository
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class SPresetToolReplyTest {
    @get:Rule val main = MainDispatcherRule()
    @get:Rule val temp = TemporaryFolder()

    private val presetJson = """
        {
          "prompts":[{"identifier":"main","content":"Narrate."},{"identifier":"chatHistory","marker":true}],
          "prompt_order":[{"character_id":100001,"order":[
            {"identifier":"main","enabled":true},{"identifier":"chatHistory","enabled":true}
          ]}],
          "tools":[{"type":"function","function":{"name":"write","description":"Narrative",
            "parameters":{"type":"object","properties":{"text":{"type":"string"}}}}}],
          "tool_choice":{"type":"function","function":{"name":"write"}},
          "extensions":{"SPreset":{"OutputPreprocessing":{
            "enabled":true,"consumeToolCalls":true,
            "script":"({chunk}) => chunk.toUpperCase()",
            "toolCallFormatter":{"enabled":true,"script":"({calls}) => calls[0].arguments.fail ? null : calls[0].arguments.text"}
          }}}
        }
    """.trimIndent().encodeToByteArray()

    private val requests = mutableListOf<ChatCompletionsRequest>()
    private val generator = object : ConversationGenerator {
        override fun stream(connection: StoredConnection, plan: GenerationPlan) = flow<GenerationEvent> {
            val prepared = GenerationRequestMapper.map(connection, plan) as PreparedGenerationRequest.Chat
            requests += prepared.request
            emit(GenerationEvent.RequestPrepared(prepared.preview))
            emit(GenerationEvent.TextDelta("prefix"))
            val args = if (requests.size == 1) """{"text":"gate opens"}""" else """{"fail":true,"text":"hidden"}"""
            emit(GenerationEvent.ToolCalls(listOf(GeneratedToolCall("call-id", "write", args))))
            emit(GenerationEvent.Finished("tool_calls"))
        }
    }

    @Test fun toolTextPersistsAsRegularHistoryAndFormatterFailureDoesNotExecuteOrRetry() = runTest {
        val root = temp.newFolder()
        val presets = PresetRepository(root, ioDispatcher = main.dispatcher)
        val imported = presets.importPreset(presetJson, "fixture.json") as PresetLibraryImportResult.Saved
        val id = repository(root).use { repo ->
            val record = repo.create(DemoConversationContent.character, DemoConversationContent.persona, imported.preset)
            send(repo, presets, record.id)
            assertEquals(1, requests.size)
            assertEquals("write", requests.single().tools.single().name)
            assertEquals("write", requests.single().toolChoice)
            record.id
        }
        repository(root).use { repo ->
            val saved = requireNotNull(repo.open(id)).turns.last().selected
            assertEquals(PersistedMessageStatus.COMPLETE, saved.status)
            assertEquals("stop", saved.finishReason)
            assertEquals("PREFIX\nGATE OPENS", saved.message.content)
            assertEquals("write", saved.generationPlan?.tools?.single()?.name)
            assertTrue(saved.generationPlan!!.sentStructure.any { it.title == "工具声明 · write" })
            send(repo, PresetRepository(root, ioDispatcher = main.dispatcher), id)
            assertEquals(2, requests.size)
            val replay = requests.last().messages.single { it.content == saved.message.content }
            assertEquals(ChatRole.ASSISTANT, replay.role)
            assertNull(replay.structure)
        }
        repository(root).use { repo ->
            val partial = requireNotNull(repo.open(id)).turns.last().selected
            assertEquals(PersistedMessageStatus.PARTIAL, partial.status)
            assertEquals(ReplyIssue.EARLY_END, partial.replyIssue)
            assertEquals("prefix", partial.message.content)
            assertFalse(partial.message.sourceText.contains("hidden"))
        }
        assertEquals(2, requests.size)
    }

    @Test fun boundActionCommitsOnlyWithTheCompletedReplyAndDoesNotReplayOnReopen() = runTest {
        val root = temp.newFolder()
        val presets = PresetRepository(root, ioDispatcher = main.dispatcher)
        val mark = """
            return {name:"mark", description:"Set local flag", parameters:{type:"object"}, stealth:true,
              action() { insertOrAssignVariables({seen:true}); return "private result"; }};
        """.trimIndent()
        val imported = presets.importPreset(presetWithBindings("shop" to purchaseTool, "flag" to mark), "fixture.json")
            as PresetLibraryImportResult.Saved
        val results = mutableListOf<Int>()
        val savedDuringContinuation = mutableListOf<Int?>()
        var calls = 0
        val id = repository(root).use { repo ->
            val chat = repo.create(DemoConversationContent.character, DemoConversationContent.persona, imported.preset)
            val model = object : ConversationGenerator {
                override fun stream(connection: StoredConnection, plan: GenerationPlan) = flow<GenerationEvent> {
                    calls++
                    emit(GenerationEvent.RequestPrepared(GenerationRequestMapper.map(connection, plan).preview))
                    if (plan.toolChoice != "none") {
                        assertEquals(plan.diagnostics.toString(), listOf("buy", "mark"), plan.tools.map { it.name })
                        val call = if (calls == 5) GeneratedToolCall("local", "mark", "{}")
                            else GeneratedToolCall("call", "buy", """{"count":2}""")
                        emit(GenerationEvent.ToolCalls(listOf(call)))
                        emit(GenerationEvent.Finished("tool_calls"))
                    } else {
                        val result = plan.messages.last().injection!!.toolResults.single().content
                        results += result.jsonObject.getValue("remaining").toString().toInt()
                        savedDuringContinuation += repo.get(chat.id)!!.runtimeState.browserChatVariables["balance"]?.toString()?.toInt()
                        emit(GenerationEvent.TextDelta("Bought two items."))
                        emit(GenerationEvent.Finished(if (results.size == 1) "stop" else "length"))
                    }
                }
            }
            val session = ConversationSession(connections(), PromptCompiler(), model, repo, presets,
                projectionDispatcher = main.dispatcher, loadToolHost = ::toolHostSource)
            suspend fun idle() = withContext(Dispatchers.Default) {
                withTimeout(20_000) { session.uiState.first { !it.busy } }
            }
            try {
                session.loadConversation(chat.id)
                val initial = idle()
                assertFalse(initial.presetToolsEnabled)
                assertEquals(2, initial.presetToolCount)
                session.setPresetToolsEnabled("stale", true)
                assertFalse(idle().presetToolsEnabled)
                session.setPresetToolsEnabled(initial.presetToolKey, true)
                assertTrue(idle().presetToolsEnabled)
                repeat(2) {
                    session.updateInput("Buy two")
                    session.send()
                    idle()
                }
                session.updateInput("Mark")
                session.send()
                assertNull(idle().message)
            } finally {
                session.close().join()
            }
            chat.id
        }
        repository(root).use { repo ->
            val saved = requireNotNull(repo.open(id))
            val (complete, partial) = saved.turns.filter { it.role == MessageRole.ASSISTANT }.takeLast(2).map { it.selected }
            assertEquals(listOf(4, -2), results)
            assertEquals(listOf(null, 4), savedDuringContinuation)
            assertEquals(imported.preset.toolKey(), saved.presetToolsAuthorization)
            assertEquals(PersistedMessageStatus.COMPLETE, complete.status)
            assertEquals("买入 2", complete.generationPlan!!.nativeToolCall!!.formattedMessage)
            assertEquals(PersistedMessageStatus.PARTIAL, partial.status)
            assertEquals(JsonPrimitive(4), saved.runtimeState.browserChatVariables["balance"])
            assertEquals(MessageRole.USER, saved.turns.last().role)
            assertEquals(JsonPrimitive(true), saved.runtimeState.browserChatVariables["seen"])
            assertEquals(5, calls)
        }
    }

    private fun repository(root: File) = ConversationRepository(root, PromptCompiler(), ioDispatcher = main.dispatcher)

    private suspend fun send(repo: ConversationRepository, presets: PresetRepository, id: String) {
        val vm = ChatViewModel(connections(), PromptCompiler(), generator, repo, presets, projectionDispatcher = main.dispatcher)
        val store = ViewModelStore().apply { put("chat", vm) }
        try {
            vm.loadConversation(id)
            vm.updateInput("Continue")
            vm.send()
            withContext(Dispatchers.Default) {
                withTimeout(20_000) { vm.uiState.first { !it.busy } }
            }
        } finally {
            store.clear()
        }
    }

    @Test fun embeddedPanelRestoresNormalHistoryAndKeepsInterruptedToolText() = runTest {
        val root = temp.newFolder()
        val presets = PresetRepository(root, ioDispatcher = main.dispatcher)
        val source = FloorInterceptorTest.floorScriptFixture
        val bytes = """
            {
              "prompts":[{"identifier":"chatHistory","marker":true}],
              "prompt_order":[{"character_id":100001,"order":[{"identifier":"chatHistory","enabled":true}]}],
              "extensions":{"tavern_helper":{"scripts":[{"id":"alternate","enabled":true,"content":${JsonPrimitive(source)}}]}}
            }
        """.trimIndent().encodeToByteArray()
        val preset = (presets.importPreset(bytes, "fixture.json") as PresetLibraryImportResult.Saved).preset
        val plans = mutableListOf<GenerationPlan>()
        val waitingForStop = CompletableDeferred<Unit>()
        val model = object : ConversationGenerator {
            override fun stream(connection: StoredConnection, plan: GenerationPlan) = flow {
                plans += plan
                emit(GenerationEvent.RequestPrepared(GenerationRequestMapper.map(connection, plan).preview))
                if (plan.tools.isNotEmpty()) {
                    emit(GenerationEvent.ToolArgumentDelta("""{"content":"Arriv"""))
                    if (plans.size == 3) {
                        waitingForStop.complete(Unit)
                        awaitCancellation()
                    }
                    if (plans.size == 4) throw java.io.IOException("Disconnected")
                    emit(GenerationEvent.ToolCalls(listOf(GeneratedToolCall("answer", "output_everything_here",
                        """{"content":"Arrived."}"""))))
                } else emit(GenerationEvent.TextDelta("Ordinary reply"))
                emit(GenerationEvent.Finished("completed"))
            }
        }
        repository(root).use { repo ->
            val chat = repo.create(DemoConversationContent.character, DemoConversationContent.persona, preset)
            val session = ConversationSession(connections(ModelProtocol.OPENAI_RESPONSES), PromptCompiler(), model,
                repo, presets, projectionDispatcher = main.dispatcher)
            suspend fun idle() = withContext(Dispatchers.Default) { withTimeout(20_000) { session.uiState.first { !it.busy } } }
            try {
                session.loadConversation(chat.id)
                val snapshot = idle().browserSnapshot
                val actor = BrowserActor("frame", scriptId = (snapshot.getValue("floorScriptId") as JsonPrimitive).content)
                suspend fun setPanel(enabled: Boolean, presetId: String = preset.id) {
                    session.invokeBrowser(actor, (snapshot.getValue("revision") as JsonPrimitive).content, "floor.settings",
                        buildJsonObject {
                            put("sha256", io.github.zvensmoluya.tavernplayer.content.BrowserProgramReader.sha256(source))
                            put("presetId", presetId)
                            putJsonObject("settings") { put("toolTransport", enabled) }
                        })
                }
                setPanel(true)
                setPanel(false, "stale")
                session.updateInput("Take the train")
                session.send()
                assertEquals("Arrived.", idle().messages.last().message.content)
                assertTrue(FloorInterceptor.applied(plans.single()))
                setPanel(false)
                session.updateInput("Continue")
                session.send()
                assertEquals("Ordinary reply", idle().messages.last().message.content)
                assertEquals(2, plans.size)
                assertTrue(plans.last().messages.any { it.content == "Arrived." && it.injection == null })
                setPanel(true)
                session.updateInput("Stop")
                session.send()
                withContext(Dispatchers.Default) { withTimeout(20_000) { waitingForStop.await() } }
                session.cancel()
                val stopped = idle().messages.last()
                assertEquals(ChatMessageStatus.CANCELLED, stopped.status)
                assertEquals("Arriv", stopped.message.content)
                session.updateInput("Disconnect")
                session.send()
                val interrupted = idle().messages.last()
                assertEquals(ChatMessageStatus.PARTIAL, interrupted.status)
                assertEquals("Arriv", interrupted.message.content)
                assertEquals("Arriv", repo.get(chat.id)!!.turns.last().selected.message.content)
            } finally { session.close().join() }
        }
    }

    @Test fun connectionModesUseOneRequestAndOnlyPersistDecodedHistory() = runTest {
        val root = temp.newFolder()
        val presets = PresetRepository(root, ioDispatcher = main.dispatcher)
        val requests = mutableListOf<GenerationPlan>()
        val model = object : ConversationGenerator {
            override fun stream(connection: StoredConnection, plan: GenerationPlan) = flow {
                requests += plan
                emit(GenerationEvent.RequestPrepared(GenerationRequestMapper.map(connection, plan).preview))
                if (connection.replyOutputMode == ReplyOutputMode.STANDARD) {
                    emit(GenerationEvent.TextDelta("Regular"))
                } else {
                    emit(GenerationEvent.ToolArgumentDelta("""{"content":"Turn """))
                    emit(GenerationEvent.ToolCalls(listOf(GeneratedToolCall("reply", "submit_response",
                        """{"content":"Turn ${requests.size}"}"""))))
                }
                emit(GenerationEvent.Finished("completed"))
            }
        }
        val id = repository(root).use {
            it.create(DemoConversationContent.character, DemoConversationContent.persona, presets.captureActive()).id
        }
        val modes = listOf(ReplyOutputMode.TOOL, ReplyOutputMode.READ_WRITE, ReplyOutputMode.STANDARD)
        for ((index, mode) in modes.withIndex()) repository(root).use { repo ->
            val session = ConversationSession(connections(ModelProtocol.OPENAI_RESPONSES, mode), PromptCompiler(), model,
                repo, presets, projectionDispatcher = main.dispatcher)
            suspend fun idle() = withContext(Dispatchers.Default) { withTimeout(20_000) { session.uiState.first { !it.busy } } }
            try {
                session.loadConversation(id)
                idle()
                session.updateInput("Continue $index")
                session.send()
                val expected = if (index == 2) "Regular" else "Turn ${index + 1}"
                assertEquals(expected, idle().messages.last().message.content)
                assertEquals(index + 1, requests.size)
                val saved = repo.get(id)!!.turns.last().selected
                assertEquals(PersistedMessageStatus.COMPLETE, saved.status)
                assertEquals(expected, saved.message.content)
                assertNull(saved.generationPlan?.nativeToolCall)
            } finally { session.close().join() }
        }
        assertEquals(listOf(1, 2, 0), requests.map { it.tools.size })
        assertTrue(requests[1].messages.last().injection!!.toolResults.single().content.toString().contains("Turn 1"))
        assertTrue(requests.last().messages.any { it.role == MessageRole.ASSISTANT && it.content == "Turn 2" })
        assertTrue(requests.last().messages.none { it.injection != null || "submit_response" in it.content })
    }

    private fun connections(
        protocol: ModelProtocol = ModelProtocol.OPENAI_CHAT_COMPLETIONS,
        mode: ReplyOutputMode = ReplyOutputMode.STANDARD,
    ): ConnectionRepository {
        val connection = StoredConnection(
            id = "test", name = "Test", templateId = "test", protocol = protocol,
            apiAddress = "https://example.com/v1", streamEndpoint = if (protocol == ModelProtocol.OPENAI_RESPONSES)
                "https://example.com/v1/responses" else "https://example.com/v1/chat/completions",
            catalogEndpoint = null, authScheme = AuthScheme.NONE, credentialRef = null, approvedOrigins = emptySet(),
            selectedModel = "model", modelCache = ModelCache(), replyOutputMode = mode,
        )
        val store = object : ConnectionStateStore {
            override val state = MutableStateFlow(GatewayAppState(connections = listOf(connection), recentConnectionId = connection.id))
            override suspend fun update(transform: (GatewayAppState) -> GatewayAppState) {
                state.value = transform(state.value)
            }
        }
        val credentials = object : CredentialStore {
            override suspend fun put(credentialId: String, secret: String) = error("No credentials expected")
            override suspend fun getOrNull(credentialId: String): String? = null
            override suspend fun delete(credentialId: String) = Unit
            override suspend fun contains(credentialId: String): Boolean = false
        }
        return ConnectionRepository(store, credentials, catalogLoader = { error("No network access expected") })
    }
}
