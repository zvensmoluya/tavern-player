package io.github.zvensmoluya.tavernplayer.conversation

const val DEFAULT_REWRITE_PROMPT = """请从玩家最后一次发言处开始，依据下方草稿改写本轮回复。保留主要事件和人物意图，写到原稿的收尾处为止，不往后续写。

结合当前设定和上下文，修正草稿中的矛盾，按当前文风润色对白与叙述。若玩家本次的修改要求与原先的写作提示冲突，以本次要求为准。

遵循当前的输出格式和状态更新规则，直接给出完整回复，不解释修改过程。"""

/** Captured for one generation. The draft and instructions never become chat history. */
data class RewriteRequest(
    val draft: String,
    val prompt: String,
    val instructions: String = "",
) {
    internal fun message(turnGuidance: String) = PreparedMessage(
        role = MessageRole.USER,
        content = buildString {
            append("【改写要求】\n").append(prompt)
            if (turnGuidance.isNotBlank()) append("\n\n【玩家原先的写作提示】\n").append(turnGuidance)
            append("\n\n【回复草稿】\n").append(draft).append("\n【草稿结束】")
            if (instructions.isNotBlank()) append("\n\n【本次额外修改要求】\n").append(instructions)
        },
        origin = PromptOrigin(TURN_GUIDANCE_STAGE, listOf("rewrite")),
        required = true,
    )
}
