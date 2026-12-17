# SPreset 结构化消息与工具设计

更新于 2026-12-17。Player 已支持静态结构化示范、函数声明和调用转正文。播放器不执行工具，不把调用交给网页，也不触发额外生成。对照[实现架构](../architecture.md#spreset-预设增强)中记录的 SPreset 版本及酒馆提交 `8172dcd0`，重点检查 `applySPresetMessageInjections`、`wrapSPresetOutputGenerator`、`getActiveEntryIdentifiers` 和 `syncSPresetToolRegistrations`。

## 已实现的两条路径

### 静态示范

`extensions.SPreset.MessageInjections` 或旧版 `SPresetSettings` 中的同名对象按条目 identifier 绑定。在下例中，条目 `sample` 可以只有一个空字符串作为正文。该组内容用来展示模型应当如何理解一次调用和返回。没有工具声明也能发送静态示范。

```json
{
  "MessageInjections": {
    "sample": {
      "enabled": true,
      "toolCalls": [{"id": "c1", "name": "roll", "arguments": {"sides": 6}}],
      "toolResults": [{"toolCallId": "c1", "content": {"value": 4}}]
    }
  }
}
```

- 两个数组都要提供，没有调用或结果时使用空数组。可选字段包括条目级 reasoning 和 signature、调用级 signature、结果级 name 和 isError。参数支持 JSON 对象或编码该对象的 JSON 字符串。
- 条件、开关、生成类型和深度决定本轮条目顺序。绑定到聊天历史或示例对话集合标记时跳过并提示。单条配置无效时保留原配置，导入诊断标出条目。
- 一条消息可含多个调用。结果可以在同一条目内，也可以在紧随其后的纯结果条目内。按 ID 配对，缺失、重复、名称冲突或只有孤立结果时中止发送。必选提示不能被预设改成工具消息。
- 每个 `PreparedMessage` 可携带一组 `SPresetMessageInjection`，与聊天历史的 `ReasoningBlock` 分开。请求适配器把这组数据展开为该协议的调用与结果。消息合并、重分段和脚本编辑不会拆开它们。脚本可读示范推理、调用与结果，不能伪造新工具行或修改受保护的组。签名不进入消息脚本。
- 本地预算包含结构和声明的估算成本。调用与结果同进同出。设有原生计数的协议按适配后请求核对，其他协议对含工具的请求使用序列化字节数保守校验，可能提前裁剪部分历史。

### 调用转正文

示例为预设顶层字段片段，合入含 prompts 与 prompt_order 的预设即可使用。模型若返回 `write({"text":"雨停了。" })`，默认转换产生“雨停了。”。是否接受声明与指定函数由实际模型服务决定。

```json
{
  "tools": [{
    "type": "function",
    "function": {
      "name": "write",
      "description": "Output the next scene.",
      "parameters": {
        "type": "object",
        "properties": {"text": {"type": "string"}},
        "required": ["text"]
      }
    }
  }],
  "tool_choice": {"type": "function", "function": {"name": "write"}},
  "extensions": {
    "SPreset": {
      "OutputPreprocessing": {
        "enabled": true,
        "consumeToolCalls": true
      }
    }
  }
}
```

1. 输出预处理与 consumeToolCalls 同时开启才允许发送声明。识别预设顶层或最终请求脚本提供的 Chat Completions 函数声明，字段为 name、description、parameters。名称由 1 至 64 个英数字、下划线或短横线组成。最多 128 个函数，声明数组上限为 262,144 个 UTF-16 代码单元。选择支持 auto、required、none 和指定函数对象。三种模式名保留给选择模式。不转发托管工具或 action。静态声明无效时全部省略并提示，最终请求脚本产生无效声明时中止发送。
2. 网关按流隔离调用，合并并行索引、调用 ID、参数增量与整包快照。完整收到正常结束事件且传输正常收尾后，统一交付一次。每轮最多 128 个调用，标识、签名和参数合计最多 2,097,152 个 UTF-16 代码单元。参数必须能解析成 JSON 对象。错误、超限或中断时不发布半截调用。
3. 默认提取单一字符串字段，其余对象按 JSON 输出，多个调用按顺序换行拼接。可在 OutputPreprocessing 内提供 `toolCallFormatter`，如 `{"enabled":true,"script":"({calls}) => calls[0].arguments.text"}`。自定义函数收到 calls（含解析后的 arguments 及调用级 signature）、defaultText、provider、stream、final 和 channel。若主输出脚本存在，转换文字会在结束前进入同一脚本会话。
4. 成功时，工具专用结束原因转换为 stop。只有普通正文进入后续历史。格式化失败则保留模型原始正文并报告未完成，无正文时不能冒充成功。未开启转换时也不执行工具。进程退出后不重放调用。
5. 打开「上下文 → 技术详情」查看适配后声明、示范调用和结果以及省略项。签名仅标记存在。编排详情按需加载，存储规则见[会话存储](../conversation-storage.md)。

## 协议映射

| 协议 | 静态示范及限制 |
| --- | --- |
| Chat Completions | assistant.tool_calls 与 role=tool。普通兼容连接不附带预设推理或签名。DeepSeek 映射 reasoning_content。OpenRouter 保留 reasoning，签名转为 reasoning_details 并关联调用 ID。 |
| Responses | function_call 和 function_call_output 通过 call_id 关联。无法从预设恢复原生推理项，省略并提示。 |
| Anthropic Messages | tool_use 和 tool_result 内容块。thinking 需要推理和签名齐全。开启思考时强制工具选择会省略并提示。 |
| Gemini GenerateContent | functionCall 和 functionResponse，按需把顶层签名移到首个调用。响应支持完整 args 对象，遇到 partialArgs 路径分片会报协议错误。没有 ID 的调用按出现顺序独立处理。 |
| Gemini Interactions | function_call 和 function_result 步骤。推理摘要与签名保留在 thought 步骤，调用级签名省略并提示。 |

结构化示范里的签名来源于预设，模型服务仍可能拒绝，与当前会话的模型签名分开处理。回归覆盖 `StructuredMessagesTest`、`PresetToolsTest`、`StructuredRequestTest`、`GeneratedToolCallTest`、`SPresetRequestMappingTest`、`SPresetToolReplyTest`、`SPresetOutputPreprocessingTest` 与 `RoomConversationRepositoryTest`。这些夹具验证本地行为，不代表线上每个模型都接受同一请求。

## 预设为什么需要工具

以可选的掷骰规则为例。预设条目描述何时判定、怎样解读点数。打开该条目后，绑定可以向支持的模型提供掷骰工具的名称、说明和参数定义。模型请求掷骰，由宿主产生点数，把结果交回模型续写。关闭条目后，该工具也应消失。这是说明机制的假设场景。

上游按 `prompt_order` 中 character_id 为 100001 的顺序表，应用本轮条目条件后取得启用的 identifier。只注册同 identifier 下 valid、enabled 都为真的绑定。定义由绑定代码生成，同名冲突保留第一个。条目开关和条件决定工具是否可用，模型决定是否请求调用。普通提示词、正则和合并历史都可以独立工作。

## 后续设计

1. **Player 原生工具**。以单次纯计算工具验证执行路径。声明、执行器、调用记录分开，模型只接触声明。每轮锁定工具表、参数范围、最大调用次数、时限、输出长度及总预算。转正文和执行互斥。以生成 ID 与调用 ID 保存状态，结果和续写归属当前候选。取消后停止续写，重启不重放，切换分支不重复执行。需要向用户展示额外模型请求。
2. **社区条目绑定**。复用原生工具协议，按当前预设快照和本轮条目条件生成工具表。先验证切换预设、同名冲突、重试、辅助生成及模型不支持的情况。当前不求值 `ToolBindings.code`，不动态注册 action。将来需要单独设计宿主访问权限、资源约束与执行隔离。

每项以能复现的最小夹具和适配器请求或输出为验收依据。新社区样本只记录中性编号、哈希与具体启用字段。仅出现配置容器不能证明某项玩法依赖它。
