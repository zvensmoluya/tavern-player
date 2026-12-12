# 会话存储与事务实现

更新于 2026-12-12。对应[性能设计](performance-design.md)中的 Room、统一会话协调与流式事务。

## 生产路径

`ChatViewModel → ConversationSession → ConversationRepository → RoomConversationStore`。

ViewModel 选择当前 Session、转发输入与处理销毁。切换期间可同时持有正在生成的会话与正在浏览的会话。同一对话只对应一个 Session，持有唯一可写 record、已提交基线、草稿、生成缓冲、待提交结果和业务版本。原生与网页操作共用提交锁。数据库只保存和读取数据，不执行模型、规则或作者代码。

Room 2.8.4 使用 KSP 生成 DAO，开启 WAL。schema 1、2 保存在 `app/schemas`。1 → 2 在原库的会话摘要上新增标题与编号，按角色、创建时间、ID 为已有网页会话编号，从开局已选中的玩家发言回填标题。消息、候选与活动时间保留。选型来源：[Room 发布说明](https://developer.android.com/jetpack/androidx/releases/room)、[KSP 发布记录](https://github.com/google/ksp/releases/tag/2.3.6)。

| 数据 | 表及行为 |
| --- | --- |
| 会话头 | `conversation_head`：版本、角色/Persona/运行状态/世界书的内容引用 |
| 列表 | `conversation_summary`：角色 ID、角色内编号、稳定标题、活动时间、消息数、预览、执行模式；列表 Flow 仅观察该表 |
| 草稿 | `conversation_draft`：正文、来源、单调递增 draftSeq；普通打字不改历史或活动时间 |
| 消息与候选 | `conversation_turn`、`variant`：稳定身份、顺序、选中候选、正文/推理/检查点引用 |
| 生成诊断 | `generation`、`generation_part`：计划元数据、编排消息、发送正文、未加入条目、轨迹与诊断。发送正文按内容复用。 |
| 原生操作 | `runtime_operation`：每个操作独立存储，保留已成功的小事务及结束状态 |
| 流式进度 | `stream_progress`、`stream_chunk`：求值上下文、有序原始事件、持久/投影水位、最近预览 |
| 内容 | `content_blob`：带版本前缀的 SHA-256 指纹和不可变 UTF-8 bytes，引用共享正文和检查点 |
| 旧数据 | `legacy_import`：来源哈希、逐份完成标记、全体激活标记 |

生成计划随候选保存当轮的来源标签及文本偏移。收到模型响应事件后，把对应协议映射的正文按发送顺序写入 `sent` 分片，条目核对说明保存在 `context-notes` 分片。两者均在打开「上下文」后按候选读取。没有发送分片的历史记录可阅读已保存的编排正文。

活动会话的读取共享相同正文与运行检查点实例，避免把完整 turn 列表重新编码成 JSON 后再解码。保存以已提交对象为基线，只编码变化的候选和计划部分。业务事务校验 revision、消息所属会话、候选所属消息、选中候选与重复身份。

新会话在创建事务中按同一角色的最大编号加一。标题为空时才从前六条玩家发言中取名，写入后随存档保留。点选或手填只更新摘要的标题列；并发保存从数据库读取现有标题。打开更名对话框才读取前六条和最近六条玩家发言的 source 摘录，不装载生成明细和完整存档。

`content_blob` 沿用 schema 1 和原有指纹。读取时每次查询最多返回 256 KiB，小内容一次取完。大内容按 SQLite BLOB 的字节偏移分段查询，拼齐后再解码 UTF-8，保留跨段的多字节字符。已有会话可以直接使用这条读取路径。当流式上下文大于设备的 `CursorWindow` 时，重新打开会话也能读取已保存的预设和事件。

## 流式提交

会话一次持有一个生成任务。发送、重试、重新生成、从用户消息重新生成，以及网页辅助生成，都在准备请求前显示“停止”。等待模型首段和接收后续内容时也可以停止。停止会取消当前 HTTP 调用；尚未发出的生成请求会跳过。网页按 ID 停止只作用于对应的辅助生成。

停止时界面显示“正在停止…”，直到写入结束。主对话保留已收到的正文或推理，并将候选标记为 CANCELLED。空候选移除，末尾的用户消息可重试，重新生成则恢复之前选中的候选。正常收完整条流后显示“正在保存…”，提交结束再开放下一次操作。

1. 保存 STREAMING 候选及编排计划，建立生成日志，随后开始 Provider 请求。
2. 接收的 text、reasoning、signature、独立状态确认、结束原因、usage 和诊断保持原顺序进入原始队列。正文与推理使用可增长缓冲。
3. 预览任务最多约每 50 ms 投影一次；停止到来时取消并等待预览任务。原始批次每 500 ms 保存，或在待保存载荷达到 64 Ki 字符 / 256 事件时提前保存；单个 Provider 事件不被截断。
4. 记录第一个非空结束原因，继续消费尾随 usage。Responses 提前结束时优先读取 `incomplete_details.reason`。正常结束原因包括 `completed`、`stop`、`end_turn` 和 `stop_sequence`，忽略大小写。流结束后才做最终投影，完整回复才更新 MVU。
5. 最终候选、canonical/source/reasoning、用量、运行状态和日志删除在一个 SQLite 事务内完成。完整回复成功提交才发布 COMPLETE 并装载作者完成页面。未正常结束且有正文的候选保存为 PARTIAL，候选元数据保存原始 `finishReason` 与分类 `replyIssue`。缺失新字段的旧候选继续按原状态读取，Room 表结构不变。
6. 保存失败保留待提交结果，进入 storageFailed，阻止后续业务操作并提供“重试保存”。最终事务重试复用已计算结果，不重复调用模型或 MVU。

落盘临界区不可被协程取消截断：取消先等数据库结果交回 Session，之后再完成任务清理。普通草稿可独立保存，不让每次按键使业务 revision 失效；网页草稿发布直接替换 draft/revision，复用已有历史数组。

孤立内容回收安排在生成完成后的空闲任务，按数据库现存引用扫描，不放入最终提交事务。当前尚非分批增量 GC；规模很大时仍需进一步优化。

## 导入与中断恢复

首次访问只导入标记为 `BROWSER` 的网页会话。缺少执行模式或标记为 `LEGACY_NATIVE` 的 JSON 原件跳过，已入库的原生会话由摘要查询过滤，按 ID 打开也会返回空。导入目录为 `tavern/conversations/*.json`。每份网页会话在事务内回读并比较全部持久字段，再写入来源哈希。全部成功才激活 Room，随后只写数据库。旧 JSON 始终保留原路径、原 bytes。损坏、内容变化或不一致会停止激活并显示错误，修复来源后可续跑；已激活后不重新用旧备份覆盖新数据。

接受网页 JSON 的 v1/v2/v3 记录，沿用此前 JSON 仓库的序列化默认值与未知字段读取规则，保留记录原版本；未知版本仍拒绝激活。不能只接受 v3：旧版本读取后保存并不自动提升 `schemaVersion`。2026-09-15 手机升级发现该检查会让混合旧库同时无法创建新对话，已修复；不需要重新导入角色卡。此次不恢复早已退出当前模型的旧状态字段，完整原件仍保留。

打开网页会话时把遗留的 STREAMING 候选标记为 INTERRUPTED。有原始日志时，使用保存的预设、模型标识、求值时间/时区和投影版本重建正文/推理，保留签名与用量；不提交本次未完成的运行状态，不重做 MVU、模型或作者动作。恢复结果与日志删除同事务。无法识别的投影版本拒绝恢复并保留日志，尚无跨投影版本的降级展示。

## 当前边界

- 会话列表只读摘要。打开聊天仍读取全部消息和候选，以及生成计划中的运行状态、Token 统计和世界书注入结果。历史请求消息、编排轨迹和警告留在数据库，点开「上下文」时按当前候选 ID 加载一轮。编辑正文保留这些明细，明确重置候选的生成计划时一并清除。消息分页接口已提供，聊天首屏仍展示内存中的历史窗口。
- 正文预览仍会构造原生 UI 快照后差分；原始进度独立保存，但未完成完整强类型变化集改造。
- 辅助作者生成沿用现有事件协议与显式宿主写入；上述候选终结事务对应主聊天回复。
- EJS 仍使用现有求值策略，未实现挂起续行；未改变作者 iframe 生命周期或引入引擎池。
- 进程突然退出最多丢失尚未落盘的一批原始事件/草稿，不保证后台继续生成。最终业务状态不会半提交。

## 验证

2026-11-28 生成明细延迟读取验证：Room 测试记录实际 SQL，打开会话时对 `generation_part` 的查询数为 0，查看详情时只查询目标候选。真机样本含 61 条消息和 30 份生成计划；覆盖安装后原有 8,348 条明细仍在，能从「上下文」查看。每次重新启动应用，等会话列表就绪，再计时从点击到 WebView 中出现 50 个消息行。旧版三次耗时为 2768、2586、2469 ms；新版为 1850、1986、1845 ms。该指标包含界面构建，用于同机同会话比较。

2026-11-28 大字段恢复验证：Room 回归用例把超过 2 MiB 的多字节预设写入生成日志，关闭数据库后重开，校验预设内容、部分回复、中断状态和再次打开的结果。`RoomConversationRepositoryTest` 与 `ChatViewModelTest` 共 42 项通过。在读取窗口为 2 MiB 的 Android 手机上覆盖更新后，原会话成功打开；前序历史校验值相同，末条回复原文与更新前按序拼接的已保存正文事件逐字节一致，界面可见恢复正文。

新增真实文件 SQLite 测试覆盖完整旧数据对照、损坏导入续跑、草稿隔离/过期拒绝、跨会话身份拒绝、事件连续性、最终事务回滚，以及原始文本/推理签名/尾随用量恢复。Session 测试在最终事务内部制造失败，断言 UI 和数据库仍为 STREAMING，重试后一次完成且模型调用次数不增加。

已执行并通过：

- `.\gradlew.bat :conversation-core:test :app:testDebugUnitTest :app:compileDebugAndroidTestKotlin :app:assembleDebug :app:lintDebug --max-workers=2 --no-configuration-cache --no-daemon`：核心 184 项全部通过；应用 259 项中 241 项通过、18 项沿用可选条件跳过；仪器测试编译、APK、lint 通过。
- 消息编辑改为先保存再发布、重试同时保存新增草稿后，再执行 `.\gradlew.bat :app:testDebugUnitTest --tests '*ChatViewModelTest' :app:compileDebugAndroidTestKotlin :app:assembleDebug :app:lintDebug --max-workers=2 --no-configuration-cache --no-daemon`：46 项会话回归、仪器测试编译、APK 与 lint 通过。
- `tools/web-runtime` 下执行 `npm test`（43 项）与 `node --test --test-concurrency=1 test/browser/*.test.mjs`（14 项），全部通过。
- 最终 lint 为 0 errors、16 warnings；`git diff --check` 与七份相关 Markdown 的本地链接检查通过。

lint 曾发生一次 JAR 类路径读取异常；JAR 完整性检查正常，随后使用新 Gradle 进程完成验证，没有禁用规则。`adb devices` 无设备，未执行仪器测试、真机进程终止、旋转/导航、WebView 完成页面、键盘输入、PSS/耗电或真实 Provider 验收。上述 JVM/浏览器结果不代表 Android 设备耗时。
