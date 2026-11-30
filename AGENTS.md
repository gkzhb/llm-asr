# 项目协作规则

## 每轮功能开发的完成顺序

1. 完成功能实现及相关文档更新。
2. 按改动的影响选择[验证范围](.agents/skills/llm-asr-delivery/SKILL.md#按改动范围选择验证)：小改动跑定向回归，跨边界或高风险改动才升级全量。交付 Android APK 仍需实际构建、验包和必要审查；修复阻塞后只重跑受影响的层。
3. 核对当前源码、测试证据和 APK 的构建输入指纹，确保向用户交付的 APK 对应本轮代码。真实设备未验证的项目必须明确标为待验证，不得将主机测试通过等同于设备验收。
4. **每轮功能开发、测试和必要审查完成后，必须先进行本地 Git 代码提交，再告知用户可以验证 APK。** 提交包含本轮相关源码、测试、构建脚本及文档，提交说明应概括功能和验证情况。
5. 收尾时按 [交付 skill](.agents/skills/llm-asr-delivery/SKILL.md#每轮收尾回收闲置-agent) 检查并关闭不再需要的派遣 agent。提交成功后向用户报告提交短哈希、APK 路径、版本/身份及建议验证项。未提交成功或测试/审查仍有阻塞时，只报告当前状态，不宣称本轮已交付可验证 APK。

## 提交与数据安全

- 提交前检查暂存差异和文件清单；不得夹带无关用户改动，不得重置或覆盖用户成果。存在无法确认的改动归属或提交阻塞时，先说明并请求确认。
- **不提交模型权重、音频或私人转写内容、APK/其他编译产物、下载缓存、签名密钥、凭据及本地代理会话数据。** 保持 `.gitignore` 防护，只保留必要的非敏感文本验证报告和产物哈希。
- 此规则授权功能轮次完成后的本地提交；**未经用户明确授权不推送远端**，不自动修改已有提交或重写历史。
- 构建失败、检查失败、提交失败应如实记录；不得跳过安全检查、降低测试门槛或用旧产物/旧审查替代当前证据。
- 设备、麦克风及私人文件访问需要单独授权；本地提交不构成此类授权。

## 项目上下文与任务导航

- 项目需求核查：[docs/requirements-audit.md](docs/requirements-audit.md)。该页是快照；实时任务、依赖、blocker、assignee 以本项目 Beads 为准：`bd status`、`bd ready`、`bd blocked`、`bd show <id>`。
- **继续、接手或分派前**：核当前 Git/cwd/diff、项目 Beads `bd context` 与显式 `bd show <id>`（含真正 `blocks` 依赖/owner）、关联 plan 三文件及 Herdr runtime；本库为 embedded `llm_asr`，异常不自动初始化 global/redirect。冲突或 unknown 先协调，`ready` 不是实施授权。
- 长期路线与进展入口：[docs/agent-roadmap.md](docs/agent-roadmap.md)（P1–P10 与 Beads 映射）；原 M 阶段规格：[docs/modern-android-roadmap.md](docs/modern-android-roadmap.md)，总任务 `llm-asr-76d`。M0 已 closed，不让新人一律重做；后续范围与 Kotlin owner 须实时核交接。
- **2026-10-15 快照**：P1-A `2d869e5`、P1-B `add5d2c`、SAF 工程切片 `86a9446` 已提交；M4 `llm-asr-76d.5` / M5 `.6` 尚 `in_progress`，不等于 Android runner/设备验收。`llm-asr-ap5` deferred、`llm-asr-tc3` blocked；`llm-asr-mqn` closed 仅闭规划。未来以实时 show 与当批 reports/receipt/Git 为准，不沿旧 pending 重做或复用旧 APK 身份。
- 根 `task_plan.md` / `findings.md` / `progress.md` 保留累计执行历史；活动任务使用明确绑定任务 ID / owner 的 `.planning/<id>/`，一计划一 writer。旧阶段 TODO 不应绕过当前 Beads 重复分派。
- Agent 运行状态以 Herdr 查询为准；`bd ready` 不等于实施授权。分派前核对依赖、owner、runtime 与任务范围。发现汇总与逐条记录不一致时以显式 `bd show <id>` / `bd list --status blocked` 核查，不只看 `bd status` 的计数。

## 项目 Skills

- **审查源代码或检查复杂度回归时**：读取 [llm-asr-code-review](.agents/skills/llm-asr-code-review/SKILL.md)，按同版本同范围 cccc/knots 基线定位热点与相对退化，结合行为测试作人工处置。
- **选择工作目录、派遣、续接后台、审查或提交交付时**：读取 [llm-asr-delivery](.agents/skills/llm-asr-delivery/SKILL.md)。单 writer 默认复用原工作树；独立 worktree 只用于确需并行写入的任务。工作目录预算、准入、验证与两阶段安全提交见该 skill。
- 第三方库新增、升级、删除和排查：读取 [llm-asr-dependencies](.agents/skills/llm-asr-dependencies/SKILL.md)，按 Gradle/JVM、Nix 工具链、native 源码和模型资产分类管理，保留版本锁、来源校验、许可与分层验证。Skill 不扩大下载、设备或推送授权；Pi 可用 `/skill:llm-asr-dependencies` 显式加载。

## Project Knowledge

长期项目知识保存在本项目 Beads memories；索引不代替任务状态或 memory 正文。

- 查找：`bd memories '<keyword>'`；全文：`bd recall '<key>'`。
- 已存类别关键词：`Nix` / `资源约束` / `复现` / `KleidiAI` / `ASR` / `P0` / `验证边界` / `Kotlin` / `D8` / `Gradle` / `现代Android` / `异步终态`。
- 相关 keys：`build-tiny-mirror`、`build-kleidiai-reproduction`、`asr-quality-evidence`、`kotlin-d8-compatibility`、`modern-android-migration-boundaries`、`gradle-nix-verification`、`agent-delivery-terminal-evidence`。
- 仅在成功保存知识且需要新增导航时更新此索引，不复制调试流水账。
