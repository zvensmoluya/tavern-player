package io.github.zvensmoluya.tavernplayer.conversation

import io.github.zvensmoluya.tavernplayer.content.*
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class GlobalWorldBookSnapshotTest {
    private val entry = WorldBookEntryDefinition("global:entry", content = "GLOBAL RULE", enabled = false, keys = listOf("never"), probability = 0, delay = 999)
    private val book = WorldBookDefinition("global", tokenBudget = 0, entries = listOf(entry))
    private fun input() = NormalGenerationInput(
        character = CharacterAsset("card", name = "A", worldBooks = listOf(WorldBookDefinition("card-book", entries = listOf(
            WorldBookEntryDefinition("card-entry", content = "CHARACTER RULE", constant = true))))).snapshot(),
        persona = Persona("p", "Player"), history = listOf(ConversationMessage("u", MessageRole.USER, "continue", "Player")),
        preset = BuiltInPresets.default, modelContextTokens = 32768, modelOutputTokens = 512,
    )
    private fun plan(input: NormalGenerationInput) = when (val result = PromptCompiler().compile(input)) {
        is CompilationResult.Success -> result.plan
        is CompilationResult.Failure -> error(result.diagnostics.toString())
    }
    @Test fun `forced global content joins character content without changing the character snapshot`() {
        val original = input()
        val captured = GlobalWorldBookSnapshot(listOf(book), mapOf(book.id to mapOf(entry.id to WorldBookEntryOverride(WorldBookEntryMode.FORCED))))
        val effective = captured.apply(original)
        val plan = plan(effective)
        assertTrue(plan.messages.any { "GLOBAL RULE" in it.content && it.required })
        assertTrue(plan.messages.any { "CHARACTER RULE" in it.content })
        assertEquals(1, original.character.worldBooks.size)
        assertTrue(plan(captured.apply(original.copy(preset = BuiltInPresets.default.copy(name = "Other")))).messages.any { "GLOBAL RULE" in it.content })
        assertFalse(plan(original).messages.any { "GLOBAL RULE" in it.content })
    }
    @Test fun `automatic global timers are isolated by conversation and reused only in that checkpoint`() {
        val timed = book.copy(tokenBudget = null, entries = listOf(entry.copy(enabled = true, constant = true, probability = 100, delay = 0, cooldown = 3)))
        val captured = GlobalWorldBookSnapshot(listOf(timed))
        val first = plan(captured.apply(input().copy(conversationId = "one")))
        assertTrue(first.messages.any { "GLOBAL RULE" in it.content })
        val secondTurn = plan(captured.apply(input().copy(conversationId = "one", runtimeState = first.runtimeState)))
        assertFalse(secondTurn.messages.any { "GLOBAL RULE" in it.content })
        val other = plan(captured.apply(input().copy(conversationId = "two")))
        assertTrue(other.messages.any { "GLOBAL RULE" in it.content })
    }

    @Test fun `session copy shadows its library source through editing restart and removal`() {
        val original = input()
        val global = GlobalWorldBookSnapshot(listOf(book), mapOf(book.id to mapOf(entry.id to
            WorldBookEntryOverride(WorldBookEntryMode.FORCED, "latest library text"))))
        val localEntry = entry.copy(id = "local-entry", content = "copied text", enabled = true)
        val localBook = book.copy(id = "local", entries = listOf(localEntry))
        val copy = BorrowedWorldBook(book.id, localBook, forcedEntries = setOf(localEntry.id))
        val other = ConversationRecord(id = "other", character = original.character, persona = original.persona,
            turns = emptyList(), createdAtEpochMillis = 1, updatedAtEpochMillis = 1)
        val added = ConversationWorldBookController.addBook(other.copy(id = "one"), copy)
        assertEquals(added, ConversationWorldBookController.addBook(added, copy.copy(book = localBook.copy(id = "duplicate"))))
        val edited = ConversationWorldBookController.setContent(added, localBook.id, localEntry.id, "session revision")
        val restored = Json.decodeFromString<ConversationRecord>(Json.encodeToString(edited))
        fun contents(record: ConversationRecord, library: GlobalWorldBookSnapshot = global): String {
            val effective = library.apply(original.copy(worldBookState = record.worldBookState))
            return plan(effective).messages.joinToString("\n") { it.content }
        }

        assertTrue(contents(other).contains("latest library text"))
        assertTrue(contents(restored, GlobalWorldBookSnapshot()).contains("session revision"))
        val localText = contents(restored)
        assertTrue("session revision" in localText)
        assertFalse("latest library text" in localText)
        val automatic = ConversationWorldBookController.setMode(restored, localBook.id, localEntry.id, WorldBookEntryMode.AUTO)
        assertFalse("session revision" in contents(automatic))
        val disabled = ConversationWorldBookController.setMode(restored, localBook.id, localEntry.id, WorldBookEntryMode.DISABLED)
        assertFalse("latest library text" in contents(disabled))
        val reset = ConversationWorldBookController.setMode(disabled, localBook.id, localEntry.id, null)
        assertTrue("session revision" in contents(reset))
        val removed = ConversationWorldBookController.removeBook(reset, localBook.id)
        assertEquals(other.worldBookState, removed.worldBookState)
        assertTrue("latest library text" in contents(removed))
        assertFalse("session revision" in contents(removed))
    }
    @Test fun `global browser templates share rendering and reject edited forced templates`() {
        val template = entry.copy(content = "<%= 'rendered' %>", enabled = true, constant = true, probability = 100, delay = 0)
        val source = book.copy(tokenBudget = null, entries = listOf(template))
        val original = input().let { it.copy(character = it.character.copy(browserProgram = BrowserProgram()), ejsRenderer = { EjsResult("RENDERED GLOBAL") }) }
        val captured = GlobalWorldBookSnapshot(listOf(source))
        assertTrue(plan(captured.apply(original)).messages.any { "RENDERED GLOBAL" in it.content })
        val changed = captured.copy(overrides = mapOf(book.id to mapOf(entry.id to WorldBookEntryOverride(WorldBookEntryMode.FORCED, "<%= 'edited' %>"))))
        assertTrue(PromptCompiler().compile(changed.apply(original)) is CompilationResult.Failure)
    }

}
