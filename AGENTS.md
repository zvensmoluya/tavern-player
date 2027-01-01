# Tavern Player repository guidance

## Development stage

- 项目目前处于开发阶段，允许进行大范围、暴力的非兼容重构，不必为尚未发布或承诺的 API、数据结构、界面和内部实现保留兼容层。
- 进行此类重构时，应明确影响范围，删除过时路径，并同步更新相关文档和验证；一旦涉及真实用户数据或已发布版本，另行制定迁移方案。
- Text is the product. Everything else is optional.
- If it doesn't improve the conversation, it can wait.

## Product and architecture decisions

- Before making a product-flow, compatibility, or architecture change, read the relevant current documents under `docs/` and the README when useful.
- Prefer small, reversible decisions. Avoid abstractions for unconfirmed future features.
- When a compatibility assumption matters, record the relevant format or behavior.
- Treat background documents as context rather than binding specifications. Follow the user's current request and explicit product decisions when they are more specific.
- If the current implementation and a project document disagree, preserve the current explicit decision and update the document when the direction is settled.

## 角色设定与世界书

- 玩家说「角色卡就是世界书」，是因为作者可以把整套人设、人物关系和世界背景都写在随卡世界书中，传统角色字段可以留空。讨论游玩时，用户说「世界书」默认按「角色设定」理解，包含角色描述、性格、场景和随卡条目。不要把随卡内容预设为可舍弃的补充资料。
- 一条具体内容称为「设定条目」。涉及复用或作用范围时，区分随卡设定、对话扩展、世界书库和全局启用。排查导入、触发与编排时按实际字段和来源追踪，保留原有语义。详见[角色设定的含义](docs/product-direction.md#角色设定的含义)。

## General

- 默认使用中文沟通；代码、包名、标识符和提交标题使用英文，提交正文使用中文。
- Android 工程建立后，优先使用仓库内的 Gradle Wrapper，不依赖全局 Gradle。
- 不提交密钥、凭据、本机绝对路径、`local.properties`、构建产物或缓存。
- 保留与当前任务无关的用户改动；修改尽量小而清晰。
- 文档不直接指名社区角色卡和社区预设；使用中性样本编号，素材内人物使用匿名称谓。通过夹具路径、哈希和实验编号追溯，不写原始标题或含原名的素材文件名。

## Verification

- 默认运行与改动直接相关、范围最小的验证；只有改动影响共享行为、构建或发布时才扩大范围。
- 涉及设备、系统权限或生命周期的行为，应说明所需的真机验证。
- 无法运行某项检查时，明确说明原因和未覆盖的风险。
- 区分本次改动的验证、长期日常实玩和具体发行包的检查。单次未执行的项目写在相应提交和交接中，注明范围。README 介绍玩家能做的事，版本说明记录本版交付、升级影响与已知问题。引用历史验证时保留日期、样本和环境，不把某次缺少设备写成整个产品的现状，也不把其他构建的实玩记作本包验收。

## Commit and push by default

- 用户授权修改本仓库，即已授权提交并推送本次任务的改动。每次完成修改后，主动执行相关验证、提交、推送并核对远端结果，再向用户报告。无需用户另说“提交”或“推送”，不要再次询问。代码、测试、文档和本文件的修改都适用。
- 只提交本次任务的改动。默认推送到当前分支的上游，当前在 `main` 时直接推送到 `origin/main`。新分支尚无上游时，推送到 `origin` 的同名分支并设置跟踪。
- 只有以下情况才暂停自动推送：
  - 用户明确要求不提交、暂不推送或等待确认，按用户指定的范围暂停。
  - 有具体证据表明单独推送本次改动会导致项目无法构建、启动或核心功能无法使用，必须配合后续改动才能恢复。能在本次任务内修复的，先修复再推送。确需等下一次修改的，说明缺少的配套改动，补齐后一起推送。
  - 遇到权限、网络、远端冲突等实际阻塞，尝试安全解决后仍无法正常推送。禁止擅自强推、覆盖他人提交或夹带无关改动。报告具体阻塞和本地提交状态。
- 只要当前改动可独立使用，即使还有后续计划、缺少可选测试素材、未做真机验证或存在与本次改动无关的测试失败，也照常提交并推送，在报告中说明未覆盖项。不得以等待用户验收或整理 Git 历史为由搁置推送。

## Commit messages and review

- 起草提交信息前，先检查已暂存 diff，按实际改动确定主要交付结果、影响范围和验证情况；不要直接沿用任务标题或开发计划名称。
- 提交信息使用 Conventional Commits：`type(scope): summary`；无合适 scope 时省略。
- 常用类型：`feat`、`fix`、`docs`、`test`、`refactor`、`build`、`ci`、`chore`。
- summary 使用英文祈使语气，简短明确，不加句号；优先描述用户或项目新获得的行为和能力。
- 避免用 `vertical slice`、`phase 1`、`groundwork` 等计划阶段词作为 summary 的核心，也不要在同时交付完整功能时只突出某个内部实现步骤。
- 一次提交包含多个方面时，summary 描述主要结果，其余关键行为、架构边界和兼容性影响放在正文中。
- 非简单变更必须有正文，简要说明改动目的和关键行为，并只列出实际执行过的验证命令；未执行的检查应明确标为未执行，不得写成已验证。
- 提交正文必须使用真实的 UTF-8 换行。禁止把 `\n`、`\r\n` 或其他 shell 转义序列写成正文中的字面字符。
- 创建提交后、推送前，必须运行 `git show --format=fuller --stat HEAD` 检查标题、正文、换行和改动摘要是否准确；发现问题时先修正提交信息，再进行推送。
