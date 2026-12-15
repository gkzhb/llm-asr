# P1-A 本地分层验证契约

## llm-asr-dw8 App / 输入法共用录音观察（定向源码阶段，不打包）

“推理设置 · App / 输入法共用”的离线语音观察默认关闭。App 与输入法在同一进程共用一份应用私有设置；保存期间不预报成功，只在磁盘提交成功后确认。读取异常、无效值或提交失败均显式显示关闭及原因；失败后本进程不采用 Android 可能已更新但尚未持久化的缓存值。开启和关闭是两个明确的操作，不按当前有效值反推重试方向；关闭未确认时再次点击关闭仍只写入关闭。每次新录音从同一运行时状态取一次快照；改变设置不会启动录音，也不会追改已经受理的请求。

仅手动停止并释放麦克风后观察。达到 30 秒上限仍沿用原行为，不观察；非取消请求仍由 ASR 校验完整原始 WAV。输入法诊断单列显示“检测到语音／未检测到语音／无法判断”，不加入预览、确认输入或历史。请求归属、许可、编辑器会话和修订失效时不发布旧结果；观察仍由原录音 worker 负责，直到其实际清理。长录音是独立问题：PCM 收集、WAV 校验和原生观察都假定最多 30 秒，停录后增加观察不改变这些约束。

下一次私测包须另行评审：本轮预检的版本为 v24 / `0.24-debug`：Gradle、manifest、验包器及独立的旧版本码／版本名负例一致；只更新八个 JVM 生产文件和 manifest 的九条 baseline 值，不放宽任何资产或原生准入。复用 v23 的固定模型、MIT/NOTICE 和同一 JNI DSO 身份；独立重链不匹配即停，不复用旧 APK 或自动重定 pin。共享设置持久化和 IME 所有权／隐私边界变化须升级为完整影响审查，再授权离线打包及签名。主机测试不等于设备许可、IME runner、麦克风或 ASR/VAD 质量验收。

## llm-asr-75d App 录音后语音观察（v23 历史边界）

主 App 转写页的“离线语音观察（仅诊断）”每次创建页面实例默认关闭。只观察手动停录且麦克风已释放的 App 录音；自动达到 30 秒上限不观察。取消与既有提交门仲裁；若取消先赢，不发观察或转写结果，等待同一 worker 实际清理。观察三态不改变转写决策：仍将完整原始 WAV 交给原 ASR 校验和转写（无效 WAV 由原校验拒绝）。文件、示例、输入法和权限路径不变。0.5 是诊断阈值，不是门控或质量声明。

模型仅接受 App 资产名 `silero-vad-v63-direct.mnn`、1,255,144 字节、SHA-256 `a2bb05b566c4a3e1690d0d629b062a4625a0b02e05ad1838e669ef885454d01f` 的固定 Silero v6.3 直转 MNN 模型；缺失、错误或可恢复异常显示“无法判断”，不回退其他模型或从用户路径加载。v23 / 0.23-debug 仅准备请求人本人试装；新包不带示例 WAV、转写页没有示例入口，普通录音、外部文件和 IME 路径不变。生产入口从忽略路径 `.work/app-package-inputs/silero-vad-v63-direct.mnn` 读取精确模型；资产和 MIT/组件 notice 由代码与 baseline 双重限定，拒绝其他权重、旧示例及未复核的原生 NOTICE/ELF；目前只接受获定点复核的 ELF `2e55502c…`，实际重链不匹配时保留 map/rsp/driver plan 并在打包前停。旧包不是此候选，MR2 私测决定不移用。

本地隔离宿主 red/green、真实 SDK 35 Kotlin/Java 编译及 arm64/API29 JNI 单 DSO 重链入口见 `.work/75d-app-vad-contract/commands.txt` 和 `.work/75d-app-vad-integration/`，它们是原始接入阶段证据。无样本 v23 预备证据路径为 `.work/75d-app-vad-package-prep/`。检查 fixtures 用内存合成 PCM，不访问旧媒体；针对源码/资产准入、静态 ZIP 的测试不等于 AGP 全构建、手机上的模型或 ASR。归因接受、当前 ELF 正式 pin、fresh review 和另授一次完整构建前不生成或签发 APK。

## clq source-lock / canonical configure-only 身份门槛

本阶段精确采纳 source-lock `156c7ef3…`，使用正式 `scripts/prepare-native-sources.py --output .work/clq-native/sources` 与 `--check` 从固定缓存重新准备，核完整 MNN `6ea2fd5d…`/KleidiAI、9037文件及18已审成员；不是复制 bootstrap 准备结果。随后 `.work/clq-native/canonical-build` 只做原生产 CMake clause 配置、FileAPI/compile_commands 和必要 JNI header/object，派生真实 `(target,source,language)` 双射与有序 argv/outputID/完整输入闭包提案。main object-inventory/baseline 尚未采纳，因此 approved-root pin 拒绝属已知后置门槛；不伪称全部 validator/object compile 或最终 native/APK 通过。

`native_sources_test.py` ordinary/-O 直接调用生产 locator，临时空 key fixture 覆盖仅 `.work/lz8-native/sources`、`.work/clq-native/sources` 两固定布局、pin-before-parse、错 namespace/suffix/nesting/flag/symlink/缺失/常规 stat，禁止打开 fixture key 内容，更不访问真实 key。默认 flag0/空和原目录语义保持。

已完成匹配 ABI host、CPU 合成图、受控 JNI bridge24及 bootstrap Android 全TU/JNI，不等于实际 GPU/模型验收。bridge 尚无独立 GPU thread mismatch 或 execution-report alloc/copy 故障案例，CPU thread-serial 不作 GPU affinity 已测证据；这些明确 NOT RUN。GEMM job candidates 持有 Program/string/params，FAST及默认 Session_Backend_Fix 仅限定源码可达性，不作所有模式寿命证明。旧证据不回写；后续 canonical 实际编译、profile/baseline/native身份、产品链接/full/APK/提交另门槛。

## clq 当前定向验证边界（源码阶段快照）

先用冻结旧生产ImePanelGeometry编译0、phone/tablet分别精确runtime AssertionError/IllegalStateException目标红锁定零移动余量，再验证当前实际Service/controller/geometry/window生产路径及compiled mutants/restores。主UI旧17项契约按用户删叉/单主键迁移：cancel/owner/迟到结果转由实际返回/隐藏路径触发，Enter9项、poison、48dp、工具/Main导航等门槛不删；新同Button START/STOP/WAIT/RECOVER和底部fixedfooter/二维compact/multi-pointer/RTL/region/busy安全须行为断言。host树/layout参数断言不是Android测量结果；SDK35全维护Java/Kotlin编译另记。

`tests/native_gpu_resident_test.py --bounded-source REVIEWED_MEMBER_ROOT --evidence-dir NEW_DIR`显式消费有界已审生产成员，编译同一非终结/最终队列例程与KV helper，不链接MNN旧ABI库、不读模型、不load驱动。`native_backend_isolation_test.py`额外显式bounded-source模式保留既有terminal/cache故障负例；普通默认仍要求批准源码根。新的真实Runtime/Llm ABI、tensor寿命与JNI native集成测试必须等待fresh matching-source/libs，不把控制port通过冒充这些门槛。

本阶段Nix cache-only、有限owned runner/原compile-JVM预算及单heavy lease；不得prepare完整vendor/配置库编译、改pins/版本、full/APK/提交或读设备/模型/私人音频。所有当前结果以本批implementation证据和终态为准；下文冻结历史保持。新源码与旧14pin预期不一致不是自动刷SHA许可。

## llm-asr-lon App 前台实时分段（实验）

在“推理设置”中独立开启“实时分段（主 App）”，默认关闭。支持已显式准备的 CPU 或 OpenCL 驻留模型：Silero 始终走直接 CPU Interpreter，同一 worker 串行打分、转写和收尾；选中的后端、模型世代、配置与缓存不匹配时不开始录音，不把 OpenCL 请求改为 CPU。OpenCL ASR 仍使用 CPU 音频处理，部分算子可能回退。关闭实验开关后，App 普通录音和 DW8 停录后观察保持原路径。

录音仍限 30 秒。采集不等待转写，也不因 worker 持有录音仲裁锁验权而阻塞读取或入队；实际启动、取消、发布与完成仍需仲裁。缓冲满或有效段不足 0.1 秒时明确失败，已追加文本保留。只把已完成段按顺序追加到 App 自有文本，不自动提交、不覆盖用户编辑。短读按真实样本合并，16 个槽共 25,600 样本（含推理线程正在消费的槽）；仅在干净结束且麦克风实际释放后提交唯一剩余槽和 PCM 尾窗。取消、离开转写页或失权会抑制迟到结果；实际释放和 native 关闭后，取消与成功报告先仲裁再写盘，写盘失败不显示成功。连续片段不用换行，保留前次会话边界与段内标点；只暂缓段尾单个 `。`。两次非空结果的 VAD 语音帧间隔达到 16,000 样本（约一秒原始静音，不把保留的前后填充算作语音）才保留该句号；后段自带衔接标点时不用重复加。干净停录或到达 30 秒上限且成功写报告后，仍属本次未编辑文本才补回最后一个待定句号；取消、失败和手改不回写。固定 Silero 模型和原报告/原生许可边界不放宽；阈值、断句语义和模型质量未经校准，实际 Android OpenCL 驱动、端到端延迟与质量另验。

### llm-asr-os9：输入法实时预览（v27 实验开关）

在 App 的“输入法”设置页单独开启“实时预览（输入法）”。两端共用录音会话、后端选择和断句算法，但开关各自保存、下一次录音生效；以前开启过 App 实时分段不会替输入法开启。普通模式仍在文件资格就绪后先开麦，再等待模型装载；输入法实时模式则先在同一 worker 校验或恢复当前模型并准备驻留实例，之后才开始录音。不必先去主 App 预热，不扩展 30 秒上限。

实时片段只在键盘内预览，处理中不能输入。只有麦克风和 scorer 已收尾、私有临时 WAV 已删除或确认不存在，且当前连接、会话、修订、显示状态、解锁状态及麦克风权限仍有效，才将最终文本放入可确认预览并尝试保存一次历史。只有点“输入”才上屏；切字段、隐藏键盘、敏感输入、锁屏或失权会撤销旧会话，已显示的部分预览不会转成历史或成功结果。采集、串行推理、scorer 与临时 WAV 都完成收尾后才允许下一任务。普通观察模式不会对实时片段额外运行。实时片段推理失败立即关闭后续模型准入；只有 scorer 实际关闭后才在原 worker 卸载失败的驻留模型，关闭失败则隔离，不重用。

常规 JVM 开发入口 `python3 -B tests/kotlin_next_migration_test.py --green-only`（由驱动创建隔离临时目录） 包含 `SharedLiveCallersTest.java`；两端使用真实 App/Service/controller/会话和合成采集/推理，另有 `LiveRecordingContractTest.java` 验证真实队列、边界与尾部。SDK/Gradle 模块编译、JNI header/descriptor 比对、独立审查及正式构建另取证。v27 仍需新的受授权物理构建，fresh native 重新核对 740 个对象、970 条依赖、11 个 JNI 描述符及唯一 ELF 哈希，再构建、解析并绑定三只 APK；不能复用 v26 ELF、APK、构建许可或交付证据。Android runner、真机生命周期、OpenCL 驱动、识别质量和延迟另验。

## llm-asr-wdb OpenCL cache 路径 targeted（非 APK 交付）

可信 `Context.cacheDir` 祖先允许 Android 风格规范路径别名；其下 `model-variants`、content key 与 `opencl-v1` 仍为不可信 managed children，逐层拒绝 symlink、非目录、越界与创建失败。OpenCL 的 prepare / request cachePath 使用相同 canonical spelling，CPU 保留原路径/驻留行为，不迁移或递归删除缓存、不重导模型。

```bash
bash scripts/nix-env.sh apk --cache-only python3 -B tests/cache_path_contract_test.py --evidence-dir NEW_CACHE_DIR
bash scripts/nix-env.sh apk --cache-only python3 -O tests/cache_path_contract_test.py --evidence-dir NEW_CACHE_OPT_DIR
```

独立 host 入口每模式1200秒、最多5次 mixed compile（各180秒）/5次 JVM（各30秒、`-Xmx256m`）：初绿、OpenCL child/自定义 content child 两个真实可编译 unsafe-acceptance mutant 各精确外部 AssertionError1、原字节恢复 fresh compile/run0。旧 host 命令和预算不变。caller 实际通过 Catalog/Access/Repository/Verification/Residency，使用小型合成文件、内存 journal 和计数 Native 端口；覆盖 legacy+两个自定义变体、普通/可信祖先 alias、CPU 原路径、missing/existing OpenCL child、prepare/cachePath 一致与变体隔离。各 managed 层的 file、escape/inside/direct/dangling/self links、missing/non-directory trusted base 均在 fake native 前拒绝并保留 sentinel；mkdir 失败使用自有目录 POSIX 权限且先观测 OS `AccessDeniedException`，不以文件碰撞冒充权限失败。需要非特权 POSIX 主机；能力不足失败而非跳过。

`--expect-alias-red` 只用于同一冻结 caller 对旧生产字节的一次 fresh compile0/精确 `LEGAL_CONTEXT_CACHE_ALIAS_MUST_PREPARE_OPENCL: 推理缓存目录无效` runtime AssertionError1，driver0 表示成功捕获预期旧红，不是旧产品 green。普通/-O 的增强 old-red、新 green、mutant/restore 与输入/工具/owned exit 证据独立保留于本批 `.work/wdb-cache/stage2/`。版本声明本轮递增12 / 0.12-debug，但新 full/APK、baseline JVM pin 采纳、fresh 审查和安全本地提交另阶段授权；旧 APK 不是修复产物。Android runner/真实 Context mount、OpenCL driver/GPU/模型推理/设备/麦克风/私人文件均 NOT RUN，主机路径复现不替代设备验收。

## llm-asr-4jl B 支持定向边界（未 full）

原 native builder/verifier 不变，SOURCE 只由 `prepare-native-sources.py --print-approved-root` 按 baseline-pinned ADOPTED 库存定位；app native、root JNI 和 APK verifier 共用生产 resolver，BUILD/当前 JNI/receipt 保持功能树本地。支持脚本的 Python tiny fixture normal/-O 验证 root/pin/报告/path 拒绝、CLI冲突与单行输出、精确 key flag/stat、79 owner/9 app 与新 owner staging 负例；合成 class-name fixture 不是实际 JVM class 编译/模块验收，Gradle 静态接线断言不是 provider 已执行。

支持阶段不改版本/baseline，不因旧 pins 暂时拒绝 current source 就采纳未授源；测试只在自有临时 baseline/微型公开元数据 fixture 内构造准入与拒绝。原 APK/compiled-owner/native/asset 测试保留，需真实输入的全套入口留待之后完整构建，不能以选定 Python 子集代替 full。

后续父另授公共 sample 精确复制、两个 config 重建、AGP 原 key 读取及主树 wdb 重链终态后的 GHOME/源码只读重资源 lease，才可从功能树执行：

```bash
LLM_ASR_USE_CANONICAL_DEBUG_KEY=1 GRADLE_USER_HOME=/home/zhb/gitrep/llm-asr/.cache/gradle-user-home bash scripts/nix-env.sh apk --cache-only bash scripts/verify-gradle.sh --offline --rerun-tasks
```

此处仅记录未来完整命令，当前未运行；不得并行占用主树 heavy/cache/native writer，不加 task skip、任意 init/属性、关闭 strict 或写 locks/metadata。实际版本13条件重核、精确 baseline inverse-delta、真实 Gradle8.7 provider 配置/SDK/JNI/740/full/三包当前输入绑定与安全本地提交仍独立门槛。

## llm-asr-4jl 悬浮 IME targeted（非 APK / 设备验收）

```bash
bash scripts/nix-env.sh apk --cache-only python3 -B tests/ime_floating_contract_test.py --evidence-dir NEW_DIR
bash scripts/nix-env.sh apk --cache-only python3 -O tests/ime_floating_contract_test.py --evidence-dir OTHER_NEW_DIR
bash scripts/nix-env.sh apk --cache-only bash scripts/compile-android-java.sh
```

新 driver 编译实际 AsrImeService、ImePanelWindow、ImePanelGeometry 和保留的真实 controller/fixture，对可观测最小 Android fakes 验证模式、窗口配置、非零坐标/inset/面板 region、拖动/取消/旧 view generation、连接不被呈现操作读取及显式确认。五个有限生产源 mutants 分别破坏 clamp、region、零底部占位、停靠恢复、generation；仅编译成功后的精确外部 AssertionError1 与恢复0算行为红/绿，工具/编译/超时失败不算。复用 owned session/lease，必须确认实际子进程退出再恢复/清理，证据目录须全新；普通/-O 均保留4200秒总预算与270秒编译/45秒JVM界限。

纯几何边界矩阵接现有 ImeSessionTest main/JUnit，不改变旧 wrapper 库存；旧 UI/start/history/会话/敏感字段/上一键盘 tests 保留。SDK35 all-source 编译验证真实公开签名，不证明框架测量、触摸穿透、输入连接系统生命周期、Spinner/TalkBack或厂商分屏行为。此阶段不运行 Gradle/native/APK、设备/麦克风/模型；baseline/版本采纳、fresh 隔离审查、full/当前产物身份和提交另授。

## llm-asr-w05 A 模型页面呈现重构（targeted，非 APK 交付）

`ModelManagementController.pagePresentation(detailKey, residentSnapshot)` 是内存只读入口；返回现有 `ModelUiText` 内嵌的不可变卡片/详情文本与模型展示资格。Activity 保留 View、inspect 调度后的 busy 重读、页面所有权/取消/生命周期及实际操作命令；展示资格不授权执行，删除仍复核 key、installation、epoch 与确认串。不承诺跨 catalog/readiness/controller 的全局原子快照，不增加跨锁等待或渲染 IO。

复用下方原 picker 普通/`-O` 入口，每模式保留1800秒、≤6混编/12 JVM、单次180/30秒预算：green → typed mutant → restored → identity mutant → restored，共5混编/5 JVM。两个 mutant 都要求编译0、外部线程精准 `AssertionError` 退出1、源字节恢复后重新编译/运行0。增强同一真实 Activity caller 先在旧 `326c9be` 产品通过，再在当前产品运行；覆盖 A→B、同 key 新 installation、row/bound epoch、无 bound 缓存降级、期望 SHA/按钮一致、全局 ZIP 非文件证明、陈旧删除与空 custom 重试/未知项保留。受控 JVM 文件访问 guard 检查 render 不触碰合成模型目录；provider/native gate 另有断言，非 Android IO/生命周期验收。

`ModelAndroidHelpersTest` 的同入口纯 host 投影断言补充不可变返回值、内存事实/预期 SHA/资格一致与零元数据 IO，不替代实际 Activity。原完整 navigation 普通/`-O` mutants/恢复及4200秒/270秒compile/45秒JVM预算保持。局部 cccc/knots 对三生产和三测试同版本同范围复测；cccc 不支持 Kotlin，必须一起审新 Controller 入口/ModelUiText 实现，不能把策略由 Java 移至 Kotlin 宣称整体降分。当前源码/targeted 证据入口 `.work/w05-a-implement/`；版本/pins、fresh 审查、正式 full、三包/签名绑定与安全本地提交后置另授，旧 APK 不代表此候选。设备、麦克风/私人文件、模型音频/推理、下载均 NOT RUN。

## llm-asr-xyh 受控变体 targeted（实施中）

```bash
bash scripts/nix-env.sh apk --cache-only python3 -B tests/model_variants_contract_test.py --evidence-dir NEW_VARIANTS_DIR
bash scripts/nix-env.sh apk --cache-only python3 -O tests/model_variants_contract_test.py --evidence-dir NEW_VARIANTS_OPT_DIR
bash scripts/nix-env.sh apk --cache-only python3 -B tests/native_model_graph_policy_test.py --evidence-dir NEW_GRAPH_DIR
```

`--catalog-only` 不支持与 `--mutants` 同用：参数解析立即拒绝，尚未创建证据目录或启动编译/JVM。native probe 的未知/缺失/多余 `--case` 参数均失败且不输出 PASS；已知名称恰执行一例，默认执行完整有限清单；ConvTranspose3D 以及 Dilation2D/Conv2DBackPropFilter/Im2Col/Col2Im 的错 union 仅验证生产 guard 精确拒绝，不送入引擎；后四类各有 schema-valid inline Scale 错 union 与合法 Convolution2D 正例，不将 TfQuantized 独立表示强制归入同一 union。

上述仅生产policy/catalog与真实native图guard的合成行为；不加载模型/推理、不写baseline/native预期、不组装APK。graph driver的显式 `--admit-existing` 只用于另授固定四图的只读兼容检查，配对weight仅stat；正式host默认不读本地模型。所有输入/子命令exit/owned退出保留独占证据。新增API/库存适配不授权删除旧bodyguard/compiledmutant/cleanup/预算。当前full与身份采纳后置，真实FP16/INT8/INT4/MIXED推理、质量性能、Android runner/设备/mic/private均不由合成声明证明。

## llm-asr-7vl 固定 ZIP targeted

```bash
bash scripts/nix-env.sh apk --cache-only python3 -B tests/model_zip_import_contract_test.py --evidence-dir NEW_ZIP_DIR
bash scripts/nix-env.sh apk --cache-only python3 -O tests/model_zip_import_contract_test.py --evidence-dir NEW_ZIP_OPT_DIR
bash scripts/nix-env.sh apk --cache-only python3 -B tests/model_zip_picker_test.py --evidence-dir NEW_PICKER_DIR
bash scripts/nix-env.sh apk --cache-only python3 -O tests/model_zip_picker_test.py --evidence-dir NEW_PICKER_OPT_DIR
```

微型合成七文件，标准库固定ZipInfo/seekable配方，不读或打包真实权重。新ZIP driver每模式总6600s、≤24 mixed compile/64 JVM；picker1800s、≤6compile/12JVM；每compile≤180s、JVM≤30s/-Xmx256m。原host/full/JUnit45s预算不变。`--quick`仅增量checkpoint，不等完整fault/crash/mutant矩阵。默认非quick（含 `--regressions`）复用首次混编输出执行六个 catalog cleanup：remove/close/blocked/cancel-normal/cancel-blocked/cancel-throw；`--catalog-cleanup-only` 只跑同一六例，不每例复编、不加预算。Activity host harness 另覆盖列表发起全局ZIP discovery/字节/取消等待close、旧archive+未知sentinel在opener前拒绝/目录流真实close前保owner/失败清理摘要重入保留/仅fixture移除sentinel后CRC清理恢复，以及绑定前CRC失败重入、空custom记录重启/删除持久失败/确认重试/未知数据保留；host fake 不是Android运行。每child owned ledger真实exit后才释放source/dependency；ordinary/-O均显式require，不用可擦除assert判行为。

生产路径为完整首遍CEN/LFH/JSON/CRC/可信SHA→既有Repository `.part`逐文件发布→session关闭/cleanup→最终全SHA/proof。typed picker由不可变ticket带模式，Activity无provider IO、Graph固定policy/stage惰性在worker；原目录路径保留。[格式与可重复打包](model-package-format.md)。implementation阶段不改baseline pin、不跑prepareInputs/native/assemble/full，不覆盖旧APK或formal receipt；fresh审、另授identity/full/安全提交后才可交付ZIP APK。主机fakes不是设备SAF/Binder/grant/真实生命周期/性能/掉电/ASR验收。

## llm-asr-taw IME 首次使用 prepare-before-capture targeted

本批替代 t0t 的“必须先手动 prepare 才可点击”体验门槛，保留同名独立测试入口及原预算。按钮只检查当前会话 / 可见性 / 权限 / wiring / 共享 busy；点击在唯一 worker owner 内轻复核当前 proof，否则 restoreFast，再按需可取消全 SHA 并复用既有持久 commit/revoke；随后 prepare/reuse 单 resident，main-thread 最终复核字段 / 可见性 / 权限 / 会话意图，再由 RecordingControl 仲裁实际 start。PREPARING 不启用停止，可丢弃；native 加载取消等待真实返回，不硬中止、不嵌套管理 submit。缺文件 / 坏 hash 零 capture，预览仍手动提交，adapter 最终 gate 保留。

新增独立模式，必须使用全新独占 evidence 子目录：

```bash
bash scripts/nix-env.sh apk --cache-only timeout 2400 python3 -B tests/kotlin_next_migration_test.py --ime-model-ready-only --evidence-dir "$evidence/ordinary"
bash scripts/nix-env.sh apk --cache-only timeout 2400 python3 -O tests/kotlin_next_migration_test.py --ime-model-ready-only --evidence-dir "$evidence/optimized"
# 独立事务负例：遗漏准备、有效 proof 反复 restore、准备阶段误报 capturing。
bash scripts/nix-env.sh apk --cache-only timeout 2400 python3 -B tests/kotlin_next_migration_test.py --ime-first-use-only --evidence-dir "$evidence/first-ordinary"
bash scripts/nix-env.sh apk --cache-only timeout 2400 python3 -O tests/kotlin_next_migration_test.py --ime-first-use-only --evidence-dir "$evidence/first-optimized"
```

每模式恰7次 fresh mixed compile（各270秒）/JVM（各45秒）：初绿及三真实 Service mutants（错误恢复 proof-only 按钮门槛、遗漏最终权限 / 显示复核、own-busy 进度被提示覆盖）各 compile0→精确外部 AssertionError1→原字节恢复重编/run0。独立 `--ime-first-use-only` 普通/-O 各同样7次270秒compile/45秒JVM，保原 host/full 所有既有预算和 gate，不以工具失败算目标红。真实 Backend / helper / proof / residency 使用微型合成文件，不访问用户模型；覆盖跨 JVM 恢复免 SHA、自动 SHA / 持久证明、复用 / 释放后准备、缺坏文件、准备阶段取消 / 连点 / 互斥及加载真实收尾。attempted ledger、真实 root_reaped/owned_exited、primary-preserving cleanup 保留；编译/工具/cache/timeout 失败不是目标 red。`--ime-service-source` 仅在此模式隔离副本替换 Service；配合 `--expect-ime-model-ready-red` 只编译/执行一次并要求旧源精确目标红（首次使用按钮仍禁用），外层0不代表旧产品 green。旧 default/compat/ime-return/host/full 的断言、输出域与预算不改；新模式普通/-O 独立接 host。

R1/R2 修复另加 `tests/ime_start_boundary_test.py --evidence-dir NEW_DIR` 普通 / `-O` 各独立2400秒：5次270秒混编 / 11次45秒JVM，实际 gate 成功后到硬件 start 前改变资格 / pending release，生产 Service / resident 两 mutant 精确红→恢复绿；另测排队超时 / 中断禁止迟到、已运行 start 等真实返回、异常身份传播及 release/start 顺序。原 App 双参 capture API/default、RecordingControl cancel/start 和所有旧预算保持，不在持 Controller / RecordingControl monitor 时等待主线程；实际 start 主线程同回调复核资格，resident 短 monitor 只覆盖准入与硬件 start，不做文件 IO / 模型加载。旧 frozen 证据保留；修复新证据入口 `.work/taw-repair-r1r2/handoff.md`。

本批 targeted 原始证据与真实终态交接入口 `.work/taw-implement/handoff.md`（本地独占证据，非纳 Git 报告）。host fakes 只验证真实 Service/Controller/ModelAccess/Residency 工程控制流，不等 Android SDK/runner/设备。`:app:preBuild` 依赖 `prepareInputs`→native，故实际 SDK Service 编译后置获准 full，不暗跑 assemble。fresh 审查、必要 full/JNI/三 APK/input 绑定和安全本地提交均另阶段后授；旧 APK 不作本轮新产物，设备/麦克风/私人输入/模型计算/性能仍 NOT RUN。

## llm-asr-lsk 返回上一输入法 no-hide targeted

返回动作仅使应用私有会话/预览失效并取消未提交录音，不预先请求系统隐藏键盘；previous boolean 仅为请求接受，false/RuntimeException 保单次 picker 降级和原 Toast 失败保护。直接 picker/settings/model 原通用 hide 路径及 Controller/真实 worker owner 释放保持。无自动录音或编辑提交。

增强 `tests/kotlin_next_migration_test.py --ime-return-only` 复用真实 Service/Controller/按钮和现有 owned runner，显式 host fake 建模 hide 清除 show intent、accepted switch 不等于键盘可见；这不是 Android 框架或设备复现。维护 caller/fakes 先冻结，对旧 HEAD Service 独立 fresh compile0/精确 visibility AssertionError1，再同 caller 修复后 green。成功不 hide、失败单次 picker/Toast RuntimeException 与 Error、通用按钮 best-effort hide、实际返回按钮在 capture/native/cleanup 期间的真实 owner/迟到预览保护均为该入口目标。普通/-O 各9compile/9run、270/45秒及外3000秒不增；原默认五 mutants/ABI/compat/host/native/full 预算不改。IME JVM 临时目录绑定自身 evidence，原 generic/default fake 行为默认保持。

当前阶段与真实终态见[本批状态](../reports/ime-return-lsk/status.md)；targeted 不替代 fresh 审查、完整 JNI/APK/签名/input 绑定及安全本地提交。fresh NO BLOCKING已接受、两LOW覆盖gap defer；另授唯一正式full真实exit1，prepareInputs因HEAD已存在的request-cleanup patch frozen SHA不一致首停，未重试或改期望凑绿，见[失败full](../reports/ime-return-lsk/full.md)。尚无本批新APK/正式receipt/安全提交，旧APK不作修复包。其后父另授仅baseline cleanup字段的已接受表示传播修复与既有stage回归；同caller旧红/新普通-O及单文件复杂度为窄targeted，见[身份修复](../reports/ime-return-lsk/identity-repair.md)，原full失败快照不改。fresh delta审经父接受并另授后，机械续接监督命名碰撞（formal未启动）不重prepare，实际正式full `ba7b6690e` exit0/184actions/42JUnit，当前三APK/签名/238build10module84native receipts绑定通过，详[成功full](../reports/ime-return-lsk/full-rerun.md)；尚待两阶段安全提交，非APK交付。Android runner、系统 IME/fcitx5/设备往返及窗口/Binder/麦克风/private/模型仍 NOT RUN。

## llm-asr-zcm B：显式准备与单进程复用（targeted工程，尚不交包）

文件校验证明与内存loaded分开：启动只轻恢复proof，模型管理页显式prepare/release；prepare在共享worker加载一次，同有效generation幂等，App/IME共用唯一resident。未prepare在asset/provider/capture之前拒绝，adapter末次复核；请求无load fallback，warm返回load_s=0且阶段仅3/4。prepare独立UUID的1/2事件，不生成REQUEST_SUCCESS。busy release立即关新准入，原native/cleanup/RequestRunner真退出后由既有worker卸载；release失败保EVICTING/pending，UI_HIDDEN20/页面离开/IME切换不卸载，无TTL或新线程。proof第四参maintenance lease覆盖current/generation/真实Repository写事务，先unload完成再DIRTY/资产首写，期间prepare拒绝。

本轮状态及证据见[模型驻留targeted](../reports/model-residency-zcm/status.md)。真实production状态/adapter/proof/repo/owner及可编译mutants、actual JNIbridge受控port只证明工程控制流；SDK/JNI对象编译不等Android执行。用户已授权按官方Session/Module正常复用实施：撤Module4深清，仅保Llm/Omni/Tokenizer6成员请求语义清理。旧U1全私有状态枚举/必须实际图库存要求已由有效输入输出寿命、下次正常onForward正确重绑定及KV/文本隔离合同取代，旧报告保留；具体可达invalid lifetime/KV错误仍block。见[native合同与固定官方文档SHA/行号](native-build.md#官方api复用与生命周期决策)。真实合成Add/Reshape/MatMul/Attention/Session与字段/BPE证据按当批报告；无模型资产读取/实际ASR/设备/PSS/性能/ASan验收。native期望SHA保A待另授identitybootstrap，full/新APK/安全提交未执行，旧A包不是B交付。

任务 `llm-asr-76d.5`，P1-A 本地护栏切片。**当前 B3b 完整工程验证通过，待安全本地提交，尚非 APK 交付或 M4 关闭**；当前证据见 [full 报告](../reports/local-verify-p1/full.md) 与 [状态](../reports/local-verify-p1/status.md)。下文 B2/三修复/权限修复的 not-run/blocked 描述均为各自历史检查点，不代表本次 full 未执行。命令是未来 CI-ready 的同源入口；**未选择远端 provider，未创建远端 workflow、触发 CI 或上传产物**。当前 runtime 静态录音权限契约补全以 [权限修复状态](../reports/local-verify-p1/permission-fix.md) 及 `.work/p1-permission-fix/` 为准；三处生产 Lint 修复的历史 blocked 检查点见 [窄修复状态](../reports/local-verify-p1/lint-fix.md) 及 `.work/p1-lint-fix/handoff.md`（当时 runtime library 静态权限声明尚缺，不能当作补全后的 current 身份）；旧 B2 执行结果见 [B2 状态](../reports/local-verify-p1/b2.md)、`.work/p1-b2/final-handoff.md` 及 `.planning/llm-asr-76d.5/`；`.work/p1-build/handoff.md`、`.work/p1-repair/batch-a-handoff.md` 和 `.work/p1-b2/handoff.md` 均为历史检查点，不能拿旧 M3 报告或旧 A freeze 当 B2 当前通过。

## llm-asr-zcm 模型证明 targeted

`tests/model_verification_contract_test.py` 是独立生产负例入口，不导入 next/runtime 大 suite：

```bash
timeout 2400 python3 -B tests/model_verification_contract_test.py --contracts "$classes" --evidence-dir "$evidence/ordinary"
timeout 2400 python3 -O tests/model_verification_contract_test.py --contracts "$classes" --evidence-dir "$evidence/optimized"
```

`classes` 为当批 canonical host mixed compiler 输出，使用既有 owned-session/dependency lease。每模式最多9次有限 mixed compile（各180秒）、20个 JVM（各30秒、`-Xmx256m`）；原 next/defaultcompat/IME3000/runtime7200/host/full 预算不变。四 mutant 必须真实生产编译0→精确 AssertionError1→原字节恢复重编/run0：缺 proof 偷 READY、写后撤销、取消赢家残留可恢复 proof、请求 lazy hash。真实小文件/独立 JVM、故障与取消矩阵只证明 JVM 协议，不证明 Android Os 耐久、真实 native 驻留或设备输入。当前结果及 not run 分层见 [模型证明状态](../reports/model-verification-zcm/status.md)。后续 fresh 审查、full/三包/签名、安全本地提交仍各自后置，旧 APK 不是本批产品。

## P1-B 2B 测试工程层（非设备验收）

任务`llm-asr-76d.6`新增`android-test-build`层；2A/B1已接受，2B fresh上下文隔离审查NO BLOCKING已由父接受（非跨家族独立审查）。最终唯一cache-only strict offline full已真实通过，仍未安全本地提交，不据此交付APK/关闭M5；当前结果见[full报告](../reports/android-test-p1/full.md)及[状态](../reports/android-test-p1/status.md)。Android runner/SAF/Binder/grant/InputConnection及生产Service系统生命周期均not run；SDK deprecated标准runner仅编译候选，不自造runner。

```bash
bash scripts/nix-env.sh apk --cache-only bash scripts/verify-local.sh android-test-build --offline --rerun-tasks
```

固定`verifyAndroidTestBuild`依赖host 7 JVM、宿主/仪器两APK与当前产品APKassemble、正式三包checker与纯checker负例。无install/connected/managed-device/ADB任务；它会触发产品原native/prepare链，不是fast。原`verifyFast`精确35任务图/35JUnit不纳新模块；full保留全部旧host/JNI/native/Lint/checksum/签名门槛，并新增此工程层和**一次**隔离fixture行为driver。该前序targeted阶段不提前full；冻结审查接受后，本次验证leaf已唯一执行完整入口，实际exit0/174actions全部executed、原35及新7host JUnit全零、生产app/runtime Lint Error/Fatal0，warnings分类defer；host Lint未接根任务所以未执行（不以identity resolve冒执行）。full内一次fixture行为7case五阶段0/1/0/1/0、隔离Lint真实NewApi与checksum目标拒绝恢复、三包/独立产品receipt当前209build及80native绑定完成，详full报告。docs/report为supplemental，旧P1-A历史不重写。

`scripts/verify-android-test-apk.py`从三个AGP debug output-metadata精确单APK读取，调用当次SDK apksigner/aapt2/zipalign生成独立`build/verification/android-test/run-*/receipt.json`：原证书/v3三包一致，测试两包无权限/native/assets/意外组件或launcher、Backup false、正确标准runner/target/base与runner required库；全部DEX class_def无重复/产品无fixture/JUnit/mock/runner、test不重复target生产类，class_data精确12个public concrete `()V`方法（不是runner发现）。记录7host JUnit XML、完整新module含未跟踪源码库存及SHA、当前build collector、SDK optional/tool输入、三APK/hash/命令/退出/raw hash，拒执行中输入漂移。正式产品旧包身份/native/assets门槛不放松，仍由`:app:verifyDebugPackage`在full独立完成。

纯`tests/android_test_apk_test.py`普通/-O调用同checker策略和DEX解析，有限坏runner/target/权限/export/backup/library/native/assets/class/method及产品泄漏拒绝；它们是parsed-report/DEX fixture，不是签名APK变异或设备运行。`tests/android_test_inputs_test.py`在临时tree真实新增未跟踪源、变更/遗漏/SHA错/格式错、缺lock及build/cache排除，调用相同module/product/format collector，非源码grep。新module maintained全库存动态扫描src/fixtures+build.gradle.kts/lock，排除生成build/cache。

### P10 test-host Kotlin targeted（不等于三包/设备验收）

本批五维护实现真实迁为 Kotlin、Java Provider 保留，精确 main1/unit3/androidTest3 源归属；
KGP2.0.21/AGP8.6.1/Gradle8.7/JDK17/SDK35/JVM1.8/Werror/单worker/严格离线保持。
仅 test-host 正常锁采纳已审隔离候选，不在 verify 写锁/metadata，不导入 prepare 临时任务/probe guard。
新增维护 source/self guard 普通/-O、三真实生产 mutant 普通/-O 和原 Java/Kotlin 外部同 caller 故障入口
接正式 host，原全部 commands/timeouts 原样保留。fixture 五阶段仍各600秒、exact 七方法 XML；
fresh main/unit Kotlin task 与新 class 替代旧 Java 实际 emission 门槛，Java NO-SOURCE 必须明确核实。

APK checker 同时保 source 五 Kotlin+Provider 非空、namespace/DEX唯一 owner/14个public concrete `()V`、
runner/签名/无权限nativeassets。目标 host 可合法携带既有 core 依赖的 Kotlin stdlib；instrumentation
不得重复打包 Kotlin runtime 或目标 host class，不新增 runtime 依赖、不按旧包类数量硬编码。逐名 private static final lambda 仅
编译器附属候选，parsed DEX 合成测试不等真实 D8 包验收。本阶段禁止主 assemble/D8/sign/full；
旧三 APK/metadata/formal receipts 保留，不视为迁后对应产物。fresh 接受后才另授唯一 full 与安全提交。

当批 source/self/故障/真实 mutant/host/fast35+host7/graph/format 的 pass/fail/NOTRUN 分列
[P10状态](../reports/kotlin-testhost-p10/status.md)，不是沿用上述历史full。fault5 actual fixture-path 的
primary-self/distinct-close/Error/interrupt 未有合法确定性 seam，辅助静态/手译不冒动态；fault6
SAF/provider blocked IO/stop-before-delete 与 Android runner/Binder/grant/系统IME设备仍 NOTRUN。
两缓存额外 POM 未授信，工具 bundled NOTICE/source/archive、legal/CVE/PGP/SBOM 未知仍保留，
无 runtime 新依赖或下载授权。

### N1：依赖prepare安全边界

**旧ignored历史主树`deactivateDependencyLocking + --write-locks`路径已废弃，禁止重放；它曾删除root旧锁，不能作为推荐入口。** 历史日志/init只为事故审计保留。正常verify入口始终拒绝所有写锁/metadata/init/任意属性覆盖。2B不重做prepare、无新依赖/下载或锁变更。

未来仅在另行明确prepare授权后：复制必要受维护配置/源码到全新temp项目（无key/权重/音频/缓存/产物），正常启用已有locking，strict/offline固定cache与wrapper；在隔离副本解析实际配置并生成锁，**仅导出获准的新模块锁**，校验主树所有旧锁/metadata在复制前、导出前后SHA一致，并逐项审图/工件SHA/新锁scope。不得deactivate旧锁或主树--write-locks，不使用--write-verification-metadata/宽trusted/下载凑绿；缺cache或strict不符停报。事故恢复已审，不抹历史或无理由重跑旧成功链。

## 影子影响计划（只读，不是验证结果）

从仓库根目录用可信 Git 和 Python 运行。基线由审查者指定为本地完整小写 commit 或 tree OID，
例如先独立核对上次认可的提交，再将其完整 ID 放入 `BASE`。`HEAD` 作为名字、短哈希和缺失对象拒绝。

```bash
python3 -I -B -S scripts/plan-local-verification.py --base "$BASE"
```

仅向 stdout 写缩进 JSON：`selected` 是建议优先检查的项目及命中原因，不是可执行队列。
`<NEW_DIR>` 需另选全新证据目录，混编前另取原 heavy lease；包检查列出当批产物前提，
不使用历史包。`LEAF_HINT` 仅提示既有手势文件的修改，仍须人工核对接口、调用者和风险；
`WIDE` 包括共享、未知、增删、模式或类型变化，保留已命中的检查并升级审查和完整验证；
`NO_DELTA` 只表示未发现候选差异。以上退出 0 仅表示完成规划。无法解析或两次快照不一致时
`UNKNOWN` 退出 2，重新确认基线及环境，不缩小范围。所有状态都是 `NOT_RUN`：不执行任何
所列检查、不复用证据、不修改现有入口。发布仍要冻结后独立执行完整 `full` 和当批绑定。

首版只覆盖手势、Activity、真实 Graph 和 Manifest/验包四类契约，其他文件名用路径摘要显示。
取基线→HEAD、HEAD→索引、索引→工作区及普通未跟踪的并集，改名按删加两端，
`modes` 依次为上述四层，`special` 表示非常规文件或不安全路径；不跟随符号链接。
按仓库及本地 Git 忽略规则（禁系统/全局配置），另查脚本所列输入根的 ignored 新成员，
不检查生成缓存、外部资产、私有目录内容或工具是否就绪。工作区只比较 Linux stat 与 Git 索引
元数据；时间戳变化可能多选，同元数据变化不保证发现。摘要不是内容指纹、原子冻结或复用键。
假定本地仓库配置和工具可信；依赖 Git 的 NUL 路径和 `ls-files --debug` 格式，格式变化拒绝。
没有自动依赖图，不识别 ABI 与行为变化；有无关未跟踪文件时可能始终升级，不能据此删除或忽略它们。

## Manifest 与报告绑定前检（手动，不依赖 APK）

改动 Manifest、TTS 入口资源、验包或报告绑定逻辑及相关测试夹具时，先在仓库根运行：

```bash
python3 -I -B -S tests/manifest_report_preflight.py
python3 -I -B -S -O tests/manifest_report_preflight.py
```

使用 Python 3.12。两次均只在临时目录构造合成 ZIP、最小类表、占位字节及模拟工具报告。
入口直接复用 `tests/gradle_apk_identity_test.py` 中四个真实测试方法和生产 `check_identity`，
不运行实包 setUp。正例先建立 TTS 报告绑定；刻意变异返回回调、备份策略时必须刷新绑定，
使原检查分别拒绝缺失的 modern back opt-in 和 allowBackup；另测未声明的清单报告漂移必须
因绑定失效而拒绝。若误删刷新步骤，提前出现的摘要错误不能冒充原策略诊断。

这只验证校验器与夹具能否到达预期诊断，**不验证当前应用 Manifest、签名、DEX 或模型**。
测试进程只为合成数据临时替换三项资产大小/摘要常量，未改生产 pin。既有
`tests/apk_report_binding_test.py` 仍需真实固定资产，不能当此入口使用。前检不替代
`verifyApkChecker` 对当批真实 AGP 包的完整测试，不接入或重排正式任务。

## ImePanelGeometry：独立 JVM 几何反馈（手动，不接入影子计划器）

只改浮窗计算规则时，从仓库根使用固定离线环境。先取得现有
`.work/coordination/android-heavy.lock` 独占 lease，串行运行，真实子树退出前不释放；
以下每个证据目录都必须全新。日常只选所需命令，不必先跑一次首绿再跑默认矩阵。

```bash
# 编辑反馈：一次 fresh 编译和运行，不含变异或恢复。
bash scripts/nix-env.sh apk --cache-only python3 -B tests/ime_panel_geometry_test.py --green-only --evidence-dir .work/geometry-first-01
# 规则或用例变更：默认绿→精确行为红→恢复绿；修改 Python 驱动时另核 -O。
bash scripts/nix-env.sh apk --cache-only python3 -B tests/ime_panel_geometry_test.py --evidence-dir .work/geometry-ordinary-01
bash scripts/nix-env.sh apk --cache-only python3 -O tests/ime_panel_geometry_test.py --evidence-dir .work/geometry-optimized-01
```

每次只编译生产 `ImePanelGeometry.kt` 与 `tests/fixtures/kotlin-next/ImePanelGeometryContract.kt`
的独立副本。检查两种密度下的双轴可移动空间、临时停靠取消拖动和位置恢复。
默认在副本上重现 floating 的 phone-travel 变异，必须编译成功、JVM 退出 1 且命中
`FLOAT_PHONE_HORIZONTAL_TRAVEL_REQUIRED`，随后用原字节全新重编运行。编译失败不算行为红。
`inputs.json` 记录源码和工具身份；各阶段保留 argv、退出、日志、耗时和资源采样；
`result.json` 仅在该次所选范围完成后写入。每次编译/JVM 上限 270/45 秒，编译器仍用原 120 秒限制。

这是定向计算检查，不运行 AppGraph、Android、窗口或输入连接。没有替换 `ImeSessionTest`、
JUnit、真实浮窗集成及现有普通/优化变异矩阵。触及公开常量、手势接线、窗口布局或生命周期时，
仍核真实消费者和完整受影响契约；交付按原分层规则执行。

## Activity / AppGraph 改动的早期检查

改动 Activity 返回处理、窗口接线或相关 Manifest 时，先跑第一条；涉及录音设置、
AppGraph 装配、它的新增依赖或 host 夹具时，跑第二条。两者都受影响就依次执行，
在冻结、签名或大构建前发现源码和隔离编译问题。以下从仓库根运行；混编前由外层
取得现有 `.work/coordination/android-heavy.lock` 非抢占 lease，保持到子树退出，使用全新证据目录。

```bash
bash scripts/nix-env.sh apk --cache-only timeout 15 python3 tests/activity_window_source_test.py
bash scripts/nix-env.sh apk --cache-only bash -euc '
  evidence=$(mktemp -d .work/backend-contracts-XXXXXX)
  timeout 1200 python3 -B tests/backend_settings_activity_test.py --switches-only --evidence-dir "$evidence/switches"
'
```

第一条是源码检查；`--switches-only` 用受控平台替身编译并运行真实 MainActivity 和 AppGraph，
不是完整 settings 监听器变异/恢复矩阵，也不是 Android 设备验证。超时值是上限，不承诺耗时。
`verifyHost` 在共享 host 编译前执行一次源码检查和普通、`-O` 各一次默认 settings 全套（含 switches），
不复用定向结果。只调整 host 内顺序，绿色链工作量不变；`full` 仍可能先执行 native、三包等任务。
`fast` 或 `apk` 都不等于这组检查，定向通过也不替代正式交付门。

正向 `switches()`（包括默认 settings 最后一步和 `--switches-only`）使用
`tests/host_kotlin.py`。它在新证据目录内创建私有 kotlinc 入口，只为该次混编子进程
设置查找路径，向已核验的 Nix kotlinc 传固定 `-J-XX:TieredStopAtLevel=1`。
`host-compiler.json` 记录适配器、共享脚本、实际编译器及私有入口 SHA；目录需可执行。
settings 监听器及其变异/恢复、switches 基线及重试负例仍按原样编译。

IME 仅显式 `tests/ime_ui_contract_test.py --poison-only --evidence-dir NEW_DIR`
使用相同适配（按上面的环境和锁运行）；正常、变异、恢复分别全新编译。
默认六项调度、完整 IME UI 和 history 定向矩阵不启用。共享脚本、javac、测试 JVM、
JNI 和产品编译不加该参数；定向耗时不能外推为整轮提速。

## llm-asr-8m6：有界 host 调度（不是代码审查 / full 验收）

`verifyHost` 的 BVA 导航、IME UI、floating 三个完整 suite，普通与 `-O` 共六项，
现由 `scripts/host-suite-scheduler.py` 最多同时运行两项。每项仍独立复制源码、mutant、
classes、工具/输入指纹和 owned ledger；每个 mutant 保留 fresh compile0、精确行为 red1、
原字节恢复后的 fresh green0。每项原4200秒、内部270秒编译/45秒JVM预算及全部其他 host gate 不变。
没有编译缓存，不复用旧 class 或旧 partial evidence，不并行写生产源码，也不并行 Gradle/JNI/native 构建。

```bash
# 仅调度器合成生命周期回归，不是生产负例、Android 或 APK 验收：
python3 -B tests/host_suite_scheduler_test.py
python3 -O tests/host_suite_scheduler_test.py
# 获准 targeted 时：先由外层持有既有 android-heavy.lock 的非抢占 lease，使用全新目录。
bash scripts/nix-env.sh apk --cache-only python3 -B scripts/host-suite-scheduler.py --jobs 2 --evidence-dir NEW_DIR
```

默认库存固定六项；`--jobs 1` 用相同库存做串行对照。窄目的 `--manifest` 只接显式 argv、
有限预算和全新互不嵌套 evidence roots，不解释 shell，也不是统一 full 的任务跳过接口。
逐项输出 `HOST_STAGE_START/END`，每30秒 `HOST_PROGRESS`；目录保留原始 stdout/stderr、
完整库存、各阶段 walltime、退出码、PID/start 与真实 reap、日志SHA以及结果摘要。
RSS 为50毫秒采样的已观测进程树RSS之和，共享页可能重复计且短命进程可能漏采，不是PSS/全机峰值。

首个失败或timeout停止取新项，SIGINT/TERM/HUP取消所有活跃项；按祖先/PID-start 跟踪跨嵌套
session，Linux subreaper 接管孤儿，pidfd发送TERM，5秒后必要时KILL并实际wait/reap。
共享外层 `logs_activity_picker_test.py` owned runner 同样按 ancestry/PID-start 与 subreaper
孤儿跨session追踪，避免外层短TERM宽限先杀调度器后遗留内层compiler；实际外层timeout回归
必须在紧急测试清理前确认嵌套TERM抵抗后代已退出，不能只测直接给调度器发信号。
未确认退出不返回，故外层不能提前释放 heavy lease；这是受控本地工具生命周期，不是恶意进程逃逸沙箱。
取消/失败目录保留，恢复须另开全新目录并重新运行完整获准库存，不能将 partial 改为pass。
代码审查只读结论、targeted工程验证、最终full、Git提交及设备验收分别记账；本优化阶段不创建APK。

## 统一入口

```bash
# 外层 Nix 也必须 cache-only；Gradle --offline 本身不会约束 Nix。
bash scripts/nix-env.sh apk --cache-only bash scripts/verify-local.sh fast --offline --rerun-tasks
bash scripts/nix-env.sh apk --cache-only bash scripts/verify-local.sh graph-fast --offline
bash scripts/nix-env.sh apk --cache-only bash scripts/verify-local.sh lint --offline --rerun-tasks
bash scripts/nix-env.sh apk --cache-only bash scripts/verify-local.sh format --offline
# 小改动需要试装：先完成本轮定向回归，再构建并核对单个产品包。
bash scripts/nix-env.sh apk --cache-only bash scripts/verify-local.sh apk --offline
# 完整入口，旧脚本保持 full 语义，不默认变成 fast：
bash scripts/nix-env.sh apk --cache-only bash scripts/verify-gradle.sh --offline --rerun-tasks
# 完整真实 checksum 变异检查（与主缓存/metadata隔离）：
bash scripts/nix-env.sh apk --cache-only bash tests/gradle_dependency_verification_test.sh
```

`nix-env.sh apk --cache-only` 显式给 Nix `--offline`、禁止更新/写flake锁、空 substituters/builders、`--max-jobs 0`；缓存不齐即拒绝，不自行下载或构建宿主工具。旧 `nix-env.sh apk ...` 的联网准备语义保留，但**本轮不获授权使用它补缓存**。离线缓存通过不等于全新机器/hermetic。

日常按改动显式选层，默认不加 `clean` 或 `--rerun-tasks`；只在需要验证强制重跑或排查缓存时使用。无参数调用保留旧 `full` 行为。单包 `apk` 与现有 full 共用产品构建和验包 task，在同样的签名/离线约束下产出 App APK 与 `android/app/build/verification/debug/` 下的当前报告；仅验证不影响共享契约的局部修复时使用，不替代本轮定向测试，也不触发安装。整个阶段的输出应隔离，不覆盖现有交付物。

`verify-local.sh` 只接受明确 layer 和 `--offline` / `--rerun-tasks` / `clean`；拒绝任意其他任务、属性、init script、缩写、写锁/metadata、strict覆盖、排除任务或并发覆盖参数。不通过扩参绕过 gate。日志与 exit 位于 ignored `.work/verify-local/<layer>-<id>/`。管道一次保存Gradle/tee全部状态；Gradle非零优先保留，否则tee非零保留，日志捕获失败不可称成功。DEX扫描完整读取，0命中拒绝/1未命中允许/其他读取执行error拒绝，保留原失败码。`graph-fast` 仅 dry-run 任务图，不算测试通过。完整解析每条 `:module:task SKIPPED` 行，恰一次根verifyFast、无重复/畸形任务；拒绝Lint/checksum/host/JNI/native/CMake/NDK/APK/安装/设备等重型families及未审module/root任务。core/runtime也只允许已有真实35任务登记的精确path，未知如core:downloadArtifact拒绝；审批点是 `APPROVED_PATHS`，变化需真实图与语义窄审，不自动扩容。前导space/tab的task候选直接拒为畸形，不忽略/strip接受。两个确切runtime library JAR staging任务不是APK/AAB，单独允许；真实主图确认 `:asr-runtime:packageDebugResources` 为JUnit必需资源stage，亦仅此模块/确切任务允许（不允许app的同名任务或packageDebug/APK）。所有图中任务都检查，包括间接依赖；禁止借任务名子串或空图凑green。`clean` 不应在只查看图时被误认为已执行。

| 层 | Gradle任务/实际内容 | 明确不证明 |
|---|---|---|
| fast | `verifyFast`：core34/runtime1 JUnit，Java/Kotlin ABI、全部原 main body/latch、PartRecovery生产mutant、两个实际 module classpath 编译负例；source架构/隐私接线负例；入口/格式checker目标负例 | 不运行完整 host 复编、模型3mutants/ActivityWindow行为3mutants、JNI/native/APK或Android运行；不包含Lint |
| apk | `:app:verifyDebugPackage`：实际 AGP 产品构建、原生/资产准备、DEX、APK 资产/权限/签名与当前输入证据 | 不是仅 lint 或 compile；不运行完整 host/变异矩阵、独立 Lint、测试 APK 或设备验证 |
| lint | `verifyLint`：原生 AGP `:app:lintDebug`、`:asr-runtime:lintDebug` | app的preBuild→prepareInputs→buildNativeArtifact原链保留，故不是保证轻量/无native的fast任务；缺缓存/生产遗留问题必须报阻塞 |
| format | `verifyFormat`：显式维护文本列表的UTF-8/LF/终止换行/行尾空白/首部tab检查，只读 | 不是全仓Java/Kotlin语义格式化，不扫描历史readelf/原始报告 |
| full | `verifyDebug`：所有原host/ABI/latch/mutants/JNI/native/35JUnit/模块/APK checker/签名/strict输入身份，再加source架构/入口/格式、Lint及隔离真实checksum负例 | host/ELF静态检查不等于设备、麦克风、SAF/IME/JNI或4KiB/16KiB运行验收 |

完整 `verifyDebug` 的原依赖没有删除。坏依赖checksum脚本已作为 `verifyDependencyEvidence` 接入full；亦可单独运行诊断，执行strict offline help原正例→唯一AGP jar SHA变异→恢复正例。变异目标component/artifact/SHA节点须各恰1，其他metadata语义不变；当次HTML目标tbody行必须expected全零而actual等原SHA，并实核cache artifact SHA，不用页面通用帮助文字或缺缓存作红，仍须实际目标checksum diagnostic，不把工具/网络失败当红。仅 `fast` 不可交付 APK。回归层的选择按[改动影响](../.agents/skills/llm-asr-delivery/SKILL.md#按改动范围选择验证)，不用每次 clean 或强制重跑不受影响的层；交付必须有当前签名包与输入匹配的证据。各重型命令串行，保留单worker/1536MiB Gradle JVM、512MiB JUnit fork、Kotlin in-process。

`full` 中，`verifyApkChecker` 和 `verifyBuildInputs` 先于 `verifyHost` 运行。前者仍须等当批已签名 APK 生成，后者仍使用当批 native 产物。
输入或测试夹具出错时，默认遇错停止可省去后续 host 验证；成功的 `full` 不因此提速，host 自身的错误可能晚两项检查的时间才暴露。
`mustRunAfter` 只约束已选任务的顺序，单独运行 `verifyHost`、`fast` 或 `apk` 的任务图不变。下次正式验证须按最新获批输入重新冻结有序任务图，不复用旧图。

## Lint与格式政策

- 不新增格式框架/AndroidX或升级工具。Lint沿AGP8.6.1现配置，默认error失败，不加baseline、宽抑制、关闭error或删除gate。默认warning仍须在报告中披露/审查，不能声称warning不存在。若需超slice生产修复，先报范围和证据。
- Lint runtime是AGP按需解析依赖；插件可配置成功不等于Lint依赖已缓存或checksum已登记。不得在verify中自动写锁/verification metadata。
- `scripts/check-maintained-text.py` 的 `INVENTORY` 是可审查窄范围。新维护文本加入列表需同步真实fixture，不纳入历史原始readelf证据，不机械全仓格式化。测试普通与 `python3 -O` 均有效；修复A另以固定Python3.12.14普通/-O运行入口故障、图、checksum parser，记录PATH Python3.14.7差异，不改flake隐藏它。
- `tests/local_verify_entry_test.py` 使用隔离mock executable证明shell参数/退出码/诊断传播，不冒称真实Gradle/Lint acceptance；真实任务图/JUnit/Lint/full和checksum负例必须另外运行并保存exit。

## B2 Lint实际工具消费门槛

`gradle/verify-lint-tools.gradle` 按固定AGP8.6.1类型getter读debug Lint报告/分析任务的真实detached Configuration及classpath.files。每个consumer依赖只resolve的verifyLintToolIdentity；gate首次要求唯一真实Configuration，完整通过后以task对象保存该引用（不是named审计配置或旧report布尔值）。Gradle8.7在action前会将classpath源最终化为文件适配器，doFirst因此使用已成功gate的actual引用再次核验完整图及当前实际classpath.files的canonicalpath/SHA多重集，并拒重复canonical路径；不要求最终化from仍Configuration、不反射/替换AGP内部。exact根/flags/attrs/节点/完整171边（含2原constraints）/66JAR SHA与批准manifest相符，未知/缺/多节点边或文件均拒。不是named审计配置锁，也不替换AGP内部指向；主plugin reflect1.9.22与Lint工具图1.9.20分域，主锁不被fixture锁覆盖。

B2准备只合并23受准入artifact新增，旧412artifact/value/origin/configuration保持；legal-only5POM默认未合并。来源声明host准入不等NOTICE/legal release或CVE无风险，CVE/PGP/SBOM及kxmlvariant/P10边界留待发布审计。

`tests/gradle_lint_verification_test.py` 是单一隔离library实际driver：无app/native/model/key/audio装配，strict offline固定API33 guard→NewApi目标Error/Fatal→原bytes恢复。XML必须fresh、具体file/line/API33/min29；非目标工具失败不算红。identity manifest副本工件SHA/边变异须先gate拒绝不运行Lintconsumer。AGP CreationAction初始化时已对默认consumer classpath调用fromDisallowChanges，不能合法post-gate修改它。driver的普通DefaultTask测试适配器取得真实productiongate通过的Configuration引用，传独占mutableFileCollection给**同一个生产validator闭包对象**，不复制图/工件或validator实现；缺/多/替换必须共享完整validator具体files mismatch拒绝且无测试marker/目标XML，恢复仅执行普通测试marker。生产外层仍要求task-specific成功record和同fc对象。此为普通Gradle测试任务调用同生产validator/真实Configuration的集成负例，不是typed/default AGP mutation或恶意root防护；defaultAGP真实green-red-green另跑。旧test-ownedtypedconsumer三失败保留，路线停止；Gradleimmutable/validation异常不算目标红。纯identity与XML检查普通/-O区分于实际Lint证据。full新增verifyLintEvidence（fast不接）；父/子single-use Gradle JVM及Lintworker仍存在，fixture独立worker1/JVM1536m，固定AGP合法experimental lint heap768m，仅child作用。约16GiB主机仍串行，full驻父峰值须B3验证，不声称no-daemon等于无额外JVM。

## B2 历史执行状态（2026-10-15）

恢复核对已有 `run-ukwens2p` 成功 fixture，未无理由重跑：默认 AGP Lint green0=0→唯一 NewApi Error（API33/min29、目标 file/line）red=1→原 bytes green1=0，green XML 无 Error/Fatal；工件/边身份及普通共享 validator files 缺/多/替换均目标拒绝 1、普通任务恢复 0。当前 gate/manifest/wrapper/metadata 与隔离副本一致，模板与 driver literal 注入精确对应。历史未保存启动时完整 driver SHA，且当前 driver mtime 落在早期 missing 命令期间、默认 green0 之前；因此只声明恢复后的 payload/实际命令/源快照/log/XML 一致，不伪称 launch-time driver attestation。不是默认 typed AGP classpath 可变性试验。

最新共享 validator 实现另以固定 Nix cache-only、Gradle strict/offline 串行复验：主 app6/runtime7 consumer ONLY RESOLVE（各 66 工件/171 边含 2 constraints，仅两个 gate task action，无生产 Lint）；graph-fast 精确 35 任务无重型链；fast rerun23 action、core34/runtime1 JUnit 零 failure/error/skip；checksum help 原0→唯一目标1→恢复0；固定 Python3.12.14 与 Nix PATH3.14.7 各普通/-O 七项纯测试通过。193 个 build inputs 在回归前/后/当前一致，新 B2 freeze 分 build/native/supplemental/evidence 域；旧 A v4/blocked/typed-stop 快照保留而不称 current。

以上为 B2 历史快照：其后 fresh 同模型审查 NO BLOCKING，父已接受；原 B3a production Lint 真实失败（11 Error + 1 Fatal / 18 Warning），证据 `.work/p1-b3/` 只读保留。当时用户批准三处修复：已有 SDK guard 下 helper 精确 API 契约、录音权限撤销固定安全 IOException、AGP staged Manifest 去冗余 debug 属性。源 legacy Manifest、debug DSL、权限/组件/签名/录音 gate 不变。新 host Android fakes 只证明生产 adapter/cleanup 契约，不是设备测试；staging fixture 不证明最终 APK，后续 full 必须核 merged/packaged debug 身份。

B2 freeze 的193 build/94 protected是历史输入，不再宣称全部等于修复后 current；本轮仅允许的两份生产源、两项 baseline 源码 pin、stage/host接线及窄测试变化必须由新 delta 明确解释，依赖 metadata/locks/native数学保持。本轮唯一统一 Lint 真实 exit1：App原12blocking关闭/17warning，runtime首次standalone报告缺既有RECORD_AUDIO静态声明1Error/10warning（同源warning重复）。当时未授权改library权限Manifest，故停报父、不抑制/不重复猜绿；此为保留的历史失败状态。用户其后明确授权本轮必要窄修复自主推进，当前只补runtime与App相同的RECORD_AUDIO无附加属性声明并验证最终权限集合不增。**完整 full/APK/package/current APK 输入签名绑定、设备与提交仍未完成**。本状态不授权验证旧 APK、不代表 M4 关闭或产品交付。旧 B2 命令及 freeze 不重写，新修复证据独立保存。

## Runtime 静态录音权限契约

`tests/manifest_permission_test.py` 用小型 unittest 共享 XML checker 校验源 runtime/App、真实 stage 与当前生成 merged/packaged XML：精确一条无额外属性的 RECORD_AUDIO-only 声明，拒缺失/额外权限/重复/sdk23变体/maxSdkVersion/flags，保 App microphone required=false 与 debug DSL 策略。normal/-O 接主 host gate，递归 build collector 收录测试及 runtime Manifest；该 Manifest 不在现 baseline.files 静态 pin 内，不为此修改依赖 checksum 或无关身份。Manifest 声明不授予运行时权限，原权限 gate/安全异常仍必需。本轮唯一统一Lint已真实exit0、72actions全executed；App0Error/Fatal+17Warning、runtime0Error/Fatal+10同源重复Warning，原类别明确defer未抑制。六份fresh生成XML整树比较：App保持、runtime只加RECORD_AUDIO；当前195build新freeze对旧blocked194逐项解释，旧freeze保历史。详当前权限修复报告；这些不替代后续fresh差异审查/full签名APK包检查，现有包检查精确权限白名单不放宽。

## B3b 当前完整工程验证（2026-10-15）

唯一获准入口 `bash scripts/nix-env.sh apk --cache-only bash scripts/verify-gradle.sh --offline --rerun-tasks` 真实 exit0，428.052s；Gradle `111 actionable tasks: 111 executed`，完整日志140条唯一task行（含无action聚合、12 NO-SOURCE、6无action UP-TO-DATE及3 SKIPPED），不能把140或119无状态task行冒充action数。所有原required gate实际执行；pipeline Gradle0/tee0/DEXscan1。先备份166生成文件及旧APK，只清12个已知generated class/test/APK目录，保留缓存与578 MNN对象；不是全native clean或空缓存复现。

core34/runtime1共35 JUnit零failure/error/skip，原host/ABI/latch/生产PartRecovery和model3mutants、ActivityWindow82checks/7可编译mutants、capture12phase、真实module compile边界、JNI生成头/实际符号、native配置/provenance/ELF16KiB与包checker均通过。本次生产Lint两份fresh XML均0Error/Fatal；App17/runtime10同源warning继续明确defer，未baseline/抑制/关error。13 actual identity gate及8consumer各66工件/171边通过。full内新独立fixture实际完成工件/边及共享validator files缺/多/替换拒绝、marker恢复、默认AGP Lint0→唯一NewApi API33/min29 Error1→原bytes恢复0，保存本次启动driverSHA，补足旧B2历史launchSHA局限（不改旧历史）。实际checksum原0→唯一AGP目标1→恢复0，fresh HTML expected全零/actual与cacheSHA精确；非网络错误算红。

现signedAPK由既有checker真实通过，路径 `android/app/build/outputs/apk/debug/app-debug.apk`，5216237 bytes，SHA256 `3fe42d623e8f9b60e7d34fd63f432de2aa780520395fc8aeeb5bbbc1ca32df10`。0.6-debug/code6/min29/target35/arm64，唯一RECORD_AUDIO、原debug/组件/签名身份保持。包及生成报告/195build/80native输入与批准权限修复freeze exact；native仍d5bacffc…a416，578对象SHA全保持，仅JNI重新编译/增量最终链接。632旧证据SHA保持，旧blocked快照不冒current。最终文档/plan/证据分域freeze见 `.work/p1-full/final-input-freeze.json`，仓库仅非敏感摘要/输入和产物hash/JUnit清单。

5秒有界86采样观察最多4相关JVM，同时JVM RSS和最大3125124KiB（约2.980GiB）、相关树3155308KiB；host MemTotal16293168KiB，采样MemAvailable最低9748416KiB。RSS共享页可重复计，短生命周期/未见detached进程可能漏，不是PSS/全机峰值；no-daemon不等无额外JVM。单worker/JVM1536m、JUnit512m、Kotlininprocess/native并发2，fixture768m独立Lint heap策略保持，无并行第二Gradle。

本leaf未stage/commit/push；父消费后由reviewagent另授安全清单审与限定提交，成功前不宣称可验证APK已交付。已接受审查为用户指定同模型fresh上下文隔离只读、非跨家族独立，非本leaf重跑。设备4K/16K、麦克风、IME/SAF/JNI运行、模型权重计算、远端CI全部not run；不关M4。

## llm-asr-mfe picker 私有 notice targeted

本批以真实完整 `LogsActivity` 对测试侧 Android 平台/AppGraph 装配/ActivityWindow fakes 的 JVM consumer 回归锁定启动失败→真实 Refresh/render 覆盖原因；不复制生产 begin/render，也不新增产品可见性/DI/API。正式 adapter 默认运行保护组及 render-priority/retry-clear/pause-clear 三个可编译行为 mutants 与恢复正例，经 host 脚本有界接入后续 full；fast 仅运行增强的完整 LogExportTest 等既有 JUnit，不冒称包含此 adapter。

```bash
bash scripts/nix-env.sh apk --cache-only python3 -B tests/logs_activity_picker_test.py
bash scripts/nix-env.sh apk --cache-only python3 -O tests/logs_activity_picker_test.py
bash scripts/nix-env.sh apk --cache-only bash scripts/verify-local.sh fast --offline --rerun-tasks
bash scripts/nix-env.sh apk --cache-only bash scripts/verify-local.sh format --offline
```

old/fixed 隔离重放可用 `--activity-source` 与全新 `--evidence-dir`，保持正式 test SHA 不变、主树不回退，记录精确 source/工具/compile/run exit。只有旧源 fresh compile0 且具体 `picker-unavailable reason must survive foreground refresh` 外部 AssertionError1 算目标红；编译/超时/缺 cache 不算。worker 使用永不运行的独立队列，provider 输出仅内存流、无测试线程/活 IO；正常 pause/deferred/resume 和 destroy/recreate 仍走真实 Page/Controller。

R1 后 adapter 的所有编译/Java/工具身份子进程使用 Linux/Nix 本地 owned-session runner（标准库 `/proc` PID-start、pidfd 信号、当前进程 child-subreaper）；不以只杀直接 Bash 或 killpg 单组代替后代退出。嵌套 timeout 新进程组仍受本 session 跟踪，超时/中断有界 TERM→KILL→wait/reap，保存部分 stdout/stderr、实际 exit/原因与确认结果；未确认退出则保留生成目录及证据、拒删/失败，不把活输出标为 closed SHA。主异常/KeyboardInterrupt 保留；可捕获 SIGTERM 同走中断收尾。即使退出已确认，失败默认工作目录也保留诊断供消费，只有正常成功目录自动删除。受控工具须不恶意脱离 session；不是任意逃逸进程沙箱。默认正式 adapter 另执行轻量合成 TERM 抵抗、父先退后代持输出、注入中断、拒删及恢复清理保护，普通/-O 相同路径；不真实阻塞编译器。旧成功证据保历史，新最终测试身份重放及 R1 证据位于 `.work/mfe-picker-r1-fix/`。

当批真实执行与复杂度证据见[状态](../reports/runtime-logs-picker/status.md)及 ignored `.work/mfe-picker-build/`。本阶段 full/APK 覆盖/提交另授，旧 APK 仅上批身份；所有 Android runner、系统 picker/SAF/Binder/grant/真实生命周期、设备/ADB/模拟器/麦克风/私人文件/模型均 not run，host fakes 不替代设备验收。保留原 gate/签名/权限，不下载补绿。

## 执行冻结辅助工具边界

ignored freeze-a.py仅读真实collector库存span和native input_hashes span，经已人工审完整源码行片段SHA匹配后才compile/exec；任何片段变化须先审批准新身份，不能自动rehash凑通过。此处不是通用AST安全解释器或future unknown code sandbox。新freeze独立build/review/external及generator/tests身份，旧179/13/A-v2历史保留。临时tree新增script/native/source、缺source-lock及unknown源码片段有真实拒绝测试，未知片段不执行；不在main生产源码取红。

## x4a 悬浮窗口/UI记忆定向验证（候选17，非APK交付）

`tests/ime_floating_contract_test.py` 默认完整正例、可编译目标负例及字节恢复覆盖双轴实际父约束、进入时隐藏旧 dock、同尺寸 onLayout/RTL物理原点、content实际尺寸与触摸交集、左右锚定resize、取消/陈旧pointer、临时停靠和UI元数据恢复。`--green-only` 只用于开发checkpoint，不能替代默认完整矩阵；既有4200秒总预算/270秒compile/45秒JVM与heap不放宽。普通/-O均必须使用全新 `--evidence-dir`。UI21旧负例和导航旧负例保留；导航新增冷启动/已有任务齿轮入口到真实IME_SETTINGS，普通HOME/保存恢复不变。

新 Service+独立fake store恢复及非法/非有限/越界UI记录、写入异常仅证明host工程控制流，不证明Android SharedPreferences落盘耐久或真实进程/系统生命周期。SDK35使用现有 `compile-android-java.sh` 全源码编译，不启动Gradle preBuild/native；cccc/knots需同工具同范围base/candidate。fresh review之后才另授严格离线full/native/三包/签名/input绑定和安全本地提交；本节不据旧16 APK或targeted声明新APK可验证。设备、麦克风、模型、私人输入、真实触摸透传/TalkBack均NOT RUN。

## 两条mixed compiler caller的生命周期边界（ap5 batch R1/R2）

`PartRecoveryTest`和`model_review_mutation_test.py`的新混编调用使用窄`tests/mixed_compiler_lifecycle.py` adapter，只读复用既有picker owned-session/pidfd/subreaper机制，不改共享compiler或enum/picker runner。受控Linux/Nix普通工具后代即使由GNU timeout建立其他PGID，仍在owned session内跟踪、TERM→KILL有界wait/reap确认；不是恶意setsid逃逸沙箱。

Java在启动监督前保输入与实际classpath依赖目录reservation，InterruptedException写取消请求并等待监督finally，父退出/TERM的pipe EOF也触发收口；不kill直接bash冒后代终态。Part原cleanup独立Python已移除，固定work由当前Java线程检查租约标记并walkFileTree同步NOFOLLOW删除，遍历/删除与重建前检查interrupt；同work在**任何FileChannel.open之前**以当前测试JVM内小型线程安全集合做normalized absolute身份非阻塞准入，再持work旁文件锁覆盖cleanup到整个本轮复编/运行；finally先释放跨JVM锁并完整关闭channel，最后才释放JVM准入。T2同JVM拒绝不另open/close同inode fd，避免固定Linux/JDK传统fcntl进程锁被失败第二channel的close释放。JUnit中断若同步FS仍阻塞，下一次同/跨JVM准入不能与该Java线程并发重用。锁文件本身不删，避免unlink后双锁inode竞态；不承诺任意慢FS本身可中断或硬截止。Python model caller的SIGTERM/HUP/INT转换owned检查点，普通wrapper先退出不代表session停止。未确认时保输入/依赖目录/输出和marker，日志不伪装closed SHA；host EXIT通过safe-remove遇lease拒删，后续Part固定目录重用/model依赖准入也拒绝。恢复只在独立确认实际退出后显式处置保留标记，不自动凭marker年龄删活目录。

正常预算：Part每子调用20秒、监督25秒及取消收尾5秒，原JUnit45秒不放宽；model每compile15秒/run5秒，三组含各阶段最多3.25秒停止预算共79.5秒，保原host90秒。外层到期不是提前释放依赖许可；确认不了就保留并失败，不以延长timeout替生命周期治理。

```bash
bash scripts/nix-env.sh apk --cache-only python3 -B tests/mixed_compiler_lifecycle_test.py
bash scripts/nix-env.sh apk --cache-only python3 -O tests/mixed_compiler_lifecycle_test.py
```

该driver以实际两caller和实际未改wrapper接受控fake编译器，目标为不同PGID/TERM抵抗后代、父先退、Java中断/父TERM、Python中断/SIGTERM、外90秒GNU机制缩时、未确认保留/下一次拒删和实际退出后恢复。**fixedPart原观测是Java退出后再boundedwaitworker，证明有界观察后/emergency前停止，不证明caller返回前停止；TERM→EOF允许短暂异步收尾，安全依赖reservation拒重用/拒删。** cleanup定向模式`--cleanup-only`实际当前线程阻塞/中断时验证同work锁拒并发、恢复interrupt后不重建、symlink不跟随、retainedlease拒重用；`--legacy-cleanup-red`仅获准隔离旧入口故障重放。`--lock-only`进一步执行实际T1已中断但仍blocked→T2同JVM拒绝完整返回→C独立JVM仍拒且old-input不变→T1退出后同/跨JVM恢复，`--legacy-lock-red`仅获准旧channel方案三方故障重放；不能以原T1/T2双线程green提升为跨JVM证据。它不运行模型或设备；deadline缩时不冒真实等待20/90秒。旧caller目标红必须外部观测存活事实先落盘，再由紧急finally回收合成进程，编译/工具/普通timeout失败不算目标红。原PartRecovery预算顺序生产mutant和model三个compiled语义mutants仍由host/fast必要入口实跑。

C1证据更正：旧batch复杂度compare.json0字节、无独立exit/stderr，旧“实际exit2”无法证实。两collect0及路径语言scopeunknown事实仍在；另授的一次新compare保存原输入/comparatorSHA、新时间/argv/exit2/完整stderr，不追溯替代旧终态，不改旧freeze或基线。

## oms 悬浮测量接缝（HOST 模型，不等于设备验收）

`tests/ime_floating_contract_test.py` 直接编译真实 Service/window/geometry，触发切换→父 MeasureSpec→测量/布局→底部手柄原始坐标拖动→真实 insets。共享 fixture 的 measured/laid-out 分离为 opt-in，默认旧使用者语义不变；此模型仅明确测量先于布局，不冒完整 Android traversal/OEM oracle。首遍必须到当前窗口安全底部，后续测量稳定；父约束半屏时禁止扩大到物理全屏。保持原十个可编译行为 mutants/restores，再加入旧 decor 高度复活的精确下半屏负例；编译错误不是行为红。

```bash
bash scripts/nix-env.sh apk --cache-only python3 -B tests/ime_floating_contract_test.py --evidence-dir NEW_ORDINARY_DIR
bash scripts/nix-env.sh apk --cache-only python3 -O tests/ime_floating_contract_test.py --evidence-dir NEW_OPTIMIZED_DIR
```

两模式均须全新目录，外层4200秒、每compile270秒/JVM45秒及原heap不放宽；沿用 owned-session/reap/lease，未确认退出不得还原/清理输入。配套同源UI完整负例、默认fake消费者与SDK35全源码compile另外绑定当前输入；它们仍不是Gradle/full/APK或设备证明。旧decor600/本次parent1200→stage600的模型源码缺陷与实际手机根因分开，真实系统父约束/IME窗口/adjustResize/触摸/TalkBack/runner均NOT RUN。版本/pins/full/新APK/安全提交仍为后续独立gate，不得用旧15APK替当前修复验证。

## 未覆盖/授权边界

上述P1-A历史slice未覆盖P1-B；当前新增P1-B本地测试工程范围见本文2B章节及reports/android-test-p1/status.md。P1-C策略ADR、远端CI配置、release/R8/新签名、模型性能和设备运行仍不在本slice。若宿主工具或Lint缺缓存，保留入口代码及可验证检查点，报告所缺准备输入，由父决定后续授权；不交旧APK、不称本轮全部完成或M4关闭。

## M5 SAF open 后续编译工程（2026-10-15）

上述12方法/full/待提交文字为P1-B历史冻结快照，P1-B实际已提交`add5d2c`，不回写旧结果。本批在原suite增加`testSafImportOpenFailureThenRetryPreservesHistory`与`testSafImportCancellationWaitsForOpen`，正式checker精确14个public concrete `()V`方法；原7个JVM名单/行为不变。当次结果另见[状态](../reports/android-test-m5-saf-open/status.md)与[构建证据](../reports/android-test-m5-saf-open/build.md)，不继承旧输入SHA/数量或旧full结论。

新增仪器方法直接构造生产`SafModelSource`→`ModelRepository`→`ModelManagementController`、真实owner/control/state/readiness。provider实际是同进程`ContentProvider`，使用`ContentResolver.wrap`；只读自有target cache UUID/source内3字节合成文件，repository另目录，实算SHA。覆盖候选为open拒绝的安全失败/inspect保留历史/同controller重试，以及open阻塞取消必须等worker终态才释放owner。所有新增断言在外部测试线程，worker错误带出，有界latch/join和失败finally清理；cursor/PFD计数不冒InputStream关闭故障证据。不改生产装配、Graph、manifest、依赖或权限。

本批只批准普通/-O checker/input回归及统一`android-test-build --offline --rerun-tasks`、`format --offline`，外层固定Nix cache-only。checker负例经同生产DEX解析与三包策略逐名拒绝新增方法遗漏/重复/非public-concrete-()V形状，合法14库存通过；不是设备runner发现。新增SAF断言的Android运行red/green、runner发现/执行、Binder/grant/系统DocumentsProvider/真实生命周期仍全部**not run**，无自制Android runtime替代。本阶段不full/prepare/download/设备/提交；父接受targeted后安排fresh只读审、必要完整验证及另阶段安全本地提交，不能据本页宣称本轮APK已交付或M5关闭。

## M5 SAF open 本轮正式full最新状态（2026-10-15）

前述targeted/未full文字为当时历史。本轮R1 fresh同sol上下文隔离定点CLOSED经父接受后，唯一cache-only strict/offline统一full真实exit0：174 actions全部executed，原35+新7 JVM零failure/error/skip，14仪器方法仅编译/全DEX；当次209build/10module80native/current/三包与独立产品receipt绑定。生产app/runtime Lint Error/Fatal0，warnings分类defer，host Lint未执行（identity resolve不是执行）；fixture五阶段0/1/0/1/0、真实NewApi及checksum目标拒绝恢复、原host/ABI/mutants/module/JNI/native/签名权限资产gate均实际执行。详细新[full报告](../reports/android-test-m5-saf-open/full.md)与[状态](../reports/android-test-m5-saf-open/status.md)，旧P1A/P1B与targeted/R1报告字节不回写。

578 MNN对象缓存保持，仅JNI复编/增量链接，非全native clean或hermetic。新增SAF行为Android red/green、14方法runner发现/执行/sentinel、系统SAF/Binder/grant/真实生命周期、JNI-device/4K16K/mic/private/模型计算下载/远端CI/release/R8均not run；同sol fresh为上下文隔离非跨家族。当前未安全本地提交，不宣称本轮APK交付或整个M5关闭；父消费封口后另派reviewagent清单安全审及限定本地提交。


## Kotlin→Java 首批：RecordingControl 与 RequestContext（llm-asr-2a7）

本批方向与旧 Java→Kotlin 历史批次相反，不回退历史、不移除 Kotlin 工具链/stdlib/Gradle DSL。仅两个生产 owner 从 Kotlin 改为 Java；生产总数仍63，45Kt+18Java，不代表全部迁移完成。当前状态见 [首批报告](../reports/kotlin-to-java-p1/status.md)。

迁移前必须用同一增强 `tests/KotlinMigrationTest.java` 对原 Kotlin fresh compile0/run0，并冻结 caller SHA；迁移后保持九个 public final synchronized receiver 方法、原 start/null/Throwable/state 顺序以及 RequestContext 直接字段/nullable/构造 ABI。原基线实测 eligible null 为 NPE/null message/null cause/0suppressed；Java 显式保留，语言来源的 Metadata/debug 差异不扩大为可达 API 差异。

新增 `tests/kotlin_to_java_contract_test.py --baseline --evidence-dir NEW_DIR` 仅用于迁移前；正式 host 在当前 fresh classes 上接入 `--contracts CP --evidence-dir NEW_DIR` ordinary/-O 两次，每次4200秒，四个生产 mutant 各 green/compile0+精确 named assertion1/restored0（共12route）。复用现有 owned 生命周期与依赖 lease，未确认退出保留输入。其余原 host 命令、预算、JNI/native/签名/权限/完整 full gate 不变。

`gradle/baseline-inputs.json` 仅交换两源 path/SHA；staging 测试真实拒绝 Java omission/drift 与旧 Kotlin 复活 duplicate；共享 collector 增加 Kotlin→Java 的 reciprocal exact inventory/SHA fixture。捕获测试仅将 RecordingControl 依赖改为唯一 Java/Kotlin owner，仍执行原12fake-media阶段，不等同麦克风设备验收。复杂度仅在获准独立有限源码副本中逐fileadd并建立真实分析snapshot HEAD，不动主index；新增Java/driver必须纳入，语言覆盖变化保留FAIL-UNKNOWN与人工映射。

本 targeted 阶段不执行 full/主assemble/D8/sign、不覆写三APK/正式receipt、不提交产品或报告APK可验证。后续须 fresh上下文隔离审查、单次完整验证、输入身份绑定及两阶段安全本地提交。Android runner/设备/native模型运行保持not run。


## MNN backend lz8 source-stage 验证

R1 required-ON policy：本项目 patched tree 省略/OFF 必须 CMake 在受影响 targets 前明确拒绝；显式 ON 才按 GNU/Clang CXX exception profile 配置。closure driver 从实际 patch 提取同一 policy 条款，在独占 scratch standalone configure 真实验证 omitted/OFF 目标诊断、ON configure0 和 CXX flags 顺序；此许可不等于 vendor configure/build，原归档与旧 roots 不改。普通/-O 不把 compile error 冒运行红。

CPU 默认驻留；OpenCL 显式探测/实际主运行时检查/销毁后仅 PREPARED 配方，请求重新加载。共享设置 worker 准入后释放→durable commit 确认→发布。保存失败可已改变 prefs 内存/待写磁盘，进入独立 persistence-uncertain 状态，禁止执行；明确选择（包括同一已发布后端）在 worker 读取后确认重写成功才恢复，内存重读或重启不证明回滚。七个 JNI 方法保原四个，新增 prepareBackendNative/executionReportNative/enginePoisonedNative。

定向入口：固定 `bash scripts/nix-env.sh apk --cache-only python3 -B tests/backend_selection_contract_test.py --evidence-dir NEW_DIR`，另跑 -O；native_backend_isolation_test.py/native_backend_closure_test.py 同样全新 evidence-dir。前者实际生产 terminal decision 与同一 OpenCL drain routine 的受控端口，非 Llm/driver；后者精确库存 validator 合成负例。现有 owned-session/lease、compile180s/run30s 原预算不放宽。R1–R5 新 probe 区分 `-fno-exceptions` 的预期编译失败（仅策略必要性，不算行为红）与 `-fno-exceptions -fexceptions` 可编译后的 cache/quarantine/private-queue 精确运行红和恢复；真实所有 TU/manager/Llm ABI 与析构仍待 native gate。完整 configured inventory 与有序 linked 子集、18类策略破坏、root catalog 后端/修订/cache、实际 Graph checked-call 的 poison/query/report 路径单独记录，不能以端口替代 driver。source-lock/库存/native SHA 采纳、MNN 编译/full/APK/fresh 审查/提交另 gate；DRAFT 库存必须拒绝 link，不能猜对象数。

未确认完成时完整图 quarantine，sticky native/JVM poison 在 worker finally 前发布；无转写/自动 CPU fallback。真正 driver/join 不返回仍实际 busy，不造超时释放。全部引擎/模型/后端/捕获重试拒绝；完整进程重启后选 CPU，界面重建无效。host 不证明 GPU/设备/性能/质量。

### 首批 driver 恢复安全续接边界

`tests/kotlin_to_java_contract_test.py` 对每个 child 先记录全新 ledger 路径，恢复 mutant 前同时核共享 source/dependency guard 与全部本次 attempted ledger 的 `owned_exited is True` / `root_reaped is True`。缺记录、坏 JSON 或未确认退出保留 mutant/source/tree/lease、拒绝重用；原异常对象继续传播并附恢复拒绝说明。已确认退出的工程错误可以安全恢复，但不算目标 red。普通/-O 故障证据由独占 ignored harness 调用实际 suite，控制 fake compile/Java 输出及 bounded real synthetic child，未知 record 在真实 child 已退出后注入；不冒真实失控编译器证明。其正常 fake 路线输出也不作真实产品 mutant 证据，真实四 mutant 双模式另有编译/owner/precise-red/restore记录。外层监督不重复占有内层 dependency lease，不绕 guard。旧失败/raw、原 host 已正常删除的 classpath 及另授同源窄重建均独立记录，不回填历史receipt或重跑成功整链。
