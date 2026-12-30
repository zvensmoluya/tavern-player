# EJS 提示词模板

Player 在发送前执行选中的作者模板。例子中的世界书条目先按变量选择是否参加扫描，命中后再把角色名和当前楼层写入提示词。

```ejs
@@if getvar('scene.open', { defaults: false })
<%= charName %> 在第 <%= lastMessageId + 1 %> 条消息时入场。
```

同一个条件放进预设正文时，写成 `<% if (getvar('scene.open')) { %>…<% } %>`。预设是否启用、SPreset 条件和生成类型先决定条目能否入选。条目即使入选，模板也可能输出空串。检查实际发送内容时看最终消息与请求预览。

对照 [ST-Prompt-Template 1.17.10.1](https://github.com/zonde306/ST-Prompt-Template/blob/49bc7edb87fa41f2283d5eec31c91a73ce9338dd/manifest.json) 的[功能说明](https://github.com/zonde306/ST-Prompt-Template/blob/49bc7edb87fa41f2283d5eec31c91a73ce9338dd/docs/features_cn.md)、[生成处理](https://github.com/zonde306/ST-Prompt-Template/blob/49bc7edb87fa41f2283d5eec31c91a73ce9338dd/src/modules/handler.ts)、[变量](https://github.com/zonde306/ST-Prompt-Template/blob/49bc7edb87fa41f2283d5eec31c91a73ce9338dd/src/function/variables.ts)和[注入](https://github.com/zonde306/ST-Prompt-Template/blob/49bc7edb87fa41f2283d5eec31c91a73ce9338dd/src/features/inject-prompt.ts)。Player 使用自己的 QuickJS 宿主与编排顺序，未装载上游的浏览器插件。

## 一轮生成

1. 普通发送、重新生成和使用预设的网页辅助生成各自截取历史、所选候选与变量。重新生成排除将被替换的回复。网页辅助生成遵循指定的历史范围。
2. 网页会话从启用书中读取 `[InitialVariables]` 或 `@@initial_variables`。正文可经模板生成 JSON 或受限 YAML 对象。按书和条目顺序递归合并对象，后项替换数组。拒绝自定义对象、锚点、合并键和重复键。格式无效时跳过并记录诊断。初始值只供本次读取。
3. 处理世界书条件和预处理，执行生成前钩子，再进行普通世界书扫描。普通条目经筛选、Regex、宏与 EJS 得到文字。本条求值结束后，其定义与注入可供后续模板使用。
4. 按预设顺序分别求值正文、角色覆盖和被引用的原提示、角色描述、性格、场景及相应格式。支持世界书格式、深度提示、示例对话、示例前缀、新对话提示和助手预填。各来源的 EJS 标签需独立配对，不能跨条目拼接代码。支持 `print`、异步调用、控制流、原文输出和空白裁剪。生成阶段 `<%=` 与 `<%-` 均按文字输出。
5. 生成后钩子可读 `generateBuffer`，内容是前置钩子与当时编排正文的拼接，尚未做消息重组或协议映射，排除玩家本轮提示。接着展开命名注入、绑定结构化消息、执行位置注入，再做合并与请求映射。重新编排时从同一轮缓存复用相同请求的输出和数据变化。

## 可以读取的内容

| 接口 | 范围 |
| --- | --- |
| `variables`、`getvar` | 初始值、聊天变量、选中候选独立变量、MVU 检查点按顶层依次覆盖。支持路径、`defaults`、`index`、`clone`。快照只读，`noCache` 仍读本轮快照 |
| `getLocalVar`、`getMessageVar`、`findVariables` | `local` 读聊天变量，`initial` 读默认值，`cache` 与未指定楼层的 `message` 读合并值。显式 `message` 支持 `withMsg` 的 `id`、`role`、`swipe_id`，只提供当前选中的候选。可向前查找可见历史中的变量 |
| `getChatMessage`、`getChatMessages`、`matchChatMessages` | Prompt 投影后的历史，含负索引与角色过滤。保留上游范围重载和右端不含的语义 |
| 上下文 | `userName`、`charName`、`assistantName`、`model`、`lastMessageId`、最近玩家和角色正文与索引、`runType`、`generateType`、`generateBuffer`、`isDryRun` |
| `await getwi(...)`、`getWorldInfo` | 标题、正则、具名书、书内 UID 和附加对象。优先当前引用所在的书或第一本有可引用条目的书。未指定书的标题可继续跨书查找。无匹配返回空串。可显式引用未自动启用的普通条目，玩家停用项与专用钩子除外。嵌套模板可读 `world_info`，循环引用会阻止请求 |

## 世界书与注入

- 正文开头连续的 `@@` 指令参与解析。`@@if` 接受单行 JavaScript 表达式。`@@activate` 视为常开，`@@dont_activate` 抑制自动激活。玩家指定的始终注入优先，仍需通过来源检查并产生有效文字。`@@preprocessing` 或标题中的 `[Preprocessing]` 允许在扫描前求值正文与两组关键字，正文结果可触发递归。每个顶层模板都使用独立引擎，`@@private` 无需切换引擎。
- `[GENERATE:BEFORE]`、`[GENERATE:AFTER]` 与无参数的 `@@generate_before`、`@@generate_after` 按插入顺序生成前后独立系统消息。专用条目遵循 Player 启用状态和概率，绕过普通关键词扫描。
- `define('npc.rank', 5)` 供后续模板以 `npc.rank` 读取，只能共享 JSON 数据。可选第三参数控制合并。定义和注入均限本轮。普通 JavaScript 局部变量不会跨顶层模板传递。
- `injectPrompt('notes', '文字', 20)` 按顺序写入，`<%- getPromptsInjected('notes') %>` 放置出口，`hasPromptsInjected` 查询当时是否已有写入。相同键与正文去重，指定 UID 后按键与 UID 覆盖。普通世界书正文在条目求值时固定出口，其他生成模板允许后写先读。初始变量、条件、预处理和最后的 `@INJECT` 阶段不提供这组接口。
- 标题如 `@INJECT target=user,index=-1,at=before,role=system`。按位置或角色先插入，再以忽略大小写的 JVM 正则匹配首条消息。位置和角色序号从 1 起，0 同首项，负值从末尾数，`pos=-1` 插在末条之前。保留玩家发言与本轮提示、工具调用与结果的组合。找不到目标时跳过并记录原因，始终注入项则阻止请求。

## 来源和限制

世界书程序按来源哈希登记，包含条件、初始值和预处理中的动态关键字。改写或新增的未登记程序不能执行，跳过时也不把源码直接发给模型。玩家改写的角色设定含模板时会跳过该字段。宏与 Regex 不能改变原有 EJS 代码或插入新标签。历史、玩家身份、回复与模板输出不会整体再次作为程序编译。

旧会话和已添加的世界书副本沿用保存的模板登记表。只登记过正文的旧快照可能缺少独立的条件、初始变量或动态关键字。遇到 `EJS_UNREGISTERED_SOURCE` 时可用原卡新建对话验证。Player 不会从已被脚本改动过的会话内容自动补登记。

顶层求值默认限时 2 秒，QuickJS 内存上限 32 MiB。每轮最多缓存 128 次不同求值。每次输入连同按需读取总计不超过 2,097,152 个 UTF-16 代码单元，单次正文上限 262,144。世界书引用至多 128 次、嵌套至多 8 层。命名注入展开至多 8 轮，每段展开后最多 1,048,576 个代码单元。执行错误、循环出口或超过执行限制时终止本次发送。

未提供 DOM、网页私有全局对象、持久写变量、函数共享、跨轮粘性注入、注入后处理、预加载生命周期、按消息索引的生成钩子、回复渲染钩子和 `window.EjsTemplate`。专用阶段无法处理时跳过并记录诊断。使用可选访问或自行捕获异常的模板仍可能走作者的默认分支。

## 离线验证

`EjsCommunityPresetTest` 按 SHA-256 从本地 `source/` 读取[四份预设](community-samples.md)。完整哈希与逐项开关组合保存在[测试代码](../../app/src/test/java/io/github/zvensmoluya/tavernplayer/conversation/EjsCommunityPresetTest.kt)，原件缺失时按条件跳过。四份先验证默认组合，再显式启用 P-02 的九个和 P-03 的两个模板。测试检查空分支、实际预览文字、五种协议请求体是否残留标签，以及角色字段和世界书条目是否各出现一次。P-02 还用两种状态验证同一模板的取值和条件块能改变实际请求。测试不加载网页脚本，也不访问真实模型。

`PromptTemplateGenerationTest` 以合成条目覆盖分支开关、角色覆盖、钩子、跨条目传值和数据隔离，也验证单书预算填零时的注入结果。`EjsSnapshotTest` 与 `ChatViewModelTest` 覆盖候选和重生成。宿主契约还由 `tools/mvu-probe` 的 Node 测试、应用 QuickJS 及共用设备测试代码覆盖。
