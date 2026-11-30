---
name: llm-asr-delivery
description: 本项目新功能或 bugfix 的 APK 版本递增、派遣开发或验证 leaf、接续未完后台、fresh 审查及安全本地提交交付时使用；约束单 writer、异步终态、行为负例、当批输入与 APK 绑定和两阶段提交，防止 agent done 冒充验收。
---

# llm-asr 证据驱动交付

## 适用与入口

从项目根 [AGENTS](../../../AGENTS.md) 恢复授权；路线问题读 [受控长期路线](../../../docs/agent-roadmap.md)，现工程命令/层级读 [本地验证契约](../../../docs/local-verification.md)。本 skill 规定项目协调流程，不复制通用 Herdr API 或宿主工具教程；实际调用服从当前宿主协议，服务不可用标 unknown 而非无人执行。

当前用户约定：**默认直接工作，仅在有益或用户要求时分派；同一范围由自己执行或交给 leaf，不两边同时做**。开发、验证与 review 默认使用 `newapi/gpt-6.2-sol`，review 显式 `fork:false` 新上下文；同模型的 fresh review 称“同模型上下文隔离”，不能称跨家族独立。每次从 live catalog 核实准确 route 与可用性，并在开始该批工作前核实际会话模型及任务所需 thinking。显式用户指定优先；不可用时报告，不静默 fallback。续接已运行的 leaf 时，在下一个安全交接点应用新要求；历史运行证据保留真实模型，不重标、不因换模型单独重跑。本 skill 不扩大设备、麦克风、私人文件、任意下载、架构、远端 CI 或推送权限；已锁定制品精确缓存恢复按下文依赖规则执行。

## 1. 准入：先恢复事实，再划范围

核 Git/cwd/worktree/ref/current diff 与未跟踪归属；核本项目 `bd context`（embedded `llm_asr`，异常不自动 init/global/redirect）、显式目标 show、owner、验收和真正 `blocks` 依赖，再读关联 plan 三文件和 Herdr runtime。`parent-child` 不作阻塞依赖，`ready` 不作实施授权；M0 已交不默认重做。重叠 working/unknown/owner 冲突先协调，原 owner 仍在不换名抢占。

父为唯一 Beads writer，leaf 不自动 claim/改状态；各 leaf 有独占 `.planning/<task-id>-<role>/` 三文件和证据目录，一计划一 writer，不抢共享 `.active_plan`，根历史只作历史。当前窄任务在自身授权满足后实施，不等待全路线获批。先确认写域隔离，再并行只读调查；产品 writer 串行，共享 scope 审查时冻结。大构建、模型计算串行并保资源上限。

**完成条件**：任务/owner/依赖/runtime/base/允许范围均有当次证据，唯一 writer 与 plan 绑定清楚；缺项停报，不先开工后补授权。

## 2. 分派：一个 leaf，一个可核验结果

### 派遣入口（用户明确约定）

- **使用 `agents` 工具派遣**：首次单独读 `help`，核实时 runtime/ownership 后，用 `spawn` 创建、`assign` 续接；由宿主通过 tuios window 启动和管理新的 Pi agent。参数与模型/上下文能力按当次工具帮助及宿主配置核实，不臆造字段或默认值。
- `bg_run` 用于 leaf 的测试、构建等普通长命令；**不得用 `bg_run`/shell 启动 `pi -p` 等 LLM 进程替代 `agents` 派遣**。后台 PID/退出通知不等于受管 agent/window 身份；仅用 `agents list` 查看过列表也不算通过该工具派遣。
- review 的 `fork:false`/上下文隔离须由实际宿主配置或运行证据确认。独立 CLI 进程、`--no-session` 或未传 `--fork`，都不能直接当作工具 `fork:false` 已生效；不能确认则标 unknown 并协调。工具缺失、模型或隔离能力不可用时停报，不静默改走 shell/provider。
- 启动后记录工具返回的 target、实际 session/window/pane（宿主提供时）、准确模型、隔离证据与回报渠道；用 `agents` 接收报告和续接。重复 Retry 或补记入口规则不授权重复分派：已有同 scope 执行者保留唯一 ownership，等待/协调其终态；不为“补成正确入口”并发再开一个。

**完成条件**：派遣有真实 `agents` 调用/返回身份及可核验配置；入口或隔离未知时明确阻塞，不把裸进程冒充受管 agent。

发送以下有界交接，使用 `<task-slug>-<role>` 稳定名称；leaf 默认不二级委派。宿主启动后给名称/类型/角色/准确模型/worktree 摘要；对已委派范围，父只协调并核验结果，不重复执行。

```text
role: project-agent；leaf 名称/任务 ID/合法 owner/唯一 Beads writer：
runtime/session、回报渠道、cwd/worktree/branch、Git base：
目标（一个窄结果）、允许逐文件/目录、禁区与原 excluded：
绑定 plan 三文件、独占证据与 handoff 路径：
验证命令/目标诊断/完成标准、输入/产物身份、not run 项：
是否提交：默认否；只读审禁止 stage/commit，提交须父另阶段授权：
stop：归属冲突、需新权限/依赖/scope、身份不符或安全 gate 无法维持时报父：
```

### 工作目录：先复用，再考虑新建

- **单 writer、顺序任务和定向返修继续用原工作树**，通常是主树。只读审查用同一冻结候选，不新开工作树；切换会话、重跑或换运行编号也不是新建理由。
- 只有确实需要并行写入且范围不重叠，才使用独立 Git worktree。先从 `git worktree list` 选已有闲置树：核对无人或后台命令占用、分支已合入或成果另有明确归档、无已暂存/未提交/未跟踪工作，且已识别并保护 ignored 产物和证据；满足才把它切到所需的已提交基线。未提交主树改动不会自动带入。常规预算是**主树 + 一个可复用辅助树**；已有树不自动清理，无法安全复用就串行，超过预算先说明为何必须并行并取得明确同意。
- **构建目录不是 Git worktree。** 用现有 `verify-local.sh` / `verify-gradle.sh` 入口；需要隔离的正式构建复用一个路径稳定的隔离工作目录，串行持现有构建锁，保留当批冻结输入、命令终态、签名前检查和源/包指纹校验。每次运行只新增独立日志、收据和须留存的候选产物，不默认永久保存整份 checkout、缓存和中间产物。必须从当次新产物验包；不得把已有目录或旧 APK 当作新构建证据。若现有已审入口要求新目录或依赖精确路径，先核实能否安全复用，不改 pin 或跳门来强行复用。
- 复用前先确认上一轮进程已真正终止，交付 APK 和收据能从**复用目录之外**读取且哈希已核对；证据仍引用旧路径时，保留原文件，或先封存并验证原路径到保留副本的映射。未知归属、不明 ignored 文件、尚未交付的改动和历史失败证据不自动删、不强制移除、不 `reset --hard` / `clean -fdx`。已有目录只列候选，另行核对后再回收。

**完成条件**：leaf 能仅靠交接定位输入、输出和停止点；父能检查其结果而不猜“完成”含义。

## 3. 终态：回合结束不等命令结束

分清 **agent final → 命令 terminal → 工程验收 → Git commit → 设备验收**。普通 final 若仍有后台命令，只是 checkpoint：保留同一 writer，resume 原 session 接原 chain，未封口前不开 review/full/第二 writer。默认依自动完成通知，不用 poll/sleep 或反复日志读取等待。

可信成功终态到达即消费 log/exit 与后处理封口，不为等旧通知重跑昂贵成功链。仅当出现具体矛盾——例如重复等待，而 disk exit/完整 execution/log 已落且原 PID-start 身份已消失——按宿主协议做**一次 exact task registry/PID-start 恢复**，记录 task 身份、退出码、日志 SHA 与通知缺口；不能伪造通知或把异常恢复变成常态轮询。若确仍运行，继续原监督链等待真实终态。

### 每轮收尾：回收闲置 agent

在每轮开发完成、交付前，查 Herdr 的实时状态和本轮及此前自己派遣的 agent。只对**已交接、后台命令已实际终止、没有后续任务**的实例发送 `/quit`，并核其退出；保留仍需续接、正在运行或归属不明的实例。关闭实例不删除会话历史、工作树、产物或证据；本轮若无可回收实例，查一次即结束。

**完成条件**：交接包含真实命令 exit/完整 log、输入产物绑定、保护域审计封口与无相关后台事实；父独立消费实际证据，不凭 agent completed 认定验收；已检查并关闭不再需要的派遣实例。经验依据见 [终态与工程案例](references/evidence-and-recovery.md)。

## 4. 验证：有效红、实际路径、分层结论

先定目标诊断及生产路径，行为 mutants 必须可编译且由真实生产实现拒绝；编译错误、工具失败、缺 cache/网络失败不能冒目标 red。listener 内异常可能被生产吞掉，断言放外部测试线程；worker Throwable 带出，有界 latch/join、finally 清理，不删除仍被活 IO 使用的目录，owner 在实际 worker/native/provider 完成后释放。

按当批来源区分 host/JVM、真实编译、parsed DEX/APK 静态、Android runner 与设备：方法库存/checker green 不证明 runner 发现/执行；JVM fake 不冒 Android、Binder/grant/系统生命周期或真实 native。library 静态权限声明不授运行权限。工程负例和故障案例按 [工程经验分支](references/evidence-and-recovery.md) 处理。

输入分 **current build / module / native / external tool / supplemental docs-review-evidence** 域；动态库存逐 SHA 绑定，不将历史输入数或仪器方法数写为永久门槛。说明受审 freeze 与 current 差异，别用旧产物替当前。

### APK 版本门槛（用户明确约定）

**每轮包含新功能或 bugfix 的 APK 交付，必须递增 `versionCode` 并更新 `versionName`；两者均须区别于上一交付版本。** 在冻结构建输入和正式 APK 构建前完成版本变更，同一轮尚未交付的修复/构建重试可共用该轮新版本，不按每次编译递增。仅文档、skill 或独立模型包变化且不交付产品 APK 时，无需为此改 APK 版本。

- 从当前版本声明及最近实际交付记录确定旧版本，记录旧→新；`versionCode` 必须单调递增，`versionName` 按项目现有命名约定更新。版本来源冲突先协调，不能仅改 APK 文件名或沿用旧号掩盖产品变化。
- 同步当前有效的 Gradle/Manifest 声明、版本校验脚本和测试预期；保留既有版本一致性与包身份检查，历史已冻结报告及旧产物身份不追改。
- 从本轮实际 APK 解析并核对版本与源码、输入指纹和验证 receipt 一致，提交包含版本变更及必要测试/文档，交付报告列出新版本。若构建后才补版本，旧 APK 不覆盖新输入，须重做受影响的构建与验证，再完成新产物绑定。

**完成条件**：旧→新版本可追溯、`versionCode` 增大、`versionName` 已更新、当批 APK 实测版本与提交源码一致；缺一则暂停 APK 交付。

### 按改动范围选择验证

先看相对已知基线的 diff（含新文件），列出受影响的模块、直接消费者、构建输入和交付物。**按影响而不是行数选层；APK 打包与回归范围分开决定。** 入口与示例见[本地验证契约](../../../docs/local-verification.md#统一入口)。

| 改动范围 | 最小验证 | 何时升级 |
|---|---|---|
| 纯文档、文案说明 | 改动文本、链接和差异检查 | 若文档参与构建或新增可执行入口，检查相应契约 |
| 单功能/单模块、无公共契约或安全边界变化 | 最小生产路径测试；涉及 Kotlin/Java 时验证受影响目标的真实编译。需要模块通用覆盖时用 `fast`，不默认把它追加到每次定向测试 | 影响直接消费者时纳入消费者；同模块混编不能证明跨模块可见性 |
| 小改动且要交试装包 | 同一冻结输入的定向回归，加 `apk` 实际产品构建/签名/验包，核必要受影响的 Lint、Java/JNI 和输入指纹 | 若涉及下行条件，走 `full`。未跑仪器测试包、设备或全量必须注明 |
| 公共 ABI/模块布局、并发与资源所有权、权限/隐私、native/JNI/模型、依赖/工具链、生产构建/签名/验包机制，或影响范围无法界定、正式发布 | 先用真实受影响边界尽早发现故障；冻结并审查后运行 `full` | 设备行为另有针对性的验收，不以主机或 APK 静态结果替代 |

- 一轮首次验证先用最便宜的真实检查；例如跨 Kotlin 模块先编译生产者和真实消费者，不等 native、打包后才查可见性。
- 修复后只重跑输入或行为确实变化的层及其必要交付门；输入、工具和范围可核验一致的通过证据可复用。失败/中止/未覆盖不能复用为成功；若选择全量验收，必须满足完整 `full` 入口，局部复查不冒充新一轮 full。
- 测试计划和交接记下选择理由、确切命令、实际退出与耗时、覆盖与未运行范围。复审只核受影响差异，不重复分派相同范围。所有现有 host/JNI/native/包/签名门保留，所选入口不通过参数跳过其 gate。
- 固定 Nix cache-only + Gradle strict/offline，缓存通过不是全新缓存/hermetic。缺已锁定制品时按[精确缓存恢复](../llm-asr-dependencies/references/change-workflow.md#精确缓存恢复)自主协调和执行，不等用户逐次人工审批；恢复与 verify 分开。新增/升级依赖、扩大准备范围仍按 [dependencies skill](../llm-asr-dependencies/SKILL.md) 划界；verify 不写锁/metadata 或联网补绿。历史失败封口不因恢复改判。
- **纯文档批**做 frontmatter/触发入口/UTF-8 LF/围栏/新增链接/全文 diff、安全路径与情境检查，并核产品输入/既有 receipt/APK 字节未变；无产品变化不无理由重建、full 或依赖 prepare。Pi runtime reload 真实加载未做则 not run，静态结构通过不冒运行加载。

**完成条件**：每项 pass/fail/not run 各有证据与边界；目标 red 有具体失败诊断、恢复 green；当批 current 输入与对应产物可解释，未测设备保留未测。

## 5. 审查：先报告，集中最小修复

冻结受审 scope，fresh reviewer 先只读给问题/严重性/位置/依据及证据边界，不能边审边改。父消费并明确接受处置后，原 writer 集中做必要最小修复与对应回归，再 fresh 定点回审到闭合。无新增证据不重复全域审，不把无界 hardening 扩成下一批功能。R1 静态发现是审查发现，不虚称实际运行 red。

**完成条件**：阻塞项有接受处置、当前修复与回审 CLOSED/无阻塞证据；审查版本与当前输入一致，或明确列出仅 supplemental 变化。

## 6. 提交：reviewagent 分两阶段，父消费后交付

1. **只读候选安全审**：逐路径 allowlist、完整内容/diff、文件类型/权限/SHA、敏感内容/产物排除、原 excluded 与保护域、当前输入/receipt/APK 绑定。审查 leaf 不自行 stage 或提交。
2. **父另授权提交阶段**：同 reviewagent 按精确 allowlist **逐文件 stage**，再核 `cached` 全部路径、完整 diff/check、blob mode/SHA 与已审当前候选完全一致。发现候选漂移先停，父确认差异/必要重验，不自动更新 freeze 凑一致；index 有未知内容先协调，不 reset 用户成果。
3. 正常新本地 commit，不 `-A`、不 force-add；不夹产物/权重/音频/私文/key/session/cache，不 push/amend/rewrite，不跳 hooks 或签名安全策略。失败保留事实，未成功不交付。
4. 产出 receipt：commit/tree/base、精确文件/模式/blob/SHA、验证证据、committed/current/frozen 输入与 APK 身份、index 空/tracked clean、原 excluded 保持。full 在提交前 dirty freeze 下运行就如实记录，不把它重标为测试过新 commit 对象。
5. 父消费 receipt 与实际 Git 后才告知可验证 APK；明确版本/路径/身份和设备 not run。纯文档仅交文档，不制造新 APK 验收。旧冻结报告 pending 保历史，当前状态走 Beads/receipt；允许的 supplemental 差异显式记录，不为事后状态文案制造新 dirty。

**完成条件**：本轮允许提交内容与受审/受测版本可追溯，无夹带与身份漂移；任务只有自身验收满足才由唯一 Beads writer 关闭，不连带关闭 M4/M5/设备或长期路线。

## 7. 停止与回报

scope、归属、许可、权限、身份或资源安全无可辩护路径即停该分支；缺设备直接 not run，不凑三次无意义尝试。诊断中三条**确实不同且有效**路径仍失败则止损，保留各自错误、证据与所需下一输入，不重复原命令/改 SHA/删 gate。

最终 handoff 给 task/owner/base/允许文件、精确候选 SHA、命令终态与测试证据、not run/失败、保护域与产品不变或变化说明、后台是否结束、提交权限/状态及唯一下一步。附 [情境核查表](references/scenarios.md) 可做文档桌面推演；未实际运行 agent 的测试不能称压力测试。

**完成条件**：接手者不用私人聊天或 session 正文，也能由 AGENTS + Beads + plan + Git + receipt 恢复并选择下一动作。
