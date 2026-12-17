# 文档导航

先按问题选择入口。当前决策、已实现行为和阶段证据分别维护，避免从旧实验里的“当前”推断项目现状。

## 当前入口

| 文档 | 负责回答 |
| --- | --- |
| [项目 README](../README.md) | 产品介绍、当前可用能力与验证入口 |
| [产品与兼容性边界](product-direction.md) | 当前选择、交付范围与明确限制 |
| [实现架构](architecture.md) | 仓库实际运行方式、模块和状态归属 |
| [首页布局探索与首版验证](design-explorations/2026-09-17-navigation-layout/README.md) | 四项底栏、全局对话与角色双视图；概念图不代表视觉风格定稿 |
| [网页运行契约](web-runtime.md) | 原程序接口、资源固定、状态与恢复的已实现范围 |
| [EJS 提示词模板](reference/prompt-template.md) | ST-Prompt-Template 生成阶段的语法、状态、世界书、注入和兼容边界 |
| [本地试验版安装包](experimental-build.md) | 构建入口、独立包名、调试签名与覆盖更新限制 |
| [HTML Surface 与免编译游玩](html-surface-discussion-20260909.md) | 路线讨论与背景；实现状态以网页运行契约为准 |
| [性能调查与设计方向（2026-09-14）](performance-study-20260914.md) | 全链路源码调查、桌面规模实验与待讨论设计；不表示优化已实现 |
| [会话性能改造方案](performance-design.md) | 部分实施的总体方案；组件、存储、流式事务和旧数据导入设计 |
| [性能改进记录（2026-09-15）](performance-improvements-20260915.md) | 展示、编排、会话存储优化的交付与验证边界 |
| [会话存储与事务](conversation-storage.md) | Room 格式、统一 Session、流式提交、旧数据导入与恢复的实际实现 |

用户最新明确决定优先于旧方案；讨论里的目标不自动视为已交付。修改产品或架构前，先读对应当前入口，再按问题追溯参考与归档。

## 长期参考

| 文档 | 使用范围 |
| --- | --- |
| [SillyTavern 单轮生成研究](reference/st-research.md) | 固定上游版本的 Macro、Regex、世界书和生成语义；不是 Player 规范 |
| [Preset 能力调查](reference/preset-import-capabilities.md) | 样本结构与上游依赖，不能据此承诺完整兼容 |
| [SPreset 结构化消息与工具设计](reference/spreset-tools.md) | 消息注入、工具调用转正文和条目绑定工具的依赖、实现顺序与验收条件 |
| [Shelf 传输协议 v1](reference/transfer-protocol-v1.md) | 当前传输格式与接收边界 |
| [社区样本编号](reference/community-samples.md) | 中性编号、夹具与原件哈希的追溯规则 |
| [样本依赖核查](reference/sample-dependency-audit.md) | 原卡作者程序的源码引用、运行时证据与阻塞缺口三档清单；不是兼容性结论 |
| [酒馆助手兼容能力与实现顺序](reference/helper-compatibility.md) | 全量接口清单、能力域依赖、目标归属与成组交付门槛；区分目标和生产现状 |

## 历史记录

[最新版模拟器安装与验证（2026-09-15）](archive/device-verification-20260915.md)记录旧会话升级核对、Android WebView/MVU/EJS 回归、真实两轮聊天与跨进程恢复、全局世界书导入编辑实测，以及两处仪器测试修复。

[模拟器聊天实测与修复（2026-09-12）](archive/device-chat-verification-20260912.md)记录 DeepSeek 真实对话、键盘、候选和重启恢复的设备结果，以及聊天返回与作者输入焦点修复。

[角色库修复收尾与实测续接（2026-09-12）](archive/library-startup-resume-20260912.md)记录最近一次中断后的修复、模拟器复验结果，以及尚待完成的聊天实测范围。

[HTML Surface 探针复核](archive/html-surface-probe-20260909.md)保留阶段观察与局限；后续以扩展契约和实现为依据，卡片用于验收。

[归档索引](archive/README.md)按旧产品与方案、阶段接入记录、样本实验分类。原文和验证证据完整保留，相关链接已随目录调整。归档不代表代码被废弃，也不代表记录里的剩余缺口已解决。

本次整理将原生适配的旧愿景、DSL/Domain 草案、各版本编译实验、MVU/EJS 接入与设备验收移出当前入口；现有实现仍由架构文档说明。旧产品文档完整保存在[归档快照](archive/product-decisions-through-20260909.md)。

## 维护约定

- 持续变化的产品边界与实现信息更新现有入口，避免每次小改动再增加一份并列的“当前”文档。
- 新的长期格式或上游语义参考放入 `reference/`；阶段方案、实验和验收记录放入 `archive/`，写清日期、版本、成功与失败范围。
- 有独立决策价值的在讨论方案可暂留 `docs/` 顶层；被吸收或替代后更新索引并归档。
- 移动文件同步修改相对链接，包括指向源码、夹具和其他 Markdown 的链接；仅改文档时检查链接和 diff，不把旧记录里的测试写成本次已执行验证。
