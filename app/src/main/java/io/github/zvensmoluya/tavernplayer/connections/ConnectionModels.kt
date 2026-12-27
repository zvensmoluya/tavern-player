package io.github.zvensmoluya.tavernplayer.connections

import io.github.zvensmoluya.modelgateway.AuthScheme
import io.github.zvensmoluya.modelgateway.ConnectionTarget
import io.github.zvensmoluya.modelgateway.EndpointRules
import io.github.zvensmoluya.modelgateway.ModelProtocol
import io.github.zvensmoluya.modelgateway.OpenRouterClient
import io.github.zvensmoluya.modelgateway.OpenRouterEndpoint
import io.github.zvensmoluya.modelgateway.openRouterUsdPerMillion
import io.github.zvensmoluya.modelgateway.catalog.ModelDescriptor
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

data class StoredModel(
    val id: String,
    val name: String? = null,
    val inputTokenLimit: Long? = null,
    val outputTokenLimit: Long? = null,
    val supportedOperations: Set<String> = emptySet(),
    val promptUsdPerMillion: String? = null,
    val completionUsdPerMillion: String? = null,
) {
    fun asDescriptor(raw: JsonObject = JsonObject(emptyMap())) = ModelDescriptor(
        id = id,
        name = name,
        inputTokenLimit = inputTokenLimit,
        outputTokenLimit = outputTokenLimit,
        supportedOperations = supportedOperations,
        raw = raw,
    )
}

internal val StoredConnection.isOpenRouter: Boolean
    get() = templateId == ConnectionTemplates.openRouter.id && streamEndpoint == OpenRouterClient.RESPONSES_URL &&
        protocol == ModelProtocol.OPENAI_RESPONSES

internal fun ModelDescriptor.toOpenRouterModel(): StoredModel? {
    val architecture = raw["architecture"] as? JsonObject
    fun supportsText(field: String): Boolean {
        val modalities = architecture?.get(field) as? JsonArray ?: return true
        return modalities.any { (it as? JsonPrimitive)?.contentOrNull == "text" }
    }
    if (!supportsText("input_modalities") || !supportsText("output_modalities")) return null
    val pricing = raw["pricing"] as? JsonObject
    val topProvider = raw["top_provider"] as? JsonObject
    return StoredModel(
        id = id,
        name = name,
        inputTokenLimit = (raw["context_length"] as? JsonPrimitive)?.longOrNull?.takeIf { it > 0 },
        outputTokenLimit = (topProvider?.get("max_completion_tokens") as? JsonPrimitive)?.longOrNull?.takeIf { it > 0 },
        promptUsdPerMillion = pricing.openRouterUsdPerMillion("prompt"),
        completionUsdPerMillion = pricing.openRouterUsdPerMillion("completion"),
    )
}

data class ModelCache(
    val models: List<StoredModel> = emptyList(),
    val refreshedAtEpochMillis: Long? = null,
)

data class ModelTokenLimits(
    val contextTokens: Long? = null,
    val outputTokens: Long? = null,
)

enum class ReplyOutputMode(val label: String, val description: String) {
    STANDARD("标准输出", "沿用预设和模型的默认回复方式。"),
    TOOL("工具输出", "保留原消息顺序，让模型通过工具提交整段回复。"),
    READ_WRITE("工具读写", "将上下文包装成一次模拟读取的结果，再让模型通过工具提交回复。"),
}

data class StoredConnection(
    val id: String,
    val name: String,
    val templateId: String,
    val protocol: ModelProtocol,
    val apiAddress: String,
    val streamEndpoint: String,
    val catalogEndpoint: String?,
    val authScheme: AuthScheme,
    val credentialRef: String?,
    val approvedOrigins: Set<String>,
    val selectedModel: String,
    val modelCache: ModelCache = ModelCache(),
    val modelTokenLimitOverrides: Map<String, ModelTokenLimits> = emptyMap(),
    val userAgent: String? = null,
    val openRouterEndpoints: Map<String, OpenRouterEndpoint> = emptyMap(),
    val commonModels: List<String> = commonModelIds(emptyList(), selectedModel),
    val replyOutputMode: ReplyOutputMode = ReplyOutputMode.STANDARD,
) {
    fun target(): ConnectionTarget = ConnectionTarget(
        protocol = protocol,
        streamEndpoint = streamEndpoint,
        catalogEndpoint = catalogEndpoint,
        authScheme = authScheme,
        credentialRef = credentialRef,
        authorizedOrigins = approvedOrigins,
        userAgent = userAgent ?: ConnectionTarget.DEFAULT_USER_AGENT,
        openRouterEndpoints = if (isOpenRouter) openRouterEndpoints else emptyMap(),
    )

    fun currentOrigins(): Set<String> = buildSet {
        add(EndpointRules.origin(EndpointRules.validate(streamEndpoint, protocol)))
        catalogEndpoint?.takeIf(String::isNotBlank)?.let {
            add(EndpointRules.origin(EndpointRules.validate(it, protocol, isCatalog = true)))
        }
    }

    fun effectiveTokenLimits(modelId: String = selectedModel): ModelTokenLimits {
        val normalizedId = modelId.trim()
        val discovered = modelCache.models.firstOrNull { it.id == normalizedId }
        val endpoint = openRouterEndpoints[normalizedId]
        val override = modelTokenLimitOverrides[normalizedId]
        return ModelTokenLimits(
            contextTokens = override?.contextTokens ?: endpoint?.contextLength ?: discovered?.inputTokenLimit,
            outputTokens = override?.outputTokens ?: endpoint?.maxCompletionTokens ?: discovered?.outputTokenLimit,
        )
    }
}

internal fun commonModelIds(ids: List<String>, selectedModel: String): List<String> =
    (ids + selectedModel).map(String::trim).filter(String::isNotEmpty).distinct()

// Both screens use the same fallback when the last connection is gone or unavailable.
internal fun activeConnectionId(ready: List<StoredConnection>, recentId: String?): String? =
    recentId?.takeIf { id -> ready.any { it.id == id } } ?: ready.minByOrNull { it.name.lowercase() }?.id

data class GatewayAppState(
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
    val connections: List<StoredConnection> = emptyList(),
    val recentConnectionId: String? = null,
) {
    companion object {
        const val CURRENT_SCHEMA_VERSION = 2
    }
}

data class ConnectionDraft(
    val id: String,
    val name: String,
    val templateId: String,
    val protocol: ModelProtocol,
    val apiAddress: String,
    val selectedModel: String,
    val contextTokenLimitOverride: String = "",
    val outputTokenLimitOverride: String = "",
    val userAgent: String = "",
    val replyOutputMode: ReplyOutputMode = ReplyOutputMode.STANDARD,
)

sealed interface ModelDiscoveryResult {
    data class Found(val cache: ModelCache) : ModelDiscoveryResult
    data class Empty(val cache: ModelCache) : ModelDiscoveryResult
    data class Unavailable(val failure: ModelDiscoveryFailure) : ModelDiscoveryResult
}

data class ModelDiscoveryFailure(
    val kind: ModelDiscoveryFailureKind,
    val httpStatus: Int? = null,
    val diagnostic: String? = null,
)

enum class ModelDiscoveryFailureKind {
    UNSUPPORTED,
    AUTHENTICATION,
    CREDENTIAL_CONFIRMATION,
    RATE_LIMITED,
    UNREACHABLE,
    INVALID_RESPONSE,
    SERVICE,
}

enum class CredentialStatus {
    READY,
    MISSING,
    ORIGIN_CONFIRMATION_REQUIRED,
    NOT_REQUIRED,
}
