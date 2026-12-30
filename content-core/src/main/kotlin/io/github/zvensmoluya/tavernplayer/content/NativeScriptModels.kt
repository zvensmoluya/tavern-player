package io.github.zvensmoluya.tavernplayer.content

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/** Serialized metadata for reading archived snapshots. Player no longer executes this program. */
@Serializable
data class NativeScriptProgram(
    val version: Int = 1,
    val modules: List<NativeScriptModule>,
    val surfaces: List<NativeSurfaceEntry>,
    val handlers: List<NativeHandlerEntry> = emptyList(),
    val capabilities: Set<NativeScriptCapability> = emptySet(),
    val initialState: JsonObject = JsonObject(emptyMap()),
)

@Serializable
data class NativeScriptModule(
    val id: String,
    val code: String,
    val sourceIds: List<String>,
    val transformation: String,
)

@Serializable
data class NativeSurfaceEntry(val id: String, val module: String, val export: String, val surface: NativeSurfaceType)

@Serializable
data class NativeHandlerEntry(val id: String, val module: String, val export: String)

@Serializable
enum class NativeScriptCapability { VARIABLES_READ, MVU_REPLACE, PROGRAM_STATE_REPLACE, DRAFT_REPLACE, GENERATE_TEXT }

@Serializable
enum class NativeSurfaceType {
    @SerialName("status") STATUS,
    @SerialName("collection") COLLECTION,
    @SerialName("form") FORM,
    @SerialName("scene") SCENE,
    @SerialName("action_group") ACTION_GROUP,
}
