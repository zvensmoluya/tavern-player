package io.github.zvensmoluya.tavernplayer.playmate

import io.github.zvensmoluya.modelgateway.AuthScheme
import io.github.zvensmoluya.modelgateway.ModelProtocol
import io.github.zvensmoluya.tavernplayer.connections.StoredConnection
import io.github.zvensmoluya.tavernplayer.content.BuiltInPresets
import io.github.zvensmoluya.tavernplayer.conversation.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PlaymateThreadTest {
    @get:Rule val folder = TemporaryFolder()
    private val key = PlaymateKey("scene", "white")
    private val connection = StoredConnection(
        "side", "side", "custom", ModelProtocol.OPENAI_CHAT_COMPLETIONS,
        "https://example.org", "https://example.org/api", null, AuthScheme.NONE, null, emptySet(), "side",
    )
    private suspend fun prepare(before: PlaymateRecord, text: String): Pair<PlaymateStory, PlaymateRequest> {
        val story = PlaymateStory(listOf("first"), ReadingPosition(1, "mark"), "")
        return story to PlaymateRequest(
            key.id, connection, BuiltInPresets.playmate, Persona("p", "旅人"),
            before.messages + ConversationMessage("q", MessageRole.USER, text, "旅人"),
            story.story, before.shared.toList(),
        )
    }

    private suspend fun waitFor(condition: () -> Boolean) = withTimeout(5_000) {
        while (!condition()) delay(5)
    }

    @Test fun `a shortcut never consumes a draft and clearing resets runtime without forgetting selections`() = runBlocking {
        val store = PlaymateStore(folder.root)
        val thread = PlaymateThread(key, store, this)
        thread.open()
        waitFor { thread.ready }
        thread.share(setOf("first"))
        thread.draft = "you"
        val proceed = CompletableDeferred<Unit>()
        thread.send("you", false, ::prepare) { request, preview ->
            assertEquals(listOf("first"), request.shared)
            thread.lastTrace = GenerationTraceState(finishReason = "debug-only")
            preview("partial")
            proceed.await()
            PlaymateResult("done", ConversationRuntimeState(generationIndex = 1), sourceText = "raw")
        }
        waitFor { thread.lines.last().text == "partial" }
        thread.send("duplicate", true, ::prepare) { _, _ -> fail("duplicate generation"); error("duplicate") }
        thread.share(setOf("second"))
        thread.visible = false
        proceed.complete(Unit)
        waitFor { !thread.running }
        assertTrue(thread.unread)
        assertEquals("you", thread.draft)
        thread.open()
        assertFalse(thread.unread)
        assertEquals("done", thread.lines.last().text)
        thread.draft = ""
        waitFor { thread.canRelease }
        val saved = store.read(key)
        assertEquals("raw", saved.messages.last().sourceText)
        assertEquals(1, saved.runtime.generationIndex)
        assertEquals(setOf("second"), saved.shared)
        assertEquals("debug-only", thread.lastTrace?.finishReason)
        assertFalse(folder.root.walk().filter { it.isFile }.any { "debug-only" in it.readText() })
        thread.clear()
        assertNull(thread.lastTrace)
        waitFor { thread.canRelease }
        assertEquals(PlaymateRecord(shared = setOf("second")), store.read(key))
    }

    @Test fun `cancelled and failed messages preserve the unsent text without entering history`() = runBlocking {
        val thread = PlaymateThread(key, PlaymateStore(folder.root), this)
        thread.open()
        waitFor { thread.ready }
        thread.draft = "question"
        val started = CompletableDeferred<Unit>()
        thread.send(thread.draft, true, ::prepare) { _, _ ->
            started.complete(Unit)
            awaitCancellation()
        }
        withTimeout(5_000) { started.await() }
        thread.stop()
        waitFor { !thread.running }
        assertEquals("question", thread.draft)
        assertTrue(thread.lines.isEmpty())
        thread.send(thread.draft, true, ::prepare) { _, _ -> error("failure") }
        thread.draft = "new draft"
        waitFor { !thread.running }
        assertEquals("new draft", thread.draft)
        assertEquals("failure", thread.error)
        assertTrue(thread.lines.isEmpty())
    }
}
