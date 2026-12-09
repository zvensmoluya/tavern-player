package io.github.zvensmoluya.tavernplayer.conversation

import io.github.zvensmoluya.tavernplayer.content.WorldBookDefinition
import io.github.zvensmoluya.tavernplayer.content.WorldBookEntryDefinition

enum class CharacterSetting {
    DESCRIPTION, PERSONALITY, SCENARIO;

    fun original(character: CharacterSnapshot): String = when (this) {
        DESCRIPTION -> character.description
        PERSONALITY -> character.personality
        SCENARIO -> character.scenario
    }
}

fun ConversationWorldBookState.applyCharacterSettings(character: CharacterSnapshot): CharacterSnapshot {
    if (characterSettingOverrides.isEmpty()) return character
    return character.copy(
        description = characterSettingOverrides[CharacterSetting.DESCRIPTION] ?: character.description,
        personality = characterSettingOverrides[CharacterSetting.PERSONALITY] ?: character.personality,
        scenario = characterSettingOverrides[CharacterSetting.SCENARIO] ?: character.scenario,
    )
}

val ConversationRecord.promptCharacter: CharacterSnapshot
    get() = worldBookState.applyCharacterSettings(character)

/** 只修改本对话的玩家覆盖；作者程序和角色原文继续保留自己的归属。 */
object ConversationWorldBookController {
    fun addBook(record: ConversationRecord, copy: BorrowedWorldBook): ConversationRecord {
        val state = record.worldBookState
        if (state.borrowedBooks.any { it.libraryId == copy.libraryId }) return record
        return record.copy(worldBookState = state.copy(borrowedBooks = state.borrowedBooks + copy))
    }

    fun removeBook(record: ConversationRecord, bookId: String): ConversationRecord {
        val state = record.worldBookState
        val removed = state.borrowedBooks.find { it.book.id == bookId } ?: return record
        val timerKeys = removed.book.entries.map { "$bookId:${it.id}" }.toSet()
        return record.copy(
            worldBookState = state.copy(borrowedBooks = state.borrowedBooks - removed, playerOverrides = state.playerOverrides - bookId),
            runtimeState = record.runtimeState.copy(worldBookEntries = record.runtimeState.worldBookEntries - timerKeys),
        )
    }

    fun setCharacterSetting(record: ConversationRecord, field: CharacterSetting, content: String): ConversationRecord {
        val state = record.worldBookState
        val overrides = if (content == field.original(record.character)) {
            state.characterSettingOverrides - field
        } else {
            require(content.length <= 1_000_000) { "这段内容过长，无法保存" }
            state.characterSettingOverrides + (field to content)
        }
        return record.copy(worldBookState = state.copy(characterSettingOverrides = overrides))
    }

    fun setMode(record: ConversationRecord, bookId: String, entryId: String, mode: WorldBookEntryMode?): ConversationRecord =
        update(record, bookId, entryId) { current, _ -> current.copy(mode = mode) }

    fun setContent(record: ConversationRecord, bookId: String, entryId: String, content: String): ConversationRecord {
        require(content.length <= 1_000_000) { "这段内容过长，无法保存" }
        return update(record, bookId, entryId) { current, entry ->
            current.copy(content = content.takeUnless { it == entry.content })
        }
    }

    private fun update(
        record: ConversationRecord,
        bookId: String,
        entryId: String,
        change: (WorldBookEntryOverride, WorldBookEntryDefinition) -> WorldBookEntryOverride,
    ): ConversationRecord {
        val book = record.character.worldBooks.find { it.id == bookId } ?: record.worldBookState.borrowedBooks.find { it.book.id == bookId }?.book
        val entry = book?.entries?.find { it.id == entryId }
            ?: error("这项世界书内容已不存在")
        val books = record.worldBookState.playerOverrides.toMutableMap()
        val entries = books[bookId].orEmpty().toMutableMap()
        val next = change(entries[entryId] ?: WorldBookEntryOverride(), entry)
        if (next == WorldBookEntryOverride()) entries.remove(entryId) else entries[entryId] = next
        if (entries.isEmpty()) books.remove(bookId) else books[bookId] = entries
        return record.copy(worldBookState = record.worldBookState.copy(playerOverrides = books))
    }
}

fun ConversationWorldBookState.entryMode(bookId: String, entry: WorldBookEntryDefinition): WorldBookEntryMode =
    playerOverrides[bookId]?.get(entry.id)?.mode ?: when {
        !activation.isEntryEnabled(bookId, entry.id, entry.enabled) -> WorldBookEntryMode.DISABLED
        borrowedBooks.any { it.book.id == bookId && entry.id in it.forcedEntries } -> WorldBookEntryMode.FORCED
        else -> WorldBookEntryMode.AUTO
    }

fun ConversationWorldBookState.entryContent(bookId: String, entry: WorldBookEntryDefinition): String =
    playerOverrides[bookId]?.get(entry.id)?.content ?: entry.content

fun ConversationWorldBookState.projectContent(books: List<WorldBookDefinition>): List<WorldBookDefinition> =
    books.map { book -> book.copy(entries = book.entries.map { entry -> entry.copy(content = entryContent(book.id, entry)) }) }

/** 手动启用可以取用作者停用书中的单项，其余项继续保留作者的停用状态。 */
fun ConversationWorldBookState.effectiveActivation(books: List<WorldBookDefinition>): WorldBookActivationOverrides {
    val bookOverrides = activation.books.toMutableMap()
    val entryOverrides = activation.entries.toMutableMap()
    books.forEach { book ->
        if (playerOverrides[book.id].orEmpty().values.none { it.mode != null }) return@forEach
        val entries = book.entries.associate { entry ->
            entry.id to (entryMode(book.id, entry) != WorldBookEntryMode.DISABLED)
        }
        bookOverrides[book.id] = entries.values.any { it }
        entryOverrides[book.id] = entries
    }
    return WorldBookActivationOverrides(bookOverrides, entryOverrides)
}

fun ConversationWorldBookState.forcedEntries(): Map<String, Set<String>> = buildMap {
    borrowedBooks.forEach { copy -> if (copy.forcedEntries.isNotEmpty()) put(copy.book.id, copy.forcedEntries) }
    playerOverrides.forEach { (bookId, entries) ->
        val explicit = entries.filterValues { it.mode != null }
        val forced = (get(bookId).orEmpty() - explicit.keys) + explicit.filterValues { it.mode == WorldBookEntryMode.FORCED }.keys
        if (forced.isEmpty()) remove(bookId) else put(bookId, forced)
    }
}
