package io.github.zvensmoluya.tavernplayer.conversation

import io.github.zvensmoluya.modelgateway.AuthScheme
import io.github.zvensmoluya.modelgateway.GatewayException
import io.github.zvensmoluya.modelgateway.GeneratedToolCall
import io.github.zvensmoluya.modelgateway.ModelProtocol
import io.github.zvensmoluya.modelgateway.catalog.ModelCatalog
import io.github.zvensmoluya.tavernplayer.connections.ConnectionRepository
import io.github.zvensmoluya.tavernplayer.connections.ConnectionStateStore
import io.github.zvensmoluya.tavernplayer.connections.CredentialStore
import io.github.zvensmoluya.tavernplayer.connections.GatewayAppState
import io.github.zvensmoluya.tavernplayer.connections.ModelCache
import io.github.zvensmoluya.tavernplayer.connections.ModelTokenLimits
import io.github.zvensmoluya.tavernplayer.connections.StoredConnection
import io.github.zvensmoluya.tavernplayer.connections.StoredModel
import io.github.zvensmoluya.tavernplayer.content.RegexDefinition
import io.github.zvensmoluya.tavernplayer.content.RegexPlacement
import io.github.zvensmoluya.tavernplayer.content.PresetAsset
import io.github.zvensmoluya.tavernplayer.content.PresetImporter
import io.github.zvensmoluya.tavernplayer.content.PresetImportResult
import io.github.zvensmoluya.tavernplayer.content.WorldBookDefinition
import io.github.zvensmoluya.tavernplayer.content.WorldBookEntryDefinition
import io.github.zvensmoluya.tavernplayer.presets.ActivePresetSource
import io.github.zvensmoluya.tavernplayer.presets.PresetRepository
import io.github.zvensmoluya.tavernplayer.presets.PresetViewModel
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertSame
import org.junit.Assert.assertNotSame
import org.junit.Rule
import org.junit.Test

@org.junit.runner.RunWith(androidx.test.ext.junit.runners.AndroidJUnit4::class)
@org.robolectric.annotation.Config(sdk = [35])
class ChatViewModelTest {
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val roll = GeneratedToolCall("call-1", "player_roll_dice", """{"sides":6,"count":2}""")

    @Test fun `switching a common model persists the choice and pins its display name for this reply`() = runTest {
        val connections = repository(connection().copy(
            commonModels = listOf("model", "other"),
            modelCache = ModelCache(listOf(StoredModel("other", name = "Other model"))),
        ))
        val finish = CompletableDeferred<Unit>()
        val requests = mutableListOf<String>()
        val vm = ChatViewModel(
            repository = connections, compiler = PromptCompiler(), presetSource = FixedPresetSource(),
            projectionDispatcher = mainDispatcherRule.dispatcher,
            generator = FakeGenerator { connection, _ -> flow {
                requests += connection.selectedModel
                finish.await()
                emit(GenerationEvent.TextDelta("Hello"))
                emit(GenerationEvent.Finished("stop"))
            } },
        )
        try {
            vm.updateInput("草稿")
            vm.selectModel("connection", "unknown")
            assertEquals("model", vm.uiState.value.selectedConnection?.selectedModel)
            vm.selectModel("connection", "other")
            assertEquals("other", connections.requireConnection("connection").selectedModel)
            vm.send()
            assertEquals(listOf("other"), requests)
            assertEquals("Other model", vm.uiState.value.streamingModelName)
            vm.selectModel("connection", "model")
            assertEquals("other", vm.uiState.value.selectedConnection?.selectedModel)
            connections.selectModel("connection", "model")
            assertEquals("Other model", vm.uiState.value.streamingModelName)
            finish.complete(Unit)
            assertNull(vm.uiState.value.streamingModelName)
            assertEquals("other", vm.uiState.value.messages.last().metadata?.model)
        } finally { androidx.lifecycle.ViewModelStore().apply { put("test", vm); clear() } }
    }

    @Test fun `a dice reply saves two requests as one candidate without replay on reopen or fork`() = runTest {
        val root = Files.createTempDirectory("dice-reply").toFile()
        val plans = mutableListOf<GenerationPlan>()
        val generator = FakeGenerator { connection, plan -> flow {
            plans += plan
            emit(GenerationEvent.RequestPrepared(GenerationRequestMapper.map(connection, plan).preview))
            when (plans.size) {
                1 -> {
                    emit(GenerationEvent.TextDelta("判定"))
                    emit(GenerationEvent.ReasoningSignature("first signature"))
                    emit(GenerationEvent.Usage(GenerationUsage(100, 20, 120, cachedTokens = 0,
                        reasoningTokens = 8, cacheWriteTokens = 80)))
                    emit(GenerationEvent.ToolCalls(listOf(roll)))
                    emit(GenerationEvent.Finished("tool_calls"))
                }
                2 -> {
                    emit(GenerationEvent.Usage(GenerationUsage(inputTokens = 200)))
                    emit(GenerationEvent.TextDelta("结束。"))
                    emit(GenerationEvent.Usage(GenerationUsage(200, 13, 213, cachedTokens = 80,
                        reasoningTokens = 5, cacheWriteTokens = 0)))
                    emit(GenerationEvent.Finished("stop"))
                }
                else -> {
                    emit(GenerationEvent.TextDelta("普通回复"))
                    emit(GenerationEvent.Finished("stop"))
                }
            }
        } }
        fun model(repo: ConversationRepository) = ChatViewModel(repository(), PromptCompiler(), generator,
            repo, FixedPresetSource(), projectionDispatcher = mainDispatcherRule.dispatcher)
        fun database() = ConversationRepository(root, PromptCompiler(), ioDispatcher = mainDispatcherRule.dispatcher)
        val id = database().use { repo ->
            val saved = repo.create(DemoConversationContent.character, DemoConversationContent.persona, DemoConversationContent.preset)
            val vm = model(repo)
            vm.loadConversation(saved.id)
            assertFalse(vm.uiState.value.diceToolEnabled)
            vm.setDiceToolEnabled(true)
            vm.updateInput("掷两枚六面骰")
            vm.send()
            assertEquals(vm.uiState.value.message, 2, plans.size)
            val (initial, next) = plans
            assertTrue(initial.nativeToolsEnabled)
            assertEquals(initial.messages, next.messages.dropLast(1))
            assertEquals(initial.maxOutputTokens - 20, next.maxOutputTokens)
            assertEquals("none", next.toolChoice)
            assertEquals("", next.assistantPrefill)
            val step = next.messages.last()
            assertEquals("判定", step.content)
            assertEquals("call-1", step.injection!!.toolResults.single().toolCallId)
            val record = repo.get(saved.id)!!
            assertEquals(saved.turns.size + 2, record.turns.size)
            val candidate = record.turns.last().variants.single()
            assertEquals(PersistedMessageStatus.COMPLETE, candidate.status)
            assertEquals("判定结束。", candidate.message.content)
            assertTrue(candidate.message.reasoning.all { it.signature == null })
            assertEquals("stop", candidate.finishReason)
            assertEquals(300L, candidate.inputTokens)
            assertEquals(33L, candidate.outputTokens)
            assertEquals(333L, candidate.totalTokens)
            assertEquals(13L, candidate.reasoningTokens)
            assertEquals(80L, candidate.cachedTokens)
            assertEquals(80L, candidate.cacheWriteTokens)
            assertEquals(listOf(0L, 80L), candidate.requestUsages.map { it.cachedTokens })
            assertNotNull(candidate.generationPlan!!.sentReasoning)
            val execution = candidate.generationPlan!!.nativeToolCall!!
            assertEquals(candidate.generationPlan!!.sentReasoning, execution.followUpReasoning)
            assertEquals(step.injection!!.toolResults.single().content, execution.result)
            assertTrue(execution.followUpConfirmed && execution.followUpStarted)
            assertTrue(candidate.generationPlan!!.sentStructure.any { "本地掷骰结果" in it.title })
            vm.regenerate()
            assertNull(vm.uiState.value.lastTrace!!.plan!!.nativeToolCall)
            vm.previousVariant()
            assertEquals(execution, vm.uiState.value.lastTrace!!.plan!!.nativeToolCall)
            saved.id
        }
        database().use { repo ->
            val vm = model(repo)
            vm.loadConversation(id)
            assertTrue(vm.uiState.value.diceToolEnabled)
            val original = vm.uiState.value.lastTrace!!.plan!!.nativeToolCall!!
            assertNotNull(original.followUpReasoning)
            assertEquals(13L, vm.uiState.value.lastTrace!!.usage!!.reasoningTokens)
            assertEquals(listOf(80L, 0L), vm.uiState.value.lastTrace!!.requestUsages.map { it.cacheWriteTokens })
            assertEquals(plans[1].messages.last().injection!!.toolResults.single().content, original.result)
            vm.branchFromMessage(vm.uiState.value.messages.last().message.id)
            assertNotEquals(id, vm.uiState.value.conversationId)
            assertEquals(original, vm.uiState.value.lastTrace!!.plan!!.nativeToolCall)
            assertEquals(3, plans.size)
            vm.setDiceToolEnabled(false)
            vm.updateInput("继续")
            vm.send()
            assertEquals(4, plans.size)
            assertTrue(plans.last().tools.isEmpty())
            assertTrue(plans.last().messages.any { it.content == "判定结束。" })
            assertTrue(plans.last().messages.none { it.injection != null })
            assertTrue(repo.get(id)!!.diceToolEnabled)
        }
    }

    @Test fun `stop while waiting for continuation retains the roll without confirming a reply`() = runTest {
        var requests = 0
        val generator = object : ConversationGenerator {
            override fun stream(connection: StoredConnection, plan: GenerationPlan) = flow {
                requests++
                if (plan.toolChoice == "none") awaitCancellation()
                emit(GenerationEvent.TextDelta("前文"))
                emit(GenerationEvent.ToolCalls(listOf(roll)))
                emit(GenerationEvent.Finished("stop"))
            }
        }
        val vm = ChatViewModel(repository(), PromptCompiler(), generator, presetSource = FixedPresetSource(),
            projectionDispatcher = mainDispatcherRule.dispatcher)
        vm.setDiceToolEnabled(true)
        vm.updateInput("roll")
        vm.send()
        assertNotNull(vm.uiState.value.toolProgress)
        vm.setDiceToolEnabled(false)
        assertTrue(vm.uiState.value.diceToolEnabled)
        vm.cancel()
        val stopped = vm.uiState.value
        assertEquals(2, requests)
        assertEquals(ChatMessageStatus.CANCELLED, stopped.messages.last().status)
        assertNull(stopped.toolProgress)
        val record = checkNotNull(stopped.lastTrace!!.plan!!.nativeToolCall)
        assertTrue(record.followUpStarted)
        assertFalse(record.followUpConfirmed)
    }

    @Test fun `another tool call on the continuation never starts a third request`() = runTest {
        val generator = FakeGenerator { _, plan -> flow {
            if (plan.toolChoice == "none") emit(GenerationEvent.TextDelta("保留片段"))
            emit(GenerationEvent.ToolCalls(listOf(roll)))
            emit(GenerationEvent.Finished("tool_calls"))
        } }
        val vm = ChatViewModel(repository(), PromptCompiler(), generator, presetSource = FixedPresetSource(),
            projectionDispatcher = mainDispatcherRule.dispatcher)
        vm.setDiceToolEnabled(true)
        vm.updateInput("roll")
        vm.send()
        assertEquals(2, generator.calls)
        assertEquals(ChatMessageStatus.PARTIAL, vm.uiState.value.messages.last().status)
        assertEquals("保留片段", vm.uiState.value.messages.last().message.content)
        assertTrue(vm.uiState.value.lastTrace!!.error!!.contains("未重复执行"))
    }

    @Test fun `a saved conversation from an older web build accepts another reply`() = runTest {
        val root = Files.createTempDirectory("web-upgrade").toFile()
        try {
            ConversationRepository(root, PromptCompiler(), ioDispatcher = mainDispatcherRule.dispatcher,
                prepareBrowser = { it.copy(runtimeFingerprint = "previous-build") }).use { conversations ->
                val saved = conversations.create(DemoConversationContent.character, DemoConversationContent.persona, DemoConversationContent.preset)
                val generator = FakeGenerator { _, _ -> flow {
                    emit(GenerationEvent.TextDelta("Continued."))
                    emit(GenerationEvent.Finished("stop"))
                } }
                val vm = ChatViewModel(repository(), PromptCompiler(), generator, conversations, FixedPresetSource(),
                    projectionDispatcher = mainDispatcherRule.dispatcher)
                vm.loadConversation(saved.id)
                vm.updateInput("Continue")
                vm.send()
                val continued = requireNotNull(conversations.get(saved.id))
                assertEquals(saved.turns, continued.turns.take(saved.turns.size))
                assertEquals("Continued.", continued.turns.last().selected.message.content)
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun `partial replies retain reason and body across reopen and regenerate independently`() = runTest {
        val directory = Files.createTempDirectory("partial-replies").toFile()
        ConversationRepository(directory, PromptCompiler(), ioDispatcher = mainDispatcherRule.dispatcher).use { repo ->
            val saved = repo.create(DemoConversationContent.character, DemoConversationContent.persona, DemoConversationContent.preset)
            val outcomes = mutableListOf<ReplyResult>()
            var attempt = 0
            val vm = ChatViewModel(repository(), PromptCompiler(), FakeGenerator { _, _ -> flow {
                emit(GenerationEvent.TextDelta("段落 ${++attempt}"))
                when (attempt) {
                    1 -> emit(GenerationEvent.Finished("max_output_tokens"))
                    2 -> Unit
                    3 -> throw GatewayException.Network(java.net.SocketTimeoutException())
                    4 -> throw GatewayException.Network(IOException("reset"))
                    5 -> emit(GenerationEvent.Finished("content_filter"))
                    6 -> emit(GenerationEvent.Finished("model_context_window_exceeded"))
                    7 -> throw GatewayException.Protocol("context_length_exceeded")
                    else -> emit(GenerationEvent.Finished("stop"))
                }
            } }, repo, FixedPresetSource(), projectionDispatcher = mainDispatcherRule.dispatcher,
                replies = ReplyTracker { _, result -> outcomes.add(result) })
            vm.loadConversation(saved.id)
            vm.updateInput("开始")
            vm.send()
            assertEquals("max_output_tokens", vm.uiState.value.lastTrace?.finishReason)
            val issues = listOf(ReplyIssue.OUTPUT_LIMIT, ReplyIssue.MISSING_END, ReplyIssue.TIMEOUT,
                ReplyIssue.DISCONNECTED, ReplyIssue.FILTERED, ReplyIssue.CONTEXT_LIMIT, ReplyIssue.CONTEXT_LIMIT)
            issues.forEachIndexed { index, issue ->
                assertEquals(ReplyResult.PARTIAL, outcomes.last())
                assertEquals(ChatMessageStatus.PARTIAL, vm.uiState.value.messages.last().status)
                assertEquals(issue.label(), vm.uiState.value.messages.last().replyNotice)
                assertEquals("段落 ${index + 1}", vm.uiState.value.messages.last().displayContent)
                assertNull(vm.uiState.value.message)
                vm.regenerate()
            }
            assertEquals(issues.size + 1, outcomes.size)
            assertEquals(ReplyResult.COMPLETE, outcomes.last())
            val variants = repo.open(saved.id)!!.turns.last().variants
            assertEquals(issues, variants.dropLast(1).map { it.replyIssue })
            assertEquals("max_output_tokens", variants.first().finishReason)
            assertEquals(PersistedMessageStatus.COMPLETE, variants.last().status)
            assertEquals("段落 1", variants.first().message.content)
            androidx.lifecycle.ViewModelStore().apply { put("test", vm); clear() }
        }
        directory.deleteRecursively()
    }

    @Test fun `draft and coalesced reply previews share the entire unchanged history`() = runTest {
        val next = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val vm = viewModel(FakeGenerator { _, _ -> flow {
            emit(GenerationEvent.TextDelta("first"))
            next.await()
            emit(GenerationEvent.TextDelta(" second"))
            emit(GenerationEvent.Usage(GenerationUsage(outputTokens = 4)))
            finish.await()
            emit(GenerationEvent.Finished("stop"))
        } })
        try {
            vm.updateInput("question")
            vm.send()
            testScheduler.advanceUntilIdle()
            val before = vm.uiState.value
            assertEquals("first", before.messages.last().displayContent)
            vm.updateInput("my draft")
            next.complete(Unit)
            testScheduler.advanceUntilIdle()
            val after = vm.uiState.value
            assertNotNull(before.messagePrefixKey)
            assertSame(before.messagePrefixKey, after.messagePrefixKey)
            val raw = before.browserSnapshot.getValue("messages").jsonArray
            val updated = after.browserSnapshot.getValue("messages").jsonArray
            assertTrue(raw.size >= 3)
            for (index in 0 until raw.lastIndex) {
                assertSame(raw[index], updated[index])
                assertSame(before.messages[index], after.messages[index])
            }
            for (key in listOf("program", "worldbooks", "characterRegexes")) {
                assertSame(before.browserSnapshot.getValue(key), after.browserSnapshot.getValue(key))
            }
            assertEquals("first", raw.last().jsonObject.getValue("message").jsonPrimitive.content)
            assertEquals("first second", updated.last().jsonObject.getValue("message").jsonPrimitive.content)
            assertEquals("my draft", after.browserSnapshot.getValue("draft").jsonPrimitive.content)
            assertEquals(4L, after.messages.last().metadata!!.usage!!.outputTokens)
            finish.complete(Unit)
            testScheduler.advanceUntilIdle()
            assertNotSame(before.messagePrefixKey, vm.uiState.value.messagePrefixKey)
            assertEquals(ChatMessageStatus.COMPLETE, vm.uiState.value.messages.last().status)
        } finally {
            androidx.lifecycle.ViewModelStore().apply { put("test", vm); clear() }
        }
    }

    @Test fun `finish waits for trailing usage and atomic persistence before publishing complete`() = runTest {
        val directory = Files.createTempDirectory("stream-terminal-transaction").toFile()
        ConversationRepository(directory, PromptCompiler(), ioDispatcher = mainDispatcherRule.dispatcher).use { conversations ->
            val saved = conversations.create(DemoConversationContent.character, DemoConversationContent.persona, DemoConversationContent.preset)
            lateinit var vm: ChatViewModel
            val generator = FakeGenerator { _, _ -> flow {
                emit(GenerationEvent.TextDelta("Final answer"))
                emit(GenerationEvent.Finished("stop"))
                assertEquals(ChatMessageStatus.STREAMING, vm.uiState.value.messages.last().status)
                emit(GenerationEvent.Usage(GenerationUsage(inputTokens = 21, outputTokens = 4, totalTokens = 25, cachedTokens = 5, reasoningTokens = 2)))
                // Fail only the final transaction, after it has written the terminal variant.
                conversations.store.beforeCommit = {
                    val last = conversations.store.dao.turns(saved.id).last()
                    if (conversations.store.dao.variants(last.id).last().metadata.contains("\"status\":\"COMPLETE\"")) {
                        assertEquals(GenerationPhase.FINISHING, vm.uiState.value.generationPhase)
                        vm.cancel()
                        assertEquals(GenerationPhase.FINISHING, vm.uiState.value.generationPhase)
                        throw IOException("terminal commit failed")
                    }
                }
            } }
            val outcomes = mutableListOf<ReplyResult>()
            vm = ChatViewModel(repository(), PromptCompiler(), generator, conversations, FixedPresetSource(),
                projectionDispatcher = mainDispatcherRule.dispatcher, replies = ReplyTracker { _, result -> outcomes.add(result) })
            vm.loadConversation(saved.id)
            vm.updateInput("Question")
            vm.send()
            assertTrue(vm.uiState.value.storageFailed)
            assertEquals(listOf(ReplyResult.FAILED), outcomes)
            assertEquals(ChatMessageStatus.STREAMING, vm.uiState.value.messages.last().status)
            assertEquals(PersistedMessageStatus.STREAMING, conversations.get(saved.id)!!.turns.last().selected.status)
            assertEquals(1, conversations.store.dao.streams(saved.id).size)
            vm.updateInput("Next draft while storage is unavailable")
            conversations.store.beforeCommit = null
            vm.retrySave()
            assertFalse(vm.uiState.value.storageFailed)
            assertEquals(ChatMessageStatus.COMPLETE, vm.uiState.value.messages.last().status)
            val terminal = conversations.get(saved.id)!!.turns.last().selected
            assertEquals(21L, terminal.inputTokens)
            assertEquals(4L, terminal.outputTokens)
            assertEquals(25L, terminal.totalTokens)
            assertEquals(5L, terminal.cachedTokens)
            assertEquals(2L, terminal.reasoningTokens)
            assertEquals("Next draft while storage is unavailable", conversations.get(saved.id)!!.draft)
            assertTrue(conversations.store.dao.streams(saved.id).isEmpty())
            assertEquals(1, generator.calls)
            androidx.lifecycle.ViewModelStore().apply { put("test", vm); clear() }
        }
        directory.deleteRecursively()
    }

    @Test fun `stop before the first response leaves the user turn retryable without duplicating it`() = runTest {
        val release = CompletableDeferred<Unit>()
        var streams = 0
        val generator = object : ConversationGenerator {
            override fun stream(connection: StoredConnection, plan: GenerationPlan) = flow {
                if (++streams == 1) withContext(NonCancellable) { release.await() }
                emit(GenerationEvent.TextDelta("Reply"))
                emit(GenerationEvent.Finished("stop"))
            }
        }
        val vm = viewModel(generator)
        vm.updateInput("Question")
        vm.send()
        assertEquals(1, streams)
        assertEquals(GenerationPhase.ACTIVE, vm.uiState.value.generationPhase)
        vm.cancel()
        vm.cancel()
        vm.retry()
        assertEquals(GenerationPhase.STOPPING, vm.uiState.value.generationPhase)
        release.complete(Unit)
        assertEquals(1, streams)
        assertEquals(GenerationPhase.IDLE, vm.uiState.value.generationPhase)
        assertEquals("已停止生成", vm.uiState.value.message)
        assertTrue(vm.uiState.value.retryAvailable)
        vm.retry()
        assertEquals(2, streams)
        assertEquals(1, vm.uiState.value.messages.count { it.message.role == MessageRole.USER })
        assertEquals(ChatMessageStatus.COMPLETE, vm.uiState.value.messages.last().status)
    }

    @Test fun `browser generation can be stopped by id during the initial save`() = kotlinx.coroutines.runBlocking {
        val directory = Files.createTempDirectory("browser-generation-stop").toFile()
        val conversations = ConversationRepository(directory, PromptCompiler())
        val saved = conversations.create(DemoConversationContent.character, DemoConversationContent.persona, DemoConversationContent.preset)
        val generator = FakeGenerator { _, _ -> error("Cancelled request reached the model") }
        val vm = ChatViewModel(repository(), PromptCompiler(), generator, conversations, FixedPresetSource(),
            projectionDispatcher = mainDispatcherRule.dispatcher)
        val release = CountDownLatch(1)
        try {
            vm.loadConversation(saved.id)
            awaitBrowserConversation(vm, saved.id)
            val actor = BrowserActor("page", saved.turns.first().id, saved.turns.first().selected.id)
            val revision = vm.uiState.value.browserSnapshot.getValue("revision").jsonPrimitive.content
            val args = kotlinx.serialization.json.Json.parseToJsonElement(
                """{"generation_id":"aux","ordered_prompts":[{"role":"user","content":"test"}]}""").jsonObject
            val saving = CompletableDeferred<Unit>()
            conversations.store.beforeCommit = { saving.complete(Unit); check(release.await(10, TimeUnit.SECONDS)) }
            val request = launch(Dispatchers.Default) {
                try {
                    vm.invokeBrowser(actor, revision, "generation.raw", args)
                    throw AssertionError("Cancelled generation returned successfully")
                } catch (_: kotlinx.coroutines.CancellationException) {
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                }
            }
            withTimeout(5_000) { saving.await() }
            suspend fun stop(id: String) = vm.invokeBrowser(actor, revision, "generation.stop", JsonObject(mapOf("id" to JsonPrimitive(id))))
            stop("other")
            assertEquals(GenerationPhase.ACTIVE, vm.uiState.value.generationPhase)
            assertTrue(vm.uiState.value.browserGenerating)
            stop("aux")
            assertEquals(GenerationPhase.STOPPING, vm.uiState.value.generationPhase)
            release.countDown()
            withTimeout(5_000) { request.join() }
            assertFalse(vm.uiState.value.busy)
            assertEquals("cancelled", vm.uiState.value.browserGeneration.getValue("status").jsonPrimitive.content)
            assertEquals(0, generator.calls)
        } finally {
            conversations.store.beforeCommit = null
            release.countDown()
            androidx.lifecycle.ViewModelStore().apply { put("test", vm); clear() }
            directory.deleteRecursively()
        }
    }

    @Test fun `browser writes save literally and reject stale or failed operations`() = kotlinx.coroutines.runBlocking {
        val directory = Files.createTempDirectory("browser-writes").toFile()
        val conversations = ConversationRepository(directory, PromptCompiler())
        val saved = conversations.create(DemoConversationContent.character, DemoConversationContent.persona,
            DemoConversationContent.preset)
        val vm = ChatViewModel(repository(), PromptCompiler(), FakeGenerator { _, _ -> error("No generation expected") }, conversations,
            FixedPresetSource(), projectionDispatcher = mainDispatcherRule.dispatcher)
        try {
            vm.loadConversation(saved.id)
            awaitBrowserConversation(vm, saved.id)
            val actor = BrowserActor("page", saved.turns[0].id, saved.turns[0].selected.id)
            val revision = vm.uiState.value.browserSnapshot.getValue("revision").jsonPrimitive.content
            val args = kotlinx.serialization.json.Json.parseToJsonElement("""{"type":"chat","data":{"score":7}}""").jsonObject
            vm.invokeBrowser(actor, revision, "variables.replace", args)
            assertEquals(JsonPrimitive(7), conversations.get(saved.id)!!.runtimeState.browserChatVariables["score"])
            try { vm.invokeBrowser(actor, revision, "variables.replace", args); throw AssertionError("Stale revision accepted") }
            catch (_: IllegalArgumentException) {}
            conversations.store.beforeCommit = { throw IOException("Injected SQLite commit failure") }
            try {
                vm.invokeBrowser(actor, vm.uiState.value.browserSnapshot.getValue("revision").jsonPrimitive.content,
                    "variables.replace", kotlinx.serialization.json.Json.parseToJsonElement("""{"type":"chat","data":{"score":99}}""").jsonObject)
                throw AssertionError("Failed save acknowledged")
            } catch (_: BrowserPersistenceException) {}
            assertEquals(JsonPrimitive(7), vm.uiState.value.browserSnapshot.getValue("chatVariables").jsonObject["score"])
        } finally {
            androidx.lifecycle.ViewModelStore().apply { put("test", vm); clear() }
            directory.deleteRecursively()
        }
    }

    @Test fun `browser regex writes save before refresh and permit a following message operation`() = kotlinx.coroutines.runBlocking {
        val directory = Files.createTempDirectory("browser-regex-refresh").toFile()
        val conversations = ConversationRepository(directory, PromptCompiler())
        val character = DemoConversationContent.character.copy(firstMessage = "Opening", regexScripts = listOf(
            RegexDefinition("r", "sample", "Opening", "After", disabled = true,
                placements = setOf(RegexPlacement.AI_OUTPUT), markdownOnly = true)))
        val saved = conversations.create(character, DemoConversationContent.persona, DemoConversationContent.preset)
        val vm = ChatViewModel(repository(), PromptCompiler(), FakeGenerator { _, _ -> error("No generation expected") }, conversations,
            FixedPresetSource(), projectionDispatcher = mainDispatcherRule.dispatcher)
        try {
            vm.loadConversation(saved.id)
            awaitBrowserConversation(vm, saved.id)
            val actor = BrowserActor("script", scriptId = "sample")
            fun revision() = vm.uiState.value.browserSnapshot.getValue("revision").jsonPrimitive.content
            val wire = vm.uiState.value.browserSnapshot.getValue("characterRegexes").let { it as kotlinx.serialization.json.JsonArray }.first().jsonObject
            val rules = kotlinx.serialization.json.JsonArray(listOf(kotlinx.serialization.json.JsonObject(wire + ("enabled" to JsonPrimitive(true)))))
            val result = vm.invokeBrowser(actor, revision(), "regex.replace", kotlinx.serialization.json.JsonObject(mapOf("regexes" to rules)))
            assertFalse(conversations.get(saved.id)!!.character.regexScripts.single().disabled)
            assertEquals("Opening", (result.getValue("snapshot").jsonObject.getValue("messages") as kotlinx.serialization.json.JsonArray).first().jsonObject.getValue("display").jsonPrimitive.content)
            vm.invokeBrowser(actor, revision(), "messages.create", kotlinx.serialization.json.Json.parseToJsonElement("""{"messages":[{"role":"user","message":"choice"}]}""").jsonObject)
            assertEquals("choice", conversations.get(saved.id)!!.turns.last().selected.message.content)
            kotlinx.coroutines.delay(1200)
            assertEquals("After", vm.uiState.value.messages.first().displayContent)
            assertEquals("Opening", conversations.get(saved.id)!!.turns.first().selected.message.content)
        } finally {
            androidx.lifecycle.ViewModelStore().apply { put("test", vm); clear() }
            directory.deleteRecursively()
        }
    }

    @Test fun `preset EJS reads the selected visible branch and the pre-reply checkpoint for regeneration`() = runTest {
        val template = "snapshot=<%= generateType %>|<%= getLocalVar('score') %>|<%= getMessageVar('score') %>|" +
            "<%= getMessageVar('score', {withMsg:{id:0}, defaults:'-'}) %>|<%= lastMessageId %>"
        val source = """{
            "openai_max_context":8,
            "prompts":[{"identifier":"snapshot","role":"system","content":"$template"},{"identifier":"chatHistory","marker":true}],
            "prompt_order":[{"character_id":100001,"order":[{"identifier":"snapshot"},{"identifier":"chatHistory"}]}]
        }"""
        val preset = (PresetImporter().import(source.toByteArray()) as PresetImportResult.Ready).preset
        val assets = java.io.File(requireNotNull(System.getProperty("mvuProbeAssets")))
        val ejs = io.github.zvensmoluya.tavernplayer.conversation.ejs.QuickJsEjsRuntime(loadBundle = {
            java.io.File(assets.parentFile, "app-assets/ejs/runtime.js").readText()
        })
        val prompts = mutableListOf<String>()
        val generator = FakeGenerator { _, plan -> flow {
            prompts += plan.messages.joinToString("\n") { it.content }
            emit(GenerationEvent.TextDelta("reply"))
            emit(GenerationEvent.Finished("stop"))
        } }
        val directory = Files.createTempDirectory("preset-ejs-chat").toFile()
        ConversationRepository(directory, PromptCompiler(), ioDispatcher = mainDispatcherRule.dispatcher).use { conversations ->
            val saved = conversations.create(DemoConversationContent.character, DemoConversationContent.persona, preset)
            val vm = ChatViewModel(repository(), PromptCompiler(), generator, conversations, FixedPresetSource(preset),
                projectionDispatcher = mainDispatcherRule.dispatcher, ejsRuntime = ejs)
            suspend fun invoke(method: String, args: String) {
                val revision = vm.uiState.value.browserSnapshot.getValue("revision").jsonPrimitive.content
                vm.invokeBrowser(BrowserActor("script"), revision, method, kotlinx.serialization.json.Json.parseToJsonElement(args).jsonObject)
            }
            try {
                vm.loadConversation(saved.id)
                awaitBrowserConversation(vm, saved.id)
                invoke("variables.replace", """{"type":"chat","data":{"score":1}}""")
                invoke("variables.replace", """{"type":"message","data":{"score":2}}""")
                vm.updateInput("ask"); vm.send(); awaitMvuIdle(vm)
                invoke("variables.replace", """{"type":"message","data":{"score":3}}""")
                invoke("variables.replace", """{"type":"chat","data":{"score":4}}""")
                vm.regenerate(); awaitMvuIdle(vm)
                invoke("variables.replace", """{"type":"message","data":{"score":5}}""")
                invoke("generation.generate", """{"max_chat_history":1,"user_input":"side"}""")
                vm.previousVariant(); awaitMvuIdle(vm)
                vm.updateInput("next"); vm.send(); awaitMvuIdle(vm)
                invoke("generation.generate", """{"max_chat_history":0,"user_input":"only"}""")
                assertEquals(listOf("normal|1|2|2|1", "regenerate|1|2|2|1", "quiet|1|5|5|1",
                    "normal|4|3|2|3", "quiet|4|4|-|0"), prompts.map { it.substringAfter("snapshot=").lineSequence().first() })
            } finally {
                androidx.lifecycle.ViewModelStore().apply { put("test", vm); clear() }
            }
        }
    }

    @Test fun `mvu and ejs real engines follow chat candidates edits resets and disk recovery`() = runTest {
        val directory = Files.createTempDirectory("mvu-chat").toFile()
        val assets = java.io.File(System.getProperty("mvuProbeAssets"), "mvu")
        org.junit.Assume.assumeTrue(java.io.File(assets, "runtime.js").isFile)
        val fixture = kotlinx.serialization.json.Json.parseToJsonElement(java.io.File(assets, "state-card.json").readText()).jsonObject
        val runtime = io.github.zvensmoluya.tavernplayer.conversation.mvu.MvuConversationRuntime {
            java.io.File(assets, "runtime.js").readText()
        }
        val ejs = io.github.zvensmoluya.tavernplayer.conversation.ejs.QuickJsEjsRuntime(loadBundle = {
            java.io.File(requireNotNull(assets.parentFile).parentFile, "app-assets/ejs/runtime.js").readText()
        })
        val template = "EJS_DAY=<%= getvar('stat_data.days') %>; EJS_USER=<%= getChatMessage(-1, 'user') %>;"
        val original = DemoConversationContent.character
        val character = original.copy(firstMessage = "Opening.", alternateFirstMessages = listOf("<initvar>\ndays: 3\n</initvar>"),
            regexScripts = listOf(RegexDefinition(
                id = "mvu-panel", name = "MVU panel", findRegex = "<StatusPlaceHolderImpl/>",
                replaceString = "WORLD_STATE_PANEL", placements = setOf(RegexPlacement.AI_OUTPUT), markdownOnly = true,
            )),
            description = "Current variables: {{get_message_variable::stat_data}}",
            worldBooks = listOf(WorldBookDefinition("init", entries = listOf(
                WorldBookEntryDefinition("initial", name = "[initvar]", enabled = false, content = "days: 0"),
                WorldBookEntryDefinition("template", constant = true, content = template)))))
        try {
            val conversations = ConversationRepository(directory, PromptCompiler(), ioDispatcher = mainDispatcherRule.dispatcher, mvuRuntime = runtime,
                prepareBrowser = { it.copy(mvu = io.github.zvensmoluya.tavernplayer.content.NativeMvuProgram(fixture.getValue("schemaScript").jsonPrimitive.content)) })
            val saved = conversations.create(character, DemoConversationContent.persona, DemoConversationContent.preset)
            var activeId = saved.id
            suspend fun days(): Int = conversations.get(activeId)!!.runtimeState.mvuState!!.data.getValue("stat_data").jsonObject.getValue("days").jsonPrimitive.content.toInt()
            fun text(delta: Int) = "Story. <UpdateVariable><JSONPatch>[{\"op\":\"delta\",\"path\":\"/days\",\"value\":$delta}]</JSONPatch></UpdateVariable>"
            fun assertProcessed(message: ConversationMessage, raw: String) {
                assertEquals(raw, message.sourceText)
                assertFalse(message.sourceText.contains("<StatusPlaceHolderImpl/>"))
                assertEquals(1, Regex("<StatusPlaceHolderImpl/>").findAll(message.content).count())
            }
            var delta = 2
            var prompt = ""
            val generator = FakeGenerator { _, plan -> flow {
                prompt = plan.messages.joinToString("\n") { it.content }
                assertFalse(plan.messages.any { it.origin.stage == "mvu-state" })
                emit(GenerationEvent.TextDelta(text(delta)))
                emit(GenerationEvent.Finished("stop"))
            } }
            val vm = ChatViewModel(repository(), PromptCompiler(), generator, conversations, FixedPresetSource(),
                projectionDispatcher = mainDispatcherRule.dispatcher, mvuRuntime = runtime, ejsRuntime = ejs)
            suspend fun assertSavedDays(expected: Int) {
                // Editing exposes the new view before persistNow finishes; await the repository acknowledgement.
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                    kotlinx.coroutines.withTimeout(60_000) {
                        while (conversations.get(activeId)?.runtimeState?.mvuState?.data
                            ?.get("stat_data")?.jsonObject?.get("days")?.jsonPrimitive?.content?.toIntOrNull() != expected) kotlinx.coroutines.delay(10)
                    }
                }
                assertEquals(expected, days())
            }
            vm.loadConversation(saved.id)
            awaitMvuIdle(vm)
            assertEquals(0, days())
            vm.nextVariant()
            awaitMvuIdle(vm)
            // Candidate navigation persists on a debounce; sending must nevertheless use the selected checkpoint.
            vm.updateInput("Go."); vm.send(); awaitMvuIdle(vm)
            assertSavedDays(5)
            assertProcessed(vm.uiState.value.messages.last().message, text(2))
            assertTrue(vm.uiState.value.messages.last().displayContent.contains("WORLD_STATE_PANEL"))
            assertTrue(vm.uiState.value.conversationState.isEmpty())
            assertTrue(prompt.contains("EJS_DAY=3; EJS_USER=Go.;"))
            assertTrue(prompt.contains("\"days\":3"))
            assertEquals(ChatMessageStatus.COMPLETE, vm.uiState.value.messages.last().status)
            assertTrue(vm.uiState.value.messages.last().message.sourceText.contains("JSONPatch"))
            delta = 4
            vm.regenerate(); awaitMvuIdle(vm)
            assertSavedDays(7)
            assertProcessed(vm.uiState.value.messages.last().message, text(4))
            assertTrue(vm.uiState.value.conversationState.isEmpty())
            assertTrue(prompt.contains("EJS_DAY=3; EJS_USER=Go.;"))
            vm.previousVariant()
            vm.updateInput("Continue."); vm.send(); awaitMvuIdle(vm)
            assertSavedDays(9)
            assertProcessed(vm.uiState.value.messages.last().message, text(4))
            assertTrue(vm.uiState.value.conversationState.isEmpty())
            assertTrue(prompt.contains("EJS_DAY=5; EJS_USER=Continue.;"))
            assertTrue(prompt.contains("\"days\":5"))
            val target = vm.uiState.value.messages[2].message.id
            vm.editMessage(target, text(10), MessageEditMode.TEXT_ONLY); awaitMvuIdle(vm)
            assertEquals(9, days())
            assertEquals(5, vm.uiState.value.messages.size)
            val other = ConversationRepository(directory, PromptCompiler()).use { repository ->
                repository.create(original, DemoConversationContent.persona, DemoConversationContent.preset)
            }
            vm.editMessage(target, text(10), MessageEditMode.BRANCH)
            vm.loadConversation(other.id) // An in-flight edit must not write into a different conversation.
            vm.resetConversation()
            awaitMvuIdle(vm)
            activeId = requireNotNull(vm.uiState.value.conversationId)
            assertNotEquals(saved.id, activeId)
            assertEquals(activeId, vm.uiState.value.conversationId)
            assertEquals(5, conversations.get(saved.id)!!.turns.size)
            assertNull(conversations.get(other.id)!!.runtimeState.mvuState)
            assertSavedDays(13)
            assertProcessed(vm.uiState.value.messages.last().message, text(10))
            assertTrue(vm.uiState.value.conversationState.isEmpty())
            assertEquals(3, vm.uiState.value.messages.size)
            assertEquals(13, ConversationRepository(directory, PromptCompiler()).get(activeId)!!.runtimeState.mvuState!!
                .data.getValue("stat_data").jsonObject.getValue("days").jsonPrimitive.content.toInt())
            val restored = ConversationRepository(directory, PromptCompiler()).get(activeId)!!
            assertProcessed(restored.turns.last().selected.message, text(10))
            val restoredPlan = ejs.compile(PromptCompiler(), NormalGenerationInput(restored.character, restored.persona,
                restored.turns.map { it.selected.message }, DemoConversationContent.preset, runtimeState = restored.runtimeState), mutableMapOf()) as CompilationResult.Success
            assertTrue(restoredPlan.plan.messages.any { "EJS_DAY=13; EJS_USER=Go.;" in it.content })
            vm.editMessage(vm.uiState.value.messages.first().message.id, "<initvar>\ndays: 20\n</initvar>", MessageEditMode.BRANCH)
            awaitMvuIdle(vm)
            activeId = requireNotNull(vm.uiState.value.conversationId)
            assertSavedDays(20)
            assertTrue(vm.uiState.value.conversationState.isEmpty())
            assertEquals(1, vm.uiState.value.messages.size)
            vm.resetConversation(); awaitMvuIdle(vm)
            assertSavedDays(0)
        } finally { directory.deleteRecursively() }
    }

    @Test fun `mvu partial cancelled and truncated replies do not commit variable commands`() = runTest {
        val directory = Files.createTempDirectory("mvu-incomplete").toFile()
        val assets = java.io.File(System.getProperty("mvuProbeAssets"), "mvu")
        org.junit.Assume.assumeTrue(java.io.File(assets, "runtime.js").isFile)
        val runtime = io.github.zvensmoluya.tavernplayer.conversation.mvu.MvuConversationRuntime { java.io.File(assets, "runtime.js").readText() }
        val original = DemoConversationContent.character
        val character = original.copy(firstMessage = "Opening.", alternateFirstMessages = emptyList())
        try {
            val conversations = ConversationRepository(directory, PromptCompiler(), ioDispatcher = mainDispatcherRule.dispatcher, mvuRuntime = runtime,
                prepareBrowser = { it.copy(mvu = io.github.zvensmoluya.tavernplayer.content.NativeMvuProgram("$(() => registerMvuSchema(z.object({days:z.number().prefault(0)}).prefault({})));")) })
            val saved = conversations.create(character, DemoConversationContent.persona, DemoConversationContent.preset)
            val checkpoint = saved.runtimeState.mvuState
            var mode = "cancel"
            val emitted = CompletableDeferred<Unit>()
            val vm = ChatViewModel(repository(), PromptCompiler(), FakeGenerator { _, _ -> flow {
                emit(GenerationEvent.TextDelta("Story. <UpdateVariable><JSONPatch>[{\"op\":\"delta\",\"path\":\"/days\",\"value\":5}]</JSONPatch></UpdateVariable>"))
                emitted.complete(Unit)
                if (mode == "cancel") awaitCancellation()
                if (mode == "truncated") emit(GenerationEvent.Finished("length"))
            } }, conversations, FixedPresetSource(), projectionDispatcher = mainDispatcherRule.dispatcher, mvuRuntime = runtime)
            vm.loadConversation(saved.id); awaitMvuIdle(vm)
            vm.updateInput("Go."); vm.send()
            emitted.await()
            assertEquals(checkpoint, conversations.get(saved.id)!!.runtimeState.mvuState)
            vm.cancel(); awaitMvuIdle(vm)
            assertEquals(checkpoint, conversations.get(saved.id)!!.runtimeState.mvuState)
            assertEquals(ChatMessageStatus.CANCELLED, vm.uiState.value.messages.last().status)
            assertFalse(vm.uiState.value.messages.last().message.content.contains("<StatusPlaceHolderImpl/>"))
            mode = "truncated"; vm.regenerate(); awaitMvuIdle(vm)
            assertEquals(checkpoint, conversations.get(saved.id)!!.runtimeState.mvuState)
            assertEquals(ChatMessageStatus.PARTIAL, vm.uiState.value.messages.last().status)
            assertEquals("已达到模型输出上限", vm.uiState.value.messages.last().replyNotice)
            assertFalse(vm.uiState.value.messages.last().message.content.contains("<StatusPlaceHolderImpl/>"))
            mode = "no-finish"; vm.regenerate(); awaitMvuIdle(vm)
            assertEquals(checkpoint, conversations.get(saved.id)!!.runtimeState.mvuState)
            assertEquals(ChatMessageStatus.PARTIAL, vm.uiState.value.messages.last().status)
            assertFalse(vm.uiState.value.messages.last().message.content.contains("<StatusPlaceHolderImpl/>"))
        } finally { directory.deleteRecursively() }
    }

    // The initial fallback can also be idle. Bind the page only after its own conversation is visible.
    private suspend fun awaitBrowserConversation(vm: ChatViewModel, id: String) {
        withTimeout(10_000) { vm.uiState.first { it.conversationId == id && !it.busy } }
    }

    private suspend fun awaitMvuIdle(vm: ChatViewModel) = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
        kotlinx.coroutines.withTimeout(60_000) {
            while (vm.uiState.value.busy) kotlinx.coroutines.delay(10)
        }
    }

    @Test
    fun `guidance follows its player turn across retries and reopening but never enters later requests`() = runTest {
        val root = Files.createTempDirectory("turn-guidance").toFile()
        val plans = mutableListOf<GenerationPlan>()
        val firstHint = "只在本轮描写窗外的雨"
        val nextHint = "这次让远方传来钟声"
        val generator = FakeGenerator { connection, plan ->
            plans += plan
            flow {
                if (plans.size == 1) throw IOException("offline")
                emit(GenerationEvent.RequestPrepared(GenerationRequestMapper.map(connection, plan).preview))
                emit(GenerationEvent.TextDelta("他抬起头。"))
                emit(GenerationEvent.Finished("stop"))
            }
        }
        try {
            ConversationRepository(root, PromptCompiler(), ioDispatcher = mainDispatcherRule.dispatcher).use { repo ->
                val game = repo.create(DemoConversationContent.character, DemoConversationContent.persona, DemoConversationContent.preset)
                val other = repo.create(DemoConversationContent.character, DemoConversationContent.persona, DemoConversationContent.preset)
                val vm = ChatViewModel(repository(), PromptCompiler(), generator, repo, FixedPresetSource(),
                    projectionDispatcher = mainDispatcherRule.dispatcher)
                vm.loadConversation(game.id)
                vm.updateTurnGuidance(firstHint)
                vm.send()
                assertTrue(plans.isEmpty())
                assertEquals(firstHint, vm.uiState.value.turnGuidance)
                assertFalse(firstHint in vm.uiState.value.browserSnapshot.toString())
                val body = "我轻轻推开窗。"
                vm.updateInput(body)
                vm.send()
                assertTrue(vm.uiState.value.retryAvailable)
                assertEquals("", vm.uiState.value.turnGuidance)
                assertEquals(body, vm.uiState.value.messages.last().message.sourceText)
                assertEquals(firstHint, vm.uiState.value.messages.last().turnGuidance)
                vm.updateInput("我向楼下望去。")
                vm.updateTurnGuidance(nextHint)
                vm.retry()
                vm.loadConversation(other.id)
                assertEquals("", vm.uiState.value.turnGuidance)
                vm.loadConversation(game.id)
                val restored = vm.uiState.value.messages.single { it.message.role == MessageRole.USER }
                assertEquals(body, restored.displayContent)
                assertEquals(firstHint, restored.turnGuidance)
                assertFalse(firstHint in vm.uiState.value.browserSnapshot.toString())
                assertFalse(nextHint in vm.uiState.value.browserSnapshot.toString())
                vm.regenerate()
                assertEquals(nextHint, vm.uiState.value.turnGuidance)
                assertEquals("我向楼下望去。", vm.uiState.value.input)
                vm.send()
                vm.updateInput("我转身离开。")
                vm.send()
                assertEquals(5, plans.size)
                for (protocol in ModelProtocol.entries) {
                    plans.forEachIndexed { index, plan ->
                        val preview = GenerationRequestMapper.map(connection().copy(protocol = protocol), plan).preview
                        val sent = listOfNotNull(preview.systemInstruction) + preview.messages.map { it.content }
                        val label = "$protocol request $index"
                        assertEquals(label, index <= 2, sent.any { firstHint in it })
                        assertEquals(label, index == 3, sent.any { nextHint in it })
                        assertEquals(label, if (index < 4) 1 else 0, preview.captureText(plan).count { it.title == "本轮提示" })
                    }
                }
                val saved = requireNotNull(repo.get(game.id))
                assertEquals(listOf(firstHint, nextHint, ""), saved.turns.filter { it.role == MessageRole.USER }.map { it.selected.turnGuidance })
                assertTrue(saved.promptMessages().none { firstHint in it.content || nextHint in it.content })
                assertEquals("", saved.draftGuidance)
                androidx.lifecycle.ViewModelStore().apply { put("test", vm); clear() }
            }
        } finally { root.deleteRecursively() }
    }

    @Test
    fun `switching immediately after editing preserves each conversation draft on disk`() = runTest {
        val directory = Files.createTempDirectory("conversation-draft-switch").toFile()
        try {
            val conversations = ConversationRepository(directory, PromptCompiler(), ioDispatcher = mainDispatcherRule.dispatcher)
            val first = conversations.create(DemoConversationContent.character, DemoConversationContent.persona, DemoConversationContent.preset)
            val second = conversations.create(DemoConversationContent.character, DemoConversationContent.persona, DemoConversationContent.preset)
            val vm = ChatViewModel(repository(), PromptCompiler(), FakeGenerator { _, _ -> flow {} }, conversations,
                FixedPresetSource(), projectionDispatcher = mainDispatcherRule.dispatcher)
            vm.loadConversation(first.id)
            vm.updateInput("尚未发送的预约资料")
            vm.loadConversation(second.id)
            vm.updateInput("另一段草稿")
            vm.loadConversation(first.id)
            assertEquals("尚未发送的预约资料", vm.uiState.value.input)
            val reopened = ConversationRepository(directory, PromptCompiler())
            assertEquals("尚未发送的预约资料", reopened.get(first.id)?.draft)
            assertEquals("另一段草稿", reopened.get(second.id)?.draft)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun `reply entry is requested only for offscreen results and explicit notification taps`() {
        val tracker = ReplyTracker()
        fun finish(result: ReplyResult?) {
            tracker.begin("chat")
            tracker.end(result)
        }
        finish(null)
        finish(ReplyResult.FAILED)
        assertTrue(tracker.replyEntries.value.isEmpty())
        finish(ReplyResult.PARTIAL)
        val entry = checkNotNull(tracker.replyEntries.value["chat"])
        tracker.showConversation("chat")
        finish(ReplyResult.COMPLETE)
        assertEquals(entry, tracker.replyEntries.value["chat"])
        tracker.openReply("chat")
        assertTrue(checkNotNull(tracker.replyEntries.value["chat"]) > entry)
        tracker.leaveConversation("chat")
        assertTrue(tracker.replyEntries.value.isEmpty())
    }

    @Test
    fun `switching while streaming retains live generation and independent drafts without a second call`() = runTest {
        val directory = Files.createTempDirectory("conversation-stream-switch").toFile()
        try {
            val conversations = ConversationRepository(directory, PromptCompiler(), ioDispatcher = mainDispatcherRule.dispatcher)
            val first = conversations.create(DemoConversationContent.character, DemoConversationContent.persona, DemoConversationContent.preset)
            val second = conversations.create(DemoConversationContent.character, DemoConversationContent.persona, DemoConversationContent.preset)
            val third = conversations.create(DemoConversationContent.character, DemoConversationContent.persona, DemoConversationContent.preset)
            val resume = CompletableDeferred<Unit>()
            val results = mutableListOf<Pair<String, ReplyResult>>()
            var calls = 0
            val vm = ChatViewModel(repository(), PromptCompiler(), FakeGenerator { _, _ -> flow {
                calls++
                emit(GenerationEvent.TextDelta("上半句"))
                resume.await()
                emit(GenerationEvent.TextDelta("下半句"))
                emit(GenerationEvent.Finished("stop"))
            } }, conversations, FixedPresetSource(), projectionDispatcher = mainDispatcherRule.dispatcher,
                replies = ReplyTracker { id, result -> results.add(id to result) })
            vm.loadConversation(first.id)
            vm.updateInput("继续")
            vm.send()
            assertTrue(vm.uiState.value.running)
            vm.updateInput("下一句")
            vm.updateTurnGuidance("下一句的提示")
            assertEquals(first.id, vm.replies.generatingId.value)
            vm.loadConversation(second.id)
            assertEquals(second.id, vm.uiState.value.conversationId)
            assertFalse(vm.uiState.value.busy)
            assertEquals(second.turns.size, vm.uiState.value.messages.size)
            assertFalse(vm.uiState.value.canRequestTurn)
            vm.updateInput("独立草稿")
            vm.send()
            assertEquals(1, calls)
            vm.loadConversation(third.id)
            assertEquals(third.id, vm.uiState.value.conversationId)
            assertEquals("独立草稿", conversations.get(second.id)!!.draft)
            assertFalse(vm.uiState.value.canRequestTurn)
            assertEquals(1, conversations.store.dao.streams(first.id).size)
            vm.loadConversation(first.id)
            assertTrue(vm.uiState.value.running)
            assertEquals("下一句", vm.uiState.value.input)
            vm.loadConversation(second.id)
            assertTrue(results.isEmpty())
            resume.complete(Unit)
            assertEquals(listOf(first.id to ReplyResult.COMPLETE), results)
            assertEquals("独立草稿", vm.uiState.value.input)
            assertTrue(vm.uiState.value.canRequestTurn)
            assertEquals(null, vm.replies.generatingId.value)
            val saved = ConversationRepository(directory, PromptCompiler()).get(first.id)!!.turns.last().selected
            assertEquals(PersistedMessageStatus.COMPLETE, saved.status)
            assertEquals("上半句下半句", saved.message.sourceText)
            assertEquals("下一句", conversations.get(first.id)!!.draft)
            assertEquals("下一句的提示", conversations.get(first.id)!!.draftGuidance)
            vm.loadConversation(first.id)
            assertEquals("上半句下半句", vm.uiState.value.messages.last().message.content)
            assertEquals(setOf(first.id), vm.replies.replyEntries.value.keys)
            androidx.lifecycle.ViewModelStore().apply { put("test", vm); clear() }
            conversations.close()
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun `completed stream appends user once and records response metadata and latest trace`() = runTest {
        val generator = FakeGenerator { connection, _ ->
            flow {
                emit(GenerationEvent.RequestPrepared(preview(connection)))
                emit(GenerationEvent.ReasoningDelta("思考"))
                emit(GenerationEvent.ReasoningSignature("signature"))
                emit(GenerationEvent.TextDelta("欢迎回来。"))
                emit(GenerationEvent.Usage(GenerationUsage(10, 4, 14)))
                emit(GenerationEvent.Finished("stop"))
            }
        }
        val viewModel = viewModel(generator)

        viewModel.updateInput("我想住一晚。")
        viewModel.send()

        val state = viewModel.uiState.value
        assertFalse(state.running)
        assertEquals(listOf(MessageRole.ASSISTANT, MessageRole.USER, MessageRole.ASSISTANT), state.messages.map { it.message.role })
        assertEquals("欢迎回来。", state.messages.last().message.content)
        assertEquals("思考", state.messages.last().message.reasoning.single().text)
        assertEquals("signature", state.messages.last().message.reasoning.single().signature)
        assertEquals(ChatMessageStatus.COMPLETE, state.messages.last().status)
        assertEquals("stop", state.messages.last().metadata?.finishReason)
        assertEquals(14L, state.lastTrace?.usage?.totalTokens)
        assertNotNull(state.lastTrace?.providerPreview)
        assertEquals(listOf(ContextPassage("用户消息", "hello")), state.lastTrace?.plan?.sentPassages)
        assertEquals(state.messages.last().message.id, state.lastTrace?.replyMessageId)
        assertTrue(state.regenerateAvailable)
    }

    @Test
    fun `world book mode is session level and is not reverted by candidate switching`() = runTest {
        val directory = Files.createTempDirectory("tavern-chat-world-book-swipe").toFile()
        try {
            val compiler = PromptCompiler()
            var repositoryId = 0
            val conversations = ConversationRepository(
                directory,
                compiler,
                idFactory = { "world-book-repository-${repositoryId++}" },
                ioDispatcher = mainDispatcherRule.dispatcher,
            )
            val character = DemoConversationContent.character.copy(
                firstMessage = "opening",
                alternateFirstMessages = emptyList(),
                worldBooks = listOf(
                    WorldBookDefinition(
                        id = "book",
                        entries = listOf(
                            WorldBookEntryDefinition(id = "entry", content = "constant lore", constant = true),
                        ),
                    ),
                ),
            )
            val created = conversations.create(character, DemoConversationContent.persona, DemoConversationContent.preset)
            // 候选各自携带自己的剧情派生运行状态；世界书意图不放在候选里。
            fun branch(name: String) = created.runtimeState.copy(localVariables = mapOf(name to MacroValue("visited")))
            val firstBranch = branch("first")
            val secondBranch = branch("second")
            fun savedPlan(text: String) = GenerationPlan(emptyList(), 512, "", "p", "预设",
                diagnostics = emptyList(), trace = emptyList(), sentPassages = listOf(ContextPassage("系统指令", text)))
            val userTurn = ConversationTurn(
                id = "seed-user-turn",
                role = MessageRole.USER,
                variants = listOf(
                    MessageVariant(
                        id = "seed-user-variant",
                        message = ConversationMessage("seed-user", MessageRole.USER, "choose", "Traveler"),
                        runtimeStateBefore = firstBranch,
                        projectionRuntimeStateBefore = firstBranch,
                        runtimeStateAfter = firstBranch,
                    ),
                ),
            )
            val assistantTurn = ConversationTurn(
                id = "seed-assistant-turn",
                role = MessageRole.ASSISTANT,
                variants = listOf(
                    MessageVariant(
                        id = "first-variant",
                        message = ConversationMessage("first-message", MessageRole.ASSISTANT, "first", character.promptName),
                        generationPlan = savedPlan("first request"),
                        runtimeStateBefore = firstBranch,
                        projectionRuntimeStateBefore = firstBranch,
                        runtimeStateAfter = firstBranch,
                    ),
                    MessageVariant(
                        id = "second-variant",
                        message = ConversationMessage("second-message", MessageRole.ASSISTANT, "second", character.promptName),
                        generationPlan = savedPlan("second request"),
                        runtimeStateBefore = firstBranch,
                        projectionRuntimeStateBefore = firstBranch,
                        runtimeStateAfter = secondBranch,
                    ),
                ),
            )
            val seeded = conversations.save(
                created.copy(
                    turns = created.turns + userTurn + assistantTurn,
                    runtimeState = firstBranch,
                ),
            )
            val plans = mutableListOf<GenerationPlan>()
            val generator = FakeGenerator { _, plan ->
                plans += plan
                flow {
                    emit(GenerationEvent.TextDelta("response"))
                    emit(GenerationEvent.Finished("stop"))
                }
            }
            var messageId = 0
            val viewModel = ChatViewModel(
                repository = repository(),
                compiler = compiler,
                generator = generator,
                conversationRepository = conversations,
                presetSource = FixedPresetSource(),
                characterAsset = character,
                idGenerator = { "world-book-message-${messageId++}" },
                projectionDispatcher = mainDispatcherRule.dispatcher,
            )
            viewModel.loadConversation(seeded.id)

            // 玩家只停用本对话中的这一项，不随候选回退。
            viewModel.setWorldBookEntryMode("book", "entry", WorldBookEntryMode.DISABLED)
            assertEquals(WorldBookEntryMode.DISABLED, conversations.get(seeded.id)?.worldBookState?.playerOverrides?.get("book")?.get("entry")?.mode)

            viewModel.regenerate()
            viewModel.previousVariant()
            assertEquals("second-message", viewModel.uiState.value.lastTrace?.replyMessageId)
            assertEquals("second request", viewModel.readSavedPlan("second-variant")?.sentPassages?.single()?.text)
            viewModel.previousVariant()
            assertEquals("first-message", viewModel.uiState.value.lastTrace?.replyMessageId)
            viewModel.updateInput("continue from the other candidate")
            viewModel.send()

            // 切候选与再次生成都不回退会话级意图。
            assertEquals(2, plans.size)
            assertTrue(plans.all { plan -> plan.messages.none { "constant lore" in it.content } })
            assertEquals(
                WorldBookEntryMode.DISABLED,
                conversations.get(seeded.id)?.worldBookState?.playerOverrides?.get("book")?.get("entry")?.mode,
            )
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun `history restart keeps the session level world book mode and restores its own checkpoint`() = runTest {
        val directory = Files.createTempDirectory("tavern-chat-world-book-history").toFile()
        try {
            val compiler = PromptCompiler()
            var repositoryId = 0
            val conversations = ConversationRepository(
                directory,
                compiler,
                idFactory = { "world-book-history-repository-${repositoryId++}" },
                ioDispatcher = mainDispatcherRule.dispatcher,
            )
            val character = DemoConversationContent.character.copy(
                firstMessage = "opening",
                alternateFirstMessages = emptyList(),
                worldBooks = listOf(
                    WorldBookDefinition(
                        id = "book",
                        entries = listOf(
                            WorldBookEntryDefinition(id = "entry", content = "constant lore", constant = true),
                        ),
                    ),
                ),
            )
            val created = conversations.create(character, DemoConversationContent.persona, DemoConversationContent.preset)
            fun branch(name: String) = created.runtimeState.copy(localVariables = mapOf(name to MacroValue("visited")))
            val firstBranch = branch("first")
            val laterBranch = branch("later")
            val firstUser = ConversationTurn(
                id = "first-user-turn",
                role = MessageRole.USER,
                variants = listOf(
                    MessageVariant(
                        id = "first-user-variant",
                        message = ConversationMessage("first-user", MessageRole.USER, "first", "Traveler"),
                        runtimeStateBefore = firstBranch,
                        projectionRuntimeStateBefore = firstBranch,
                        runtimeStateAfter = firstBranch,
                    ),
                ),
            )
            val firstAssistant = ConversationTurn(
                id = "first-assistant-turn",
                role = MessageRole.ASSISTANT,
                variants = listOf(
                    MessageVariant(
                        id = "first-assistant-variant",
                        message = ConversationMessage("first-assistant", MessageRole.ASSISTANT, "first reply", character.promptName),
                        runtimeStateBefore = firstBranch,
                        projectionRuntimeStateBefore = firstBranch,
                        runtimeStateAfter = firstBranch,
                    ),
                ),
            )
            val laterUser = ConversationTurn(
                id = "later-user-turn",
                role = MessageRole.USER,
                variants = listOf(
                    MessageVariant(
                        id = "later-user-variant",
                        message = ConversationMessage("later-user", MessageRole.USER, "later", "Traveler"),
                        runtimeStateBefore = firstBranch,
                        projectionRuntimeStateBefore = firstBranch,
                        runtimeStateAfter = laterBranch,
                    ),
                ),
            )
            val laterAssistant = ConversationTurn(
                id = "later-assistant-turn",
                role = MessageRole.ASSISTANT,
                variants = listOf(
                    MessageVariant(
                        id = "later-assistant-variant",
                        message = ConversationMessage("later-assistant", MessageRole.ASSISTANT, "later reply", character.promptName),
                        runtimeStateBefore = laterBranch,
                        projectionRuntimeStateBefore = laterBranch,
                        runtimeStateAfter = laterBranch,
                    ),
                ),
            )
            val seeded = conversations.save(
                created.copy(
                    turns = created.turns + firstUser + firstAssistant + laterUser + laterAssistant,
                    runtimeState = laterBranch,
                ),
            )
            val plans = mutableListOf<GenerationPlan>()
            val generator = FakeGenerator { _, plan ->
                plans += plan
                flow {
                    emit(GenerationEvent.TextDelta("replacement reply"))
                    emit(GenerationEvent.Finished("stop"))
                }
            }
            var messageId = 0
            val viewModel = ChatViewModel(
                repository = repository(),
                compiler = compiler,
                generator = generator,
                conversationRepository = conversations,
                presetSource = FixedPresetSource(),
                characterAsset = character,
                idGenerator = { "world-book-history-message-${messageId++}" },
                projectionDispatcher = mainDispatcherRule.dispatcher,
            )
            viewModel.loadConversation(seeded.id)

            viewModel.setWorldBookEntryMode("book", "entry", WorldBookEntryMode.FORCED)
            viewModel.setWorldBookEntryContent("book", "entry", "revised lore")
            viewModel.setCharacterSetting(CharacterSetting.DESCRIPTION, "revised character description") {}
            assertEquals(WorldBookEntryMode.FORCED, conversations.get(seeded.id)?.worldBookState?.playerOverrides?.get("book")?.get("entry")?.mode)

            viewModel.editMessage("first-user", "changed first", MessageEditMode.BRANCH)

            assertEquals(3, viewModel.uiState.value.messages.size)
            assertEquals(listOf("entry"), plans.single().activatedWorldBookEntries)
            assertTrue(plans.single().messages.any { it.required && "revised lore" in it.content })
            assertTrue(plans.single().messages.any { "revised character description" in it.content })
            assertEquals(seeded.turns, conversations.get(seeded.id)!!.turns)
            val restarted = conversations.get(viewModel.uiState.value.conversationId!!)
            assertEquals("constant lore", restarted?.character?.worldBooks?.single()?.entries?.single()?.content)
            assertEquals(WorldBookEntryMode.FORCED, restarted?.worldBookState?.playerOverrides?.get("book")?.get("entry")?.mode)
            assertEquals("revised lore", restarted?.worldBookState?.playerOverrides?.get("book")?.get("entry")?.content)
            assertEquals("revised character description", restarted?.promptCharacter?.description)
            assertEquals(character.description, restarted?.character?.description)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun `display message variables read each floor selected candidate checkpoint`() = runTest {
        val directory = Files.createTempDirectory("tavern-chat-message-variables").toFile()
        try {
            val compiler = PromptCompiler()
            var repositoryId = 0
            val conversations = ConversationRepository(
                directory,
                compiler,
                idFactory = { "message-variable-repository-${repositoryId++}" },
                ioDispatcher = mainDispatcherRule.dispatcher,
            )
            val character = DemoConversationContent.character.copy(
                firstMessage = "opening",
                alternateFirstMessages = emptyList(),
            )
            val created = conversations.create(character, DemoConversationContent.persona, DemoConversationContent.preset)
            fun checkpoint(days: Int) = MvuStateSnapshot(
                bundleSha256 = "b".repeat(64),
                programSha256 = "c".repeat(64),
                data = JsonObject(mapOf("stat_data" to JsonObject(mapOf("days" to JsonPrimitive(days))))),
            )
            fun branch(days: Int) = created.runtimeState.copy(mvuState = checkpoint(days))
            fun variant(id: String, messageId: String, role: MessageRole, days: Int, content: String) = MessageVariant(
                id = id,
                message = ConversationMessage(messageId, role, content, character.promptName),
                runtimeStateBefore = branch(days),
                projectionRuntimeStateBefore = branch(days),
                runtimeStateAfter = branch(days),
            )
            fun turn(id: String, role: MessageRole, variants: List<MessageVariant>) = ConversationTurn(id, role, variants)
            val seeded = conversations.save(
                created.copy(
                    turns = listOf(
                        turn("opening-turn", MessageRole.ASSISTANT, listOf(
                            variant("opening-variant", "opening-message", MessageRole.ASSISTANT, 1, "开场"))),
                        turn("first-user-turn", MessageRole.USER, listOf(
                            variant("first-user-variant", "first-user-message", MessageRole.USER, 1, "继续"))),
                        turn("first-reply-turn", MessageRole.ASSISTANT, listOf(
                            variant("first-reply-variant", "first-reply-message", MessageRole.ASSISTANT, 2, "Day {{get_message_variable::stat_data.days}}"))),
                        turn("second-user-turn", MessageRole.USER, listOf(
                            variant("second-user-variant", "second-user-message", MessageRole.USER, 2, "继续"))),
                        turn("second-reply-turn", MessageRole.ASSISTANT, listOf(
                            variant("third-reply-variant", "third-reply-message", MessageRole.ASSISTANT, 3, "Day {{get_message_variable::stat_data.days}}"),
                            variant("fourth-reply-variant", "fourth-reply-message", MessageRole.ASSISTANT, 5, "Day {{format_message_variable::stat_data.days}}"))),
                    ),
                    // 会话当前 head 与任何候选都不同：广播最新检查点会立刻显示出差异。
                    runtimeState = branch(99),
                ),
            )
            var id = 0
            fun newViewModel() = ChatViewModel(
                repository = repository(),
                compiler = compiler,
                generator = FakeGenerator { _, _ -> error("No generation expected") },
                conversationRepository = conversations,
                presetSource = FixedPresetSource(),
                characterAsset = character,
                idGenerator = { "message-variable-${id++}" },
                projectionDispatcher = mainDispatcherRule.dispatcher,
            )
            suspend fun persisted() = requireNotNull(conversations.get(seeded.id))
            // 网页楼层 API 的读取路径：取选中候选自己的变量（含候选最新检查点）。
            suspend fun candidateDays(turnIndex: Int, variantIndex: Int): String {
                val selected = persisted().turns[turnIndex].variants[variantIndex]
                return ((BrowserConversation.variables(selected)["stat_data"] as JsonObject)["days"] as JsonPrimitive).content
            }
            suspend fun assertFloors(state: ChatUiState) {
                assertEquals("Day ${candidateDays(2, state.messages[2].variantIndex)}", state.messages[2].displayContent)
                assertEquals("Day ${candidateDays(4, state.messages[4].variantIndex)}", state.messages[4].displayContent)
                assertEquals("2", candidateDays(2, 0))
                assertEquals("3", candidateDays(4, 0))
            }

            val viewModel = newViewModel()
            viewModel.loadConversation(seeded.id)
            assertFloors(viewModel.uiState.value)

            // 重开对话后，同一份候选变量仍是各楼层自己的值。
            val reopened = newViewModel()
            reopened.loadConversation(seeded.id)
            assertFloors(reopened.uiState.value)

            // 切候选只改该楼层：历史楼层与另一候选继续读各自检查点。
            reopened.nextVariant()
            assertEquals("5", candidateDays(4, 1))
            assertFloors(reopened.uiState.value)
            reopened.previousVariant()
            assertFloors(reopened.uiState.value)

            // 文本编辑后，历史楼层的宏仍按各自的选中候选取值。
            reopened.editMessage("first-user-message", "继续（改）", MessageEditMode.TEXT_ONLY)
            assertFloors(reopened.uiState.value)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun `display message variables treat explicitly empty candidate data as a real value`() = runTest {
        val directory = Files.createTempDirectory("tavern-chat-message-variables-empty").toFile()
        try {
            val compiler = PromptCompiler()
            var repositoryId = 0
            val conversations = ConversationRepository(
                directory,
                compiler,
                idFactory = { "message-variable-empty-repository-${repositoryId++}" },
                ioDispatcher = mainDispatcherRule.dispatcher,
            )
            val character = DemoConversationContent.character.copy(
                firstMessage = "opening",
                alternateFirstMessages = emptyList(),
            )
            val created = conversations.create(character, DemoConversationContent.persona, DemoConversationContent.preset)
            val sessionRuntime = created.runtimeState.copy(mvuState = MvuStateSnapshot(
                "b".repeat(64), "c".repeat(64),
                JsonObject(mapOf("stat_data" to JsonObject(mapOf("days" to JsonPrimitive(99))))),
            ))
            // 作者新建的楼层显式保存空变量：即使候选带有运行状态，也不得回退到会话当前值。
            val emptyData = MessageVariant(
                id = "empty-data-variant",
                message = ConversationMessage("empty-data-message", MessageRole.ASSISTANT,
                    "Day {{get_message_variable::stat_data.days}}", character.promptName),
                runtimeStateBefore = sessionRuntime,
                projectionRuntimeStateBefore = sessionRuntime,
                runtimeStateAfter = sessionRuntime,
                browserVariables = JsonObject(emptyMap()),
                browserOwnVariables = true,
            )
            // 检查点存在但缺少 stat_data：同样按空变量处理。
            val missingStatData = MessageVariant(
                id = "missing-stat-data-variant",
                message = ConversationMessage("missing-stat-data-message", MessageRole.ASSISTANT,
                    "Day {{get_message_variable::stat_data.days}}", character.promptName),
                runtimeStateBefore = sessionRuntime,
                projectionRuntimeStateBefore = sessionRuntime,
                runtimeStateAfter = sessionRuntime.copy(mvuState = MvuStateSnapshot(
                    "b".repeat(64), "c".repeat(64), JsonObject(mapOf("schema" to JsonPrimitive("opaque"))))),
            )
            val seeded = conversations.save(created.copy(
                turns = listOf(
                    ConversationTurn("empty-data-turn", MessageRole.ASSISTANT, listOf(emptyData)),
                    ConversationTurn("missing-stat-data-turn", MessageRole.ASSISTANT, listOf(missingStatData)),
                ),
                runtimeState = sessionRuntime,
            ))
            var id = 0
            val viewModel = ChatViewModel(
                repository = repository(),
                compiler = compiler,
                generator = FakeGenerator { _, _ -> error("No generation expected") },
                conversationRepository = conversations,
                presetSource = FixedPresetSource(),
                characterAsset = character,
                idGenerator = { "message-variable-empty-${id++}" },
                projectionDispatcher = mainDispatcherRule.dispatcher,
            )
            viewModel.loadConversation(seeded.id)

            val state = viewModel.uiState.value
            assertNull(BrowserConversation.variables(emptyData)["stat_data"])
            assertNull(BrowserConversation.variables(missingStatData)["stat_data"])
            // 会话当前检查点是 99；显式空变量必须输出 null 而不是回退成 99。
            assertEquals("Day null", state.messages[0].displayContent)
            assertEquals("Day null", state.messages[1].displayContent)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun `opening greetings are swipe variants but cannot be regenerated`() = runTest {
        val character = DemoConversationContent.character.copy(
            alternateFirstMessages = listOf("备用开场，{{user}}。"),
        )
        val viewModel = viewModel(FakeGenerator { _, _ -> flow { } }, character)

        assertEquals(2, viewModel.uiState.value.messages.single().variantCount)
        assertTrue(viewModel.uiState.value.variantNavigationAvailable)
        assertFalse(viewModel.uiState.value.regenerateAvailable)

        viewModel.nextVariant()

        assertEquals("备用开场，旅人。", viewModel.uiState.value.messages.single().message.content)
        assertEquals(1, viewModel.uiState.value.messages.single().variantIndex)
    }

    @Test
    fun `regenerate adds an assistant variant and switching it has no generation side effect`() = runTest {
        var response = 0
        val generator = FakeGenerator { _, _ ->
            flow {
                response += 1
                if (response == 3) awaitCancellation()
                emit(GenerationEvent.TextDelta("回复$response"))
                emit(GenerationEvent.Finished("stop"))
            }
        }
        val viewModel = viewModel(generator)

        viewModel.updateInput("继续")
        viewModel.send()
        viewModel.regenerate()

        assertEquals(2, generator.calls)
        assertEquals(2, viewModel.uiState.value.messages.last().variantCount)
        assertEquals("回复2", viewModel.uiState.value.messages.last().message.content)

        viewModel.previousVariant()

        assertEquals(2, generator.calls)
        assertEquals("回复1", viewModel.uiState.value.messages.last().message.content)

        viewModel.regenerate()
        viewModel.cancel()
        val restored = viewModel.uiState.value.messages.last()
        assertEquals("回复1", restored.message.content)
        assertEquals(0, restored.variantIndex)
        assertEquals(2, restored.variantCount)
        assertFalse(viewModel.uiState.value.retryAvailable)
    }

    @Test
    fun `rewrite uses current settings and the original checkpoint without changing the next draft`() = runTest {
        val connections = repository()
        val presets = FixedPresetSource()
        var global = GlobalWorldBookSnapshot()
        val plans = mutableListOf<GenerationPlan>()
        val generator = FakeGenerator { _, plan -> flow {
            plans += plan
            emit(GenerationEvent.TextDelta("第${plans.size}稿{{incvar::revision}}"))
            emit(GenerationEvent.Finished("stop"))
        } }
        val vm = ChatViewModel(connections, PromptCompiler(), generator, presetSource = presets,
            projectionDispatcher = mainDispatcherRule.dispatcher, globalWorldBooks = { global })
        try {
            assertFalse(vm.uiState.value.rewriteAvailable)
            vm.updateInput("推开窗户。")
            vm.updateTurnGuidance("只描写窗外")
            vm.send()
            val original = vm.uiState.value.messages.last()
            assertTrue(vm.uiState.value.rewriteAvailable)
            vm.updateInput("下一轮发言")
            vm.updateTurnGuidance("下一轮提示")
            connections.selectModel("connection", "other-model")
            presets.set(DemoConversationContent.preset.copy(name = "Other preset"))
            global = GlobalWorldBookSnapshot(listOf(WorldBookDefinition("global", entries = listOf(
                WorldBookEntryDefinition("entry", content = "窗台上有水珠", constant = true)))))
            vm.rewrite(original.message.id, "依照草稿重写", "注意雨声")
            val rewritten = vm.uiState.value.messages.last()
            assertEquals(vm.uiState.value.message, 2, plans.size)
            assertEquals("other-model", rewritten.metadata?.model)
            assertEquals("Other preset", plans.last().presetName)
            assertEquals(original.turnId, rewritten.turnId)
            assertEquals(2, rewritten.variantCount)
            assertEquals("第2稿1", rewritten.message.content)
            val request = plans.last().messages
            for (text in listOf("只描写窗外", "依照草稿重写", "注意雨声", original.message.sourceText, "窗台上有水珠")) {
                assertTrue(text, request.any { text in it.content })
            }
            assertTrue(request.none { "下一轮" in it.content })
            assertEquals("下一轮发言", vm.uiState.value.input)
            assertEquals("下一轮提示", vm.uiState.value.turnGuidance)
            vm.send()
            val history = plans.last().messages
            assertTrue(history.any { rewritten.message.content in it.content })
            assertTrue(history.any { "下一轮提示" in it.content })
            for (text in listOf("只描写窗外", "依照草稿重写", "注意雨声", "第1稿")) {
                assertTrue(text, history.none { text in it.content })
            }
        } finally { androidx.lifecycle.ViewModelStore().apply { put("test", vm); clear() } }
    }

    @Test
    fun `rewrite targets only the selected candidate and restores it on cancellation`() = runTest {
        val plans = mutableListOf<GenerationPlan>()
        val vm = viewModel(FakeGenerator { _, plan -> flow {
            plans += plan
            if (plans.size == 3) awaitCancellation()
            emit(GenerationEvent.TextDelta("回复${plans.size}"))
            emit(GenerationEvent.Finished("stop"))
        } })
        try {
            vm.updateInput("继续")
            vm.send()
            val first = vm.uiState.value.messages.last().message
            vm.rewrite(first.id, DEFAULT_REWRITE_PROMPT, "减少对白")
            val second = vm.uiState.value.messages.last().message
            vm.previousVariant()
            vm.rewrite(second.id, DEFAULT_REWRITE_PROMPT)
            assertEquals(2, plans.size)
            vm.rewrite(first.id, DEFAULT_REWRITE_PROMPT)
            vm.cancel()
            assertEquals(first.id, vm.uiState.value.messages.last().message.id)
            assertEquals(2, vm.uiState.value.messages.last().variantCount)
            vm.nextVariant()
            vm.rewrite(second.id, DEFAULT_REWRITE_PROMPT)
            assertEquals(4, plans.size)
            assertEquals(3, vm.uiState.value.messages.last().variantCount)
            assertTrue(plans.last().messages.any { second.content in it.content })
            assertTrue(plans.last().messages.none { first.content in it.content || "减少对白" in it.content })
        } finally { androidx.lifecycle.ViewModelStore().apply { put("test", vm); clear() } }
    }

    @Test
    fun `regenerate replays from turn runtime and swipe restores each cached candidate state`() = runTest {
        val generator = FakeGenerator { _, _ ->
            flow {
                emit(GenerationEvent.TextDelta("{{incvar::answer}}"))
                emit(GenerationEvent.Finished("stop"))
            }
        }
        val viewModel = viewModel(generator)

        viewModel.updateInput("继续")
        viewModel.send()
        assertEquals("1", viewModel.uiState.value.messages.last().message.content)

        viewModel.regenerate()
        assertEquals("1", viewModel.uiState.value.messages.last().message.content)

        viewModel.previousVariant()
        viewModel.regenerate()
        assertEquals("1", viewModel.uiState.value.messages.last().message.content)
        assertEquals(3, generator.calls)
    }

    @Test
    fun `restart rewinds only the current chat and regenerates only for a player turn`() = runTest {
        val directory = Files.createTempDirectory("tavern-restart").toFile()
        try {
            ConversationRepository(directory, PromptCompiler(), ioDispatcher = mainDispatcherRule.dispatcher).use { repo ->
                val original = repo.create(DemoConversationContent.character, DemoConversationContent.persona, DemoConversationContent.preset)
                val generator = FakeGenerator { _, _ -> flow {
                    emit(GenerationEvent.TextDelta("{{getvar::route}}/{{getvar::key}}"))
                    emit(GenerationEvent.Finished("stop"))
                } }
                val vm = ChatViewModel(repository(), PromptCompiler(), generator, repo, FixedPresetSource(),
                    projectionDispatcher = mainDispatcherRule.dispatcher)
                vm.loadConversation(original.id)
                vm.updateInput("{{setvar::route::old}}first"); vm.send()
                val user = vm.uiState.value.messages[1].message.id
                vm.updateInput("{{setvar::key::held}}second"); vm.send()
                vm.branchFromMessage(vm.uiState.value.messages.last().message.id)
                val child = requireNotNull(vm.uiState.value.conversationId)
                val retainedChild = repo.get(child)
                vm.loadConversation(original.id)
                vm.editMessage(user, "{{setvar::route::new}}changed", MessageEditMode.RESTART)
                val restarted = requireNotNull(repo.get(original.id))
                assertEquals(original.id, vm.uiState.value.conversationId)
                assertEquals(3, restarted.turns.size)
                assertEquals("new/", restarted.turns.last().selected.message.content)
                assertEquals(3, generator.calls)

                vm.regenerate()
                val assistant = vm.uiState.value.messages.last()
                assertEquals(2, assistant.variantCount)
                vm.updateInput("another turn"); vm.send()
                val calls = generator.calls
                vm.editMessage(assistant.message.id, "edited reply", MessageEditMode.RESTART)
                val saved = requireNotNull(repo.get(original.id))
                assertEquals(3, saved.turns.size)
                assertEquals(1, saved.turns.last().variants.size)
                assertEquals("edited reply", saved.turns.last().selected.message.content)
                assertEquals(calls, generator.calls)
                assertEquals(retainedChild, repo.get(child))
                assertEquals(2, repo.forCharacter(original.character.assetId).size)
            }
        } finally { directory.deleteRecursively() }
    }

    @Test
    fun `nested branches keep their own checkpoints names and immediate source`() = runTest {
        val directory = Files.createTempDirectory("tavern-branches").toFile()
        try {
            ConversationRepository(directory, PromptCompiler(), ioDispatcher = mainDispatcherRule.dispatcher).use { repo ->
                val original = repo.create(DemoConversationContent.character, DemoConversationContent.persona, DemoConversationContent.preset)
                val generator = FakeGenerator { _, _ -> flow {
                    emit(GenerationEvent.TextDelta("门外有人")); emit(GenerationEvent.Finished("stop"))
                } }
                val vm = ChatViewModel(repository(), PromptCompiler(), generator, repo, FixedPresetSource(),
                    projectionDispatcher = mainDispatcherRule.dispatcher)
                vm.loadConversation(original.id)
                vm.updateInput("我推开门"); vm.send()
                val boundary = vm.uiState.value.messages.last()
                vm.updateInput("{{setvar::key::owned}}我拿到了钥匙"); vm.send()
                vm.updateInput("原来的草稿")
                vm.updateTurnGuidance("原来的本轮提示")
                vm.branchFromMessage(boundary.message.id)
                val child = requireNotNull(vm.uiState.value.conversationId)
                assertNotEquals(original.id, child)
                val fork = repo.get(child)!!
                assertFalse(fork.runtimeState.localVariables.containsKey("key"))
                assertEquals("", fork.draft)
                assertEquals("", fork.draftGuidance)
                assertEquals("原来的本轮提示", repo.get(original.id)!!.draftGuidance)
                assertEquals("原来的草稿", repo.get(original.id)!!.draft)
                assertEquals(5, repo.get(original.id)!!.turns.size)
                assertEquals("门外有人", repo.store.dao.summary(child)!!.displayTitle("角色"))
                assertFalse("我推开门" in repo.titleSuggestions(child))
                assertEquals(original.id, repo.store.dao.summary(child)!!.branch!!.rootId)
                assertEquals(boundary.turnId, repo.store.dao.summary(child)!!.branch!!.parentTurnId)
                assertEquals(fork.turns.last().id, repo.store.dao.summary(child)!!.branch!!.localTurnId)
                assertFalse(repo.store.dao.summary(child)!!.branch!!.rewritten)
                assertEquals(repo.get(original.id)!!.turns[2].selected.generationPlan, fork.turns.last().selected.generationPlan)
                vm.updateInput("我隔着门问他是谁"); vm.send()
                val source = vm.uiState.value.messages[3]
                assertEquals("我隔着门问他是谁", repo.store.dao.summary(child)!!.title)
                vm.editMessage(source.message.id, "我把信烧了", MessageEditMode.BRANCH)
                val grandchild = requireNotNull(vm.uiState.value.conversationId)
                val summary = repo.store.dao.summary(grandchild)!!
                assertEquals(original.id, summary.branch!!.rootId)
                assertEquals(child, summary.branch.parentId)
                assertEquals(source.turnId, summary.branch.parentTurnId)
                assertTrue(summary.branch.rewritten)
                assertEquals("我把信烧了", summary.title)
                assertEquals("我隔着门问他是谁", repo.get(child)!!.turns[3].selected.message.content)
                repo.rename(grandchild, "灰烬")
                vm.updateInput("我离开了"); vm.send()
                assertEquals("灰烬", repo.store.dao.summary(grandchild)!!.title)
            }
        } finally { directory.deleteRecursively() }
    }

    @Test
    fun `branching with an edited user message restores runtime and regenerates`() = runTest {
        var response = 0
        val generator = FakeGenerator { _, _ ->
            flow {
                response += 1
                val text = when (response) {
                    1 -> "{{setvar::answer::old}}one"
                    2 -> "later"
                    else -> "{{getvar::route}}/{{getvar::answer}}"
                }
                emit(GenerationEvent.TextDelta(text))
                emit(GenerationEvent.Finished("stop"))
            }
        }
        val viewModel = viewModel(generator, DemoConversationContent.character)

        viewModel.updateInput("{{setvar::route::old}}first")
        viewModel.send()
        val firstUserId = viewModel.uiState.value.messages[1].message.id
        viewModel.updateInput("{{setvar::route::later}}second")
        viewModel.send()

        viewModel.editMessage(firstUserId, "{{setvar::route::new}}changed", MessageEditMode.BRANCH)

        val state = viewModel.uiState.value
        assertEquals(3, state.messages.size)
        assertEquals("changed", state.messages[1].message.content)
        assertEquals("{{setvar::route::new}}changed", state.messages[1].message.sourceText)
        assertTrue(state.messages[1].edited)
        assertEquals("new/", state.messages.last().message.content)
        assertEquals(3, generator.calls)
    }

    @Test
    fun `text-only edit preserves the future and current runtime state`() = runTest {
        var response = 0
        val generator = FakeGenerator { _, _ ->
            flow {
                response += 1
                val text = when (response) {
                    1 -> "first answer"
                    2 -> "later answer"
                    else -> "{{getvar::route}}"
                }
                emit(GenerationEvent.TextDelta(text))
                emit(GenerationEvent.Finished("stop"))
            }
        }
        val viewModel = viewModel(generator)

        viewModel.updateInput("{{setvar::route::old}}first")
        viewModel.send()
        val firstUserId = viewModel.uiState.value.messages[1].message.id
        viewModel.updateInput("{{setvar::route::later}}second")
        viewModel.send()
        val oldFutureIds = viewModel.uiState.value.messages.drop(2).map { it.message.id }

        viewModel.editMessage(firstUserId, "{{setvar::route::corrected}}changed", MessageEditMode.TEXT_ONLY)

        val edited = viewModel.uiState.value
        assertEquals(5, edited.messages.size)
        assertEquals("changed", edited.messages[1].message.content)
        assertTrue(edited.messages[1].edited)
        assertEquals(oldFutureIds, edited.messages.drop(2).map { it.message.id })

        viewModel.updateInput("check")
        viewModel.send()
        assertEquals("later", viewModel.uiState.value.messages.last().message.content)
    }

    @Test
    fun `editing an assistant message makes it the new fact and restores its projected state`() = runTest {
        var response = 0
        val generator = FakeGenerator { _, _ ->
            flow {
                response += 1
                val text = when (response) {
                    1 -> "{{setvar::mood::old}}original"
                    2 -> "later"
                    else -> "{{getvar::mood}}"
                }
                emit(GenerationEvent.TextDelta(text))
                emit(GenerationEvent.Finished("stop"))
            }
        }
        val viewModel = viewModel(generator)

        viewModel.updateInput("first")
        viewModel.send()
        val firstAssistantId = viewModel.uiState.value.messages[2].message.id
        viewModel.updateInput("second")
        viewModel.send()

        viewModel.editMessage(firstAssistantId, "{{setvar::mood::manual}}修正", MessageEditMode.BRANCH)

        val edited = viewModel.uiState.value
        assertEquals(3, edited.messages.size)
        assertEquals("修正", edited.messages.last().message.content)
        assertEquals("{{setvar::mood::manual}}修正", edited.messages.last().message.sourceText)
        assertTrue(edited.messages.last().edited)
        assertTrue(edited.messages.last().message.reasoning.isEmpty())
        assertEquals(null, edited.lastTrace)

        viewModel.updateInput("continue")
        viewModel.send()
        assertEquals("manual", viewModel.uiState.value.messages.last().message.content)
    }

    @Test
    fun `reasoning preserves raw storage and uses a safe display projection`() = runTest {
        val character = DemoConversationContent.character.copy(
            regexScripts = listOf(
                RegexDefinition(
                    id = "reasoning-storage",
                    name = "Reasoning storage",
                    findRegex = "secret",
                    replaceString = "stored",
                    placements = setOf(RegexPlacement.REASONING),
                ),
                RegexDefinition(
                    id = "reasoning-display",
                    name = "Reasoning display",
                    findRegex = "stored",
                    replaceString = "shown",
                    placements = setOf(RegexPlacement.REASONING),
                    markdownOnly = true,
                ),
            ),
        )
        val generator = FakeGenerator { _, _ ->
            flow {
                emit(GenerationEvent.ReasoningDelta("secret"))
                emit(GenerationEvent.ReasoningSignature("opaque"))
                emit(GenerationEvent.TextDelta("正文"))
                emit(GenerationEvent.Finished("stop"))
            }
        }
        val viewModel = viewModel(generator, character)

        viewModel.updateInput("开始")
        viewModel.send()

        val assistant = viewModel.uiState.value.messages.last()
        assertEquals("secret", assistant.message.reasoning.single().text)
        assertEquals("opaque", assistant.message.reasoning.single().signature)
        assertEquals(listOf("shown"), assistant.displayReasoning)
    }

    @Test
    fun `reasoning-only empty response does not commit assistant output mutations`() = runTest {
        val character = DemoConversationContent.character.copy(
            regexScripts = listOf(
                RegexDefinition(
                    id = "reasoning-state",
                    name = "Reasoning state",
                    findRegex = "thought",
                    replaceString = "{{setvar::reasoning-side-effect::yes}}thought",
                    placements = setOf(RegexPlacement.REASONING),
                ),
            ),
        )
        var attempt = 0
        val generator = FakeGenerator { _, _ ->
            flow {
                attempt += 1
                if (attempt == 1) {
                    emit(GenerationEvent.ReasoningDelta("thought"))
                } else {
                    emit(GenerationEvent.TextDelta("{{getvar::reasoning-side-effect}}"))
                }
                emit(GenerationEvent.Finished("stop"))
            }
        }
        val viewModel = viewModel(generator, character)

        viewModel.updateInput("开始")
        viewModel.send()

        assertTrue(viewModel.uiState.value.retryAvailable)
        viewModel.retry()

        assertEquals(2, generator.calls)
        assertTrue(viewModel.uiState.value.retryAvailable)
        assertEquals(listOf(MessageRole.ASSISTANT, MessageRole.USER), viewModel.uiState.value.messages.map { it.message.role })
    }

    @Test
    fun `prompt runtime mutations are not committed when request preparation never succeeds`() = runTest {
        val directory = Files.createTempDirectory("tavern-chat-runtime").toFile()
        try {
            val compiler = PromptCompiler()
            var repositoryId = 0
            val conversations = ConversationRepository(
                directory,
                compiler,
                idFactory = { "repository-${repositoryId++}" },
                ioDispatcher = mainDispatcherRule.dispatcher,
            )
            val character = DemoConversationContent.character.copy(
                description = "{{setvar::planned::yes}}${DemoConversationContent.character.description}",
            )
            val created = conversations.create(character, DemoConversationContent.persona, DemoConversationContent.preset)
            var messageId = 0
            val viewModel = ChatViewModel(
                repository = repository(),
                compiler = compiler,
                generator = FakeGenerator { _, _ -> flow { throw IOException("before request") } },
                conversationRepository = conversations,
                presetSource = FixedPresetSource(),
                characterAsset = character,
                idGenerator = { "runtime-${messageId++}" },
                projectionDispatcher = mainDispatcherRule.dispatcher,
            )
            viewModel.loadConversation(created.id)

            viewModel.updateInput("开始")
            viewModel.send()

            val persisted = conversations.get(created.id)!!
            val userVariant = persisted.turns.last().selected
            assertEquals(null, persisted.runtimeState.localVariables["planned"])
            assertEquals("开始", userVariant.message.sourceText)
            assertNotNull(userVariant.runtimeStateBefore)
            assertNotNull(userVariant.runtimeStateAfter)
            assertTrue(viewModel.uiState.value.toString(), viewModel.uiState.value.retryAvailable)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun `failure before text keeps user and retry does not duplicate it`() = runTest {
        val outcomes = mutableListOf<ReplyResult>()
        var fail = true
        val character = DemoConversationContent.character.copy(worldBooks = listOf(
            WorldBookDefinition("world", entries = listOf(WorldBookEntryDefinition("entry", constant = true, content = "lore")))))
        val generator = FakeGenerator { connection, plan ->
            flow {
                emit(GenerationEvent.RequestPrepared(GenerationRequestMapper.map(connection, plan).preview))
                emit(GenerationEvent.Diagnostic("routing"))
                if (fail) throw GatewayException.Network(IOException("offline"))
                emit(GenerationEvent.TextDelta("现在可以了。"))
                emit(GenerationEvent.Finished("stop"))
            }
        }
        val viewModel = viewModel(generator, character, replies = ReplyTracker { _, result -> outcomes.add(result) })

        viewModel.updateInput("你好")
        viewModel.send()

        assertEquals(listOf(ReplyResult.FAILED), outcomes)
        assertEquals("与模型服务的连接中断", viewModel.uiState.value.message)
        assertTrue(viewModel.uiState.value.lastTrace?.error.orEmpty().contains("IOException"))
        assertEquals(listOf(MessageRole.ASSISTANT, MessageRole.USER), viewModel.uiState.value.messages.map { it.message.role })
        assertTrue(viewModel.uiState.value.retryAvailable)
        assertTrue(viewModel.uiState.value.lastTrace?.plan?.sentPassages.orEmpty().isEmpty())
        val pending = viewModel.uiState.value.lastTrace!!.plan!!
        assertEquals(WorldBookInjectionStatus.UNCONFIRMED, pending.worldBookInjections!!["world"]?.get("entry"))
        assertTrue(pending.contextNotes.any { "尚未收到模型响应" in it.text })

        fail = false
        viewModel.retry()
        assertEquals(listOf(ReplyResult.FAILED, ReplyResult.COMPLETE), outcomes)

        val state = viewModel.uiState.value
        assertEquals(1, state.messages.count { it.message.role == MessageRole.USER })
        assertEquals("现在可以了。", state.messages.last().message.content)
        val sent = state.lastTrace!!.plan!!
        assertEquals(WorldBookInjectionStatus.INCLUDED, sent.worldBookInjections!!["world"]?.get("entry"))
        assertFalse(sent.contextNotes.any { "尚未收到模型响应" in it.text })
        assertFalse(state.retryAvailable)
    }

    @Test
    fun `cancellation keeps partial assistant and reset clears trace`() = runTest {
        val outcomes = mutableListOf<ReplyResult>()
        val generator = FakeGenerator { connection, _ ->
            flow {
                emit(GenerationEvent.RequestPrepared(preview(connection)))
                emit(GenerationEvent.TextDelta("半句回复"))
                awaitCancellation()
            }
        }
        val viewModel = viewModel(generator, replies = ReplyTracker { _, result -> outcomes.add(result) })

        viewModel.updateInput("开始")
        viewModel.send()
        assertTrue(viewModel.uiState.value.running)
        viewModel.updateInput("下一句草稿")
        viewModel.cancel()
        assertTrue(outcomes.isEmpty())
        assertEquals("下一句草稿", viewModel.uiState.value.input)

        assertFalse(viewModel.uiState.value.running)
        assertEquals(ChatMessageStatus.CANCELLED, viewModel.uiState.value.messages.last().status)
        assertEquals("半句回复", viewModel.uiState.value.messages.last().message.content)
        assertNotNull(viewModel.uiState.value.lastTrace)

        viewModel.resetConversation()
        assertEquals(1, viewModel.uiState.value.messages.size)
        assertEquals(null, viewModel.uiState.value.lastTrace)
    }

    @Test
    fun `global variable macro remains literal and is never downgraded to local state`() = runTest {
        val generator = FakeGenerator { connection, _ ->
            flow {
                emit(GenerationEvent.RequestPrepared(preview(connection)))
                emit(GenerationEvent.TextDelta("收到。"))
                emit(GenerationEvent.Finished("stop"))
            }
        }
        val viewModel = viewModel(generator)

        viewModel.updateInput("{{getglobalvar::mood}}")
        viewModel.send()

        assertEquals("", viewModel.uiState.value.input)
        assertEquals("{{getglobalvar::mood}}", viewModel.uiState.value.messages[1].message.content)
        assertTrue(viewModel.uiState.value.lastTrace?.compileDiagnostics.orEmpty().any { it.code == "UNSUPPORTED_MACRO" })
        assertEquals(1, generator.calls)
    }

    @Test
    fun `pending preset choices block new turns until the final save without consuming drafts`() = runTest {
        val root = Files.createTempDirectory("preset-switch").toFile()
        val presets = PresetRepository(root, ioDispatcher = StandardTestDispatcher(testScheduler))
        val original = presets.captureActive()
        val first = presets.saveAs(original, "First")
        val last = presets.saveAs(original, "Last")
        presets.activate(original.id)
        val picker = PresetViewModel(presets)
        val plans = mutableListOf<GenerationPlan>()
        val vm = ChatViewModel(repository(), PromptCompiler(), FakeGenerator { _, plan ->
            plans += plan
            flow {
                if (plans.size == 1) throw IOException("offline")
                emit(GenerationEvent.TextDelta("reply"))
                emit(GenerationEvent.Finished("stop"))
            }
        }, presetSource = presets, projectionDispatcher = mainDispatcherRule.dispatcher)
        try {
            vm.updateInput("草稿")
            val readiness = mutableListOf<Boolean>()
            val observer = backgroundScope.launch(mainDispatcherRule.dispatcher) {
                vm.uiState.map { it.canRequestTurn }.distinctUntilChanged().collect { readiness += it }
            }
            picker.activate(first.id)
            picker.activate(last.id)
            assertFalse(vm.uiState.value.canRequestTurn)
            assertTrue(vm.uiState.value.canDraft)
            vm.updateTurnGuidance("放慢节奏")
            vm.send()
            testScheduler.runCurrent()
            observer.cancel()
            assertEquals("中间选择落盘后仍须等待最后一次切换", listOf(true, false, true), readiness)
            assertTrue(plans.isEmpty())
            assertEquals("草稿", vm.uiState.value.input)
            assertEquals("放慢节奏", vm.uiState.value.turnGuidance)
            assertTrue(vm.uiState.value.canRequestTurn)
            vm.send()
            assertEquals(last.id, plans.single().presetId)
            assertTrue(vm.uiState.value.retryAvailable)

            picker.activate(first.id)
            vm.retry()
            testScheduler.runCurrent()
            assertEquals(1, plans.size)
            vm.retry()
            assertEquals(first.id, plans.last().presetId)
            val player = vm.uiState.value.messages.single { it.message.role == MessageRole.USER }
            picker.activate("missing")
            vm.regenerate()
            vm.editMessage(player.message.id, "重来", MessageEditMode.RESTART)
            testScheduler.runCurrent()
            assertNotNull(picker.uiState.value.activationError)
            assertEquals(2, plans.size)
            assertTrue(vm.uiState.value.canRequestTurn)
            assertEquals(player.message, vm.uiState.value.messages.single { it.message.role == MessageRole.USER }.message)
            picker.activate(last.id)
            testScheduler.runCurrent()
            vm.regenerate()
            assertEquals(listOf(last.id, first.id, last.id), plans.map { it.presetId })
        } finally {
            androidx.lifecycle.ViewModelStore().apply { put("chat", vm); put("picker", picker); clear() }
            root.deleteRecursively()
        }
    }

    @Test
    fun `browser preset switch blocks only requests needing the active preset in other chats`() = runTest {
        val root = Files.createTempDirectory("browser-switch").toFile()
        val presets = PresetRepository(root, ioDispatcher = StandardTestDispatcher(testScheduler))
        val original = presets.captureActive()
        val selected = presets.saveAs(original, "Selected")
        val plans = mutableListOf<GenerationPlan>()
        val conversations = ConversationRepository(root, PromptCompiler(), ioDispatcher = mainDispatcherRule.dispatcher)
        fun chat() = ChatViewModel(repository(), PromptCompiler(), FakeGenerator { _, plan ->
            plans += plan
            flow { emit(GenerationEvent.TextDelta("reply")); emit(GenerationEvent.Finished("stop")) }
        }, conversations, presets, projectionDispatcher = mainDispatcherRule.dispatcher)
        val first = chat()
        val second = chat()
        suspend fun ChatViewModel.invoke(method: String, args: JsonObject = JsonObject(emptyMap())) =
            invokeBrowser(BrowserActor("script"), uiState.value.browserSnapshot.getValue("revision").jsonPrimitive.content, method, args)
        try {
            for (vm in listOf(first, second)) {
                val saved = conversations.create(DemoConversationContent.character, DemoConversationContent.persona, selected)
                vm.loadConversation(saved.id)
            }
            second.updateInput("draft")
            val switch = launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                first.invoke("preset.write", JsonObject(mapOf("operation" to JsonPrimitive("load"),
                    "version" to JsonPrimitive(presets.library.value.version),
                    "activeId" to JsonPrimitive(selected.id), "id" to JsonPrimitive(original.id))))
            }
            second.send()
            for (method in listOf("chat.send", "generation.generate")) {
                val error = runCatching { second.invoke(method) }.exceptionOrNull()
                assertEquals("预设正在保存，请稍后重试", error?.message)
            }
            val raw = kotlinx.serialization.json.Json.parseToJsonElement(
                """{"ordered_prompts":[{"role":"user","content":"test"}]}""").jsonObject
            second.invoke("generation.raw", raw)
            assertEquals("browser-raw", plans.single().presetId)
            assertFalse(second.uiState.value.canRequestTurn)
            switch.join()
            assertEquals("draft", second.uiState.value.input)
            second.invoke("chat.send")
            assertEquals(listOf("browser-raw", original.id), plans.map { it.presetId })
        } finally {
            androidx.lifecycle.ViewModelStore().apply { put("first", first); put("second", second); clear() }
            conversations.close()
            root.deleteRecursively()
        }
    }

    @Test
    fun `browser preset save during generation reaches the next request in another chat`() = runTest {
        val directory = Files.createTempDirectory("shared-presets").toFile()
        val presets = io.github.zvensmoluya.tavernplayer.presets.PresetRepository(directory, ioDispatcher = mainDispatcherRule.dispatcher)
        val plans = mutableListOf<GenerationPlan>()
        val release = CompletableDeferred<Unit>()
        fun chat() = ChatViewModel(repository(), PromptCompiler(), FakeGenerator { _, plan ->
            plans += plan
            flow {
                release.await()
                emit(GenerationEvent.TextDelta("reply"))
                emit(GenerationEvent.Finished("stop"))
            }
        }, presetSource = presets, projectionDispatcher = mainDispatcherRule.dispatcher)
        val first = chat()
        val second = chat()
        try {
            first.updateInput("first")
            first.send()
            val before = plans.single().maxOutputTokens
            val snapshot = first.uiState.value.browserSnapshot
            val library = snapshot.getValue("presetLibrary").jsonObject
            val patch = kotlinx.serialization.json.Json.parseToJsonElement("""{"settings":{"max_completion_tokens":421}}""")
            val args = JsonObject(mapOf("operation" to JsonPrimitive("replace"), "version" to library.getValue("version"),
                "activeId" to library.getValue("activeId"), "id" to library.getValue("activeId"), "patch" to patch))
            first.invokeBrowser(BrowserActor("script"), snapshot.getValue("revision").jsonPrimitive.content, "preset.write", args)
            assertEquals(421, presets.captureActive().generationSettings.maxOutputTokens)
            assertNotEquals(421, before)
            assertEquals(before, plans.single().maxOutputTokens)
            release.complete(Unit)
            second.updateInput("second")
            second.send()
            assertEquals(421, plans.last().maxOutputTokens)
            assertEquals(2, plans.size)
        } finally {
            release.complete(Unit)
            androidx.lifecycle.ViewModelStore().apply { put("first", first); put("second", second); clear() }
            directory.deleteRecursively()
        }
    }

    private fun observingCompiler(onRule: () -> Unit): PromptCompiler {
        val rules = object : RegexExecutionStrategy {
            override fun <T> execute(timeoutMillis: Long, block: () -> T): RegexExecutionResult<T> {
                onRule()
                return ImmediateRegexExecutionStrategy.execute(timeoutMillis, block)
            }
        }
        return PromptCompiler(regexEngine = CharacterRegexEngine(executionStrategy = rules))
    }

    private fun displayPreset(id: String, display: String) = DemoConversationContent.preset.copy(
        id = id, name = id, contentSha256 = "hash-$id",
        regexScripts = listOf(RegexDefinition("display", "Display", "alpha", display,
            placements = setOf(RegexPlacement.AI_OUTPUT), markdownOnly = true)),
        source = kotlinx.serialization.json.Json.parseToJsonElement(
            """{"extensions":{"tavern_helper":{"variables":{"selected":"$id"}}}}"""
        ).jsonObject,
    )

    @Test
    fun `rapid preset changes publish the latest program immediately and drop obsolete display work`() = runTest {
        val source = FixedPresetSource()
        var calls = 0
        val session = ConversationSession(repository(), observingCompiler { calls++ },
            FakeGenerator { _, _ -> error("Changing presets must not generate") }, presetSource = source,
            characterAsset = DemoConversationContent.character.copy(firstMessage = "alpha"),
            projectionDispatcher = StandardTestDispatcher(testScheduler))
        fun checkSelection(id: String) {
            val state = session.uiState.value
            assertEquals(id, state.activePresetId)
            assertEquals(id, state.activePresetName)
            val snapshot = state.browserSnapshot
            assertEquals(JsonPrimitive(id), snapshot["presetId"])
            assertEquals(JsonPrimitive("hash-$id"), snapshot["presetHash"])
            assertEquals(JsonPrimitive(id), snapshot.getValue("presetProgram").jsonObject
                .getValue("variables").jsonObject["selected"])
        }
        try {
            testScheduler.runCurrent()
            calls = 0
            source.set(displayPreset("first", "discarded"))
            source.set(displayPreset("second", "latest"))
            checkSelection("second")
            assertEquals("alpha", session.uiState.value.messages.single().displayContent)
            session.updateInput("draft")
            // Changing just the script metadata while projection is queued must not drop that work.
            source.set(displayPreset("third", "latest"))
            testScheduler.runCurrent()
            checkSelection("third")
            assertEquals("latest", session.uiState.value.messages.single().displayContent)
            assertEquals("draft", session.uiState.value.input)
            assertEquals(1, calls)
            source.set(displayPreset("fourth", "latest").copy(generationSettings =
                DemoConversationContent.preset.generationSettings.copy(maxOutputTokens = 321)))
            testScheduler.runCurrent()
            checkSelection("fourth")
            assertEquals(1, calls)
        } finally { session.close().join() }
    }

    @Test
    fun `switch during final display refresh keeps the generation preset but displays the new rules`() = runTest {
        val source = FixedPresetSource(displayPreset("first", "before"))
        var onRule: () -> Unit = {}
        val generator = FakeGenerator { _, _ ->
            flow {
                emit(GenerationEvent.TextDelta("alpha"))
                emit(GenerationEvent.Finished("stop"))
            }
        }
        val session = ConversationSession(repository(), observingCompiler { onRule() }, generator,
            presetSource = source, projectionDispatcher = StandardTestDispatcher(testScheduler))
        try {
            testScheduler.runCurrent()
            onRule = {
                val state = session.uiState.value
                if (state.generationPhase == GenerationPhase.FINISHING &&
                    state.messages.last().status == ChatMessageStatus.COMPLETE) {
                    onRule = {}
                    source.set(displayPreset("second", "after"))
                }
            }
            session.updateInput("test")
            session.send()
            testScheduler.runCurrent()
            val state = session.uiState.value
            assertEquals(GenerationPhase.IDLE, state.generationPhase)
            assertEquals("second", state.activePresetId)
            assertEquals("first", state.messages.last().metadata?.presetId)
            assertEquals("alpha", state.messages.last().message.content)
            assertEquals("after", state.messages.last().displayContent)
        } finally { session.close().join() }
    }

    @Test
    fun `generation captures one preset while active changes affect display and the next request`() = runTest {
        val presetA = DemoConversationContent.preset.copy(
            id = "preset-a",
            name = "Preset A",
            contentSha256 = "fingerprint-a",
            builtIn = false,
            generationSettings = DemoConversationContent.preset.generationSettings.copy(maxOutputTokens = 111),
        )
        val presetB = presetA.copy(
            id = "preset-b",
            name = "Preset B",
            contentSha256 = "fingerprint-b",
            generationSettings = presetA.generationSettings.copy(maxOutputTokens = 222),
            regexScripts = listOf(
                RegexDefinition(
                    id = "display-b",
                    name = "Display B",
                    findRegex = "alpha",
                    replaceString = "beta",
                    placements = setOf(RegexPlacement.AI_OUTPUT),
                    markdownOnly = true,
                ),
            ),
        )
        val presetSource = FixedPresetSource(presetA)
        val releaseFirst = CompletableDeferred<Unit>()
        val plans = mutableListOf<GenerationPlan>()
        val generator = FakeGenerator { _, plan ->
            plans += plan
            flow {
                if (plans.size == 1) releaseFirst.await()
                emit(GenerationEvent.TextDelta("alpha"))
                emit(GenerationEvent.Finished("stop"))
            }
        }
        var id = 0
        val viewModel = ChatViewModel(
            repository = repository(),
            compiler = PromptCompiler(),
            generator = generator,
            presetSource = presetSource,
            idGenerator = { "capture-${id++}" },
            projectionDispatcher = mainDispatcherRule.dispatcher,
        )

        viewModel.updateInput("first")
        viewModel.send()
        assertTrue(viewModel.uiState.value.running)
        assertEquals("preset-a", plans.single().presetId)
        assertEquals(111, plans.single().maxOutputTokens)

        presetSource.set(presetB)
        assertEquals("preset-b", viewModel.uiState.value.activePresetId)
        assertEquals("preset-a", plans.single().presetId)
        releaseFirst.complete(Unit)

        val firstAssistant = viewModel.uiState.value.messages.last()
        assertEquals("alpha", firstAssistant.message.content)
        assertEquals("beta", firstAssistant.displayContent)
        assertEquals("preset-a", firstAssistant.metadata?.presetId)
        assertEquals("fingerprint-a", firstAssistant.metadata?.presetContentSha256)

        viewModel.updateInput("second")
        viewModel.send()
        assertEquals(2, plans.size)
        assertEquals("preset-b", plans.last().presetId)
        assertEquals(222, plans.last().maxOutputTokens)
        assertEquals("preset-b", viewModel.uiState.value.messages.last().metadata?.presetId)
    }

    @Test
    fun `provider rejection retains the full user turn until explicit retry`() = runTest {
        val preset = DemoConversationContent.preset.copy(
            generationSettings = DemoConversationContent.preset.generationSettings.copy(maxContextTokens = 8),
        )
        val plans = mutableListOf<GenerationPlan>()
        val generator = FakeGenerator { _, plan -> flow {
            plans += plan
            if (plans.size == 1) throw GatewayException.HttpFailure(400, null, null, "context_length_exceeded")
            emit(GenerationEvent.TextDelta("完成"))
            emit(GenerationEvent.Usage(GenerationUsage(inputTokens = 2_100_000)))
            emit(GenerationEvent.Finished("stop"))
        } }
        val vm = ChatViewModel(repository(), PromptCompiler(), generator,
            presetSource = FixedPresetSource(preset), projectionDispatcher = mainDispatcherRule.dispatcher)
        val question = "从头讲起".repeat(1000)
        vm.updateInput(question)
        vm.send()
        assertEquals(1, plans.size)
        assertEquals(question, vm.uiState.value.messages.last().message.content)
        assertTrue(vm.uiState.value.retryAvailable)
        assertEquals(ReplyIssue.CONTEXT_LIMIT.label(), vm.uiState.value.message)
        assertEquals(ReplyIssue.CONTEXT_LIMIT.label(), vm.uiState.value.lastTrace?.error)
        vm.retry()
        assertEquals(2, plans.size)
        assertTrue(plans.all { plan -> plan.messages.count { question in it.content } == 1 })
        assertEquals(1, vm.uiState.value.messages.count { it.message.role == MessageRole.USER })
        assertEquals(2_100_000L, vm.uiState.value.lastTrace?.usage?.inputTokens)
        assertEquals("完成", vm.uiState.value.messages.last().message.content)
    }

    @Test
    fun `generation uses selected model token limit overrides`() = runTest {
        val connection = connection().copy(
            modelTokenLimitOverrides = mapOf(
                "model" to ModelTokenLimits(contextTokens = 128_000, outputTokens = 32_000),
            ),
        )
        val preset = DemoConversationContent.preset.copy(
            generationSettings = DemoConversationContent.preset.generationSettings.copy(
                maxContextTokens = 2_000_000,
                maxOutputTokens = 65_535,
            ),
        )
        var captured: GenerationPlan? = null
        val generator = FakeGenerator { _, plan ->
            captured = plan
            flow {
                emit(GenerationEvent.TextDelta("完成"))
                emit(GenerationEvent.Finished("stop"))
            }
        }
        val viewModel = ChatViewModel(
            repository = repository(connection),
            compiler = PromptCompiler(),
            generator = generator,
            presetSource = FixedPresetSource(preset),
            projectionDispatcher = mainDispatcherRule.dispatcher,
        )

        viewModel.updateInput("开始")
        viewModel.send()

        assertEquals(32_000, captured?.maxOutputTokens)
        assertTrue(captured?.diagnostics.orEmpty().none { it.code.endsWith("_FALLBACK") })
    }

    @Test fun `global books are captured for each send and regenerate independently of preset`() = runTest {
        val plans = mutableListOf<GenerationPlan>()
        var global = GlobalWorldBookSnapshot(listOf(io.github.zvensmoluya.tavernplayer.content.WorldBookDefinition("global-test", entries = listOf(
            io.github.zvensmoluya.tavernplayer.content.WorldBookEntryDefinition("global-entry", content = "GLOBAL INSTRUCTION", constant = true)))))
        val presets = FixedPresetSource()
        val vm = ChatViewModel(repository(), PromptCompiler(), FakeGenerator { _, plan ->
            plans += plan
            flow { emit(GenerationEvent.TextDelta("reply")); emit(GenerationEvent.Finished("stop")) }
        }, presetSource = presets, projectionDispatcher = mainDispatcherRule.dispatcher, globalWorldBooks = { global })
        try {
            vm.updateInput("continue")
            vm.send()
            assertTrue(plans.single().messages.any { "GLOBAL INSTRUCTION" in it.content })
            presets.set(DemoConversationContent.preset.copy(name = "Other"))
            vm.regenerate()
            assertEquals(2, plans.size)
            assertTrue(plans.last().messages.any { "GLOBAL INSTRUCTION" in it.content })
            global = GlobalWorldBookSnapshot()
            vm.updateInput("again")
            vm.send()
            assertEquals(3, plans.size)
            assertFalse(plans.last().messages.any { "GLOBAL INSTRUCTION" in it.content })
            assertTrue(plans.first().messages.any { "GLOBAL INSTRUCTION" in it.content })
            assertFalse(vm.uiState.value.character.worldBooks.any { it.id == "global-test" })
        } finally { androidx.lifecycle.ViewModelStore().apply { put("test", vm); clear() } }
    }

    private fun counterCard() = DemoConversationContent.character.copy(
        description = "COUNTER={{incvar::probe}}",
        worldBooks = listOf(WorldBookDefinition("world", entries = listOf(
            WorldBookEntryDefinition(id = "cooling", constant = true, cooldown = 2, content = "COOLING_TEST"),
        ))),
    )

    @Test fun `retry after an empty attempt reuses player state without advancing prompt macros or cooldowns`() = runTest {
        for (failure in listOf("preflight", "offline", "rejected", "cancel", "reasoning", "blank")) {
            val plans = mutableListOf<GenerationPlan>()
            val vm = viewModel(FakeGenerator { connection, plan ->
                plans += plan
                flow {
                    if (plans.size == 1 && failure == "preflight") throw GatewayException.Network(IOException("offline"))
                    emit(GenerationEvent.RequestPrepared(preview(connection)))
                    if (plans.size == 1) when (failure) {
                        "offline" -> throw GatewayException.Network(IOException("offline"))
                        "rejected" -> throw GatewayException.Protocol("context_length_exceeded")
                        "cancel" -> awaitCancellation()
                        "reasoning" -> emit(GenerationEvent.ReasoningDelta("thought"))
                        "blank" -> emit(GenerationEvent.TextDelta("  "))
                    } else emit(GenerationEvent.TextDelta("ok"))
                    emit(GenerationEvent.Finished("stop"))
                }
            }, counterCard())
            vm.updateInput("continue {{incvar::player}}")
            vm.send()
            if (failure == "cancel") vm.cancel()
            assertTrue(failure, vm.uiState.value.retryAvailable)
            vm.retry()
            assertEquals(failure, 2, plans.size)
            assertTrue(failure, plans.all { plan -> plan.messages.any { "COOLING_TEST" in it.content } })
            assertEquals(failure, listOf(1, 1), plans.map { it.runtimeState.generationIndex })
            for (key in listOf("probe", "player")) {
                assertEquals(failure, listOf("1", "1"), plans.map { it.runtimeState.localVariables[key]?.text })
            }
            assertEquals("ok", vm.uiState.value.messages.last().message.content)
        }
    }

    @Test fun `saved partials consume only prompt state and failed swipes preserve the selected head`() = runTest {
        val root = Files.createTempDirectory("reply-checkpoint").toFile()
        try {
            ConversationRepository(root, PromptCompiler(), ioDispatcher = mainDispatcherRule.dispatcher).use { repo ->
                val saved = repo.create(counterCard(), DemoConversationContent.persona, DemoConversationContent.preset)
                val plans = mutableListOf<GenerationPlan>()
                val generator = FakeGenerator { connection, plan ->
                    plans += plan
                    flow {
                        emit(GenerationEvent.RequestPrepared(preview(connection)))
                        when (plans.size) {
                            1 -> throw GatewayException.Network(IOException("offline"))
                            2 -> {
                                emit(GenerationEvent.TextDelta("kept {{incvar::output}}"))
                                throw GatewayException.Network(IOException("interrupted"))
                            }
                            3 -> emit(GenerationEvent.TextDelta("replacement {{incvar::output}}"))
                            4 -> emit(GenerationEvent.TextDelta(" "))
                            else -> throw GatewayException.Network(IOException("offline"))
                        }
                        emit(GenerationEvent.Finished("stop"))
                    }
                }
                val vm = ChatViewModel(repository(), PromptCompiler(), generator, repo, FixedPresetSource(),
                    projectionDispatcher = mainDispatcherRule.dispatcher)
                vm.loadConversation(saved.id)
                vm.updateInput("go {{incvar::player}}")
                vm.send()
                val player = repo.open(saved.id)!!
                assertEquals(MessageRole.USER, player.turns.last().role)
                assertEquals(player.turns.last().selected.runtimeStateAfter, player.runtimeState)
                assertEquals("1", player.runtimeState.localVariables["player"]?.text)
                assertEquals(0, player.runtimeState.generationIndex)
                vm.retry()
                val partial = repo.open(saved.id)!!
                assertEquals(PersistedMessageStatus.PARTIAL, partial.turns.last().selected.status)
                assertEquals(plans.last().runtimeState, partial.runtimeState)
                assertNull(partial.runtimeState.localVariables["output"])
                vm.regenerate()
                assertEquals("1", repo.get(saved.id)!!.runtimeState.localVariables["output"]?.text)
                vm.previousVariant()
                repeat(2) {
                    vm.regenerate()
                    val restored = repo.open(saved.id)!!
                    assertEquals(2, restored.turns.last().variants.size)
                    assertEquals(partial.turns.last().selected.id, restored.turns.last().selected.id)
                    assertEquals(partial.runtimeState, restored.runtimeState)
                    assertFalse(vm.uiState.value.retryAvailable)
                }
                assertEquals(5, plans.size)
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun `tool-only failure keeps its result outside future prompts and requires explicit regeneration`() = runTest {
        val root = Files.createTempDirectory("tool-checkpoint").toFile()
        try {
            ConversationRepository(root, PromptCompiler(), ioDispatcher = mainDispatcherRule.dispatcher).use { repo ->
                val saved = repo.create(counterCard(), DemoConversationContent.persona, DemoConversationContent.preset)
                val plans = mutableListOf<GenerationPlan>()
                val generator = FakeGenerator { connection, plan ->
                    plans += plan
                    flow {
                        emit(GenerationEvent.RequestPrepared(preview(connection)))
                        when (plans.size) {
                            1 -> {
                                emit(GenerationEvent.ToolCalls(listOf(roll)))
                                emit(GenerationEvent.Finished("tool_calls"))
                            }
                            2 -> throw GatewayException.Network(IOException("offline"))
                            else -> {
                                emit(GenerationEvent.TextDelta("done"))
                                emit(GenerationEvent.Finished("stop"))
                            }
                        }
                    }
                }
                val vm = ChatViewModel(repository(), PromptCompiler(), generator, repo, FixedPresetSource(),
                    projectionDispatcher = mainDispatcherRule.dispatcher)
                vm.loadConversation(saved.id)
                vm.setDiceToolEnabled(true)
                vm.updateInput("roll")
                vm.send()
                val partial = repo.open(saved.id)!!
                val candidate = partial.turns.last().selected
                assertEquals(PersistedMessageStatus.PARTIAL, candidate.status)
                assertNotNull(candidate.generationPlan?.nativeToolCall)
                assertEquals(plans.first().runtimeState, partial.runtimeState)
                assertTrue(partial.promptMessages().none { it.id == candidate.message.id })
                assertFalse(vm.uiState.value.retryAvailable)
                vm.retry()
                assertEquals(2, plans.size)
                vm.setDiceToolEnabled(false)
                vm.regenerate()
                assertEquals(3, plans.size)
                assertEquals("done", vm.uiState.value.messages.last().message.content)
                assertEquals(1, plans.last().runtimeState.generationIndex)
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun `editing either role uses the same visible history as normal generation`() = runTest {
        val root = Files.createTempDirectory("visible-history").toFile()
        try {
            ConversationRepository(root, PromptCompiler(), ioDispatcher = mainDispatcherRule.dispatcher).use { repo ->
                for (mode in MessageEditMode.entries) {
                    val saved = repo.create(DemoConversationContent.character.copy(firstMessage = "VISIBLE"),
                        DemoConversationContent.persona, DemoConversationContent.preset)
                    val actor = BrowserActor("page", saved.turns.first().id, saved.turns.first().selected.id)
                    val args = kotlinx.serialization.json.Json.parseToJsonElement(
                        """{"messages":[{"role":"assistant","message":"HIDDEN","is_hidden":true}]}"""
                    ).jsonObject
                    repo.save(BrowserConversation.apply(saved, actor, "messages.create", args))
                    val plans = mutableListOf<GenerationPlan>()
                    val generator = FakeGenerator { _, plan ->
                        plans += plan
                        flow {
                            emit(GenerationEvent.TextDelta("ok"))
                            emit(GenerationEvent.Finished("stop"))
                        }
                    }
                    val vm = ChatViewModel(repository(), PromptCompiler(), generator, repo, FixedPresetSource(),
                        projectionDispatcher = mainDispatcherRule.dispatcher)
                    vm.loadConversation(saved.id)
                    vm.updateInput("read-{{lastCharMessage}}")
                    vm.send()
                    assertTrue(plans.single().messages.any { "read-VISIBLE" in it.content })
                    vm.editMessage(vm.uiState.value.messages.last().message.id, "reply-{{lastCharMessage}}", mode)
                    assertEquals(mode.name, "reply-VISIBLE", vm.uiState.value.messages.last().message.content)
                    val player = vm.uiState.value.messages.last { it.message.role == MessageRole.USER }
                    vm.editMessage(player.message.id, "edit-{{lastCharMessage}}", mode)
                    val current = repo.get(vm.uiState.value.conversationId!!)!!
                    assertTrue(current.turns.any { it.selected.browserHidden && it.selected.message.content == "HIDDEN" })
                    assertEquals("edit-VISIBLE", current.turns.last { it.role == MessageRole.USER }.selected.message.content)
                    if (mode == MessageEditMode.TEXT_ONLY) assertEquals(1, plans.size) else {
                        assertEquals(2, plans.size)
                        assertTrue(plans.last().messages.any { "edit-VISIBLE" in it.content })
                    }
                    assertTrue(plans.all { plan -> plan.messages.none { "HIDDEN" in it.content } })
                }
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun `regenerate and rewrite without a saved checkpoint start at the player browser head`() = runTest {
        val root = Files.createTempDirectory("regenerate-prefix").toFile()
        try {
            ConversationRepository(root, PromptCompiler(), ioDispatcher = mainDispatcherRule.dispatcher).use { repo ->
                val saved = repo.create(DemoConversationContent.character.copy(description = "from-{{getvar::origin}}"),
                    DemoConversationContent.persona, DemoConversationContent.preset)
                fun state(origin: String) = ConversationRuntimeState(localVariables = mapOf("origin" to MacroValue(origin)))
                val player = MessageVariant("player", ConversationMessage("user", MessageRole.USER, "go", "U"),
                    runtimeStateAfter = state("old"), browserHead = state("before"))
                val future = MessageVariant("future", ConversationMessage("answer", MessageRole.ASSISTANT, "draft", "A"),
                    runtimeStateAfter = state("discarded"))
                repo.save(saved.copy(runtimeState = future.runtimeStateAfter!!, turns = saved.turns + listOf(
                    ConversationTurn("one", MessageRole.USER, listOf(player)),
                    ConversationTurn("two", MessageRole.ASSISTANT, listOf(future)),
                )))
                val plans = mutableListOf<GenerationPlan>()
                val generator = FakeGenerator { _, plan ->
                    plans += plan
                    flow {
                        emit(GenerationEvent.TextDelta("answer"))
                        emit(GenerationEvent.Finished("stop"))
                    }
                }
                val vm = ChatViewModel(repository(), PromptCompiler(), generator, repo, FixedPresetSource(),
                    projectionDispatcher = mainDispatcherRule.dispatcher)
                vm.loadConversation(saved.id)
                vm.regenerate()
                vm.previousVariant()
                vm.rewrite("answer", "rewrite")
                assertEquals(2, plans.size)
                assertTrue(plans.all { plan -> plan.messages.any { "from-before" in it.content } })
                assertEquals("before", repo.get(saved.id)!!.runtimeState.localVariables["origin"]?.text)
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun `failed and empty quiet generations leave the saved chat head untouched`() = runTest {
        val root = Files.createTempDirectory("quiet-checkpoint").toFile()
        try {
            ConversationRepository(root, PromptCompiler(), ioDispatcher = mainDispatcherRule.dispatcher).use { repo ->
                val saved = repo.create(counterCard(), DemoConversationContent.persona, DemoConversationContent.preset)
                val plans = mutableListOf<GenerationPlan>()
                val generator = FakeGenerator { connection, plan ->
                    plans += plan
                    flow {
                        emit(GenerationEvent.RequestPrepared(preview(connection)))
                        when (plans.size) {
                            1 -> throw GatewayException.Network(IOException("offline"))
                            2 -> emit(GenerationEvent.TextDelta(" "))
                            else -> emit(GenerationEvent.TextDelta("ok"))
                        }
                        emit(GenerationEvent.Finished("stop"))
                    }
                }
                val vm = ChatViewModel(repository(), PromptCompiler(), generator, repo, FixedPresetSource(),
                    projectionDispatcher = mainDispatcherRule.dispatcher)
                vm.loadConversation(saved.id)
                awaitBrowserConversation(vm, saved.id)
                suspend fun generate() = vm.invokeBrowser(BrowserActor("script"),
                    vm.uiState.value.browserSnapshot.getValue("revision").jsonPrimitive.content, "generation.generate",
                    JsonObject(mapOf("user_input" to JsonPrimitive("ask"))))
                assertTrue(runCatching { generate() }.exceptionOrNull() is GatewayException.Network)
                assertEquals(saved.runtimeState, repo.get(saved.id)!!.runtimeState)
                generate()
                assertEquals(saved.runtimeState, repo.get(saved.id)!!.runtimeState)
                assertEquals(JsonPrimitive("ok"), generate()["value"])
                val result = repo.get(saved.id)!!
                assertEquals(3, plans.size)
                assertTrue(plans.all { plan -> plan.messages.any { "COOLING_TEST" in it.content } })
                assertEquals(plans.last().runtimeState, result.runtimeState)
                assertEquals(result.runtimeState, result.turns.last().selected.nativeHead())
                assertEquals(saved.turns.size, result.turns.size)
            }
        } finally { root.deleteRecursively() }
    }

    private fun viewModel(
        generator: ConversationGenerator,
        character: CharacterAsset = DemoConversationContent.character,
        replies: ReplyTracker = ReplyTracker(),
    ): ChatViewModel {
        var id = 0
        return ChatViewModel(
            repository = repository(),
            compiler = PromptCompiler(),
            generator = generator,
            presetSource = FixedPresetSource(),
            characterAsset = character,
            idGenerator = { "message-${id++}" },
            replies = replies,
            projectionDispatcher = mainDispatcherRule.dispatcher,
        )
    }

    private class FixedPresetSource(initial: PresetAsset = DemoConversationContent.preset) : ActivePresetSource {
        private val state = MutableStateFlow(initial)
        override val activePreset = state

        fun set(preset: PresetAsset) {
            state.value = preset
        }
    }

    private fun repository(connection: StoredConnection = connection()): ConnectionRepository {
        return ConnectionRepository(
            stateStore = FakeStateStore(GatewayAppState(connections = listOf(connection), recentConnectionId = connection.id)),
            credentialStore = FakeCredentialStore(),
            catalogLoader = { ModelCatalog(emptyList(), truncated = false) },
        )
    }

    private fun connection() = StoredConnection(
        id = "connection",
        name = "Test",
        templateId = "test",
        protocol = ModelProtocol.OPENAI_CHAT_COMPLETIONS,
        apiAddress = "https://example.com/v1",
        streamEndpoint = "https://example.com/v1/chat/completions",
        catalogEndpoint = null,
        authScheme = AuthScheme.NONE,
        credentialRef = null,
        approvedOrigins = emptySet(),
        selectedModel = "model",
        modelCache = ModelCache(),
    )

    private fun preview(connection: StoredConnection) = ProviderRequestPreview(
        protocol = connection.protocol,
        model = connection.selectedModel,
        systemInstruction = null,
        messages = listOf(ProviderPreviewMessage("user", "hello")),
        maxOutputTokens = 512,
        store = false,
        usesHostedState = false,
        assistantPrefillApplied = false,
    )
}

private class FakeGenerator(
    private val block: (StoredConnection, GenerationPlan) -> Flow<GenerationEvent>,
) : ConversationGenerator {
    var calls: Int = 0
        private set

    override fun stream(connection: StoredConnection, plan: GenerationPlan): Flow<GenerationEvent> {
        calls += 1
        return block(connection, plan)
    }
}

private class FakeStateStore(initial: GatewayAppState) : ConnectionStateStore {
    private val mutable = MutableStateFlow(initial)
    override val state: Flow<GatewayAppState> = mutable

    override suspend fun update(transform: (GatewayAppState) -> GatewayAppState) {
        mutable.value = transform(mutable.value)
    }
}

private class FakeCredentialStore : CredentialStore {
    override suspend fun put(credentialId: String, secret: String) = Unit
    override suspend fun getOrNull(credentialId: String): String? = null
    override suspend fun delete(credentialId: String) = Unit
    override suspend fun contains(credentialId: String): Boolean = false
}
