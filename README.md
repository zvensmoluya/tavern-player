<p align="center">
  <img src="assets/branding/exports/avatar-circle-512.png" width="180" height="180" alt="Tavern Player：白发红瞳的看板娘">
</p>

<h1 align="center">Tavern Player</h1>

<p align="center">
  <strong>Just characters. Just chat.</strong><br>
  在 Android 上，走进角色的故事。
</p>

<p align="center">
  <img src="https://img.shields.io/badge/Android-8.0%2B-782C40?style=flat-square" alt="Android 8.0 及以上">
  <img src="https://img.shields.io/badge/Status-In_Development-54434B?style=flat-square" alt="开发中">
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-AGPL--3.0--only-782C40?style=flat-square" alt="AGPL-3.0-only"></a>
</p>

<p align="center">
  <strong>简体中文</strong> · <a href="readme-en.md">English</a><br>
  <a href="https://github.com/zvensmoluya/tavern-player/releases">下载 APK</a> · <a href="#开始使用">开始使用</a> · <a href="docs/README.md">项目文档</a> · <a href="https://github.com/zvensmoluya/tavern-player/issues">反馈问题</a>
</p>

---

Tavern Player 是一个面向 Android 的原生角色扮演客户端。

SillyTavern 和社区已经积累了非常丰富的内容生态：角色卡、世界书、预设、Regex，以及各种长期演化出来的玩法。

我们想保留这些能力，但不希望玩家必须先学会管理它们。

## 角色、预设、模型，然后聊天

大多数时候，你只需要理解三件事：

| 角色 | 预设 | 模型 |
| --- | --- | --- |
| 你想体验谁 | 你希望它怎么写 | 由谁来生成 |
| 带上角色卡和它的故事 | 使用内置默认，或导入熟悉的预设 | 连接你使用的模型服务 |

复杂的东西可以继续存在于底层。

只是没有必要全部变成你的设置项。

> **复杂留在内部，其余保持简单。**

## 现在可以做什么

| | 已有能力 |
| --- | --- |
| **带上你的角色** | 导入 V1 / V2 / V3 的 JSON、PNG / APNG 角色卡；也可以扫描 Tavern Shelf，从同一局域网接收角色卡、世界书或受支持的预设。 |
| **阅读角色的世界** | 浏览角色定义、作者说明和世界书；准备角色图片后离线查看。可从世界书库为本次对话添加扩展。 |
| **用自己的身份入场** | 设置名字、描述和头像。新对话记录当时的身份，同一角色可以开启多场独立对话。 |
| **找回想继续的那一场** | 对话名自动摘自开局的玩家发言。点列表里的铅笔，可以换成另一句自己的原话，也可以手填。 |
| **导出对话** | 在聊天「更多 → 导出对话」预览完整对话，或选「仅角色回复」去掉写作指令。可修改标题、替换名字、截取片段，保存为 Word 文档（DOCX）、纯文本（TXT）或电子书（EPUB），也能直接复制或用阅读器打开。 |
| **调整回复风格** | 使用内置默认预设，或导入 ST OpenAI / Chat Completion Preset；支持调整、恢复、另存为和无损导出。连接支持 OpenAI、Anthropic、Gemini 协议的模型服务。 |
| **按剧情调整提示词** | 预设、角色设定与世界书可以通过 [EJS 提示词模板](docs/reference/prompt-template.md)读取本轮变量、选择内容并插入消息。 |
| **体验作者的玩法** | 原生输入栏搭配网页消息区，在已声明的宿主范围内运行作者 HTML/JS，并免编译准备 MVU/EJS。 |
| **让对话继续下去** | 选择开场、重新生成、切换候选、修正历史文字，或从某句原话或改写另开分支，再回到分叉原处；保存角色快照和运行状态，进程重启后恢复。 |

项目仍在开发中。单角色对话闭环已可用，具体兼容范围见[产品边界](docs/product-direction.md)和[网页运行契约](docs/web-runtime.md)。

## 开始使用

先从 [GitHub Releases](https://github.com/zvensmoluya/tavern-player/releases) 下载试验版 `.apk`，在 Android 8.0 及以上手机上打开并按提示允许安装来源。请下载 APK 附件，不是页面自动提供的 Source code 压缩包。

当前试验版使用独立包名和调试签名，可与未来正式版并存，数据不自动迁移；换签名不能直接覆盖更新。首版已通过构建、lint 和签名检查，尚未完成真机安装与聊天验收。详见[试验版说明](docs/experimental-build.md)。

1. **导入角色**：在角色库选择 PNG / JSON 角色卡，或扫描 Tavern Shelf。没有模型连接也能先浏览角色内容。
2. **连接模型**：在“模型”中添加连接。使用 OpenRouter 时只需填写 API Key 并选一个模型。其他服务可选择“自定义连接”。预设可以先使用内置“默认”。
3. **开始对话**：进入角色详情，选择“开始新对话”，从角色提供的开场进入故事。

“我的身份”可以按需填写；全局世界书和导入预设也都是可选项。需要从源码构建时，见下方[开发与验证](#开发与验证)。

想轮换几个模型，可以在「模型」页找到对应连接，点「添加模型」，给常用的模型点星标。聊天时打开「更多 → 模型」，按连接直接点选。所有对话共用一个当前模型，发送、重新生成和改写都使用它。「正在生成…」旁会显示这次使用的模型名，回复结束后消失。

输入到第三行时可以展开全屏书写。想单独告诉模型这一轮怎么写，可以点「提示」，例如写上“这次放慢节奏，多写一些环境细节”。提示必须随正文发送，在这条发言下可以展开回看。重试和重新生成同一轮会沿用提示，下一轮不再发送，导出对话也不会带上它。

想保留剧情、换个写法，可以在最新回复下点「改写」。播放器将当前选中的版本作为草稿，按现在的模型、预设和世界书改写这一轮。可以直接确认，也可以临时补一句“保留对白，精简环境描写”。原稿和新稿可以切换对比。在「我的 → 改写提示词」里可以全屏编辑所有对话共用的要求。点「恢复默认」后可以撤销，确认保存后才生效。

等待回复时可以先写下一条草稿，也可以返回列表、浏览角色和其他对话。列表中的「正在生成回复…」标出当前会话，点进去就能继续看。主剧情一次只生成一条回复。遇到断流，已经收到的正文会保留，可以接着聊或重新生成。

想找人一起看剧情，在「我的 → 玩伴」开启后，点输入框左边的头像。可以点「你看这个！」听小白怎么说，点「帮我想想怎么回」，也可以直接和她聊。只有发送消息才会调用玩伴模型，可能另行计费。主笔写回复时也能聊，玩伴不会读到正在生成的半截回复。

玩伴默认跟随主模型，阅读本场玩家和角色的发言。点玩伴聊天里的「角色世界书」可以选择分享哪些设定。点玩伴名字可以换成自己的角色卡、选择独立模型、调整场外身份和阅读楼数。每场对话按玩伴角色分别保存聊天和分享选择。点「清空玩伴聊天」会保留主剧情和分享选择。

点「内置玩伴人设」可以直接改小白的名字和性格，原来的侧聊会保留。「聊天要求」决定怎么说话，默认只说给你听，省去动作、外貌、环境描写和状态栏。切换玩伴角色或预设后仍然适用。两处都能恢复默认。回复仍受模型和预设影响，想排查冲突，可以在玩伴聊天的「更多 → 玩伴上下文」里搜索上一次请求的来源和正文。上下文只在内存中保留。

「玩伴预设」可以导入或从主笔预设复制。想精简预设，在「批量调整」选「提示词」或「文本处理」，按名字和内容搜索，勾选后点「删除」。更多菜单里的「仅保留所选」会删除这一类中未选中的可删项，包含搜索结果以外的内容。「清理已停用」保留条件控制和未编排的提示词。确认前可以核对清单，继续编辑前可以撤销，返回预设页保存后生效。改动玩伴预设不会影响主笔。

在「我的」打开「后台回复通知」，应用退到后台后会在主对话回复完成、中断或失败时提醒。通知隐藏角色名与聊天内容，点击可回到原对话。提醒默认关闭，系统回收进程后无法继续接收或发出提醒。

## 能力与兼容细节

<details>
<summary><strong>完整能力清单</strong></summary>

当前 Android 版本已经打通单角色 Character Card 对话闭环：

- 导入并保存 V1 / V2 / V3 JSON 或 PNG / APNG 角色卡；
- 扫描 Tavern Shelf 二维码，从同一局域网接收并校验角色卡、世界书或受支持的 Preset；
- 在角色详情打开一个世界书条目，选择「条目入库」，即可按条目标题保存为一本独立的书。也可在目录中找到对应的书，选择「整本入库」。在另一段对话的「世界书 → 对话扩展」里添加、编辑或移除副本。在「我的 → 世界书库」可导入、复制和管理藏书；
- 在角色世界书中一起阅读角色描述、性格、场景和附带条目，可为当前对话逐项修改或恢复正文。世界书条目可选择停用、按原条件或始终注入。角色详情也提供作者说明与兼容性报告；
- 在角色详情的“角色资源”中识别并准备静态图片，持久保存在应用私有目录，支持离线查看、暂停与失败重试；无需配置模型，不参与 Native 编译；
- 编辑一份全局默认用户身份，包括名字、描述和可选头像；新对话会捕获当时的身份；
- 导入、切换、调整、恢复、另存为、删除和无损导出 ST OpenAI / Chat Completion Preset；
- 在「预设 → 快速设置 → 请求参数」选择思考强度，返回预设页保存。「跟随模型」省略强度，模型仍可能思考。「关闭思考」需要模型支持 Responses 的 `none`。「显示思考过程」只影响聊天展示。
- 「上下文 → 技术详情」可核对本轮预设思考强度、播放器发出的思考参数和服务报告的思考用量。若预设脚本改了强度，或模型映射时降低档位、略去参数，详情会说明变化。未报告用量时不推算。
- 支持 [SPreset 结构化示范和工具调用转正文](docs/reference/spreset-tools.md)。在「上下文 → 技术详情」查看当轮声明、调用与示范结果。
- 使用 Responses（含 OpenRouter）时，可在「聊天模型 → 连接详情 → 正文输出」选择「直接输出」或实验性的「封装输出」。选择封装后还可开启「同时封装上下文」。设置随连接保存，只影响之后的主聊天请求。详见[正文输出](docs/architecture.md#正文输出)。
- 使用 Responses 连接时，部分预设可在作者面板分别开启文本插入和「反截断」。开启「反截断」后，若服务端逐段返回工具参数，聊天会同步显示其中的正文。仅对可信预设开启。详见[兼容范围与中断行为](docs/web-runtime.md#预设面板的工具输出)。
- 当前预设带有可用的 `ToolBindings` 时，聊天「更多 → 预设工具」可授权本对话运行作者代码，默认关闭。仅对可信来源开启。工具随条目开关和条件生效，可读写本对话的变量、消息和世界书。普通工具会把结果发给模型续写，静默工具只在本地执行。与掷骰共用每轮一次调用、最多一次额外计费生成的限制。见[工具示例和支持范围](docs/reference/spreset-tools.md#社区预设工具)。
- 在聊天「更多 → 掷骰工具」按对话开启本地掷骰，默认关闭。可以试着发“请掷两枚六面骰，根据总点数描写判定结果”。模型选择调用时，本轮最多多一次计费生成请求。「上下文」可核对点数。预设启用工具调用转正文时，掷骰自动暂停。
- 使用卡片开场和备用开场创建独立 Conversation；新对话统一使用原生输入栏与单个 WebView 消息区；
- 在声明的宿主范围内直接运行作者 HTML/JS，免编译准备 MVU/EJS，按需保存网页依赖并复用角色原图；
- 在发送时执行卡片 World Book、Character Regex、Macro、Prompt 编排与 context 预算；
- 将当前全局 Preset 捕获到单次生成，并向五种 OpenAI、Anthropic 或 Gemini 协议安全映射参数；
- 在模型目录未声明能力时，按 Preset 声明的未验证预算运行，并允许按模型 ID 覆盖 context / output token 上限；
- 在聊天气泡内修正用户或 AI 历史文字，或显式从修改处截断旧未来并恢复 Macro 与 World Book 运行状态；
- 保存消息候选、角色快照和运行状态，并在进程重启后恢复。

</details>

<details>
<summary><strong>预设与用户身份的作用范围</strong></summary>

内置“默认”Preset 不可删除，但可以直接调整并随时恢复内置状态。导入或另存为的 Preset 也保留不可变初始版本。Preset 不绑定 Conversation：运行中的请求使用开始时的快照，切换只影响下一次生成；历史展示则使用当前 Preset 的 display Regex 与 `show_thoughts`。

角色库中的“我的身份”是单一默认身份，不提供身份列表或自动绑定。名字用于 `{{user}}` 和用户消息署名；描述提供给 `{{persona}}` 与 `personaDescription` marker，是否进入请求以及所在位置仍完全由 Preset 决定。已有 Conversation 保留创建时的身份快照。在「我的」开启「显示聊天头像」，新旧对话都会在署名旁显示角色卡头像和该对话保存的身份头像。此开关默认关闭，缺少头像时只显示名字。

Preset 列表选择的就是当前正在使用和编辑的 Preset。详情以实际 `prompt_order` 中的普通 Prompt 与 Regex 开关为主；开关只改变启用状态，不插入、删除或移动队列。Prompt 详情、格式结构与模型请求参数使用独立页面；请求参数可逐项关闭，关闭后保留本地值，但不再进入兼容 Provider 请求或 ST 导出。Provider 必填字段仍由播放器提供安全值。

</details>

<details>
<summary><strong>网页运行与 Shelf</strong></summary>

导入与 Shelf 接收不执行程序或调用编译模型。进入默认网页对话后，启用的助手脚本和符合渲染规则的作者页面按 `player-web-1` 运行；普通 HTML 禁止脚本，缺失能力明确报告。新建对话不需要 Native 适配。原程序范围、资源版本及恢复限制见[网页运行契约](docs/web-runtime.md)。Preset 中 Provider、endpoint、自定义 headers/body 和凭据形字段仍是惰性内容，不会改变播放器连接。

Shelf 接收入口位于角色库首页。Android 17 会在首次接收前请求本地网络权限；独立 World Book 导入全局世界书列表，默认不启用。

旧的角色卡原生适配（Native Adaptation）已弃用。新对话通过 WebView 运行作者页面，旧原生会话退出对话列表。要继续游玩该角色，请从角色详情新建网页对话。

</details>

## 项目文档

| 你想了解 | 从这里开始 |
| --- | --- |
| 文档结构与当前进展 | [文档导航](docs/README.md) |
| 产品定位与支持范围 | [产品与兼容性边界](docs/product-direction.md) |
| 模块、数据与运行方式 | [当前实现架构](docs/architecture.md) |
| 作者页面、脚本与恢复限制 | [网页运行契约](docs/web-runtime.md) |
| 人物头像、应用图标与导出方式 | [视觉资源](assets/branding/README.md) |

## 开发与验证

想先打一个可直接安装的试验包，可以使用 `./gradlew.bat :app:assembleExperimental`。试验版使用独立包名和本机调试签名，可与正式版并存；数据独立，换签名不能直接覆盖。详见[本地试验版说明](docs/experimental-build.md)。

使用仓库内的 Gradle Wrapper 构建 Android 工程。需要配置 Android SDK，并让 Node.js 与 npm 在命令行可用；构建会准备网页与 MVU 运行资源。

```powershell
.\gradlew.bat :app:assembleDebug
```

生成的调试 APK 位于 `app/build/outputs/apk/debug/app-debug.apk`。

<details>
<summary><strong>回归检查与本地兼容性材料</strong></summary>

核心回归检查：

```powershell
.\gradlew.bat :content-core:test :conversation-core:test :model-gateway:test :app:testDebugUnitTest
.\gradlew.bat lint assembleDebug
```

可选的本地社区角色卡兼容测试可通过 `-DcommunityCard=<path>` 指定文件。ST 默认 Preset 的导入、导出和再导入验收可通过 `-DstDefaultPreset=<Default.json path>` 执行；`source/` 仅作为本机验收材料，不进入版本库。

</details>

## 开源

欢迎通过 [Issues](https://github.com/zvensmoluya/tavern-player/issues) 反馈问题或建议，贡献方式见 [CONTRIBUTING](CONTRIBUTING.md)。

SillyTavern 建立了这个生态。我们想做一个更适合消费它的 Player。

这个生态本来就是开放的。

**播放器也应该如此。**

Copyright (C) 2026 Zven. 本项目仅依据 AGPL-3.0-only 授权。

[AGPL-3.0-only](LICENSE)
