# M2 显式 MNN/JNI 原生构建

## clq 当前身份阶段：source-lock 采纳 / strict fresh / configure-only

当前精确采纳已审源码锁 SHA `156c7ef329c4bb09523087ada7fa46c65aec11541e6662500fa6ecc1bdb074f4`，MNN tree `6ea2fd5d2f1567a842a17c57f6c2f23403110ca66d45f5bd55b972f153493198`；revision、归档、其余四补丁及 KleidiAI 不变。最终 SOURCE 选 `.work/clq-native/sources`，工程 BUILD 选 `.work/clq-native/canonical-build`。本阶段正式 strict preparer 从缓存归档 fresh 准备并 `--check`，然后仅配置与生成未采纳库存；不得复制 bootstrap 源树/对象冒充此严格准备或 canonical 编译。旧14根/产物不动，main object-inventory/baseline 仍旧 pin，approved-root 元数据准入预期拒绝直至后续分别采纳。

签名 locator 显式 flag1 仅接受精确后缀 `('.work','lz8-native','sources')` 或 `('.work','clq-native','sources')`；先核 pinned metadata，再从同 repo 深度派生原 `.cache/android-signing/debug.p12`，仅安全路径/常规文件 stat，不读取真实密钥。默认/flag0 不变，其他 namespace、嵌套布局、flag、链接均拒绝；测试仅用临时空文件。

新匹配 ABI host/CPU/RuntimeManager/Llm 与 Android bootstrap 全 TU/JNI 编译已有分层证据，但 canonical configure-only **不等于740对象已编译、最终DSO/native SHA、APK或设备通过**。bridge24受控案例没有独立 GPU 跨线程 mismatch 或 execution-report allocation/copy 故障案例，不能声称 GPU affinity 已测；这些尚 NOT RUN。GEMM候选任务持有 Program/string/params 等对象，不是仅数值；FAST与默认 Session_Backend_Fix 约束可达路径，不证明所有模式的借用寿命。真实 Omni/model/GPU driver/ASR 未运行。下面旧阶段身份与 pending 叙述保留历史，不替代当前提案/receipt。

## clq 驻留源码候选：原源码阶段快照

当前维护补丁新增非终结 `Runtime::onAsrRequestComplete`、Manager/Executor遍历及Llm work/request完成边界；OpenCL先关闭producer准入、等待GEMM/prebuild实际inflight与队列空，再检查四类distinct CL队列。成功重开准入而不设置terminal stop/drainDone，不逐请求导出cache。最终释放仍停止并join worker、checked drain/cache-before-destruction；未确认完成保留整个engine/executor/scope/request图并sticky POISONED，无silent CPU fallback。

JNI候选在prepare前分配worker绑定outer scope/envelope，保存真正已load的GPU图；暖请求不create/load。正常完成后才清理Llm/Omni敏感语义、request stream和输入引用；保留正常Module/Session重绑定与previous/remove=previous KV合同，不声称物理擦除。异常、JNI/报告分配与copy不确定仍checked终态淘汰或完整隔离。CPU请求正常cleanup/math不改。

隔离补丁精确新增成员CPUBackend.hpp和AttentionBufExecution.hpp/.cpp（后者仅抽取生产KV范围计算用于受控probe）；Runtime虚表/OpenCL字段/新方法改变ABI，**禁止旧host库配新headers或复用旧740对象冒验收**。此阶段只编辑有界scratch并形成维护patch、控制port例程测试；旧canonical源根/source-lock/inventory/baseline/nativeSHA保持14身份，新完整vendor prepare、匹配ABI host和Android编译/JNI链接/精确身份采纳另gate。受控port不是实际MNN ABI或GPU计算/性能证明；旧报告不覆盖本候选。

## llm-asr-4jl B：固定 canonical SOURCE / 功能树隔离 BUILD（支持实施阶段）

父协调选择 B：为避免新的外部 DSO 复用模式及 verifier 改造，功能树之后独立编译当前 JNI 与740对象，最终 DSO 仍须匹配 `339840b40fbbfc0e85554a2fb627090d5b9808c0fe723a1a19aa7858dd7b700c`，不复制对象、源码树、缓存或旧 DSO，也不更新 source-lock/object-inventory/native SHA 凑绿。

`prepare-native-sources.py --print-approved-root` 只从当前 baseline 已 pin 的 ADOPTED 库存选取 canonical SOURCE，拒绝未 pin/重复 JSON/状态或路径错误/缺失/链接/报告和 patch lock 漂移；它仅作元数据准入，不冒充9037文件实时校验。root Gradle 的单一 provider 供 app native 与独立 JNI 使用，APK verifier 调同一生产 resolver。原 builder、native verifier、对象/配置/FileAPI/JNI/ELF gate 保持不变，实际 BUILD、JNI classes/header、verification 和 APK 全在功能树。

签名默认仍返回仓库原 `.cache/android-signing/debug.p12` 路径，不在配置时要求本地 key 已存在。显式 `LLM_ASR_USE_CANONICAL_DEBUG_KEY=1` 才定位 canonical 仓库同一路径，并只作安全路径与常规文件 stat；无任意 key 路径覆盖、keytool/密钥读取或复制。app/test-host 共用 provider；只有之后另获授权的 AGP 签名阶段读取原 key，最终三包仍核原公共证书。其他 flag 值拒绝。

当前仅 Python 微型 fixture 支持验证获准；真实 Gradle provider 配置、JNI/740 编译、公共样例与两个配置准备、真实密钥读取、版本13/baseline 采纳、full/APK/提交均另 gate。默认 main 路径含义保持；此段不是功能树构建成功或设备验收声明。

## lz8 CPU / OpenCL candidate（待 native/full gate）

源码身份已按独立审查的精确提议采纳：`native/source-lock.json` SHA `c4dff5f51d67d960dda3999ce26ae2efc6394daf69f6f0d121a784d0fc9961c2`，MNN tree `273adeb763bf425a97708137c49448db6e2452e95b7282b12c9784be9dc32ebb`；原 revision/归档/四补丁与 KleidiAI 不变，追加 primary/isolation 两补丁。此阶段仅授权 unchanged strict preparer 的 fresh canonical 源准备与 configure-only；生产脚本明确设置 `MNN_LLM_BUILD_DEMO=OFF`、`MNN_LLM_BUILD_TEST=OFF`、`BUILD_MLS=OFF`，与已审 bootstrap 配置一致。canonical 库存仍是未采纳提议；源码锁采纳不等于 native 二进制 SHA、库存、最终链接、APK 或设备通过，旧时点证据保持历史。

R1 最终构建契约：本项目 patched MNN 必须显式 `MNN_ASR_CHECKED_TERMINAL_EXCEPTIONS=ON`；省略或 OFF 在受影响 targets 前以 required-ON 诊断终止，不承诺同一 patched tree 默认 OFF 可构建。不影响原上游归档/revision/旧 prepared roots。异常模式/codegen 预期变化如实记录，不能称字节相同或零影响；CPU 数学/调度/cleanup/cache 语义保持。仅 standalone policy probe 验证此条款，真实所有 TU 仍待后续 native gate。

R1–R5 源码修复：`MNN_ASR_CHECKED_TERMINAL_EXCEPTIONS=ON` 明确用于 Android 与 changed-ABI host；MNN 顶层目录在 core/Math/Utils/backend targets 前对全部 CXX 加 `-fexceptions` 覆盖原 `-fno-exceptions`，其余 CPU/math flags 不改，真实逐 TU 命令仍待 configure/compile 审计。Terminal cache export 在销毁提交前执行可失败准备，并标记 manager 析构不得重复分配；失败完整图保留。普通 CPU cache 路径不改。Terminal executor 使用实例原 map 引用遍历，不复制 RuntimeInfo。库存 schema2 分开完整 configured targets/compileunits 和有序 linked OBJECT 子集，非链接 dummy/demo 必须具明确 owner/type/source/compiler/reason，严格校验逐 unit argv/exception/language/defines/includes、compilegroups/effectiveconfig/headers-kernels closure；不能把当前元数据 hash 当批准策略。DRAFT 未采纳仍禁止链接。

候选两个额外 patch：actual-primary 验证实际 RuntimeManager/BACKENDS；OpenCL isolation 在 module/pool 销毁前停止 host async/worker 并检查 main/tuning/record/private GEMM distinct queue。Scope.hpp 仅两处 insertion/depth 提交顺序修复。CPU 原 cleanup/math 不改。OpenCL 固定 buffer+record+FAST，CPU 音频、算子可 fallback，非全 GPU/加速证明。

确认完成才消耗实例；未确认则完整预分配 engine/executor/request graph quarantine，native/JVM sticky POISONED，有限错误返回，禁止自动恢复/CPU fallback。新源根 `.work/lz8-native/sources`，host `.work/lz8-native/host-build` 需另授 fresh bootstrap。source-lock/tree/native SHA/完整 target-source-object ledger 分别审计采纳，`native/object-inventory.json` DRAFT 时 link 拒绝；禁止猜对象数或旧对象替当前。旧 prepared/build/reports 不回写。


编译器身份与普通输入路径分开审计：显式 profile 必须批准 compiler literal path、固定 toolchain root、逐跳 `readlink` 文本、最终常规文件路径及二进制 SHA；实际 argv 不改写为 resolved path。仅这些已批准 compiler alias 可逐跳验证，源码/build/object/include/input 的 symlink/traversal 拒绝保持不变。固定 Nix 工具链的来源、目录所有权与不可变性属于外部信任前提；此检查不声称抵抗可并发改写工具链目录的宿主攻击者，也不执行 profile 指定的编译器来验证身份。临时提议 profile 测试通过不等于独立采纳。

## B request cleanup 正式源码接线（未完成native身份交付）

本轮按官方正常复用合同，将`patches/mnn-asr-request-cleanup.patch`由旧10成员简化为Llm/Omni/Tokenizer精确6成员；撤销新增Module/StaticModule四成员API及descriptor/Command/geometry强清，恢复原三数学patch后字节。新patch SHA `059521069394f08ac0a89bdd2d82aa605dd39fc537a0cc6c1b5de1d0450c8392`，MNN tree `cdf16da6e5bd5c66095ac9796d385e58267c3dc6b37f5548f37dc15c68069626`；锁由旧完整库存替换已解释6成员/恢复4成员推导，再由fresh四patch原子prepare独立核实，不盲接受扫描结果。revision/原归档/三数学patch不变。`prepare-native-sources.py`精确核lock.patches，缺/多/错映射拒绝，原archive/tree/symlink门槛保留。新稳定根`.work/native-session-reuse/sources`供app/root JNI共同消费；旧native-m2/native-resident-b及其build/证据冻结。StaticModule/CPUAttention observer friend仅在新host测试副本，不纳生产锁。

### 官方API复用与生命周期决策

锁定revision `a03b005cf6f888ebf092e4753840f935827f9c36`的[session.md](https://github.com/alibaba/MNN/blob/a03b005cf6f888ebf092e4753840f935827f9c36/docs/inference/session.md#L49)第49行明确建议Session只创建一次、多次使用；文档SHA `085bab95c4c53030fa1fcddbbb5f1c41b15749c16faf896a72b498f602c14854`。同文第285行共享Runtime须映射/拷贝填充，不能缓存host指针跨resize；第493–518行要求Session变shape后正常resize、CPU运行同步。锁定[module.md](https://github.com/alibaba/MNN/blob/a03b005cf6f888ebf092e4753840f935827f9c36/docs/inference/module.md#L5) SHA `6a59ee69b9331887b682bf58a281df67337e75b165242da4cbf994c8d5150ab3`第5/8/24/155–157/266行：Module自动resize，Executor单线程且创建/使用/销毁绑定scope，shapeMutable=true直接借当前输入，clone共享不变权重/常量。它不保证Llm自动清除请求语义。

工程合同是输入活到同步onForward和输出读取完成、下一次执行重新绑定当前输入、请求生成状态不串用；不是idle所有私有指针为空/物理擦除/PSS下降。真实锁定StaticModule::_resize逐input刷新refTensorContent，地址变化触发正常needMalloc，shape/control内容变化触发正常resize；NetModule每forward原有clearCache不改。Llm::forwardRaw参数/inputs保持到输出readMap及async=false wait，Omni::audioProcess局部features保持到encoder返回及embedding物化，JNI正常状态后先完成`raw.str()`文本复制，再清请求语义，最后复制至JNI byte array；任一步失败仍默认淘汰。SDK证据是一个arm64 JNI对象及四个native方法的descriptor/export ABI，不是四种CPU架构。默认不增加last-input-owner/历史音频保活，若实际重绑定缺口成立仍必须阻塞处置。新合成图数值/对象寿命证据与完整身份见当批报告，不冒实际ASR。

JNI现四方法：double prepareNative(config,cache,listener)、void releaseNative()及原两byte[]。单mutex默认evict覆盖异常/非正常/cleanupfalse/UTF/JNIallocation-copy-pending，raw寿命长于guard；fresh成功load空态单独确认，不在RUNNING上伪造NORMAL_FINISHED cleanup成功。请求只用已prepare实例，auto显式空语言，逻辑KV previous保留/remove=previous，下次Attention清旧，不声称idlefree/物理擦除。

父已接受新生产native候选身份：`4ee0b300caa099a7ef0358fdf42901b9f963d5e2be8fb8e330fb5cad55394481`、5,406,248 bytes，并精确授权rebase（仅native.sha与B范围说明）。真实578当前对象+JNI单DSO构建与逐gate独立audit完成；旧expected A下原strict verifier实际exit1 `Native identity mismatch`保留历史，不能改称当时通过。当前新expected下原`verify-native-artifact.py`已实际exit0，完整身份/config/578/JNI/ELF门槛通过，当前artifact新增verification.json；新DSO原native_artifact_test普通/`-O`各4测试通过，详[身份报告](../reports/model-residency-zcm/native-identity.md)。不重编SDK/578、不改原verifier或跳等式。旧M2/A历史身份在下文保留原时点，不全局替换。实际targeted四ABI SDK/NDKobject和host控制流不等Android链接/ASR。`tests/native_request_cleanup_test.sh`是正式真实定义入口：显式`--build`可在全新目录构建CPU MNN/Express/Llm/Omni/audio与三个维护probe；`--prebuilt`只消费绑定当前源码/headers/libs的已审build，不隐式构建/下载。运行Add/Reshape/MatMul/Attention和Session map/unmap、真实LlmOmni字段+Module组合、真实BPE/cache，owned-session/每case60秒及完整流receipt。八生产漏清变异与旧输入内容数值负控另在当批证据，后者只证明测试sensitivity，不声称发现上游算法bug。旧U1的全私有状态枚举/必须读取实际固定图要求由用户明确授权的API有效寿命/next-rebind合同取代，旧报告保留历史；任何具体可达失效借用或KV错误仍是blocker。正式full/新APK/实际ASR设备/ASan/性能/提交仍NOTRUN，当前状态见[模型驻留](../reports/model-residency-zcm/status.md)。

任务 `llm-asr-76d.3`。实现与最终 strict offline 全量43项实际Gradle任务、checksum负例、直接自审和161输入绑定已通过；提交身份以 Git 为准，**提交失败不交付**。当前产物与证据见 [M2 报告](../reports/native-m2/status.md)。不继承 M1 的旧包验收，4KiB/16KiB 设备运行均待验证。

## M3 模块接线说明

M3仅将Java JNI桥/Android适配归属`:asr-runtime`、纯JVM业务归属`:core`；显式MNN/JNI artifact任务/当前native目录仍由`:app`持有。生产源码物理路径、包名、JNI头/符号/native数学flags与SHA门槛不改。当前全源为10Kotlin+53Java（M6新增ActivityWindow）；包检查汇集三个模块实际class并核全DEX唯一owner，不沿用app单目录假设。见[完整测试映射](module-test-map.md)和[M3实施报告](../reports/modules-m3/status.md)。M3的设备运行仍not run，旧用户M2手工验证不自动覆盖新包。

## 输入与构建分阶段

1. 显式准备锁定归档（来源及原始 SHA 见 [本机复现文档](local-apk-reproduction.md)）。默认受控缓存为 `.work/sources/mnn.tar.gz` 与 `kleidiai-v1.16.0.tar.gz`，只消费归档，不读取旧展开源码或旧对象。脚本不下载。
2. 离线解压与三补丁得到 `.work/native-m2/sources/`；核对 `native/source-lock.json` 的完整公开源码树摘要及补丁 SHA。无关上游 symlink 不复制，`schema/private/`/`source/internal/` 不展开、启用或编译；不接触模型权重。
3. 显式 CMake 目标在当前构建目录编译 MNN OBJECT targets，再编译 JNI 桥并链接一份 `libqwen_asr_jni.so`。不解析 `build.ninja` 或 glob 任意旧 `.o`。
4. AGP `buildNativeArtifact → prepareInputs → preBuild/assembleDebug` 消费当前产物，实际包验收重新核对 provenance/config/ELF/JNI/签名/权限/资产和源码指纹。

```bash
# 仅需要 Python/patch、已校验的两个公开源归档，无模型或设备。
python3 scripts/prepare-native-sources.py --output .work/native-session-reuse/sources
python3 scripts/prepare-native-sources.py --check --output .work/native-session-reuse/sources
# 若缓存置于其他位置，可显式 --cache /path/to/archive-cache。

# 新目录单独复现。源准备与编译是两个命令；配置阶段不获取依赖。
bash scripts/nix-env.sh apk bash scripts/build-native-artifact.sh \
  .work/native-session-reuse/sources .work/native-session-reuse/clean-build

# AGP android/app/build/native-debug 为本轮实际生产 native 目录。
bash scripts/nix-env.sh apk bash scripts/verify-gradle.sh --offline --rerun-tasks
```

已有 prepared tree 仅复验，不覆盖；漂移必须停止排查，不能自动重解压覆盖未知改动。输出不允许 `..`/symlink/special/重复归档路径；tree 摘要对照已提交锁，不能只修改本地 `sources.json` 伪造通过。使用本地 `flock` 序列化同路径准备/构建，防止合作进程并写；不宣称抵抗拥有目录任意写权限的恶意宿主进程或断电持久化事务。

## 显式目标与身份保持

`native/cmake/mnn-artifact.cmake` 通过 `CMAKE_PROJECT_MNN_INCLUDE` 注入固定上游顶层工程，deferred finalizer 读取上游公开的 `MNN_OBJECTS_TO_LINK`（CMake `TARGET_OBJECTS`）并生成显式列表。`qwen_asr_artifact` 依赖这批真实对象、JNI 生成头与链接脚本；原 MNN shared 编译配置不改为 static（避免额外 `MNN_BUILD_STATIC_LIBS` defines），但 **不打包 MNN DSO**。

沿用原链接顺序与参数：JNI 首位、577 上游对象及 dummy 末位；578 MNN 对象均限于当前 build。单 DSO 与一个 static libc++，原 16KiB max-page-size/无未定义符号/GC/strip 保持。

锁定 MNN `a03b005cf6f888ebf092e4753840f935827f9c36`、KleidiAI1.16.0、NDK28.2.13676358、arm64/API29/Release；CPU/ARM82/SME2/KleidiAI 配置维持。`MNN_BUILD_LLM_OMNI` 会强制 OPENCV/audio/imgcodecs ON，报告核有效 cache 而非只记命令行 OFF。KleidiAI 必须准备，不接受上游下载失败后的静默降级。

原期望 JNI SHA 保留为：

```text
d5bacffc659fb82d862703fc486eda5b34a6184f92a7330dd15eabdb7dcaa416
```

首轮全新目录及第二个 AGP native-debug 目录实际构建均匹配该 SHA；完整 strict offline 验证43个action全部执行通过，当前APK也与M1字节一致；仍不等于设备已验收。新位置对象完整 SHA 可能因源路径等非运行元数据不同，不声称旧对象逐字相同；最终 stripped DSO 在首轮逐字一致。若最终字节变动，必须保留差异并走解释/质量/设备 gate，不能更新期望哈希凑通过。

## 验证层次与回退

- 生产源码准备负例：坏归档摘要、archive traversal/duplicate/special、path symlink/`..`、prepared tree drift及提交锁不一致；普通及优化 Python 均运行。
- 原生边界负例：对象计数/重复/越界/symlink、真实 ELF LOAD 对齐/stack/RELRO 变异和报告输入清单存在性；prepared报告改写也必须被提交tree lock拒绝。
- 真实 native gate：生成 JNI header/descriptor/导出符号、当前对象 SHA、MNN有效配置、NDK compiler SHA、ELF arm64/LOAD16KiB/RELRO/无可执行栈及单库动态依赖。
- 全量 host/Java-Kotlin/AGP/签名/组件/权限/资产/DEX和报告绑定继承原验证门槛，但输出为本轮独立包及报告。
- 4KiB/16KiB 普通 App JNI运行、SAF/IME/麦克风和具体设备行为没有本轮授权，均 `not run`。静态对齐不保证系统/插件依赖/运行成功。

旧 [M1](gradle-build.md) 已校验 DSO 的过渡设计、旧手工 `link-apk-native.py` 及历史 provenance 保留作回退/复现历史，不作为当前 AGP 发布输入。旧报告不覆盖，新报告在 `android/app/build/verification/debug/run-*/`，native 自身在 `android/app/build/native-debug/artifact/`。模型/音频/源缓存/密钥/APK/编译对象不提交，不 push 或重写历史。
