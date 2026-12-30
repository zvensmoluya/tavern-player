package io.github.zvensmoluya.tavernplayer.conversation

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

@Serializable
enum class NativeOperationStatus { RUNNING, COMPLETE, CANCELLED, FAILED, INTERRUPTED }

@Serializable
data class NativeDraftOrigin(val variantId: String, val operationId: String, val text: String)

@Serializable
data class NativeOperationCommit(val id: String, val parentId: String, val runtime: ConversationRuntimeState)

@Serializable
data class NativeOperationRecord(
    val id: String, val baseRevision: String, val artifactSha256: String,
    val surfaceId: String, val handlerId: String, val args: JsonObject, val input: Map<String, String>,
    val status: NativeOperationStatus = NativeOperationStatus.RUNNING,
    val commits: List<NativeOperationCommit> = emptyList(),
    val generationRequests: List<String> = emptyList(),
)

/** Message-end snapshots remain immutable; subsequent action commits form that branch's head. */
fun MessageVariant.nativeHead(): ConversationRuntimeState? {
    browserHead?.let { return it }
    val action = nativeOperations.asReversed().firstNotNullOfOrNull { it.commits.lastOrNull() } ?: return runtimeStateAfter
    // A saved checkpoint can be newer than the last operation in an older record.
    return runtimeStateAfter?.takeIf { it.nativeCommitId == action.id } ?: action.runtime
}

/** The pinned Zod helper may use a scalar schema marker; preserve it exactly, do not invent a schema. */
fun MvuStateSnapshot.withDirectReplacement(replacement: JsonObject): MvuStateSnapshot {
    require(replacement["stat_data"] is JsonObject && "schema" in replacement && replacement["schema"] == data["schema"]) {
        "MVU 数据必须保留 stat_data 对象及原 schema 值"
    }
    return copy(data = replacement)
}
