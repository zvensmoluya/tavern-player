package io.github.zvensmoluya.tavernplayer.connections

internal fun StoredConnection.modelDisplayName(modelId: String = selectedModel): String =
    modelCache.models.firstOrNull { it.id == modelId }?.name?.trim()?.takeIf { it.isNotEmpty() } ?: modelId
