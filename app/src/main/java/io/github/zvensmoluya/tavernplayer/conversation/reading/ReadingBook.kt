package io.github.zvensmoluya.tavernplayer.conversation.reading

import android.content.Context
import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.QuickJsException
import io.github.zvensmoluya.tavernplayer.conversation.ChatMessageState
import io.github.zvensmoluya.tavernplayer.conversation.ChatMessageStatus
import io.github.zvensmoluya.tavernplayer.conversation.MessageRole
import java.util.concurrent.Executors
import kotlinx.coroutines.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
internal data class ReadingRun(val text: String, val bold: Boolean = false, val italic: Boolean = false)

internal data class ReadingEntry(
    val speaker: String,
    val player: Boolean,
    val paragraphs: List<List<ReadingRun>>,
    val messageId: String = "",
) {
    fun plainText() = paragraphs.joinToString("\n\n") { runs -> runs.joinToString("") { it.text } }
}

internal data class ReadingBook(val title: String, val character: String, val entries: List<ReadingEntry>) {
    fun plainText() = entries.joinToString("\n\n") { if (it.speaker.isBlank()) it.plainText() else it.speaker + "\n" + it.plainText() }
}

// Keep source indices stable while filtering and editing the export copy.
internal class ReadingSelection(book: ReadingBook, first: Int, last: Int, repliesOnly: Boolean) {
    val indices = book.entries.indices.filter { it in first..last && (!repliesOnly || !book.entries[it].player) }
    val entries = indices.map { index ->
        val entry = book.entries[index]
        if (repliesOnly) entry.copy(speaker = "") else entry
    }
    val output = book.copy(entries = entries.filter { it.paragraphs.isNotEmpty() })
    val skipped = entries.size - output.entries.size
    val characters = output.entries.sumOf { entry -> entry.paragraphs.sumOf { runs -> runs.sumOf { it.text.length } } }
}

internal suspend fun prepareReadingBook(context: Context, title: String, character: String, messages: List<ChatMessageState>): ReadingBook {
    val bundle = withContext(Dispatchers.IO) { context.assets.open("reading.js").bufferedReader().use { it.readText() } }
    val dispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    try {
        return withContext(dispatcher) {
            val js = QuickJs.create(dispatcher)
            try {
                js.memoryLimit = 96L * 1024 * 1024
                // Stop deeply nested markup before exhausting the Android worker thread's native stack.
                js.maxStackSize = 256L * 1024
                js.evaluationTimeoutMillis = 10_000
                js.evaluate<Any?>(bundle, filename = "reading.js")
                val entries = messages.mapNotNull { item ->
                    ensureActive()
                    if (item.hidden || item.message.role == MessageRole.SYSTEM || item.message.content.isBlank()) return@mapNotNull null
                    // DISPLAY can be blank, stale or an executable template. Only read the saved candidate.
                    val content = Json.encodeToString(item.message.content)
                    val changes = Json.encodeToString(Json.encodeToString(item.displayChanges))
                    val incomplete = item.status != ChatMessageStatus.COMPLETE
                    val paragraphs = try {
                        val result = js.evaluate<String>("JSON.stringify(Reading.paragraphs($content, JSON.parse($changes), $incomplete))")
                        Json.decodeFromString<List<List<ReadingRun>>>(result)
                    } catch (error: QuickJsException) {
                        ensureActive()
                        if (error.message?.startsWith("InternalError: stack overflow") != true) throw error
                        listOf(listOf(ReadingRun("〔内容嵌套过深〕")))
                    }
                    ReadingEntry(item.message.authorName, item.message.role == MessageRole.USER, paragraphs, item.message.id)
                }
                ReadingBook(title, character, entries)
            } finally { js.close() }
        }
    } finally { dispatcher.close() }
}
