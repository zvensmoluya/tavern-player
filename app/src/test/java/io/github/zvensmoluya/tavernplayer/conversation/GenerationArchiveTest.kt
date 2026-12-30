package io.github.zvensmoluya.tavernplayer.conversation

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.zvensmoluya.tavernplayer.conversation.storage.*
import io.github.zvensmoluya.tavernplayer.content.PresetToolResult
import io.github.zvensmoluya.tavernplayer.content.SPresetMessageInjection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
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
class GenerationArchiveTest {
    @get:Rule val folder = TemporaryFolder()
    private val root by lazy { folder.newFolder() }
    private fun open() = ConversationRepository(root, PromptCompiler(), context = ApplicationProvider.getApplicationContext())
    private suspend fun create(repo: ConversationRepository) = repo.create(
        DemoConversationContent.character, DemoConversationContent.persona, DemoConversationContent.preset)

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

    @Test fun longPlansSharePagesAndKeepTheirOwnExactDetailsAcrossEditsAndBranches() = runBlocking(Dispatchers.IO) {
        val history = history(1000)
        val prior = plan(history.take(998))
        val next = plan(history)
        val firstId = open().use { repo ->
            val initial = create(repo)
            val old = turn("first", prior)
            val recent = turn("second", next)
            val pending = repo.save(initial.copy(turns = listOf(old, recent)), initial)
            val dao = repo.store.dao
            val parts = dao.planParts("second")
            val details = parts.count { it.kind in setOf(GenerationArchive.MESSAGES, GenerationArchive.TRACE, GenerationArchive.SENT) }
            println("1000 history messages, rows per request: legacy=${next.trace.size + next.messages.size + next.sentPassages.size}, packed=$details")
            assertTrue(parts.size < 100)
            val reused = dao.planParts("first").map { it.content }.toSet()
            assertTrue(parts.count { it.kind == GenerationArchive.MESSAGES && it.content in reused } >= 15)
            assertEquals(next, repo.readPlan("second"))
            val context = StreamContext("stream", DemoConversationContent.preset.snapshot(), "model", "2026-09-15T00:00:00Z", "UTC")
            repo.startStream("stream", pending, "second", context)
            assertEquals(CompactionResult.BUSY, repo.compactStorage { _, _ -> })
            val saved = repo.save(pending, pending, finishStream = "stream")
            assertEquals("first", saved.turns.first().selected.generationPlan!!.deferredPartsVariantId)
            assertSame(next, saved.turns.last().selected.generationPlan)
            val child = saved.copy(id = "branch", turns = listOf(turn("copy", saved.turns.first().selected.generationPlan!!)))
            repo.fork(saved, child, 0, false, "")
            val edited = recent.copy(variants = listOf(recent.selected.copy(generationPlan = next.copy(
                messages = next.messages.dropLast(1), sentPassages = next.sentPassages))))
            repo.save(saved.copy(turns = listOf(edited)), saved)
            repo.collectUnusedBlobs()
            assertEquals(prior, repo.readPlan("copy"))
            assertEquals(next.copy(messages = next.messages.dropLast(1)), repo.readPlan("second"))
            saved.id
        }
        open().use { repo ->
            assertEquals(prior, repo.readPlan("copy"))
            assertEquals(next.sentPassages, repo.open(firstId)!!.turns.single().selected.generationPlan!!.sentPassages)
        }
    }

    @Test fun appendedChatKeepsOneLoadedPlanAndReopensOlderRequests() = runBlocking(Dispatchers.IO) {
        val history = history(1000)
        val session = StreamContext("stream", DemoConversationContent.preset.snapshot(), "model", "2026-09-15T00:00:00Z", "UTC")
        val recordId = open().use { repo ->
            var saved = repo.create(DemoConversationContent.character.copy(firstMessage = ""),
                DemoConversationContent.persona, DemoConversationContent.preset)
            val baseline = repo.storageUsage().database
            var legacyParts = 0
            var packedParts = 0
            for (n in 2..history.size step 2) {
                val request = plan(history.take(n - 1))
                val id = "assistant-$n"
                val user = ConversationTurn("user-$n", MessageRole.USER, listOf(MessageVariant("user-$n",
                    ConversationMessage("user-$n", MessageRole.USER, history[n - 2].content, "Reader"))))
                val reply = ConversationTurn(id, MessageRole.ASSISTANT, listOf(MessageVariant(id,
                    ConversationMessage(id, MessageRole.ASSISTANT, history[n - 1].content, "Guide"), generationPlan = request)))
                val start = System.nanoTime()
                val pending = repo.save(saved.copy(turns = saved.turns + user + reply), saved)
                repo.startStream("stream", pending, id, session)
                saved = repo.save(pending, pending, finishStream = "stream")
                legacyParts += request.messages.size + request.trace.size + request.sentPassages.size
                packedParts += repo.store.dao.planParts(id).count {
                    it.kind in setOf(GenerationArchive.MESSAGES, GenerationArchive.TRACE, GenerationArchive.SENT)
                }
                if (n in listOf(100, 500, 1000)) {
                    val loaded = saved.turns.count { it.selected.generationPlan?.messages?.isNotEmpty() == true }
                    assertEquals(1, loaded)
                    val writeMillis = (System.nanoTime() - start) / 1_000_000
                    val growth = repo.storageUsage().database - baseline
                    println("archive $n messages: legacyParts=$legacyParts packedParts=$packedParts growth=$growth saveMs=$writeMillis")
                }
            }
            assertTrue(packedParts < legacyParts / 20)
            saved.id
        }
        open().use { repo ->
            val opened = repo.openForPlay(recordId, DemoConversationContent.preset, null)!!
            assertEquals(1000, opened.record.turns.size)
            for (n in listOf(2, 100, 500, 1000)) {
                val start = System.nanoTime()
                val loaded = repo.readPlan("assistant-$n")
                println("archive $n messages: readMs=${(System.nanoTime() - start) / 1_000_000}")
                assertEquals(plan(history.take(n - 1)), loaded)
            }
        }
    }

    private fun writeLegacy(store: RoomConversationStore, id: String, plan: GenerationPlan) = store.transaction {
        val dao = store.dao
        val json = Json { encodeDefaults = true }
        fun write(kind: String, index: Int, meta: String, text: String) {
            val bytes = text.encodeToByteArray()
            val hash = "v1:" + RoomConversationStore.sha256(bytes)
            dao.put(BlobRow(hash, bytes))
            dao.put(PlanPartRow(id, kind, index, meta, hash))
        }
        listOf(GenerationArchive.MESSAGES, GenerationArchive.TRACE, GenerationArchive.SENT, GenerationArchive.STRUCTURE).forEach { dao.deletePlanParts(id, it) }
        plan.messages.forEachIndexed { i, m ->
            m.injection?.let { write("injection", i, "{}", json.encodeToString(it)) }
            val meta = json.encodeToJsonElement(m.copy(content = "", injection = null)).jsonObject - "content"
            write("message", i, JsonObject(meta).toString(), m.content)
        }
        if (plan.sentStructure.isNotEmpty()) write("sent-structure", 0, "{}", json.encodeToString(plan.sentStructure))
        plan.sentPassages.forEachIndexed { i, row -> write("sent", i, row.title, row.text) }
        plan.trace.forEachIndexed { i, row -> write("trace", i, "{}", json.encodeToString(row)) }
    }

    @Test fun damagedLegacyTextCannotBeReplacedWithAValidArchive() = runBlocking(Dispatchers.IO) {
        open().use { repo ->
            val initial = create(repo)
            val plan = plan(history(3))
            repo.save(initial.copy(turns = listOf(turn("v1", plan))), initial)
            writeLegacy(repo.store, "v1", plan)
            val original = repo.store.dao.planParts("v1")
            val key = original.first { it.kind == "message" }.content
            repo.store.database.openHelper.writableDatabase.execSQL(
                "UPDATE content_blob SET bytes = ? WHERE id = ?", arrayOf("changed".encodeToByteArray(), key))
            try {
                repo.compactStorage { _, _ -> }
                fail("Corrupt legacy text must not replace the original snapshot")
            } catch (_: InvalidArchiveException) {}
            assertEquals(original, repo.store.dao.planParts("v1"))
        }
    }

    @Test fun legacyCompactionVerifiesEachSnapshotRollsBackAndReclaimsSpace() = runBlocking(Dispatchers.IO) {
        val sample = history(256)
        val result = buildJsonObject { put("messages", "历史".repeat(7000)) }
        val wrapped = sample.first().copy(injection = SPresetMessageInjection(reasoning = "多字节".repeat(2500),
            toolResults = listOf(PresetToolResult("id", "read_context", result))))
        val plan = plan(sample + wrapped).copy(sentStructure = listOf(
            ContextPassage("结果", result.toString()), ContextPassage("明细", "其他正文")))
        val first = open().use { repo ->
            val initial = create(repo)
            val record = repo.save(initial.copy(turns = listOf(turn("v1", plan), turn("v2", plan))), initial)
            writeLegacy(repo.store, "v1", plan)
            writeLegacy(repo.store, "v2", plan)
            assertEquals(plan, repo.readPlan("v1"))
            val legacy = repo.store.dao.planParts("v1").size
            repo.collectUnusedBlobs()
            var attempts = 0
            repo.store.beforeCommit = { if (++attempts == 2) throw IOException("simulated write failure") }
            try { repo.compactStorage { _, _ -> }; fail("Expected rollback") } catch (_: IOException) {}
            repo.store.beforeCommit = null
            assertEquals(listOf("v2"), repo.store.dao.legacyPlans())
            assertTrue(repo.store.dao.planParts("v1").size < legacy / 10)
            assertEquals(legacy, repo.store.dao.planParts("v2").size)
            val structurePage = repo.store.dao.planParts("v1").single { it.kind == GenerationArchive.STRUCTURE }
            assertTrue(structurePage.metadata.toInt() < 512)
            assertEquals(record, repo.get(record.id))
            record
        }
        open().use { repo ->
            val before = repo.storageUsage().database
            assertEquals(CompactionResult.DONE, repo.compactStorage { _, _ -> })
            val after = repo.storageUsage().database
            println("archive fixture bytes: before=$before after=$after")
            assertTrue("before=$before after=$after", after < before)
            assertTrue(repo.store.dao.legacyPlans().isEmpty())
            assertEquals(first, repo.get(first.id))
            assertEquals(CompactionResult.DONE, repo.compactStorage { _, _ -> })
        }
        open().use { repo -> assertEquals(first, repo.get(first.id)) }
    }
}
