package io.github.zvensmoluya.tavernplayer.conversation.storage

internal data class ConversationStorageUsage(
    val database: Long,
    val characters: Long,
    val web: Long,
    val legacy: Long,
)

internal class InvalidArchiveException : IllegalStateException("生成明细核对失败，已保留原记录")
internal enum class CompactionResult { DONE, LOW_SPACE, BUSY }
internal const val STORAGE_RESERVE = 32L * 1024 * 1024

/** VACUUM must run outside a transaction. Checkpoint first to count the actual remaining pages. */
internal fun RoomConversationStore.reclaimSpace(): CompactionResult {
    val sqlite = database.openHelper.writableDatabase
    fun number(sql: String): Long = sqlite.query(sql).use { cursor ->
        check(cursor.moveToFirst())
        cursor.getLong(0)
    }
    fun checkpoint() = number("PRAGMA wal_checkpoint(TRUNCATE)") == 0L
    if (!checkpoint()) return CompactionResult.BUSY
    val free = number("PRAGMA freelist_count")
    if (free == 0L) return CompactionResult.DONE
    val live = (number("PRAGMA page_count") - free) * number("PRAGMA page_size")
    if (file.usableSpace < 2 * live + STORAGE_RESERVE) return CompactionResult.LOW_SPACE
    sqlite.execSQL("VACUUM")
    return if (checkpoint()) CompactionResult.DONE else CompactionResult.BUSY
}
