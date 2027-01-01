package io.github.zvensmoluya.tavernplayer.conversation

import android.content.Context
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.zvensmoluya.tavernplayer.conversation.storage.ConversationDatabase
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class RoomConversationReadTest {
    @get:Rule val folder = TemporaryFolder()
    private val root by lazy { folder.newFolder() }
    private val queries = ConcurrentLinkedQueue<Pair<String, List<Any?>>>()
    private fun open(): ConversationRepository {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val file = File(root, "tavern/conversation.db").also { it.parentFile!!.mkdirs() }
        val database = Room.databaseBuilder(context, ConversationDatabase::class.java, file.absolutePath)
            .setQueryCallback(RoomDatabase.QueryCallback { sql, args ->
                if (sql.trimStart().startsWith("SELECT", ignoreCase = true)) queries.add(sql to args.toList())
            }, Executor { it.run() }).build()
        return ConversationRepository(root, PromptCompiler(), context = context, databaseOverride = database)
    }

    private suspend fun save(turns: List<ConversationTurn>) = ConversationRepository(root, PromptCompiler()).use { repo ->
        val start = repo.create(DemoConversationContent.character, DemoConversationContent.persona, DemoConversationContent.preset)
        repo.save(start.copy(turns = turns), start)
    }

    @Test fun openAndPageBatchCandidatesWithoutLoadingRequestBodies() = runBlocking(Dispatchers.IO) {
        val saved = save(List(200) { i ->
            val role = if (i % 2 == 0) MessageRole.USER else MessageRole.ASSISTANT
            val before = ConversationRuntimeState(generationIndex = i)
            val after = before.copy(generationIndex = i + 1)
            val variants = List(if (role == MessageRole.USER) 1 else 2) { j ->
                // Candidate IDs deliberately sort in reverse selection order.
                val id = "v-$i-${1-j}"
                val message = ConversationMessage("m-$id", role, "正文-$id", "Reader",
                    sourceText = "source-$id", stateConfirmation = "ok-$id",
                    reasoning = listOf(ReasoningBlock("thought-$id", "sig-$id")))
                val plan = if (role == MessageRole.USER) null else GenerationPlan(
                    listOf(PreparedMessage(role, "prompt-$id", PromptOrigin("test", listOf(id)))),
                    42, "", "p", "preset", diagnostics = emptyList(), trace = emptyList(), runtimeState = after)
                val operations = if (i % 20 == 1) listOf("b", "a").map { suffix ->
                    NativeOperationRecord("$id-$suffix", "rev", "hash", "surface", "handler",
                        buildJsonObject {}, emptyMap(), NativeOperationStatus.COMPLETE)
                } else emptyList()
                MessageVariant(id, message, generationPlan = plan, nativeOperations = operations,
                    runtimeStateBefore = before, runtimeStateAfter = after, projectionRuntimeStateBefore = before,
                    browserHead = if (j == 1) after else null)
            }
            ConversationTurn("t-$i", role, variants, variants.lastIndex)
        })
        open().use { repo ->
            assertEquals(saved, repo.get(saved.id))
            queries.clear()
            val opened = repo.openForPlay(saved.id, DemoConversationContent.preset, null)!!.record
            val latest = saved.turns.last()
            val deferred = latest.copy(variants = latest.variants.map {
                it.copy(generationPlan = it.generationPlan!!.copy(messages = emptyList(), deferredPartsVariantId = it.id))
            })
            assertEquals(saved.copy(turns = saved.turns.dropLast(1) + deferred), opened)
            assertSame(opened.turns[127].selected.runtimeStateAfter, opened.turns[128].selected.runtimeStateBefore)
            assertSame(opened.turns.last().selected.runtimeStateAfter, opened.turns.last().selected.browserHead)
            assertFalse(queries.any { "generation_part" in it.first })
            assertTrue("Expected batch reads, got ${queries.size} queries", queries.size in 1..80)

            queries.clear()
            val page = repo.readMessages(saved.id, before = 179, limit = 50)
            val expected = saved.turns.subList(129, 179).map { turn ->
                turn.copy(variants = turn.variants.map { it.copy(generationPlan = null) })
            }
            assertEquals(expected, page)
            assertTrue("Expected bounded page reads, got ${queries.size} queries", queries.size in 1..24)
            assertFalse(queries.any { "FROM generation" in it.first })
            assertTrue(repo.readMessages(saved.id, before = 0).isEmpty())
        }
    }

    @Test fun oneTurnWithManyAlternativesKeepsOrderAndSlicesLargeMultibyteText() = runBlocking(Dispatchers.IO) {
        val large = "汉字🙂".repeat(220_000)
        val candidates = List(1001) { i ->
            val content = when (i) {
                0, 1000 -> large
                in 1..4 -> "文".repeat(50_000) + i
                else -> "正文-$i"
            }
            MessageVariant("v-$i", ConversationMessage("m-$i", MessageRole.ASSISTANT, content, "A"))
        }
        val saved = save(listOf(ConversationTurn("t", MessageRole.ASSISTANT, candidates, 1000)))
        open().use { repo ->
            val largeId = repo.store.dao.variant("v-0")!!.canonical
            val mediumIds = (1..4).map { repo.store.dao.variant("v-$it")!!.canonical }
            queries.clear()
            val turn = repo.readMessages(saved.id, limit = 1).single()
            assertEquals(saved.turns.single(), turn)
            assertSame(turn.variants.first().message.content, turn.selected.message.sourceText)
            assertTrue(queries.all { it.second.size < 999 })
            val slices = queries.filter { "substr(bytes" in it.first && largeId in it.second }
            assertEquals(9, slices.size)
            val batches = queries.filter { "SELECT * FROM content_blob" in it.first }.map { it.second }
            assertTrue(batches.none { largeId in it })
            // Each medium text fits, but no two fit together in a 256 KiB payload.
            assertEquals(4, batches.count { batch -> mediumIds.any { it in batch } })
        }
    }
}
