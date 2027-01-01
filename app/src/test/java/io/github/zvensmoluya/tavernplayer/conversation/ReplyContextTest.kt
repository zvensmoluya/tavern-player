package io.github.zvensmoluya.tavernplayer.conversation

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.zvensmoluya.tavernplayer.conversation.storage.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import java.util.zip.DeflaterOutputStream
import java.util.zip.InflaterInputStream
import java.io.ByteArrayOutputStream
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.UUID

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class ReplyContextTest {
    @get:Rule val folder = TemporaryFolder()
    private val root by lazy { folder.newFolder() }
    private fun open() = ConversationRepository(root, PromptCompiler(), context = ApplicationProvider.getApplicationContext())
    private suspend fun create(repo: ConversationRepository) = repo.create(
        DemoConversationContent.character.copy(firstMessage = "", alternateFirstMessages = emptyList()), DemoConversationContent.persona, DemoConversationContent.preset)

    private fun plan(history: List<PreparedMessage>): GenerationPlan {
        val prefix = PreparedMessage(MessageRole.SYSTEM, "世界设定", PromptOrigin("world-book", listOf("book")))
        val messages = listOf(prefix) + history
        return GenerationPlan(messages, 16, "", "preset", "demo",
            diagnostics = listOf(CompilationDiagnostic(DiagnosticSeverity.WARNING, "SAMPLE", "test")),
            trace = history.mapIndexed { i, m ->
                CompilationTraceEntry("chat-history", m.origin.sourceIds, "projected depth=${history.lastIndex - i}", m.role, m.content)
            } + messages.map { CompilationTraceEntry("final-message", it.origin.sourceIds, "sent", it.role, it.content) } +
                CompilationTraceEntry("post", emptyList(), "changed", MessageRole.USER, "独立文本"),
            sentPassages = messages.map { ContextPassage(it.role.name, it.content) } + ContextPassage("request", "仅发送版"),
            contextNotes = listOf(ContextPassage("notes", "未触发")))
    }

    private fun history(n: Int) = List(n) { i ->
        PreparedMessage(if (i % 2 == 0) MessageRole.USER else MessageRole.ASSISTANT,
            "第${i}条 " + "多字节正文。".repeat(30), PromptOrigin("chat-history", listOf(UUID.randomUUID().toString())),
            authorName = "A", reasoning = if (i % 9 == 1) listOf(ReasoningBlock("思考", "signature")) else emptyList())
    }

    private fun turn(id: String, plan: GenerationPlan) = ConversationTurn(id, MessageRole.ASSISTANT,
        listOf(MessageVariant(id, ConversationMessage(id, MessageRole.ASSISTANT, "answer", "A"), generationPlan = plan)))

    private fun GenerationPlan.persisted() = copy(trace = emptyList(), diagnostics = emptyList())

    @Test fun sentTextUsesOnlyExactMatchesWithinTheRequestAndStillReadsLiteralArchives() = runBlocking(Dispatchers.IO) {
        val first = plan(history(3))
        val text = first.messages[1].content
        val plan = first.copy(sentPassages = listOf(
            ContextPassage("one", text), ContextPassage("two", text), ContextPassage("changed", text + " "),
            ContextPassage("empty", ""), ContextPassage("different", "独立段落")))
        open().use { repo ->
            val start = create(repo)
            repo.save(start.copy(turns = listOf(turn("v", plan))), start)
            val dao = repo.store.dao
            val part = dao.planParts("v").single()
            val bytes = dao.blobSlice(part.content, 0, 256 * 1024)!!.bytes
            val packed = Json.parseToJsonElement(InflaterInputStream(bytes.inputStream()).use {
                it.readBytes().decodeToString()
            }).jsonObject
            val sent = packed.getValue("sent").jsonArray
            assertEquals(listOf(1, 1, null, null, null), sent.map { it.jsonObject["index"]?.jsonPrimitive?.int })
            assertTrue(sent.take(2).none { "text" in it.jsonObject })
            assertEquals(plan.persisted(), repo.readPlan("v"))

            // The 0.2.0 representation stored every sent passage literally.
            val legacy = JsonObject(packed + ("sent" to Json.encodeToJsonElement(plan.sentPassages)))
            val output = ByteArrayOutputStream()
            DeflaterOutputStream(output).use { it.write(legacy.toString().encodeToByteArray()) }
            val old = output.toByteArray()
            val key = "reply:" + RoomConversationStore.sha256(old)
            dao.put(BlobRow(key, old))
            dao.put(part.copy(content = key))
        }
        open().use { repo -> assertEquals(plan.persisted(), repo.readPlan("v")) }
    }

    @Test fun idleSweepsSkipActiveStreamsAndRememberTheLastScanAcrossRestarts() = runBlocking(Dispatchers.IO) {
        var timestamp = 100_000_000L
        fun timed() = ConversationRepository(root, PromptCompiler(), now = { timestamp })
        timed().use { repo ->
            create(repo)
            repo.collectUnusedBlobs(onlyIfDue = true)
            repo.store.dao.put(BlobRow("orphan", byteArrayOf(1)))
        }
        timed().use { repo ->
            val dao = repo.store.dao
            assertEquals(0, repo.collectUnusedBlobs(onlyIfDue = true))
            assertNotNull(dao.blobSlice("orphan", 0, 1))
            timestamp += 3_600_000L
            val start = create(repo)
            val saved = repo.save(start.copy(turns = listOf(turn("v", plan(history(1))))), start)
            repo.startStream("stream", saved, "v", StreamContext("stream", DemoConversationContent.preset.snapshot(),
                "model", "2026-09-15T00:00:00Z", "UTC"))
            assertEquals(0, repo.collectUnusedBlobs(onlyIfDue = true))
            repo.save(saved, saved, finishStream = "stream")
            assertTrue(repo.collectUnusedBlobs(onlyIfDue = true) > 0)
            assertNull(dao.blobSlice("orphan", 0, 1))
            dao.put(BlobRow("orphan", byteArrayOf(1)))
            timestamp -= 1000
            assertEquals(1, repo.collectUnusedBlobs(onlyIfDue = true))
        }
    }

    @Test fun latestCandidatesSurviveReopenAndBranchIndependently() = runBlocking(Dispatchers.IO) {
        val a = plan(history(3)).copy(runtimeState = ConversationRuntimeState(generationIndex = 7),
            activatedWorldBookEntries = listOf("book"),
            worldBookInjections = mapOf("book" to mapOf("entry" to WorldBookInjectionStatus.INCLUDED)))
        val b = plan(history(5))
        val id = open().use { repo ->
            val start = create(repo)
            val reply = turn("a", a).copy(variants = listOf(turn("a", a).selected, turn("b", b).selected))
            val saved = repo.save(start.copy(turns = listOf(reply)), start)
            assertEquals(a.persisted(), saved.turns.single().selected.generationPlan)
            saved.id
        }
        open().use { repo ->
            val saved = repo.get(id)!!
            assertEquals(listOf(a.persisted(), b.persisted()), saved.turns.single().variants.map { it.generationPlan })
            val child = saved.copy(id = "branch", turns = listOf(turn("c", a.persisted())))
            repo.fork(saved, child, 0, false, "")
            val next = repo.save(saved.copy(turns = saved.turns + turn("d", plan(history(7)))), saved)
            assertEquals(listOf(a.summary(), b.summary()), next.turns.first().variants.map { it.generationPlan })
            repo.collectUnusedBlobs()
            assertEquals(a.persisted(), repo.readPlan("c"))
            assertEquals(a.summary(), repo.readPlan("a"))
            assertEquals(b.summary(), repo.readPlan("b"))
            assertTrue(repo.store.dao.planParts("a").isEmpty())
            val rewind = repo.save(next.copy(turns = next.turns.take(1)), next)
            assertEquals(a.summary(), repo.get(rewind.id)!!.turns.single().selected.generationPlan)
        }
    }

    @Test fun pendingReplyOnlyExpiresPreviousDetailsOnCommit() = runBlocking(Dispatchers.IO) {
        open().use { repo ->
            val start = create(repo)
            val plan = plan(history(2))
            val previous = repo.save(start.copy(turns = listOf(turn("a", plan))), start)
            val next = turn("b", plan(history(4)))
            val pending = next.copy(variants = listOf(next.selected.copy(status = PersistedMessageStatus.STREAMING)))
            val streaming = repo.save(previous.copy(turns = previous.turns + pending), previous)
            repo.startStream("stream", streaming, "b", StreamContext("stream", DemoConversationContent.preset.snapshot(),
                "model", "2026-09-15T00:00:00Z", "UTC"))
            repo.retireOldContexts()
            assertEquals(plan.persisted(), repo.readPlan("a"))
            repo.store.beforeCommit = { throw IOException("disk full") }
            try {
                repo.save(streaming.copy(turns = previous.turns + next), streaming, finishStream = "stream")
                fail("Expected write to fail")
            } catch (_: IOException) {
            } finally {
                repo.store.beforeCommit = null
            }
            assertEquals(plan.persisted(), repo.readPlan("a"))
            assertNotNull(repo.store.dao.stream("stream"))
            val cancelled = repo.save(streaming.copy(turns = previous.turns), streaming, finishStream = "stream")
            assertEquals(plan.persisted(), repo.readPlan("a"))
            repo.save(cancelled.copy(turns = cancelled.turns + next), cancelled)
            assertEquals(plan.summary(), repo.readPlan("a"))
        }
    }

    @Test fun cleanupCanRetryAndReadTheLastLegacyPage() = runBlocking(Dispatchers.IO) {
        open().use { repo ->
            val start = create(repo)
            val p = plan(history(4))
            val dao = repo.store.dao
            repo.save(start.copy(turns = listOf(turn("old", p), turn("last", p))), start)
            val bytes = Json.encodeToString(p.messages).encodeToByteArray()
            val output = ByteArrayOutputStream()
            DeflaterOutputStream(output).use { it.write(bytes) }
            val page = output.toByteArray()
            val key = "page2:" + RoomConversationStore.sha256(page)
            dao.put(BlobRow(key, page))
            dao.put(dao.plan("last")!!.copy(id = "old"))
            for (id in listOf("last", "old")) {
                dao.clearDetails(id)
                dao.put(PlanPartRow(id, "messages-v2", 0, bytes.size.toString(), key))
                for (kind in listOf("trace", "trace-v2", "diagnostic"))
                    dao.put(PlanPartRow(id, kind, 0, "{}", key))
            }
            repo.store.beforeCommit = { throw IOException("interrupted") }
            try {
                repo.retireOldContexts()
                fail("Expected cleanup to fail")
            } catch (_: IOException) {
            } finally {
                repo.store.beforeCommit = null
            }
            assertEquals(4, dao.planParts("old").size)
            assertNull(dao.imported(LATEST_CONTEXT_MARKER))
            val parent = repo.get(start.id)!!
            assertTrue(parent.turns.first().selected.generationPlan!!.summaryOnly)
            val child = parent.copy(id = "during-upgrade", turns = listOf(turn("fork", p.summary())))
            repo.fork(parent, child, 0, false, "")
            assertEquals(p.summary(), repo.readPlan("fork"))
            assertTrue(dao.planParts("fork").isEmpty())
            repo.retireOldContexts()
            repo.retireOldContexts()
            assertNotNull(dao.imported(LATEST_CONTEXT_MARKER))
            assertEquals(p.summary(), repo.readPlan("old"))
            assertTrue(dao.planParts("old").isEmpty())
            assertEquals("messages-v2", dao.planParts("last").single().kind)
            assertEquals(p.messages, repo.readPlan("last")!!.messages)
        }
    }

    @Test fun thousandMessagesLeaveOneRequest() = runBlocking(Dispatchers.IO) {
        val id = open().use { repo ->
            var saved = create(repo)
            val messages = history(1000)
            for (i in 1..500) {
                val user = ConversationTurn("u$i", MessageRole.USER, listOf(MessageVariant("u$i",
                    ConversationMessage("u$i", MessageRole.USER, messages[2*i-2].content, "user"))))
                val reply = turn("a$i", plan(messages.take(2*i-1)))
                saved = repo.save(saved.copy(turns = saved.turns + user + reply), saved)
            }
            val db = repo.store.database.openHelper.writableDatabase
            for (query in listOf("SELECT count(*) FROM generation_part",
                "SELECT count(*) FROM content_blob WHERE id GLOB 'reply:*'")) {
                db.query(query).use { assertTrue(it.moveToFirst()); assertEquals(1, it.getInt(0)) }
            }
            saved.id
        }
        open().use { repo ->
            val saved = repo.get(id)!!
            assertEquals(1000, saved.turns.size)
            assertEquals(499, saved.turns.count { it.selected.generationPlan?.summaryOnly == true })
            assertEquals(1000, saved.turns.last().selected.generationPlan!!.messages.size)
        }
    }
}
