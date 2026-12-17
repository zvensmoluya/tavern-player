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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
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

    private fun connections(): ConnectionRepository {
        val connection = StoredConnection(
            id = "test", name = "Test", templateId = "test", protocol = ModelProtocol.OPENAI_CHAT_COMPLETIONS,
            apiAddress = "https://example.com/v1", streamEndpoint = "https://example.com/v1/chat/completions",
            catalogEndpoint = null, authScheme = AuthScheme.NONE, credentialRef = null, approvedOrigins = emptySet(),
            selectedModel = "model", modelCache = ModelCache(),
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
