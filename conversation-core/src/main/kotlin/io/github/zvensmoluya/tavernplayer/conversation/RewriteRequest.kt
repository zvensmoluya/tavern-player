package io.github.zvensmoluya.tavernplayer.conversation

const val DEFAULT_REWRITE_PROMPT = """请以回复草稿为基础，重新完成对玩家最后一次发言的回复。草稿中的情节尚未发生，不能从草稿末尾继续推进剧情。

请对照当前的角色设定、世界书、对话上下文和写作要求，修正不符之处，润色语言、人物表现和叙事节奏。除非玩家另有修改要求，保留草稿的主要事件和剧情结束位置。

遵循当前的输出格式和状态更新规则，直接给出完整的新版本，不要解释修改过程。"""

/** Captured for one generation. The draft and instructions never become chat history. */
data class RewriteRequest(
    val draft: String,
    val prompt: String,
    val instructions: String = "",
) {
    internal fun message(turnGuidance: String) = PreparedMessage(
        role = MessageRole.USER,
        content = buildString {
            append("【重写要求】\n").append(prompt)
            if (turnGuidance.isNotBlank()) append("\n\n【玩家原先的写作提示】\n").append(turnGuidance)
            append("\n\n【回复草稿】\n").append(draft).append("\n【草稿结束】")
            if (instructions.isNotBlank()) append("\n\n【本次额外修改要求】\n").append(instructions)
        },
        origin = PromptOrigin(TURN_GUIDANCE_STAGE, listOf("rewrite")),
        required = true,
    )
}
