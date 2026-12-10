package io.github.zvensmoluya.modelgateway

import io.github.zvensmoluya.modelgateway.transport.GatewayTransport
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.math.BigDecimal

data class OpenRouterKeyUsage(val monthlyUsd: BigDecimal, val remainingUsd: BigDecimal?)

data class OpenRouterEndpoint(
    val tag: String,
    val name: String,
    val contextLength: Long? = null,
    val maxCompletionTokens: Long? = null,
    val serviceTier: String? = null,
    val promptUsdPerMillion: String? = null,
    val completionUsdPerMillion: String? = null,
)

fun JsonObject?.openRouterUsdPerMillion(field: String): String? =
    this?.string(field)?.toBigDecimalOrNull()?.takeIf { it.signum() >= 0 && it.scale() in -12..24 }
        ?.movePointRight(6)?.stripTrailingZeros()?.toPlainString()

class OpenRouterClient internal constructor(private val transport: GatewayTransport) {
    suspend fun endpoints(target: ConnectionTarget, model: String): List<OpenRouterEndpoint> {
        val parts = model.split('/')
        if (parts.size != 2 || parts.any { it.isBlank() || it == "." || it == ".." }) {
            throw GatewayException.Configuration("A provider-qualified model ID is required")
        }
        val url = "$BASE_URL/models".toHttpUrl().newBuilder()
            .addPathSegment(parts[0]).addPathSegment(parts[1]).addPathSegment("endpoints").build()
        val entries = data(target, url)["endpoints"] as? JsonArray
            ?: throw GatewayException.Protocol("Missing OpenRouter endpoints")
        return entries.mapNotNull {
            val row = it as? JsonObject ?: return@mapNotNull null
            val tag = row.string("tag")?.takeIf(String::isNotBlank) ?: return@mapNotNull null
            val pricing = row.obj("pricing")
            OpenRouterEndpoint(
                tag = tag,
                name = row.string("provider_name") ?: tag.substringBefore('/'),
                contextLength = row.long("context_length")?.takeIf { limit -> limit > 0 },
                maxCompletionTokens = row.long("max_completion_tokens")?.takeIf { limit -> limit > 0 },
                serviceTier = row.string("service_tier"),
                promptUsdPerMillion = pricing.openRouterUsdPerMillion("prompt"),
                completionUsdPerMillion = pricing.openRouterUsdPerMillion("completion"),
            )
        }.distinctBy { it.tag }
    }

    private suspend fun data(target: ConnectionTarget, url: HttpUrl): JsonObject {
        if (target.streamEndpoint != RESPONSES_URL || target.authScheme != AuthScheme.BEARER) {
            throw GatewayException.Configuration("OpenRouter requires its official endpoint and an API key")
        }
        val body = transport.getJson(target, url)
        val root = try {
            Json.parseToJsonElement(body) as? JsonObject
        } catch (error: SerializationException) {
            throw GatewayException.Protocol("Malformed OpenRouter response", error)
        }
        return root?.obj("data") ?: throw GatewayException.Protocol("Missing OpenRouter response data")
    }

    suspend fun keyUsage(target: ConnectionTarget): OpenRouterKeyUsage {
        val data = data(target, "$BASE_URL/key".toHttpUrl())
        val monthly = data.string("usage_monthly")?.toBigDecimalOrNull()
            ?: throw GatewayException.Protocol("Missing OpenRouter monthly usage")
        val remaining = if (data["limit_remaining"] == JsonNull) null else {
            data.string("limit_remaining")?.toBigDecimalOrNull()
                ?: throw GatewayException.Protocol("Missing OpenRouter remaining key limit")
        }
        return OpenRouterKeyUsage(monthly, remaining)
    }

    companion object {
        const val BASE_URL = "https://openrouter.ai/api/v1"
        const val RESPONSES_URL = "$BASE_URL/responses"
        const val MODELS_URL = "$BASE_URL/models/user"
    }
}
