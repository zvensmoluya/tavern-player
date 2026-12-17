# SPreset 结构化消息与工具设计

更新于 2026-12-17。Player 支持静态结构化示范、函数声明和调用转正文。需要本机执行的工具分为原生掷骰和[社区预设工具](#社区预设工具)，分别按对话授权。网页不能注册工具。对照[实现架构](../architecture.md#spreset-预设增强)中记录的 SPreset 版本及酒馆提交 `8172dcd0`，重点检查 `applySPresetMessageInjections`、`wrapSPresetOutputGenerator`、`getActiveEntryIdentifiers`、`syncSPresetToolRegistrations` 和酒馆的 `ToolManager.invokeFunctionTools`。

## 无需执行工具的两条路径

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
4. 成功时，工具专用结束原因转换为 stop。只有普通正文进入后续历史。格式化失败则保留模型原始正文并报告未完成，无正文时不能冒充成功。声明本身不授予执行权限。进程退出后不重放调用。
5. 打开「上下文 → 技术详情」查看适配后声明、示范调用和结果以及省略项。签名仅标记存在。编排详情按需加载，存储规则见[会话存储](../conversation-storage.md)。

## Player 原生掷骰

在聊天「更多 → 掷骰工具」开启，默认关闭。试着发送“请调用掷骰工具掷两枚六面骰，合计至少 8 点时开门，否则敲门”。模型可以直接回复，也可以请求 `player_roll_dice({"sides":6,"count":2})`。例如本地得到 `{"sides":6,"count":2,"rolls":[5,4],"total":9}`，模型收到点数再续写。文字由模型生成，实际结果以「上下文」中的记录为准。技术详情列出续写尝试、是否收到响应、输入计数及输出上限。

1. 授权随本对话保存，新分支继承。主聊天发送、重试和重新生成各自捕获本轮开关、预设与连接。预设启用调用转正文时暂停掷骰。网页辅助生成、导入和连接测试不提供此工具。声明在最终请求脚本完成后加入，按 `auto` 发送，参与本地裁剪及适配后计数。
2. 只接受完整、正常结束的一次调用。调用 ID 最长 256 个字符，不与静态示范重名。参数最多 1024 个 UTF-16 代码单元，只允许必填的整数 `sides`（2 至 1000）和可选整数 `count`（1 至 20，默认 1）。本地计算限时 1 秒，最多返回 20 个点数和 20,000 的总点数。未授权函数、多个调用或无效参数会中止，不把原始参数当成正文。
3. 先保存结果，再用同一请求快照追加助手调用和配对结果。续写不重跑预设编排、变量求值或世界书选取，清空尾部预填充并设 `tool_choice=none`。两次请求共用输出预处理会话，第一段原文用于回传，处理后的正文顺序拼接。只有一个回复候选，工具消息不会混入下一轮聊天历史。每轮至多多一次计费生成，输入上下文会再次发送。即使模型仍返回调用，也不再执行。
4. 续写从编排后的输出额度扣除首段已用量。服务未报告时按生成的文本、推理、函数名和参数的 UTF-8 字节数估算。重新校验带工具结果的输入，续写上限取剩余额度和上下文余量的较小值，额外请求始终带上限。没有余量时停止，保留已收到的正文。两次请求的用量按服务已报告的字段累计，估算不代表账单。原生计数接口与端点探测不计作生成。
5. 工具结果随候选保存。停止会取消尚未完成的验证或模型请求，重启、切换候选及分支不补发。显式重试和重新生成可以产生新点数。存储与空候选规则见[会话存储](../conversation-storage.md)。

原生调用用 `toolReplay` 临时保留当前协议需要的内容，最多 4096 段、约 1 Mi 个 UTF-16 代码单元。签名和加密推理不由 Player 生成。Chat Completions 和 Responses 在原生首轮关闭并行调用。Responses 请求返回加密推理项，OpenRouter 只保留指定的推理字段。Claude 回传带签名的思考块及遮蔽块，缺少必要签名时拒绝调用，剩余预算不足以延续手动思考时停止续写。Gemini GenerateContent 保留分段及签名位置，无 ID 的调用只在本机关联编号。Interactions 按思考步骤回传。

验收入口包括 `PlayerDiceToolTest`、`PlayerDicePromptTest`、`ToolGenerationTest`、`ToolReplayTest`、`SPresetRequestMappingTest`、`ChatViewModelTest`、`ChatScreenTest` 与 `RoomConversationRepositoryTest`。这些检查基于本地夹具。真实服务可能不支持声明、指定工具选择或回传推理。

## 协议映射

| 协议 | 静态示范及限制 |
| --- | --- |
| Chat Completions | assistant.tool_calls 与 role=tool。普通兼容连接不附带预设推理或签名。DeepSeek 映射 reasoning_content。OpenRouter 保留 reasoning，签名转为 reasoning_details 并关联调用 ID。 |
| Responses | function_call 和 function_call_output 通过 call_id 关联。无法从预设恢复原生推理项，省略并提示。 |
| Anthropic Messages | tool_use 和 tool_result 内容块。thinking 需要推理和签名齐全。开启思考时强制工具选择会省略并提示。 |
| Gemini GenerateContent | functionCall 和 functionResponse，按需把顶层签名移到首个调用。响应支持完整 args 对象，遇到 partialArgs 路径分片会报协议错误。没有 ID 的调用按出现顺序独立处理。 |
| Gemini Interactions | function_call 和 function_result 步骤。推理摘要与签名保留在 thought 步骤，调用级签名省略并提示。 |

结构化示范里的签名来源于预设，模型服务仍可能拒绝，与当前会话的模型签名分开处理。回归覆盖 `StructuredMessagesTest`、`PresetToolsTest`、`StructuredRequestTest`、`GeneratedToolCallTest`、`SPresetRequestMappingTest`、`SPresetToolReplyTest`、`SPresetOutputPreprocessingTest` 与 `RoomConversationRepositoryTest`。这些夹具验证本地行为，不代表线上每个模型都接受同一请求。

## 社区预设工具

例如预设作者可以提供一条商店规则，约定买东西时由模型调用 `buy`。作者编写余额检查和扣款逻辑，播放器负责注册、校验、执行和回传。无需在播放器中预先登记商店、商品或函数名。

下面是可导入的最小示例。角色初始有 10 枚金币，买两件后剩 4 枚。如果模型直接回复，播放器不会扣款。

```json
{
  "prompts": [
    {"identifier":"shop","role":"system","content":"Use buy to purchase items. Only confirm a purchase if buy succeeds."},
    {"identifier":"chatHistory","marker":true}
  ],
  "prompt_order":[{"character_id":100001,"order":[
    {"identifier":"shop","enabled":true},{"identifier":"chatHistory","enabled":true}
  ]}],
  "extensions":{"SPreset":{"ToolBindings":{"shop":{
    "enabled":true,"valid":true,"uuid":"shop-v1",
    "code":"const price=3; return {name:'buy',description:'Buy one or more items',parameters:{type:'object',properties:{count:{type:'integer'}},required:['count']},async action({count}){const v=getVariables(); const balance=v.balance??10; if(count<1||price*count>balance)return {ok:false,balance}; v.balance=balance-price*count; await replaceVariables(v); return {ok:true,balance:v.balance};}};"
  }}}}
}
```

### 授权和条目开关

1. 导入、编辑和切换预设只读取绑定配置。存在 `enabled` 和 `valid` 均为布尔真、代码非空的绑定时，聊天「更多 → 预设工具」显示绑定数。只有信任来源才开启。授权覆盖当前预设的这组代码，包含暂时未开启的提示条目，分支继承。改变代码、有效绑定集合或绑定顺序会使旧授权失效。单独切换提示条目无需再次授权。
2. 每次主聊天生成根据 `prompt_order` 中 character_id 为 100001 的顺序表和本轮条目条件确定可用标识。查找 `extensions.SPreset.ToolBindings` 或旧版配置中同标识的绑定，按绑定表顺序注册，同名保留首个有效声明。`player_roll_dice` 是保留名。调用转正文优先，暂停两类本机工具。
3. 绑定的 `code` 是函数体，接收 `console` 并返回含 `name`、`description`、`parameters`、`action` 的对象。定义阶段可以读会话，即使模型最终没有选择工具也会运行定义代码。同一轮复用闭包，只有合法调用才进入 `action(parameters)`。支持异步 action、可选 `displayName` 和异步 `formatMessage(parameters)`。
4. 一轮最多执行一个工具，包括原生掷骰。普通工具把 JSON 结果发给当前模型，可能增加一次计费生成请求。工具描述和结果都可能带出脚本读到的对话信息。续写、预算和协议沿用掷骰路径。静默绑定 `stealth:true` 在本地结束本轮，不保存调用参数或返回值，不回传、不续写。有正文时保留正文，只有工具操作时不创建空回复。
5. 在「上下文 → 技术详情」查看未授权、暂停、声明错误、同名冲突等诊断，以及普通调用的声明、参数、结果与续写情况。导入时发现的无效配置仍在预设卡片上提示。

### 作者代码能使用什么

- 每轮单独建立 QuickJS 环境。复用酒馆助手的变量、消息、会话世界书和已有 MVU 数据接口，提供 `TavernHelper`、`_`、`substitudeMacros`、当前预设只读视图和部分只读 `SillyTavern.getContext()`。消息视图截至本轮玩家发言。脚本不能删除或替换当前回复所依附的玩家候选。
- 修改在内存中暂存。普通工具随续写成功保存，静默工具随本轮正常结束保存。抛错、取消、超限或续写中断时丢弃。已经交给模型的结果无法撤回。切换候选不撤销已保存的历史消息和世界书编辑。
- 没有 DOM、插件事件、远程模块、网络、文件、连接凭据、跨对话写入、全局资源写入或额外生成接口。只有依赖已支持接口的绑定可以直接使用。预设、角色与原始素材库不会被工具改写。
- 支持常用 JSON Schema 类型、属性、必填项、枚举、数值范围、字符串模式、数组和组合约束。未知约束或引用会跳过声明并提示。每轮最多 128 个声明，含原生掷骰。绑定工具的参数上限为 16,384 个 UTF-16 代码单元，返回结果上限为 32,768 个。QuickJS 内存上限 64 MiB，单项定义执行限时 250 毫秒，动作脚本执行限时 1 秒，单轮宿主调用最多 64 次。

验证使用 `SPresetToolBindingsTest`、`QuickJsSPresetToolsTest`、`ToolParametersTest`、`ToolGenerationTest`、`SPresetToolReplyTest` 和 `tool-host.test.mjs` 中的自建夹具。本地抽查的四份社区预设均未启用有效工具绑定。仅有配置容器不能证明该预设依赖此功能。
