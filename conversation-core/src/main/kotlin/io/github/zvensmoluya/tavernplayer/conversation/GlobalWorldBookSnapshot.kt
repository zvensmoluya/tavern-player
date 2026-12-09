package io.github.zvensmoluya.tavernplayer.conversation

import io.github.zvensmoluya.tavernplayer.content.*
import kotlinx.serialization.Serializable

@Serializable
data class BorrowedWorldBook(
    val libraryId: String,
    val book: WorldBookDefinition,
    val forcedEntries: Set<String> = emptySet(),
    val templates: List<NativeWorldBookReference> = emptyList(),
)

data class GlobalWorldBookSnapshot(
    val books: List<WorldBookDefinition> = emptyList(),
    val overrides: Map<String, Map<String, WorldBookEntryOverride>> = emptyMap(),
) {
    fun apply(input: NormalGenerationInput): NormalGenerationInput {
        val borrowed = input.worldBookState.borrowedBooks
        if (books.isEmpty() && borrowed.isEmpty()) return input
        val borrowedIds = borrowed.map { it.libraryId }.toSet()
        val global = books.filterNot { it.id in borrowedIds }
        val combined = input.character.worldBooks + borrowed.map { it.book } + global
        require(combined.distinctBy { it.id }.size == combined.size)
        val templates = borrowed.flatMap { it.templates } + global.flatMap { book -> book.entries.filter { "<%" in it.content }.map {
            NativeWorldBookReference(book.id, it.id, BrowserProgramReader.sha256(it.content))
        } }
        return input.copy(
            character = input.character.copy(worldBooks = combined,
                browserProgram = input.character.browserProgram?.let { it.copy(ejsTemplates = it.ejsTemplates + templates) }),
            worldBookState = input.worldBookState.copy(playerOverrides = input.worldBookState.playerOverrides + (overrides - borrowedIds)),
        )
    }
}
