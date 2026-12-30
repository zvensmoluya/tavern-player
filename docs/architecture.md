# Tavern Player 当前实现架构

> 状态：描述当前仓库已经建立的边界，更新于 2026-12-23。默认网页消息区、宿主桥和原程序装载已接入，范围见[网页运行契约](web-runtime.md)。
>
> 产品与兼容性决定见 [`product-direction.md`](product-direction.md)。

## 模块

```text
app ───────────────> model-gateway
 │
 └─> conversation-core ─> content-core
```

- `content-core` 是纯 Kotlin 内容层，负责 Character Card 与 ST OpenAI Preset 的检测、解码、规范化模型、完整来源保留、导出和兼容性诊断。
- `conversation-core` 是纯 Kotlin 对话运行层，负责 Macro、Regex、World Book、Prompt、token accounting 和一次生成事务。
- `model-gateway` 是协议边界，负责协议原生请求、最终 token 验证和流式响应。
- `app` 负责 Android 文件访问、私有仓库、Compose 界面、生命周期和流式持久化。

模块边界刻意把“不可信角色卡内容”与网络、文件系统和 Android UI 隔开。纯 Kotlin 内容层不自行联网或运行浏览器；作者页面/后台脚本由 app 层隔离 WebView 执行，MVU/EJS 由 QuickJS 宿主执行。

## 网页运行路径

`BrowserProgramReader` 保留原文与来源，`BrowserProgramPreparer` 仅解析并识别登记公共模块。`BrowserSession` 连接 Android WebMessageListener 与可信外壳，`BrowserConversation` 负责身份/版本校验、同步视图快照与纯状态提案；`ConversationSession` 统一持有可写会话、已提交基线、版本与生成任务，串行提交玩家与作者页面的会话操作；`ChatViewModel` 只做生命周期和 UI 适配。网页消息修改不调用用户编辑的 Macro 重处理或截断入口。

网页外壳先创建一个持久作者会话协调 iframe，再挂载消息和后台脚本。`session.mjs` 统一保存共享对象、事件监听器、待提交视图和命令队列；各 `host.mjs` 保留页面身份与原生传输入口。作者内容与协调器同源，通过实际对象引用共享函数和回调；协调器仍与可信外壳不同源且不直接访问原生桥。原生事实事件只向协调器分发一次，销毁页面按所属身份清理监听器、等待及排队操作。

普通流式文字通过 DOM 修补续写；静态富文本在持久 iframe 内清洗并更新，保留未变节点和用户输入状态。展示缓冲未完整 HTML/CSS，作者交互页面仍在最终事务保存后启动，准备完成再替换可见占位。源码或候选变化按作者页面生命周期重建，静态修补不会用于可执行作者页面。

可信外壳和作者兼容父页面使用不同来源；消息和后台脚本各自持有候选/脚本身份。初次快照、后续增量、50 ms 合并更新、先保存后确认、失败停止实例及销毁取消均由生产路径实现。新建记录标记为 `BROWSER`。列表与打开入口只接受网页会话，旧原生记录留在原存储中。

网页图片命中已有持久资源索引，缺失图片按需补入。`WebResourceRepository` 独立保存 HTTPS 静态资源，URL 在会话内绑定首个内容哈希，重定向模块/CSS 保留最终解析基址。具体协议、容量、接口、恢复和验证命令集中维护在[网页运行契约](web-runtime.md)。

## Tavern Shelf 接收

`app` 中的 `ShelfTransferClient` 消费 Tavern Shelf Transfer Protocol v1。角色库和两处预设管理页共用扫码入口取得短期 URL；Android 17 在首次连接前请求本地网络权限。客户端读取 manifest 和原始 source，限制为现有 32 MiB 导入上限，并核对字节数与 SHA-256 后按 `kind` 路由到现有仓库：

- `character` 进入 `CharacterRepository`；
- `preset` 从角色库进入主笔预设库。预设管理页只接收此类型，在下载原件前检查 `kind`，由当前页面的 `PresetViewModel` 导入对应的 `PresetRepository` 并启用；
- `worldbook` 进入 `WorldBookRepository`，校验独立 ST World Info / Character Book JSON 并默认停用。

二维码 URL 只用于当前接收，不进入持久化状态。Shelf 使用局域网明文 HTTP，因此 Android 应用显式允许 cleartext；该能力只由 Shelf 接收入口触发。

## Character 内容层

`CharacterCardImporter` 支持 V1、V2、V3 JSON 与带 `tEXt` metadata 的 PNG / APNG。它执行输入大小、PNG chunk / CRC、base64、UTF-8 和必选名称校验；同时存在 `ccv3` 与 `chara` 时采用 `ccv3`。

导入结果规范化为不可变 `CharacterAsset`，并保留：

- 官方角色字段、开场、备用开场、原始 examples 和 Prompt overrides；
- V3 nickname 派生的 prompt name；
- depth prompt、内嵌 Character Book 与 Character Regex；
- 未识别的官方字段、extensions 和资产 URI；
- 来源格式、规范版本、SHA-256、原始 JSON 与兼容性诊断。

导入只识别与保存来源，不执行程序或抓取远程依赖。新建网页会话通过独立 BrowserProgramReader/BrowserProgramPreparer 装载声明范围内的原程序；未知能力继续报告限制。

## Preset 内容层

`PresetImporter` 只接受不超过 32 MiB 的可识别 ST OpenAI / Chat Completion JSON。它解析 Prompt 定义池、`character_id=100001`（兼容 `100000`）的全局 order、未使用定义、legacy prompt、generation / control settings 和 Preset Regex。缺失定义的引用通常跳过并告警。`worldInfoBefore` 和 `worldInfoAfter` 的引用本身就能指定位置和开关，单独保留在原顺序中。助手修改可见提示词时保留这些引用。导入、编辑与导出均不补造定义。

完整当前对象保存在 `PresetAsset.source`，不可变恢复点由 `PresetAsset.initialState` 保存完整初始 source；恢复设置时保留当前资产名称。未知字段、Provider / 模型选择、endpoint、自定义 headers/body 和凭据形字段都是惰性内容：可以落盘和重新导出，但不会自动改变 Player 连接、发起网络请求或获得脚本执行权。`PresetExporter` 把编辑后的正式字段合并回完整 current source；内容指纹基于合并后的规范化 JSON。

`BuiltInPresets.default` 是内置恢复基线：ST 默认 Prompt 骨架、中性 main prompt、无额外文风限制、context 不设人为上限、回复上限 32768。为完整正文、思考及变量更新保留充足输出空间，不用过低预算作为常规聊天或实测配置。仓库可以持久化同 ID 的当前调整版本，但删除和恢复基线仍由代码内置版本约束；已有保存的预设参数保留，需调整回复上限或恢复默认基线才使用新值。

`PresetGenerationSettings.disabledParameters` 保存请求控制的显式拔插状态。关闭不会清空最后编辑值；导出会移除对应 ST 顶层字段，重新导入时也由字段是否存在恢复开关。内置默认只开启回复上限，避免无意义的 sampler 默认值进入不同 Provider。

Preset 编辑与仓库行为：

名称大小写不敏感且唯一；重复内容复用已有资产，同名异内容自动编号。删除 active 项会原子回退到内置默认。

导入、内置和“另存为”分别捕获不可变初始版本，当前编辑不覆盖该恢复基线。编辑采用显式保存；带修改返回时必须选择保存、放弃或继续编辑。“另存为”从当前草稿创建并立即启用新 Preset；导出 JSON 使用当前草稿。

从 Preset 列表进入编辑器会打开该项的草稿。主界面只把实际 `prompt_order` 中的普通 Prompt 与 Preset Regex 投影为快速开关。已编排的结构插槽按已知标识符或 `marker` 识别，在「名称、格式与结构」中单独显示。Prompt 开关只修改既有 order entry 的 `enabled`，不插入、移除或移动队列，未编排定义继续完整保留。

开关直接修改草稿，点击条目名称进入详情。导入与保存提示显示在列表外。从详情、请求参数或结构设置返回时保留主列表的滚动位置。文本处理详情先显示规则作用和处理位置，匹配与替换内容按需展开。

在详情或批量调整页删除时，`planRemoval` 在后台从当前草稿生成确认清单和修改结果。确认时核对原草稿，保留最近一次删除前的草稿供撤销。结构 marker、已知结构标识符、SPreset 配置和 ID 冲突的正则受保护。按 ID 移除提示词定义、各排序表引用、旧式提示字段、对应工具绑定及结构化示范的调用与结果。移除正则时同步清理已知的绑定副本和分组索引，避免重新导入后从旧格式恢复。保留未知扩展，不尝试改写手写宏与脚本。保存后仍使用原有恢复基线。

Prompt 文本与兼容字段、Preset 名称 / 控制格式 / 结构 marker、模型请求参数分别位于独立次级页面。请求参数可逐项开启或关闭；关闭时保留本地值，但从兼容 Provider 请求和 ST 导出中移除。切换 Provider 不反向修改 Preset，Provider 协议必填值由播放器的安全预算补齐并进入诊断。

### SPreset 预设增强

Player 从预设快照读取配置，导入时不执行脚本，无需安装社区加载器。行为对照来自 2026-12-17 查阅的脚本（加载器 SHA-256 前缀 `0e8d40e3`，远端实现 ETag `6af2c142-46dc3`）及本地中性样本。范围限于以下功能。

| 输入 | Player 行为 |
| --- | --- |
| `extensions.SPreset` | 使用当前对象。字段缺失时才读取 `SPresetSettings` 提示词正文中的 JSON。该提示词和 `regexes-bindings` 是配置，不发送给模型。导入时把 `role=model` 归为 assistant。 |
| 预设正则 | 非空 `extensions.regex_scripts` 优先，缺少此字段时兼容顶层 `regex_scripts`。原生列表为空时取 `RegexBinding.regexes` 或旧 `regexes-bindings`，补入 `prompt_order[1].xiaobai_ext.regexBindings.scripts` 中未出现的 ID。导出使用原生列表，删除全部规则时一并清空旧副本。旧库加载时保护从非空原生列表主动删空的记录。 |
| `MacroNest` | 对提示词按闭合顺序从内向外求值。内层返回值直接作为外层参数，结果中的花括号按字面量保留。沿用 Player 支持的宏、32 层和 1 MiB 限额。 |
| `spreset_condition_enabled` | 在主生成、重新生成、使用预设的网页辅助生成开始时，分别以 `normal`、`regenerate`、`quiet` 求值 `spreset_condition_script`。布尔值只覆盖本轮 order 开关，原有触发类型仍生效。EJS 补算、上下文和 Provider 重裁剪复用该决定。 |
| `ChatSquash` | 支持全消息或仅历史、按标签启用和移除标签、角色映射、连续同角色前后缀、字面量或正则分隔、重分段和常用 Clewd 空白指令及内联替换。沿用 JVM 正则语义，不能保证覆盖全部 JS 正则。 |
| `squashed_post_script_enable` | 开启合并时，每段合并正文在 Clewd 处理后、重分段前交给同步函数。关闭合并时，函数可原地修改或返回消息数组。条件标签未命中时跳过合并和脚本。失败时保留脚本之前的值并记录诊断。 |
| `FinalRequestProcessing` | 同步或异步函数可修改 `request` 并返回 undefined，也可返回替代对象。可读 `provider`、`model`、`source`、`stream`、`preview`。失败、尝试切换连接或返回不支持的字段时，以 `SPRESET_FINAL_REQUEST_FAILED` 中止发送。 |
| `ForcedPostProcessing` | 先给请求填入 `custom_prompt_post_processing`，最终请求脚本可以覆盖它。脚本后再执行相邻同角色合并（merge）、转换中间 system（semi）、补首轮 user（strict）、合成 user（single）或不处理（空值）。claude 按合并处理，带 `_tools` 的模式只支持纯文本部分。 |
| `OutputPreprocessing` | 主正文增量经脚本后进入预览、保存与后续正文处理。每次生成独立维护闭包、state 和 hold，结束时调用一次 final。出错时以模型原文替换已处理前缀，后续正文直通。推理、签名、用量和独立状态事件不经过脚本。 |
| `MessageInjections` | 条目按 identifier 绑定推理、签名、函数调用与结果。允许空正文。应用条目条件后按消息顺序核对调用和结果，整组参与预算与裁剪。历史和请求脚本能看到示范调用与结果，不能拆开或改写这组消息。 |
| `OutputPreprocessing.consumeToolCalls` | 与输出处理同时启用时允许顶层或最终请求脚本中的 `tools`、`tool_choice`。五种协议的流式响应在正常结束后汇总调用，按序将参数提取或经自定义 `toolCallFormatter` 格式化后交给同一正文处理会话。 |
| `enable_stop_string` | 合并和停止开关均开启时，纯文本或 JSON 字符串列表按原序去重。即使本轮未命中合并标签也生效。Chat Completions 取前 4 个，Gemini GenerateContent 取前 5 个，Anthropic Messages 和 Gemini Interactions 传递列表。Responses 及匹配 o3、o4 的 Chat 模型省略。裁减和省略写入请求诊断。 |

条目条件在独立 QuickJS 实例中执行，支持返回布尔值的同步或异步函数。只提供 `model`、`source`、`type`、当前 `entry`、`provider` 摘要以及 `chat` 中的 name、mes、is_user、is_system。来源按连接协议和已知服务判断，未知 OpenAI 兼容地址归入 custom。每条最多 250 ms、32 MiB 堆、1 MiB 栈，输入最多 2,097,152 个 UTF-16 代码单元，整批时间预算 2 s。没有宿主桥、网络、凭据或页面环境。异常、超时和非布尔结果只停用该条，诊断不回显异常正文。

消息重组只改本次发送投影。保留本轮提示、强制世界书内容、状态消息、具名消息和推理签名的边界。合并使用有界执行器，超时、分段失败或结果为空时回退原消息并记录诊断。预算按重组后的正文核算，仍按原来源裁剪。前后缀宏只提交最终成功的那次变量和随机数进度。

最终请求使用酒馆适配前的字段。允许编辑文本消息、stop、消息整理模式和已开放的采样、推理强度、详略参数。max_tokens 只能在原预留范围内缩小，裁剪仍按原上限留足空间。模型、来源、流式开关、生成类型、用户名和角色名固定。脚本无权访问 HTTP 请求头、凭据或连接地址。适配器继续检查模型能力、参数范围并报告省略项。编排预算会按裁剪后的不同输入重新求值，最后一次有效结果直接交给适配器。

这些脚本沿用上述 QuickJS 隔离和单次限额。历史和最终请求脚本每类每轮累计执行预算各 2 s。正文脚本仅处理 `main` 通道，接收 chunk、hold、buffer、raw、output、state、stream 和 final，返回增量字符串或带 output、hold、state 的对象。处理时间累计预算 10 s，等待模型不计时。使用预设的网页辅助生成沿用这条路径，裸请求不套用预设。

条目工具绑定（`ToolBindings`）在导入时只解析数据。聊天「更多 → 预设工具」授权本对话中当前预设的绑定代码后，`QuickJsSPresetTools` 在本轮条目条件确定后、初次编排前创建专用 QuickJS 环境。按绑定顺序读取声明并保留 action 闭包，重新裁剪不重复注册。静态示范和最终请求脚本不能新增可执行工具。独立的 `tool-host.js` 复用酒馆助手的数据接口，`PresetToolHost` 在当前对话副本上应用变更，不加载网页、插件或远程脚本。

原生掷骰由对话开关授权，默认关闭。主对话编排在预设最终请求脚本之后加入受限的 `player_roll_dice` 声明，计入裁剪预算。预设调用转正文优先。完整接收一次合法调用后，播放器保存点数并复用同一编排快照，将调用及结果追加给同一模型。续写禁用再次调用。两段流共用一个输出处理会话和候选，只在最终结束时提交回复与 MVU。详见[结构化消息与工具设计](reference/spreset-tools.md)。

回归入口为各模块的 `*SPreset*Test`、`PresetRepositoryTest`、`RoomConversationRepositoryTest`、`GenerationRequestMapperTest` 和 `ProtocolClientsTest`。本地样本测试按 SHA-256 识别四份预设，缺少素材时跳过。功能开关、异常和实际请求字段由独立夹具覆盖。

## 全局 World Book

接入与验证记录见[全局世界书](archive/global-world-books-20260915.md)。

`WorldBookImporter` 接受至多 32 MiB 的 UTF-8 JSON：ST World Info 的 `entries` 对象，或独立 Character Book 的 `entries` 数组。ST 扁平字段先归一化，再复用角色书解析器；重复 ID、无效条目拒绝整份导入。保留原始 JSON 和字段诊断，不执行程序。字段基线参考固定 [ST world-info.js](https://github.com/SillyTavern/SillyTavern/blob/8172dcd0ee672d3cd9a5e5f7af134f91a45cd2b8/public/scripts/world-info.js)。

`WorldBookRepository` 异步读取独立原子 manifest，保存来源、不可变导入定义、启用状态和玩家覆盖，先落盘后发布；损坏文件不自动覆盖。书 ID 使用独立全局命名空间；同源重复导入复用已有项，不改变启用状态。复制藏书时，以当前内容建立新的恢复基线和 ID。

角色详情支持保存整本附带书或单一条目。保存单条时按原始列表下标从解析定义及导出 JSON 中取出同一条目，以阅读器的条目标题命名，保留书级扫描和预算设置。同源复用规则同文件导入。「从书库添加」将条目正文、使用方式和原始模板哈希冻结为 `BorrowedWorldBook`，与来源书 ID 一起保存在会话的 `worldBookState`。副本使用独立的书和条目 ID，支持会话内调整和恢复到添加时的版本。

生成开始捕获 `GlobalWorldBookSnapshot`，计入角色附带书、会话副本及启用的书库原书。对已有副本的来源 ID 跳过全局版本，移除副本后重新读取全局启用状态。Provider 重裁剪复用同一份捕获。全局条目继续使用现有 `WorldBookEngine` 和 required 注入保证；timed state 进入该会话的 runtime checkpoint。网页会话为原始 EJS 建立哈希引用，编辑模板后沿用来源变化的跳过／强制失败规则；原生模式不新增模板执行能力。全局库不暴露为作者脚本可写的共享状态。

共享总预算依次分配给角色附带书、按添加顺序排列的会话副本、按库内顺序排列的全局书。各书显式预算照常生效；分组和递归限于书内，注入按原位置及 order 合并。未新增跨书递归或 ST 可配置混排，也不按名称／正文去重。停用后不再参与；保存的计时检查点按既有引擎的代际规则处理。

复制藏书时保留来源结构和未知字段，合并正文与使用方式。角色、对话和书库共用阅读器。对话内按角色设定和扩展分页，扩展按书分组。书库管理入口位于「我的」。

## Conversation Runtime

性能路径更新（2026-09-15）：`DefaultTokenAccounting` 显式提供各条 prepared message 的可加和成本与请求开销。Context 裁剪先扣除已删除消息的成本，结束前再做完整请求校验；自定义非加和计数器继续逐次完整校验。Character Regex 与世界书关键词复用有界 Pattern 缓存，以实际展开/兼容改写后的源码和 flags 为键，每次匹配仍创建独立 Matcher，宏事务与规则诊断不缓存。实现及测量边界见[性能改进记录](performance-improvements-20260915.md)。

`GenerationPlanner` 是发送编排边界，当前由 `PromptCompiler` 实现。一次 generation transaction 依序处理：

1. USER_INPUT storage Regex 与 Macro；
2. prompt-side 历史投影；
3. 从选中候选和聊天检查点生成 EJS 快照，处理初始变量、世界书条件与预处理、生成前钩子，再执行世界书扫描、分组、概率、正文 Macro、Regex、模板求值、预算与递归。
4. examples、角色 / Preset overrides、模板、generation trigger、names behavior、system squash、depth prompt 和各 placement 注入；
5. Player 固定的 Conversation State system projection、assistant prefill 与 context 预算 / 裁剪；
6. Provider 最终计数与必要的重新裁剪。

深度、顺序和角色相同的提示按原顺序合并，相邻系统消息也可按预设合并。编排期间保留每组移除可选世界书内容后的文字和来源。预算不足时先裁早期历史和示例，再处理世界书。混合消息原位保留预设、角色提示和强制注入项，重算分隔符、来源偏移和请求成本。若必选内容仍超限则停止发送。诊断只把实际移除的世界书条目标为超出预算。

Macro 采用固定 ST 1.18.0（commit `8172dcd0ee672d3cd9a5e5f7af134f91a45cd2b8`）行为基线的新 Macro Engine 子集。local variables 的变更、稳定随机数和 World Book timed state 都属于求值事务：编排预览不会重复提交；请求成功准备后才提交 prompt runtime，完整回复的 AI_OUTPUT 投影在结束时提交。

Regex 来源顺序为 Preset 后 Character。canonical storage、Provider prompt 和安全 display 是不同投影；Provider 原始 reasoning / signature 不被破坏，当前 Preset 只控制其展示投影。斜杠字面量允许 flags 后有空白，裸正则的首尾空格参与匹配。开头的 JavaScript 正向后向断言会改写为保留前缀的等价前向匹配，编号捕获组与 `{{match}}` 仍按原规则求值，以避开 Android 可变长度 lookbehind 的性能陷阱。不支持的 JS 正则语义会跳过并报告，生产执行使用共享有界 worker 和 250 ms 单规则熔断；测试可以注入确定性执行策略。

每次新建 Conversation、发送、重试或 regenerate 都先深拷贝当前 active Preset。该不可变快照贯穿编排、Provider 请求和流式 output projection；运行期间的全局切换不改变已开始事务，下一次生成立即使用新资产。Generation plan 与 MessageVariant 保存名称、内容指纹和参数诊断，不保存可供运行时反查的 Preset 引用；历史 display 使用当前 active Preset 重投影。

World Book 的 sticky / cooldown 状态以 `bookId:entryId` 保存；delay 根据当前选中分支的消息数判断。自动模式保留角色字段扫描开关、分组、概率、递归、WORLD_INFO Regex 与预算行为，默认 scan depth 为 2、世界书预算为有效输入预算的 25%、递归关闭。历史修正与语义范围见[世界书阅读与编排修正](archive/world-book-reader-and-semantics-20260908.md)。

角色前后世界书的编排区分三种情况。

- `prompt_order` 有引用时使用其顺序和本轮开关。已有定义继续控制角色、深度和生成类型。仅有引用时按相对位置的系统消息处理。主动关闭、条件未通过或生成类型不匹配时，自动条目不参与该位置的注入。
- 缺少引用时，仅为通过筛选且有正文的自动条目临时安排位置。前置和后置分别紧邻本轮相对排列的角色描述、性格和场景的首尾。缺少这些位置时放在示例或历史前，二者都没有时放在末尾。前置也可用现有后置位置作参照。此处保留 Player 的角色前后语义，区别于 ST 把缺失项追加到队尾的顺序。临时位置不执行未编排定义或其绑定，不进入编辑器、导出或存档的预设。技术详情记录 `world-info-fallback`，普通条目仍可裁剪。
- 格式参照 [ST 1.18.0 的 formatWorldInfo](https://github.com/SillyTavern/SillyTavern/blob/8172dcd0ee672d3cd9a5e5f7af134f91a45cd2b8/public/scripts/openai.js#L780-L792)。`wi_format` 留空或全为空白时沿用处理后的世界书正文。非空格式缺少 `{0}` 时保留作者指定的格式输出，提示缺少占位符，并将格式输出与条目正文分开归因。模板主动输出空文本时记录原因。性格和场景的格式为空字符串时也沿用相应正文。

`ConversationRecord.worldBookState.playerOverrides` 按书 id / 条目 id 保存玩家的 `mode` 和 `content`，与作者程序使用的 `activation`、`forcedBooks`、`editedContent` 分开。`ConversationWorldBookController` 只修改玩家覆盖，不改 `CharacterSnapshot` 或角色资产；恢复使用方式与恢复正文分别处理。读取展示和编排时合成覆盖，玩家明确选择的模式优先于作者启停，正文在 Native 原文选择后覆盖，避免原文范围失效或选文覆盖玩家文字。作者删除条目时回收对应玩家覆盖。旧作者书级 force 接口仍只绕过关键词和概率，不暴露为玩家“始终注入”。

普通生成、重新生成及带预设的网页辅助生成显式传入会话世界书状态。玩家强制项在 `WorldBookEngine` 绕过自动条件及世界书预算，仍做正文 Macro / Regex / EJS 处理；空输出或失效模板不能满足强制要求。强制文字以本轮临时标记沿原位置编排，缺失的 marker / outlet 补到历史前；文字在最终编排时恢复为字面量。`PreparedMessage.required` 贯穿名字处理、system squash、上下文预算及 Provider 重裁剪，无法容纳时返回明确错误。`GenerationPlan.worldBookInjections` 对逐项实际处理文字和最终消息做核对，区分已注入、未注入与未确认，不把 `activatedWorldBookEntries` 作为最终注入证据。结果随消息候选持久化。

角色描述、性格和场景的调整保存在 `worldBookState.characterSettingOverrides`，按角色字段标识索引。空字符串表示玩家清空正文，恢复原文会移除对应字段的覆盖。编排时先将覆盖应用到本轮的角色快照，供预设位置、宏和关键词扫描共同读取。

玩家覆盖在会话级保存，不随候选回退；sticky / cooldown 继续使用剧情检查点。世界书保存期间占用 `worldBookSaving`，先落盘再发布，正文编辑器仅在成功后退出。

## Token 与 Provider

导入期 Native 编译独立于普通聊天预算：不使用固定 context／16K output 兜底，也不以保守 token 估算阻止完整源码请求。连接的模型输出上限存在时直接使用；未知时省略协议可选的输出限制。Anthropic 的 `max_tokens` 必填，缺少模型声明时使用 65,536 回退值。真实上下文容量由 Provider 判定；本地来源、格式及运行资源校验仍然执行。

`TokenAccounting` 先进行本地内容选择：

- 已映射的 OpenAI 模型使用 JTokkit 的 r50k / p50k / cl100k / o200k 编码与消息 framing；
- 未知或自定义 endpoint 使用带消息开销的保守 UTF-8 估算；
- 当前模型的用户覆盖和模型目录提供明确声明的上限，并不代表已经过 Provider 实测验证：存在时会约束 Preset 声明的 context / output 预算；
- 连接存储在原有 JSON 结构中增加可选的 `commonModels`，按添加顺序保存模型 ID。旧连接读取时自动纳入 `selectedModel`。一次切换同时更新该连接的 `selectedModel` 和全局 `recentConnectionId`，聊天与管理页共用同一选择。移出常用保留按模型 ID 设置的服务商和 token 上限。请求开始时捕获连接，生成状态沿用该次请求的模型目录名，缺失时用模型 ID。
- 模型连接与目录未声明上限时，context / output 直接采用 Preset 声明并标记为未验证，不再按模型名称猜测能力；Preset 也没有声明 context 时不设置本地上下文上限，由 Provider 判定请求是否超限。output 受明确的本轮 context 约束；未知 context 不产生额外约束。此规则同时用于普通聊天和原生动作辅助生成。
- context 未声明时，`maxContext` / `maxPrompt` 宏返回空值；世界书不套用依赖 context 的百分比预算，但仍遵守世界书显式 token budget。Token 计数继续记录，未知容量不触发本地裁剪。

最终协议请求构造后，Anthropic 与 Gemini 使用官方 count-tokens endpoint 验证；OpenAI 已映射模型使用本地精确计数；其余请求保持 `ESTIMATED`。超过已声明的上下文预算时最多按同一优先级重新裁剪三次；容量未知时只记录计数并提交原请求。

`ModelGateway` 保留五个协议原生客户端：OpenAI Responses、OpenAI Chat Completions、Anthropic Messages、Gemini Interactions 和 Gemini GenerateContent。不同协议拥有各自的强类型请求与流式事件，不通过伪通用 OpenAI 请求模型抹平差异，也不依赖 Provider hosted state。

app mapper 先拔除 Preset 中已关闭的 generation settings，再在 adapter 边界做能力映射：Responses 使用 output / temperature / top-p / reasoning / verbosity；Chat Completions 另含 penalties、seed 和 name；Anthropic 映射 sampler、manual / adaptive thinking 与可用 prefill；Gemini Interactions 只映射 output、seed 和 thinking level；GenerateContent 映射 sampler、seed、penalties 与 thinking config。Anthropic 的 `max_tokens` 是协议必填，Preset 关闭 output limit 时使用播放器已经预留的安全预算并记录诊断。OpenAI-compatible 协议可以原生表达的显式 reasoning / verbosity 会乐观转发，不再依赖模型名称白名单；“已应用”表示已经编码进请求，最终是否接受由 Provider 响应确认。Responses 遇到 Player 固定状态回写契约时，把当前 Conversation State 投影与该契约编码为顶层 `instructions`，其他卡片 / World Book / Preset system 消息保留时序并降为 `developer`，确保不可信内容不能改写 Player-owned 当前事实或放宽执行协议。协议本身无法表达或明确需要模型特定形态的参数仍会省略并进入 `ProviderRequestPreview` 和流式诊断。所有请求强制流式、单候选和无 hosted continuation state。

## Android 仓库与界面

角色详情提供独立“角色资源”入口。`CharacterImageDiscovery` 只提取原卡中的静态图片引用；`CharacterImageRepository` 在用户点击准备后，通过独立 HTTP 客户端下载并校验，保存到 `filesDir/tavern/characters/{id}/resources/images`，按内容哈希在角色内去重。页面仅从本地文件预览，下载完成项跨进程复用，不进入相册，也不自动淘汰。普通导入仍不抓取远程资源；该入口不调用模型、不修改原卡或 Native 编译协议。支持范围和限制见[角色图片资源](archive/character-image-resources-20260909.md)。

角色详情和对话共用 `WorldBookReaderScreen`，`WorldBookReaderComponents` 提供本模块的纸面阅读样式、目录摘录、翻页栏和使用方式面板，无搜索或书级控制。`display_index` 存在时沿用作者展示顺序，否则按原数组顺序。多书只标明内容来源；目录对模板显示占位提示，正文以可选择的原始文字分块呈现。详情的上一项、下一项沿目录顺序导航；使用方式常驻底部，选项和恢复操作按需展开，正文编辑从右上角进入独立页面。角色详情只读；对话详情另显示最近生成的注入结果。编辑草稿、选中内容及列表位置可恢复。对话内使用全屏窗口保留下层 WebView，阅读不会销毁作者运行环境；生成中可读和翻页，调整锁定。

`MvuConversationRuntime` 在网页会话创建、完整回复和重启式编辑时执行角色声明的 MVU 程序。处理后的正文参与显示与编排，原文和 MVU 检查点随候选保存，切换候选时恢复。

`CharacterRepository` 在 app-private 目录中按角色保存版本化 manifest、原始 source、静态头像缩略图和通过 Native Decoder 验证的本地 PNG/JPEG/WebP 资产。SHA-256 相同的导入返回已有资产；同名但内容不同的卡片形成新资产。资产物化限制内嵌字节数、边长和像素数，远程 URI 不会联网解析。

角色自定义卡面保存在角色私有 `covers/` 目录，按照片方向生成静态缩略图后原子更新 manifest 中的文件名与当前选择。切回原图时保留自定义图片。播放器界面订阅角色卡面状态，作者网页的 `/avatar` 继续读取导入时生成的原卡头像。

`PresetRepository` 在同一把锁内原子保存后发布。私有 `library.json`（schema 3）流式读写预设、初始 source 树、写入时的全局 active ID 和内容版本 `revision`。内置默认的初始版本由代码注入。单纯切换只原子替换 `selection.json` 中的版本和 active ID，复用原资产与网页条目。重启时仅在版本匹配且 ID 存在时采纳选择。旧库的版本为 null，可直接切换。导入新内容、保存、另存或删除时随主文件生成新版本，旧选择随即失效。导入去重、大小写不敏感唯一命名和删除当前项后回退仍在同一事务内完成。导出保留完整 JSON 数据，不保证原文件的空白与键格式。按键排序分段计算内容指纹，恢复时复用初始 JSON 对象。

`PresetRepository` 在调度写入前登记涉及活跃预设的操作，保存结束、失败或取消时解除登记。原生连续选择从第一次点击到最后一次保存完成都保持登记。各会话在开始生成前检查保存状态，发送按钮和网页操作共享这一限制，已开始的请求继续使用捕获的快照。

`PersonaRepository` 原子保存一份全局默认 Persona。「我的」中的身份编辑器允许修改 name、description 与可选头像；创建 Conversation 时捕获当前值，之后修改默认身份不会改写已有 Conversation。当前没有身份列表、选择器或 Character 绑定。

`ConversationRepository` 通过 `RoomConversationStore` 保存 Character Snapshot、Persona、turn/variants、运行检查点、世界书意图和生成诊断，不保存 Conversation 级 Preset 绑定。会话头、摘要、草稿、消息、候选、生成计划分片、原生操作、原始流日志与不可变内容引用分表；相同正文和检查点按内容哈希复用。角色列表只读摘要，打开会话才重建该会话对象，读取中共享相同检查点和正文实例。Persona description 的编排语义保持不变。

数据库位于应用私有目录 `tavern/conversation.db`，Room schema 1 导出在 `app/schemas`。旧 `tavern/conversations/*.json` 首次逐份导入、完整字段回读比较，全部成功后激活；损坏文件阻止激活，原文件始终保留。JSON 导入格式仍为 Conversation record schema v3，不支持更早的 `adaptationState` 名称。正常写入不再生成会话 JSON 文件。

`ChatViewModel` 由 Activity 持有。进入另一场对话时，如果当前会话正在生成，保留其 `ConversationSession`，用第二个 Session 打开目标对话。最多同时保留两个，按会话 ID 复用。回到正在生成的会话直接观察内存状态，避免将活动日志当作崩溃恢复。离开聊天页释放 WebView，普通生成仍由 Session 执行。依赖网页生命周期的辅助生成期间保留页面。两个 Session 共用 `ReplyTracker`，生成、停止和最终写入期间均不受理第二次生成。

每个 `ConversationSession` 独占本会话业务写入，持有 `commitRevision` 和独立 `draftSeq`。普通打字仅更新 draft 表，不改最近活动时间。流式事件按序进入独立日志，预览最多约每 50 ms 更新，进度每 500 ms 或达到批次门槛写入。Finished 后继续接收尾随 usage。最终投影、正文、用量、运行状态与日志删除在同一事务提交，完整输出才执行 MVU 并发布 COMPLETE。部分回复保存为 PARTIAL，存储失败可重试保存。最终销毁时取消任务并等待落盘，进程意外退出后重建 INTERRUPTED 正文，不重新调用模型、MVU 或作者动作。详细边界见[会话存储与事务实现](conversation-storage.md)。

`ReplyNotifications` 只接收会话 ID 和结果类别。开关保存在 player_ui，Android 13 起在玩家启用时请求通知权限。主对话收尾时按 Activity 可见性、屏幕与锁屏状态决定是否提醒，同一会话的通知相互替换。点击使用指向非导出 Activity 别名的不可变 PendingIntent，冷启动与已打开应用共用导航。通知不延长进程生命周期。

导出取打开时选中候选的 `message.content`，跳过隐藏消息和系统消息。该字段已经过存储投影。既有存储规则删除的文字无法恢复。导出不读取当前预设的 DISPLAY 结果、`sourceText` 或独立思考字段。`reading.mjs` 在离线 QuickJS 中先排除已知私有区段，展开叙事标签（含未闭合的正文），再按 Markdown 和静态 HTML 整理段落，普通文本节点沿用已保存的显示替换。局部样式按选择器排除可能隐藏的子树，外链样式和无法确认可见性的页面保守跳过。不执行脚本、不加载外部资源。整条空白可在预览定位和补写，未补写的空条目不会进入成品。

`ReadingBook` 在截取或过滤玩家消息前统一处理化名，按段落跨粗斜体匹配，忽略大小写，优先匹配较长称呼，不递归替换。`ReadingSelection` 按原消息下标截取，仅角色模式去掉逐条署名。预览、剪贴板和文件写出共用处理后的选段。DOCX 和 EPUB 保留段落、换行与强调，TXT 用空行分段。保存时通过系统文件选择器写入已生成的临时文件，直接打开 EPUB 使用只读内容 URI。

EPUB 与聊天开场按角色资产 ID 共用当前卡面选择，独立于聊天头像开关。导出时限尺寸解码本地静态卡面，按原比例居中绘制并排入处理后的书名和角色名，书架与扉页共用重新编码的 `cover.jpg`。不复制原始卡文件、路径或图片元数据。关闭卡面或解码失败时沿用文字封面。封面选项只保留在导出预览内，启用化名时默认关闭。

应用启动只立即创建角色库所需的轻量对象；角色 manifest 在后台 I/O 初始化并同时建立路径元数据索引，头像、来源文件和本地资产查询不再重复反序列化完整 manifest。首页会在后台 I/O 初始化 Room/旧数据导入并持续订阅已有对话摘要，供全局对话列表和角色详情共用，无需先进入详情。Preset、模型连接与 Chat ViewModel 仍按进入详情或对应功能后才创建；连接 DataStore 的已解析状态由应用级共享流复用，多个 ViewModel 不会分别解析同一份模型目录缓存。角色详情的系统返回与页面返回按钮共用同一导航操作，清除角色选择并回到角色库。

每个消息候选同时保存投影前 `sourceText`、canonical storage content，以及消息处理前、内容投影前和处理后的 Conversation Runtime State。聊天气泡可以直接编辑已完成的用户或 assistant 消息。“保存文字”只重新产生该候选的 canonical content，保留 reasoning、生成 metadata、其他候选、后续 Turn 和当前运行状态；后续请求读取修正后的历史，但不会假装已经重新执行过去的 Macro 或 World Book 状态变化。直接另开继承所选楼层的检查点，编辑另开从该楼层的处理前检查点重新投影。新会话复制截至该处各楼层的选中候选、角色与身份快照和当前会话级世界书设置，为消息、楼层和候选分配新标识。Room v3 的摘要同时存储根会话、直接来源、两侧楼层及命名起点；新会话和来源信息在同一事务内保存。

添加连接时可以选择 OpenRouter 快捷连接或自定义连接。自定义连接允许填写请求 URL、选择请求格式、输入可选的 API Key，初始地址为 OpenAI 基础地址，格式为 Responses。切换格式保留用户填写的 URL，端点解析和同源路由回退由所选协议处理。

### 正文输出

思考强度随预设保存。「快速设置 → 请求参数」首项可选择跟随模型、关闭思考或指定强度。「跟随模型」与旧预设中未启用的强度都省略请求字段。「关闭思考」导入导出使用 `reasoning_effort: "none"`，Responses 请求发送 `reasoning.effort = "none"`。其他协议省略并记录原因。部分 Responses 模型只接受有强度的档位，服务拒绝时保留原错误，由玩家选择其他档位。「显示思考过程」控制展示，独立于请求档位。

「上下文 → 技术详情」分别展示预设在最终请求脚本运行前的思考强度、脚本调整后的档位、协议映射后的参数及服务报告的思考 token 数。参数来自本轮请求对象使用的值，可核对 Responses 的 `reasoning.effort`、Chat 的 `reasoning_effort`、Anthropic 的模式和预算或强度、Gemini 的思考级别或预算。这里能确认播放器发给连接端点的字段，无法确认转发服务二次改写或模型内部采用的档位。未收到响应时只展示待确认的参数。用量为服务已报告的数值，缺失时显示「未报告」，不会按思考文本长度估算。

Responses 连接（含 OpenRouter）在详情页提供「直接输出」和「封装输出」。选择「封装输出」后显示「同时封装上下文」开关。同一连接的模型共用原有字段 `replyOutputMode`。缺少字段、遇到未知值或保存其他协议时使用直接输出。主聊天生成时捕获当前设置，包含重试、重新生成和改写。连接测试、网页辅助生成和其他独立请求不套用此设置。

| 详情页显示 | 存储值 | 本轮请求 |
| --- | --- | --- |
| 直接输出（默认） | `STANDARD`（省略） | 沿用既有预设及工具行为。 |
| 封装输出 | `TOOL` | 保留消息与顺序，指定模型调用一次 `submit_response`，用字符串参数 `content` 提交完整回复。 |
| 封装输出（含上下文） | `READ_WRITE` | 将有序消息放进一对已配好的 `read_context` 调用及结果，再指定同一个输出工具。播放器的对话状态和回写契约留在顶层指令中。 |

封装输出在预设处理后、最终预算检查前组装。每次重裁剪后重新组装并核对开销。若本轮已有掷骰等工具、预设面板工具输出、预设输出处理、结构化示范或回复预填充，保持原请求，并在「上下文 → 技术详情」记录 `REPLY_OUTPUT_SKIPPED` 和原因。只插入文本的面板可以与封装输出一起使用。

封装输出是实验功能，不需要网页脚本。读取结果由播放器直接随请求提供，输出函数只承载文字，不执行本机操作或触发续写。服务端提供可识别的工具参数增量时，聊天逐段显示正文，正常结束后核对完整结果。仅返回整包时要等到结束。中断时保留已解码文字，后续历史仍使用普通正文。封装会增加输入开销，不提高模型输出上限。服务端拒绝指定工具时，可切回直接输出重试。

开启「同时封装上下文」后，读取结果中的各条消息分开展示在「上下文」，保留按正文搜索的能力。原始调用和返回结构见「技术详情」。

「技术详情」中的流式诊断区分从工具参数增量预览、结束时提取完整正文、模型直接返回正文三种情况。模型直接返回时继续展示原文，不为强制封装而重新请求。

DeepSeek 官方 Responses 端点开启思考时校验历史工具调用的推理项。播放器及兼容面板在本机构造的上下文读取没有服务端签发的调用 ID。对这两种读取，在调用前附上一条 `reasoning`，其中 `reasoning_text` 仅说明上下文由客户端提供。「技术详情」显示为「上下文封装说明」。跟随模型时也附上说明，显式关闭思考时省略。实测空文本仍返回 HTTP 400。此规则按端点主机名判断，不扩展到代理、普通结构化示范或真实工具续写，也不发起额外请求。

### 连接管理

OpenRouter 快捷连接只需填写普通 API Key。「保存并获取模型」从官方 `/api/v1/models/user` 读取当前账户目录，展示支持文本输出的模型及已声明的上下文和每百万 token 的输入、输出参考价。模型目录的 `context_length` 和 `top_provider.max_completion_tokens` 接入现有预算规则。选定模型后，测试和聊天使用官方 `/api/v1/responses` 及既有协议映射。用量页按需读取 `/api/v1/key`，显示此 Key 的本月用量和限额余量，账户余额入口打开 OpenRouter 官网。

OpenRouter 连接详情的「服务商」按当前模型获取官方端点目录，以 tag 的服务商前缀分组。单端点直接选用，多端点展开后显示服务档位、地区或变体，以及目录提供的每百万 token 报价。服务商达到八家时提供搜索。手动选择后，对应模型的 Responses 请求使用目录返回的完整端点 tag 设置单项 `provider.only` 和 `allow_fallbacks: false`。选择按连接和模型 ID 保存。「未指定」使用账户设置。预算优先采用手动上限，其次采用所选端点声明的上限，最后使用模型目录。

已有连接的详情页展示地址、格式、Key 设置状态与当前模型。地址与格式在同一页保存，跨源复用凭据须确认目标地址。更换 Key 在详情页原位输入、取消或保存，界面与连接元数据仅需凭据引用，无需保留尾号。连接名称默认使用主机名，重命名和模型上限各自在自己的编辑窗口保存。

模型页以模型名称标识各个连接，并显示当前用于聊天的模型。点击「使用」切换到已配置的模型。全屏模型列表支持搜索、刷新目录与手填模型 ID。点选后保存并返回，连接就绪时显示已选用的模型名称。修改连接参数和测试连接都保留原先的模型选择。目录保留上次成功获取的结果；「测试连接」则使用已保存的配置实际请求所选模型，结果和重试入口留在详情页。每次测试重新读取连接与凭据，区分本机凭据读取失败、服务身份验证失败（HTTP 401）、拒绝访问（HTTP 403）和网络连接失败。

模型请求默认使用 `User-Agent: TavernPlayer`。新建连接可在首次获取目录前展开「自定义请求标识」，已有连接可在详情页的「更多操作」中修改。标识按连接保存，留空恢复默认。目录、测试、聊天、token 计数、导入编译和 OpenRouter 用量查询共用网关请求头。

模型连接按模型 ID 保存可选的 context / output token 上限覆盖。覆盖值逐字段优先于 Provider 模型目录，只进入运行时能力解析，不反向修改 Preset；切换模型会切换到对应模型自己的覆盖记录。

界面以「对话｜角色｜模型｜我的」四个主区域组织。冷启动进入全局对话列表，每个 Conversation 独立展示并直接续聊；角色页 → 角色详情仍提供新建和已有对话入口。「我的」提供单一默认身份编辑器、Preset 中心和全局世界书入口；Chat 仍可进入 Preset 中心，并保留运行中禁用的快捷切换 bottom sheet。预设管理页通过 Storage Access Framework 导入和导出文件，也可扫码接收。`openEditor` 按 ID 读取草稿，`activate` 独立切换。主笔和玩伴各自保存选择。详情默认只展示实际 order 中的普通 Prompt 与 Regex 快速开关，Prompt 开关只改 `enabled`，不会改变成员关系或相对顺序；单项内容、兼容字段、结构设置和请求参数使用独立全屏次级页面。全部修改显式保存，带未保存修改返回时提供保存、放弃和继续编辑。导入和浏览不要求模型配置，首次发送时才引导配置。普通续聊定位到末尾。新回复和切换的候选按实测高度跟随，首行到达可视区顶部后停止滚动。生成结束沿用当前阅读位置。只有 reasoning 尚无正文的流会显示轻量“正在思考…”状态。消息的铅笔按钮直接打开编辑框。点“另开分支”沿用框内的文字，保留原文时从该楼层的现有检查点继续，改写后从该楼层重新投影。“保存文字”在正文有修改时可用。「原地重来」在当前对话恢复编辑处的剧情状态，使用改后的消息继续。若将丢弃后文或当前楼层的其他候选，先显示数量供确认。开场和备用开场是 opening swipe；regenerate 为最后一个 assistant turn 增加候选，切换已缓存候选不会重新求值 Macro。

网页模式在破坏性清理前取得 DISPLAY 投影，交给单 WebView 的可信消息外壳；普通 HTML 清理后展示，格式化后识别出的页面代码块按顺序进入不同源的作者兼容区。消息编辑在网页模式使用原生弹窗，沿用文字保存/截断重启两种业务入口。

聊天页的系统返回先由输入法处理。键盘隐藏后，若在全屏书写则先收起输入框，否则与顶部返回按钮共用导航操作，按 `canLeave` 回到全局对话列表或角色详情。全屏书写和常规输入共用一个 `ChatComposer`。发送可能等待角色状态保存，只有发送消耗草稿后才自动收起，手动删空可以继续写。

本轮提示随玩家发言保存在 `MessageVariant.turnGuidance`。主对话生成只从本轮对应的玩家候选取值，重试、重新生成和从该楼层重做沿用原提示。下一轮的草稿独立保存。普通历史、网页辅助生成与导出只读取消息正文。提示不改动预设，也不参与世界书触发、宏、EJS 或正则处理。

「改写」复用 `regenerate` 触发类型、生成前检查点和同楼候选保存流程。聊天历史与 EJS 快照排除待改回复。原稿取选中候选的 `sourceText`，与文字编辑器一致，不附加推理和展示页面。每次打开确认框读取本机全局改写提示词。沿用本机偏好键 `rewrite_prompt`，已有自定义文案保持原样。全屏编辑页仅在保存默认文案时移除覆盖，未覆盖时使用当前内置版本。临时要求只属于这次请求，和原稿、改写提示词一起可在该候选的上下文记录中查看。

`RewriteRequest` 把可替换的改写提示词、原本的本轮提示、回复草稿和可选修改要求作为一条必选 USER 消息放在玩家发言后，保留预设的后置指令与优先级。改写时省去普通提示的“直接续写”引导。沿用本轮提示的字面量和裁剪边界，重裁剪也必须保留整段。缺少玩家正文、必选内容超出预算或预设处理后丢失改写材料时中止发送。

`PromptCompiler` 在最后一条玩家正文之后、后续预设指令之前插入一条 `USER` 消息，标明仅限本轮和写作要求。提示参与必选内容预算，在「上下文」中单列来源。模型协议合并同角色消息时仍保留提示的文字边界。如果预设未编入聊天历史或规则清空了玩家正文，有提示的请求会报错，避免单独发送提示。

## 玩伴

`PlaymateViewModel` 随 Activity 保留，按主对话 ID 和玩伴角色 ID 区分 `PlaymateThread`。各自拥有草稿、生成任务、预览和写入顺序。打开面板才读取历史，切换角色或收起不取消请求。关闭功能会停止运行中的玩伴任务。主剧情的 `ReplyTracker`、作者页面、通知和存档均不接收玩伴事件。

玩伴设置与各场侧聊保存在私有目录 `tavern/playmates`，使用临时文件原子替换。侧聊保存问答、运行状态、分享条目 ID、上次阅读楼数和原文指纹。历史读取失败时不覆盖原记录，保存失败可重试写入，不重复生成。主动停止不提交本轮，已有正文的网络中断会保存部分回复并显示提示。草稿和流式预览仅保留在内存，进程被终止后从上一次完整写入恢复。

`PlaymateSettings` 保存内置名字、人设和所有玩伴共用的聊天要求，旧设置缺少的字段采用默认值。内置玩伴沿用固定的侧聊标识。内置人设在预设编排后直接加入，独立于角色描述插槽。自选卡仍使用原有角色插槽和卡内世界书。聊天要求非空时放在本轮玩家提问前。这两段参与上下文预算且不可裁掉，仅替换 `{{char}}` 和 `{{user}}`，不执行宏脚本。

`PresetRepository.playmate` 使用独立目录 `tavern/playmate-presets` 和内置「默认玩伴」。复制主笔预设时用当时已保存的正文和参数建立恢复点。两处复用同一套预设编辑器，各自持有独立的选择与编辑状态。模型选择只对发送时捕获的连接副本生效。

`PlaymateThread.lastTrace` 在内存中保留当前玩伴最近一次编排结果，沿用主聊天的上下文查看器和模型请求映射。只有收到回复、完成原因或用量时才把映射正文标作发送内容。下一次发送、清空聊天及释放线程时清除，侧聊存档不保存这份请求。

发送时通过导出正文使用的 `prepareReadingBook` 提取选中候选的静态文字，按双方可见发言计楼。比较上次阅读位置，标明新增楼层或提醒剧情有改动。分享资料只取本场角色设定和卡内条目的当前正文，作为字面文字，不触发主笔世界书，不求值分享资料中的宏和模板。

`PlaymateGenerator` 以玩伴角色、场外身份、预设和侧聊历史编排，保留自身世界书、宏、Regex 和已支持的 EJS 语义。主剧情在上述处理之后由 `PlaymateReading` 作为有署名、按楼分隔的阅读资料加入，不参与玩伴世界书扫描。历史插槽必须保留本轮提问。超限先裁较早剧情，再裁较早侧聊。最新一楼、分享资料和本轮提问无法容纳时明确报错。侧聊仅展示文字，不运行玩伴卡的网页、MVU、掷骰或可执行预设工具。

## EJS 提示词执行

`ConversationSession` 在普通生成、重新生成和带预设的辅助生成开始时冻结选中分支的只读变量。网页世界书按登记哈希核对可执行字段。预设按本轮选择结果和覆盖规则进入编排。`PromptCompiler` 分别处理原始来源，检查 Macro 和 Regex 没有改写模板代码，再交给 `QuickJsEjsRuntime`。玩家发言、历史回复和求值输出不作为新模板。执行异常会阻止请求，取消时释放引擎。

`GenerationEjs` 在一次编排内保存初始变量、`define` 数据和命名注入。每个顶层模板使用独立引擎，编排重入与 Provider 重裁剪按完整请求缓存正文和作用于本轮的数据，重新组装时不重复执行相同请求。普通世界书条目通过预算后才发布本条的定义与注入。位置注入保留历史、结构化消息与本轮提示的裁剪边界。接口与差异见 [EJS 提示词模板](reference/prompt-template.md)，最初接入记录见[归档](archive/ejs-quickjs-integration-20260907.md)。

## 首页布局与导航状态

`TavernPlayerApp` 保存当前页面、聊天来源、会话 ID 与详情角色 ID；主区域由 `HomeScaffold` 统一提供底栏。详情、聊天和各编辑页面收起底栏。模型编辑的系统返回关闭编辑器，身份编辑的系统返回与页面返回一致；从其他主区域按系统返回先回到对话页。页面的搜索和滚动状态由 `SaveableStateHolder` 保存，切换主区域后可以恢复。

全局对话列表沿用 Room 的摘要流，不读取完整消息历史，也不按角色折叠。每条记录用对话名作主标题，展示最新摘要和活动时间。分支在副标题并列显示角色和根故事的当前名称；两级以上的分支仍使用同一根故事名。查看来源时，消息区先加载分叉楼层附近最多 50 条消息，再按需向前或向后展开。缺少原角色资产时保留入口与占位身份，仍可加载会话自身的快照；当前摘要表不含快照角色名，因此此时列表显示「已保存的角色」。打开新会话期间显示等待或错误状态，不展示上一场对话或演示内容。

角色页共用同一数据源和名字/标签过滤，切换两列封面或单列名册。显示偏好保存在 `player_ui` Preferences DataStore 的 `character_library_layout` 字段，值为 `grid` / `list`，缺省或未知值使用 `grid`。偏好读取失败不阻断角色加载，保存失败在页面提示。角色卡辅助信息取最多三个非空标签，再回退到作者或「查看角色详情」。顶部「＋」菜单复用文件导入与 Shelf 扫码；原角色页中的模型、预设、身份和世界书快捷入口已移到新的导航位置。

角色头像在 I/O 线程按最大边不超过 768 px 的采样尺寸解码，坏图或无图使用占位；共享线性图标由 Compose 绘制，未引入新图片、字体或动画资源。页面视觉仍为可迭代首版，不将布局探索图作为主题规范。

## 启动扉页

首次角色库初始化期间展示 Compose 绘制的童话书扉页：浅纸色、固定细纸纹、书页与枝叶线描、逐渐显现的字标，以及低幅度明灭的星星。纸色沿用现有主题背景，不引入图片、视频、外部字体、动画 SDK 或网络资源；纹理坐标按尺寸缓存，不逐帧生成随机噪声。

`CharacterLibraryUiState.initialLoading` 等待角色/默认身份初始化结束及对话摘要首次返回（空库也算完成）。异常终止对应等待并沿用角色库错误提示，不让动画掩盖读取失败。没有最低播放时长，数据就绪后用 180 ms 淡化进入默认的对话页；加载更快时可直接跳过扉页。后台返回、导航回库和导入不会重置首次加载标记。动画沿用 Compose 的系统动画时长缩放；系统禁用动画时显示静态完成画面。Android 系统启动窗口仍由系统管理，窗口底色与扉页一致。

静态预览入口为 `StorybookPagePreview` / `StorybookPageLandscapePreview`。设备验收需覆盖冷启动快/慢加载、空库、错误提示、后台恢复、系统关闭动画、横屏与大字体，以及帧率和启动耗时；主机测试不作为这些效果的实测证据。

## 当前尚未实现

当前闭环不包含 CHARX、YAML、BYAF、Text Completion Preset、空白 Preset 创建、多 Persona 管理 / 选择 / 绑定、Character 编辑 / 导出、独立 Regex 管理、完整第三方扩展宿主，以及 Conversation delete、continue 和独立存档点。真实社区卡和 OpenAI Preset 可以进入对话。直接运行作者程序的已实现范围见[网页运行契约](web-runtime.md)。
