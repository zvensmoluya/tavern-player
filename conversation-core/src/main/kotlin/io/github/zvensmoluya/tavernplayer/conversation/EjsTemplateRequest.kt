package io.github.zvensmoluya.tavernplayer.conversation

import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.JsonObject

/** Captured once before compilation, never persisted as a second variable timeline. */
data class EjsVariableSnapshot(
    val variables: JsonObject,
    val localVariables: JsonObject,
    val messages: Map<String, EjsMessageState>,
    val generateType: String,
)

data class EjsMessageState(val variables: JsonObject?, val swipeId: Int)

@Serializable
data class EjsHistoryMessage(
    val role: String,
    val content: String,
    @Transient val variables: JsonObject? = null,
    val swipeId: Int = 0,
) {
    // Variable trees may span many turns. Equality still checks the snapshot on a cache hit.
    override fun hashCode() = 31 * content.hashCode() + swipeId
}

@Serializable
data class EjsWorldInfo(
    val book: String,
    val title: String,
    val uid: Int?,
    val template: Boolean,
    @Transient val content: String = "",
)

@Serializable
data class EjsInjection(val key: String, val prompt: String, val order: Int, val uid: String)

@Serializable
data class EjsResult(
    val text: String,
    val injections: List<EjsInjection> = emptyList(),
    val defines: JsonObject = JsonObject(emptyMap()),
)

@Serializable
data class EjsTemplateRequest(
    val sourceId: String,
    val template: String,
    val variables: JsonObject,
    val history: List<EjsHistoryMessage>,
    val localVariables: JsonObject = JsonObject(emptyMap()),
    val localEqualsVariables: Boolean = false,
    val generateType: String = "normal",
    val userName: String = "",
    val characterName: String = "",
    val modelId: String = "",
    val generateBuffer: String = "",
    val initialVariables: JsonObject = JsonObject(emptyMap()),
    val defines: JsonObject = JsonObject(emptyMap()),
    val injections: List<EjsInjection> = emptyList(),
    val outletPrefix: String = "",
    /** Included in generation cache equality. QuickJS reads one value at a time. */
    @Transient val worldInfo: List<EjsWorldInfo> = emptyList(),
)

/** Suspends preparation at the app boundary without introducing a JS dependency into core. */
class EjsRenderRequired(val request: EjsTemplateRequest) : RuntimeException(null, null, false, false)
