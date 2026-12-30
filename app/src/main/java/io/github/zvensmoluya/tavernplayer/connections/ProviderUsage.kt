package io.github.zvensmoluya.tavernplayer.connections

import io.github.zvensmoluya.modelgateway.anthropic.AnthropicUsage
import io.github.zvensmoluya.modelgateway.chat.ChatCompletionsUsage
import io.github.zvensmoluya.modelgateway.gemini.GeminiGenerateContentUsage
import io.github.zvensmoluya.modelgateway.gemini.GeminiInteractionsUsage
import io.github.zvensmoluya.modelgateway.responses.ResponsesUsage
import io.github.zvensmoluya.tavernplayer.conversation.GenerationUsage

internal fun GenerationUsage.tokenSummary() = listOf(
    "输入 ${inputTokens ?: "未报告"}",
    "输出 ${outputTokens ?: "未报告"}",
    "合计 ${totalTokens ?: "未报告"}",
).joinToString(" · ")

internal fun GenerationUsage.cacheSummary() =
    "缓存读取 ${cachedTokens ?: "未报告"} · 缓存写入 ${cacheWriteTokens ?: "未报告"}"

internal fun ResponsesUsage.toGenerationUsage() = GenerationUsage(
    inputTokens = inputTokens,
    outputTokens = outputTokens,
    totalTokens = totalTokens,
    cachedTokens = cachedInputTokens,
    reasoningTokens = reasoningOutputTokens,
)

internal fun ChatCompletionsUsage.toGenerationUsage() = GenerationUsage(
    inputTokens = promptTokens,
    outputTokens = completionTokens,
    totalTokens = totalTokens,
    cachedTokens = cachedPromptTokens,
    reasoningTokens = reasoningCompletionTokens,
)

internal fun AnthropicUsage.toGenerationUsage(): GenerationUsage {
    // Anthropic reports uncached input separately. Other protocols include cached reads in input.
    val input = inputTokens?.let { it + (cacheReadInputTokens ?: 0L) + (cacheCreationInputTokens ?: 0L) }
    return GenerationUsage(
        inputTokens = input,
        outputTokens = outputTokens,
        totalTokens = input?.let { totalInput -> outputTokens?.plus(totalInput) },
        cachedTokens = cacheReadInputTokens,
        cacheWriteTokens = cacheCreationInputTokens,
    )
}

internal fun GeminiInteractionsUsage.toGenerationUsage() = GenerationUsage(
    inputTokens = totalInputTokens,
    outputTokens = totalOutputTokens,
    totalTokens = totalTokens,
    cachedTokens = totalCachedTokens,
    reasoningTokens = totalThoughtTokens,
)

internal fun GeminiGenerateContentUsage.toGenerationUsage() = GenerationUsage(
    inputTokens = promptTokenCount,
    outputTokens = candidatesTokenCount,
    totalTokens = totalTokenCount,
    cachedTokens = cachedContentTokenCount,
    reasoningTokens = thoughtsTokenCount,
)
