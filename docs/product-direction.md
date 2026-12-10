# Tavern Player 产品方向与边界

更新：2026-11-25。本页维护产品方向、稳定原则与当前能力边界；实现细节和参数只在架构文档维护。具体代码边界见[实现架构](architecture.md)，当前路线讨论见[HTML Surface 与免编译游玩](html-surface-discussion-20260909.md)。历次暂停、编译版本与旧阶段决定见[归档快照](archive/product-decisions-through-20260909.md)，不再作为并列的当前要求。

## 保存与最近会话

- 最近会话按消息、编辑、候选切换和持久业务操作更新；普通打字和流式中间进度不会反复重排列表。
- 回复只有在正文、用量和状态保存成功后才显示完成。保存失败时保留当前内容，提供“重试保存”，完成前暂停后续业务操作。
- 意外退出后恢复最近已保存的草稿和生成片段，片段标记为已中断；不会自动重新生成或重做作者操作。旧版对话导入失败时保留原文件并显示失败原因。

## 兼容主路线与实现状态

- 角色卡兼容以 WebView 在声明的宿主能力范围内直接运行作者原程序为主线。逐卡用模型重写作者程序的 Native Adaptation 路线已弃用。遇到缺失依赖时，播放器报告具体缺口。
- 默认聊天使用原生外壳与输入栏、单个 WebView 消息区。Player 拥有会话、消息、权威状态、生成编排、候选和持久化；原页面/后台脚本由 WebView 执行，MVU/EJS 由 QuickJS 执行。
- 验收目标是零导入模型调用、不改原卡，在真实消息链路完成核心交互、状态更新、候选和重启恢复；不表示零聊天模型调用或零网络请求。
- 新建、列表与续聊仅支持网页会话。旧原生会话退出支持范围；已有角色卡仍可用于新建网页会话。网页会话继续使用共享的 MVU/EJS、生成和存储能力。导入和 Shelf 接收不执行程序，进入网页会话后按 [player-web-1 契约](web-runtime.md)装载原文与资源，不要求模型编译。
- 下文“不支持”描述当前交付边界，不把旧阶段限制当作排除新路线研究的永久禁令；新能力在明确范围和验证后更新本页。
- 酒馆助手的公开接口和可观察行为作为持续扩展的兼容契约。作者 JS 直接运行，宿主调用映射到 Player 的原生业务能力；不识别并翻译每段作者逻辑，不复刻扩展管理界面。安全约束集中于凭据、原生入口及操作归属，不以代码来自角色卡为由拒绝正常变量、消息或世界书业务能力。现有接口缺口按兼容工作推进，不视作永久安全禁令。
- 兼容按完整能力域及依赖顺序交付，样本负责验收，不按单个报错决定接口范围。会话级共享作者环境先于变量、消息、世界书和生成扩展；清单、目标归属和出口条件见[酒馆助手兼容能力与实现顺序](reference/helper-compatibility.md)。该设计不表示生产运行时已完成重构。

## 1. 产品与兼容原则

- Tavern Player 是面向角色对话和剧情体验的播放器，不是 SillyTavern 创作工作台或小说续写器；原程序兼容只在声明的宿主能力边界内提供。
- 用户主流程围绕 Character、Preset、Model 和 Conversation；底层能力不必都暴露为独立管理界面。
- 与角色的 Conversation 是一次情景体验，不是独立的可分享“作品”，不建立 `Experience` 对象。
- 只支持结构化 role messages 的对话管线，不支持 Text Completion 字符串续写管线。
- 简化发生在支持能力的集合上，不发生在已选择能力的语义上：先明确不支持的 ST 能力；能力一旦被选择，就以 ST 的可观察行为作为语义基线。
- 只复刻行为，不复制 ST 的源码结构、全局状态、ToolManager、事件系统或扩展架构，也不为了内部结构更优雅而重新解释已选择的能力。

## 首页与导航

- 首页底部固定四个区域：「对话｜角色｜模型｜我的」，冷启动默认进入对话页。具体聊天、角色详情和编辑页收起底栏；模型编辑结束后回到模型列表。
- 对话页汇总全部已保存会话，按最近更新时间排序，同一角色的不同会话各占一行，点击直接续聊。由对话页进入的聊天返回列表，由角色详情进入的聊天返回详情；不要求先选中角色才能打开已保存会话。
- 角色页提供两列封面与单列名册，默认两列并记住上次选择；共用名字/标签搜索与原有排序。辅助信息使用原卡标签，缺少标签时显示作者，再缺少则提示查看详情，不生成简介或展示角色提示词片段。
- 角色详情的「更多操作 → 卡面」可以从系统图片选择器添加一张自定义卡面。原始卡面和自定义卡面可随时切换，角色库、角色详情、对话列表和已启用的聊天头像跟随本机选择。作者互动页继续读取原卡头像。没有原图的角色使用默认占位。
- 模型区域负责服务连接、模型与连接测试；「我的」集中默认身份、预设和全局世界书入口。聊天内继续提供模型、预设切换和管理入口。没有新增账号体系。
- 聊天更多菜单的「上下文」打开最近一轮的正文阅读页。页面引用对应回复，切换候选后读取该候选的记录。「上一轮发送内容」按协议映射顺序展示已确认请求中的文字与来源；只有编排证据时显示「编排后的内容」。次级页提供未加入或待确认的条目，以及完整技术详情。
- 聊天顶栏保留角色名、返回、世界书与更多菜单。菜单前两项显示当前模型、预设并可进入切换，网页会话的资源重新准备入口在菜单底部。加载失败时可在消息区重试或阅读已保存的文字。
- 聊天以角色正文为主，使用完整栏宽；玩家发言靠右，气泡随文字长度展开。双方保留署名，旁边的小铅笔可直接编辑。聊天头像沿用「我的」里的可选开关。
- 首页和角色详情的历史列表使用同一对话名。每场对话按角色获得固定编号，未命名时显示「角色名 · 第 N 场」。开局前六条已发送的玩家消息中有合适的原句时自动命名一次，跳过简单寒暄，保留简短选择。角色开场白、草稿和仅触发页面操作的按钮不参与取名。
- 在首页点铅笔或在聊天「更多」里选「更换对话名」，可以直接点选开局或最近发言的摘录，也可以自己填写。更名只更新列表名称，活动时间、消息和聊天顶栏的角色名沿用原值。全程在本地完成。
- 聊天「更多 → 导出阅读稿」在本机整理当前选中的玩家发言和角色回复。预览默认整场，可选连续范围，直接用阅读器打开 EPUB、保存到自选位置，或复制选段。书名沿用对话名，文字封面显示角色名；正文保留署名、段落和强调。离线提取互动页的静态文字，控件、图片及无法确定可见内容的页面使用占位。消息嵌套过深时，预览在该条显示「〔内容嵌套过深〕」，后续消息照常整理。仅预览中的正文进入阅读稿，不包含隐藏消息、思考、角色卡、作者程序与会话状态。
- 概念图的纸纹、插画和配色不构成全局视觉规范；对话搜索仍未加入。

## 2. 内容资产与配置

### Character Card

- 在当前范围内不裁剪 Character Card 的官方行为语义，包括角色定义、开场与备用开场、示例对话、system prompt / post-history override 和 depth prompt。
- Character Book、Character-scoped Regex 和卡片文本中的 Macro 保留关联关系，但分别受 World Book、Regex 和 Macro 的产品边界约束。
- Character Card 字段最终怎样进入请求，遵循受支持的 ST Preset / Prompt 编排语义。
- 当前 Character 导入基线是 Character Card V2 / V3，并兼容 V1 JSON 与 PNG；不支持 CHARX、YAML 和 BYAF。
- V3 `nickname` 是 Prompt 与聊天作者身份，角色库仍显示卡片 `name`。

### Preset

- 不主动裁剪 Preset 的核心官方语义。保留通用 Prompt、Prompt 定义与顺序、启用状态、role、marker、placement / depth、generation settings 和通用模型请求控制。
- `charDescription`、`scenario`、`worldInfo`、`chatHistory` 等 marker 是可跨 Character 复用的动态内容插槽，不表示 Preset 与某个 Character 绑定。
- Preset 是当前全局活跃的生成配置和写作策略。切换 Preset 后，所有后续生成直接使用新 Preset。
- Preset 不属于 Conversation 的剧情状态；Conversation 不绑定历史 Preset 来决定后续生成。单次请求使用不可变快照，并保存必要的生成诊断信息。
- Preset 引用的 Macro、Regex、Tools 和 Provider 特殊能力分别受对应领域的产品边界约束。
- 当前只导入可识别的 ST OpenAI / Chat Completion JSON；不支持 Text Completion Preset、空白创建或 Provider / 模型绑定；预设助手脚本受网页运行契约限制。
- 内置“默认”Preset 提供中性的起始配置，可编辑、可恢复且不可删除。导入和另存为的 Preset 也保留独立恢复基线。
- 导入保留完整解析后的 JSON，包括定义池、全局 Prompt order、未使用定义、Prompt / Regex / 控制字段、未知扩展，以及 Provider / 模型、endpoint、自定义 headers/body 和凭据形字段。后几类只作为惰性兼容内容落盘和导出，不会自动改变 Player 连接、触发网络访问或获得执行权；不额外保留原文件的空白与格式。

### World Book

角色世界书目录先列出原卡有正文的角色描述、性格和场景，再列出附带的世界书条目。角色详情可阅读这些设定，对话内可逐项修改、清空和恢复原文。保存后，角色字段的预设位置、宏引用与世界书的角色字段扫描都读取本对话的设定。使用方式开关仅适用于世界书条目。

- 玩家可以从角色详情打开任意世界书条目，选择「条目入库」。书库以该条目的显示标题收录一本只有这一条的新书，沿用其正文、触发条件和插入位置。角色详情目录按书名分组，分组标题旁显示条目数和「整本入库」。新书默认关闭「所有对话启用」。角色描述、性格和场景继续属于原卡，可在对话内单独调整。
- 聊天顶栏「世界书」直达当前对话，分为「角色设定」和「对话扩展」。在扩展页选择「添加扩展」，从书库点选一本加入。添加时复制当前正文、条目使用方式和触发条件。本对话可以继续修改或移除副本；以后修改或删除书库原书都不会改写已有副本。同一本书同时开启「所有对话启用」时，本对话只使用副本，移除后从下一次生成起跟随书库开关。
- 全局世界书与预设同级，支持文件和 Shelf 导入，可同时启用多本。导入不自动启用；切换预设不改变启用列表。书级开关决定是否参与，条目继续提供“按原条件／始终注入／停用”，不提供整本全部强制。
- 书库原书的正文与使用方式修改对使用原书的后续生成生效。正文和使用方式可分别恢复存入书库时的版本，另存为以当前内容建立独立副本且默认停用。删除书库原书后，已生成消息和已添加的对话副本仍然保留。「我的 → 世界书库」提供文件导入、藏书阅读和管理。每本书的操作菜单提供所有对话启用、复制和删除。
- 单次生成捕获全局书与调整的不可变快照；不将全局书写入 Character Snapshot。冷却、持续激活等沿会话候选检查点保存，不建立全局运行状态。普通生成、重试、重新生成和带预设的网页辅助生成参与；raw 辅助请求仍只使用调用者显式消息。
- 多书引擎依次筛选角色附带书、对话副本和全局启用的书库原书，共享总世界书预算。分组和递归在书内进行，最终注入按原位置与 order 编排。同一本书的副本按来源 ID 优先，同名或相同正文的其他书仍可参与。
- 世界书是可阅读的角色内容。角色详情与对话内共用完整阅读页，目录展示标题和正文摘录，沿用作者展示顺序；模板内容只显示提示，不执行或生成摘要。详情以正文为主，提供上一项、下一项连续阅读；不提供搜索；全局书的独立列表仅负责导入和使用管理。阅读包含停用条目，只显示原始文字，不执行模板。
- 内部允许一个 Character 关联多本 World Book；普通 V2 / V3 导入读取一份内嵌 `character_book`。多本书只在内容上标注来源，不把书名或互斥 `group` 推断成阅读分类。
- 角色详情保持只读。对话内和全局书阅读页在详情底部常驻显示本项使用方式，点击后在底部面板选择“按原条件／始终注入／停用”，说明和恢复操作集中在此面板，不挤占正文。作者停用的内容初始为停用，启用的内容沿用原条件。玩家可以手动启用作者默认停用的内容，恢复原设置只撤销该项的手动使用方式。
- “始终注入”是 Player 扩展：选中的内容绕过关键词、概率、延迟、冷却、递归门槛、互斥筛选和世界书预算。强制项优先于同组自动项；用户明确选择的多个强制项可以同时加入。沿原位置编排，预设未提供相应位置或 outlet 时直接补入历史前的必选消息；不会因为隐藏条件静默丢弃。最终上下文及 Provider 重裁剪必须保留它，容量不足或处理后无正文时明确失败，不承诺模型一定在回复中体现。
- 角色世界书的正文修改是对当前游玩的局部调整，通过详情右上角“修改”进入独立文字编辑页，保留明确的保存、恢复原文和未保存提示。正文草稿显式保存到本对话，失败保留草稿；“恢复原文”先恢复草稿，再由玩家保存。玩家正文和使用方式独立覆盖作者内容，不修改角色资产、其他对话或之后的新对话；对话内标明手动调整和正文修改。
- 正文调整保留既有模板约束：被登记为 EJS 模板的条目改写后，不执行来源已变化的模板；改成普通文字后按普通内容使用。仍含模板代码时跳过注入并诊断，设为始终注入时明确失败。编辑入口说明这一影响，恢复原文可恢复模板。作者程序自己的世界书读写能力继续保留。
- 玩家调整独立于作者程序状态，属于会话级，不随消息候选或历史重启回退；sticky / cooldown 等剧情派生状态继续跟随候选检查点，delay 根据当前选中分支的消息数判断。只读浏览在生成中可用，调整在生成及保存期间禁用。
- 内容详情提供最近一次生成的注入结果，以最终请求正文为依据；激活不等同于注入。无法确认的转换显示“未确认注入”，旧记录缺少证据时不推断结果。
- 保留受支持的触发、排序、注入、预算和跨轮状态语义。高级正则、扫描格式和递归仍有明确边界，不能将功能覆盖视为整体语义等价；具体行为与证据见[实现架构](architecture.md)。
- 角色附带 World Book 定义随 Character 一起进入 Character Snapshot；全局定义由独立仓库管理。
- 不支持 vectorized / embedding 候选激活、聊天或文件向量记忆 / RAG、外部强制激活入口和 `automationId`。

### Persona

- 当前只维护一份全局默认 Persona，保留 name、avatar 与可选 description，并在「我的」提供显式编辑入口。默认值仍是 name 为“旅人”、description 为空。
- name 是 `{{user}}` 和用户消息身份的数据来源，description 是 `{{persona}}` 与 Preset `personaDescription` marker 的动态内容源；具体编排完全由当前 Preset 决定，不另行实现 Persona 自有的 placement / depth / role。
- 新建 Conversation 捕获当时的默认 Persona 快照；之后修改默认身份不改写已有 Conversation 及其历史消息。当前不提供多 Persona 列表或创建对话时的选择器，也不支持 Persona Lorebook、Persona 参与 World Book 扫描、Character → Persona 绑定、Conversation 临时 Persona 等拓扑。

## 3. Conversation 与剧情状态

- 一个 Character 可以创建多个独立 Conversation。
- Conversation 当前实现 opening swipe、assistant regenerate / swipe、进程恢复，以及用户 / assistant 历史消息的内联编辑。“保存文字”保留后续事实与既有运行状态，只让未来请求读取修正后的 canonical history；玩家可从某条消息另开对话，或在编辑时「另开分支」，从该处的运行检查点继续。原对话独立保存。「原地重来」在当前对话恢复编辑处的剧情状态，使用改后的消息继续。若将丢弃后文或当前楼层的其他候选，先显示数量供确认。列表平级显示路线名与根故事名，分叉处可查看直接来源和其他走法。分支从第一句有内容的新玩家发言取名，之前用分叉消息短摘，手动命名优先。delete、continue 留在后续 Conversation 工作；impersonate、quiet 和自动操作不作为 V1 核心要求。
- 创建 Conversation 时，从当前 Character Asset 实例化 Character Snapshot：`Character Asset -> Character Snapshot -> Conversation`。
- Character Asset 的后续修改不会隐式改变旧 Conversation。旧 Conversation 升级角色版本必须显式进行。
- Conversation 不维护 ST 式的 scenario、system prompt、examples 等 Character override patch。未来若允许会话内修改角色设定，修改的是该 Conversation 自己的 Character Snapshot。
- Character Snapshot 表示这场剧情使用什么角色定义；Conversation Runtime State 表示剧情运行到了什么状态；Chat History 表示实际发生了什么。
- Conversation Runtime State 包含当前 Persona、Macro local variables、World Book timed state 和 Conversation State；各消息候选保存处理前后的状态快照，swipe、regenerate、截断与恢复必须选择同一条时间线上的状态。

## 4. 请求处理语义

### Macro

- 保留角色、当前用户身份和聊天状态等角色 / 会话级上下文引用，以及普通文本、条件、计算和随机能力。
- 保留当前 Conversation 范围内 local variables 的读取与修改。
- 不支持跨角色、跨会话共享的 global variables，也不得把 global variable 自动降级为 local variable。
- group、Text Completion 和第三方扩展动态 Macro 随对应领域排除。
- Macro 兼容基线固定到明确的上游版本，只纳入当前产品边界列出的能力；版本与执行机制见[实现架构](architecture.md)。

### Regex

- 只保留 Character-scoped 和 Preset-scoped Regex，删除 application-global Regex。
- Regex 是 Character / Preset 的附属运行能力，不建立独立 Regex 资产或全局管理层。
- 已保留规则的 placement、顺序、深度、Prompt / storage / display 投影和 Macro replacement 等行为，以 ST 的可观察语义为基线，并受 Macro 产品边界约束。
- 耗时或不支持的规则应隔离并给出诊断，不拖垮对话；具体改写和熔断机制见[实现架构](architecture.md)。

### Token / Context

- Context 管理是必须能力。保留 ST 的内容取舍语义，包括回复 token 预留、必选 Prompt、历史由近到远进入、examples 与 history 的预算关系、World Book 独立预算，以及 depth injection 等内容的既定优先关系。
- Tokenizer、模型 context window 和实际请求 token 计算由 Tavern Player 自己正确实现。兼容目标是 ST 的 context semantics，不是 ST 当前的 token accounting implementation。
- 模型连接、目录与 Preset 明确声明的上限用于分配预算；声明不等于 Provider 实测验证。上下文容量均未声明时不设置产品默认上限，由 Provider 接受请求或返回超限错误。运行时约束不能静默改写 Preset 资产。
- 模型连接允许按模型 ID 手动覆盖 context / output token 上限，用于目录不声明能力的自定义模型。覆盖值属于连接侧模型能力，逐字段优先于目录元数据，不绑定或改写 Preset。

## 5. Provider 与回复能力

- role / system 转换、模型参数映射、流式事件解析、usage、finish reason 和错误处理属于 Provider adapter 的基础职责。
- Tavern Player 强制采用自己的流式生成策略，不兼容 Preset 的 streaming 开关；当前请求路径要求 Provider 支持流式。
- 支持 Reasoning / Thinking 的接收、保存和必要展示。Provider 的 reasoning 与 thought signature 映射在 adapter 中处理。
- Provider 返回的原始 reasoning 与 thought signature 始终保存；当前 Preset 的 `show_thoughts` 和 display Regex 只控制展示投影。
- Assistant Prefill 是内容语义，予以保留；各 Provider 的具体表达由 adapter 处理。
- 不使用 `previous_response_id` 等 Provider Hosted State。供应商托管状态不是 Conversation 语义或运行依赖。
- 不支持 Provider 原生多候选 `n`；swipe 通过再次生成新候选实现。
- 当前模型对话不支持 Multimodal，包括用户图片、附件与模型图片生成；角色静态图片资源属于内容资产能力，不等于多模态模型请求。
- V1 不支持 JSON Schema / structured output、Provider web search、logprobs 等特殊生成模式。
- 各 Provider 映射已开启且协议能够表达的 Preset 参数；明确声明的参数采用乐观转发，不按模型名称白名单决定是否发送。无法表达或被拒绝的能力应给出诊断，不反向改写 Preset。字段映射和协议必填值处理见[实现架构](architecture.md)。

## 6. 脚本、原生适配与工具边界

- 网页模式直接读取原脚本、消息页面和 EJS 入口。旧原生适配编译、安装、表单及状态展示已退出应用。历史设计见[原生适配归档](archive/README.md)。
- World Book 书本级与条目级 activation override 跟随候选、截断和恢复；当前不存在完整 Tavern Helper、STscript、任意扩展事件/Macro 或通用外部执行框架。
- 当前不复刻 ST ToolManager，不提供动态工具注册、tool execution/history 或递归工具生成。Preset 中的 function calling 等字段保留不等于获得执行能力。

## 7. 角色资源与传输

- 图片属于角色的持久内容资产。角色详情的“角色资源”在本地发现静态引用，用户点击准备后下载、校验和保存；该流程不依赖模型或 Native 编译。
- 原图保存于应用私有存储，不进入相册，不纳入普通缓存淘汰。缩略图、解码缓存与下载临时文件可重建；未来删除角色需考虑仍引用资源的会话。
- 图片来源包括已支持的静态 assets、HTML/Markdown 固定地址与内嵌图片。提前准备只发现静态引用；网页游玩时动态地址按需保存到同一索引。图片准备本身不表示作者交互已兼容。
- 已保存图片不因远程地址失效而失效。备份、迁移和导出应按角色资产整体考虑，具体打包方案尚未实现。资源取得与容量边界见[图片实现记录](archive/character-image-resources-20260909.md)。
- Shelf 通过二维码传输单份原始 Character、World Book 或受支持的 Preset，接收端校验后走本地导入。独立 World Book 进入全局列表并默认停用；协议见[传输契约](reference/transfer-protocol-v1.md)。

## 阅读与维护

已交付能力以 README 和[实现架构](architecture.md)为入口；网页兼容范围与恢复限制见[运行契约](web-runtime.md)；路线背景保留于[讨论记录](html-surface-discussion-20260909.md)。上游语义资料、样本编号与阶段实验从[文档导航](README.md)进入。实验记录不替代当前契约，验证结果只证明其记录的版本和场景。
