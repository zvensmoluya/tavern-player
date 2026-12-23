package io.github.zvensmoluya.tavernplayer.playmate

import android.content.Context
import io.github.zvensmoluya.tavernplayer.conversation.CharacterSetting
import io.github.zvensmoluya.tavernplayer.conversation.CharacterSnapshot
import io.github.zvensmoluya.tavernplayer.conversation.ChatMessageState
import io.github.zvensmoluya.tavernplayer.conversation.ChatMessageStatus
import io.github.zvensmoluya.tavernplayer.conversation.ConversationWorldBookState
import io.github.zvensmoluya.tavernplayer.conversation.MessageRole
import io.github.zvensmoluya.tavernplayer.conversation.reading.prepareReadingBook
import io.github.zvensmoluya.tavernplayer.worldbooks.displayTitle
import java.security.MessageDigest
import java.util.Base64
import kotlinx.serialization.Serializable

/** A reading list, never a second activation of the main player's world book. */
internal fun shareableEntries(character: CharacterSnapshot, state: ConversationWorldBookState): List<PlaymateEntry> = buildList {
    CharacterSetting.entries.forEach { field ->
        val title = when (field) {
            CharacterSetting.DESCRIPTION -> "角色描述"
            CharacterSetting.PERSONALITY -> "角色性格"
            CharacterSetting.SCENARIO -> "场景"
        }
        val content = state.characterSettingOverrides[field] ?: field.original(character)
        if (content.isNotBlank()) add(PlaymateEntry("setting:$field", title, content))
    }
    for (book in character.worldBooks) {
        book.entries.forEachIndexed { index, entry ->
            val content = state.playerOverrides[book.id]?.get(entry.id)?.content ?: entry.content
            if (content.isNotBlank()) {
                val title = listOf(book.name, entry.displayTitle(index)).filter(String::isNotBlank).joinToString(" · ")
                add(PlaymateEntry("book:${book.id.length}:${book.id}:${entry.id}", title, content))
            }
        }
    }
}

@Serializable
internal data class ReadingPosition(val count: Int, val fingerprint: String)

internal data class PlaymateStory(
    val story: List<String>,
    val position: ReadingPosition,
    val note: String,
)

internal suspend fun Context.readForPlaymate(
    messages: List<ChatMessageState>, recent: Int?, previous: ReadingPosition?,
): PlaymateStory = readStory(messages, recent, previous) { candidates ->
    // Identical text projection to export. Author HTML is data and never executed here.
    prepareReadingBook(this, "", "", candidates).entries.associate { it.messageId to it.plainText() }
}

internal suspend fun readStory(
    messages: List<ChatMessageState>,
    recent: Int?,
    previous: ReadingPosition?,
    extract: suspend (List<ChatMessageState>) -> Map<String, String>,
): PlaymateStory {
    val visible = messages.filter {
        !it.hidden && it.message.role != MessageRole.SYSTEM &&
            it.status != ChatMessageStatus.STREAMING && it.message.content.isNotBlank()
    }
    // Compare the previously read prefix to detect edits, truncation or another selected reply.
    // Persist neither the main story nor its hidden state in the playmate transcript.
    fun position(n: Int): ReadingPosition {
        val digest = MessageDigest.getInstance("SHA-256")
        visible.take(n).forEach {
            digest.update(it.message.id.toByteArray())
            digest.update(it.message.content.toByteArray())
        }
        return ReadingPosition(n, Base64.getEncoder().encodeToString(digest.digest()))
    }
    val current = position(visible.size)
    val note = when {
        previous == null -> ""
        previous == current -> "上次聊天后剧情没有变化。"
        previous.count !in 0..visible.size || position(previous.count) != previous ->
            "玩家切换、改动或回退了剧情。先前聊到的内容可能属于旧版本，以现在提供的原文为准。"
        else -> "上次聊天看到第${previous.count}楼，之后是新剧情。"
    }
    val first = (visible.size - (recent ?: visible.size)).coerceIn(0, visible.size)
    val selected = visible.drop(first)
    val text = extract(selected)
    val story = selected.mapIndexedNotNull { i, item ->
        val body = text[item.message.id]?.takeIf(String::isNotBlank) ?: return@mapIndexedNotNull null
        val role = if (item.message.role == MessageRole.USER) "玩家" else "角色"
        "第${first + i + 1}楼 · $role（${item.message.authorName}）\n$body"
    }
    return PlaymateStory(story, current, note)
}
