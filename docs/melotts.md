# MeloTTS 离线朗读

任务 `llm-asr-3iv`，选包修复 `llm-asr-2sc`，独立朗读与系统 TTS 客户端 `llm-asr-070`，基准停顿与系统 TTS 引擎 `llm-asr-ujc`（v36）。本页记录资产协议与接入边界；设备验收仍以对应批次证据为准。

## 固定模型包

首版只选中英单音色 MeloTTS MNN FP16 **权重存储**，与[实测](research/cosyvoice-offline-tts-feasibility.md)同源。原始模型包是官方 sherpa-onnx `vits-melo-tts-zh_en.tar.bz2` release asset `203769960`，原始 ONNX SHA-256 `bf30582eb1b012250a35b1a4a80e7dfbcf8485e7bb9de0d95efbbeef0e4ad86d`；MNNConvert 3.6.1 转换后的 `model.mnn` 为 85,829,760 字节，SHA-256 `b51a8c3337230e8590db57ce8dc7ddcd4e76bdb4b14701e9da36c7963912a392`。保留原包的 MyShell.ai MIT 许可；第三方词表/字典/前端与原生代码的 NOTICE 闭包在正式引入前另核。

已有校验通过的本地研究资产可用以下无网工具封装。命令拒绝覆盖已有结果；不下载、不重新量化、不把权重加入 APK 或 Git。

```sh
python3 -B model-tools/pack_melotts.py \
  --model .work/gv4-tts/melo-convert-01/mnn-fp16.mnn \
  --assets .work/gv4-tts/melo-prep-v2/assets \
  --output .work/melotts-zh-en-fp16.melotts
```

`.melotts` 是固定字节串而不是 ZIP 或用户配置：魔数 `LLMASR-MELO-V1` 加 LF，之后按 `MeloModelStore` 的固定顺序串联 11 个文件，不含用户可控制的名称、路径、长度、压缩、链接或配置。每项必须满足 APK 源码固定的大小与 SHA-256，末尾不许附加字节。复制及核验使用有界缓冲；提供方流关闭成功、校验完成并通过发布仲裁后，才在 App 私有目录原子发布。取消若先于发布准入则不安装；下一次安装会回收唯一受管残片，绝不追随字典链接。文件提供方的打开、读取或关闭卡住时只占安装线程，ASR/IME 工作线程不受阻；仍运行的安装线程不会被提前释放。锁屏/交互状态检查也不持有安装仲裁锁；离页会撤销独立令牌，安装线程不保留 Activity。不涉及 ASR 的固定 ZIP 或模型管理策略。

首个本机输出为 104,391,473 字节，SHA-256 `cb733dce2c54e21de9bb6576c4c8b58a69d28c71a13fee3bab1d54c8aa8d723a`。JVM 导入实测通过：完整包可导入并重新校验；拒绝取消、坏魔数、尾随字节、同大小坏哈希、单文件或安装目录符号链接及覆盖安装。该测试不调用 Android 文件选择器。

## v34 选包与安装反馈修复（设备待验证）

v33 用户反馈选包后仍未安装、未看见校验文字；手机 provider、SDK 和原提示未知。主机实际 `MainActivity → MeloUi` 路径已复现：旧实现静默拒绝所有非空 ClipData，`data` 单 URI 可入队，同 URI 的 `data + single ClipData` 和 clip-only 均不入队。v34 仅接受一个 `content` URI（data、单 clip 或两者编码完全一致）；多项、冲突、文本/嵌套 Intent、非 content 和畸形结果拒绝并在恢复前台后给固定提示。取消无误报，离页/新 Intent/重建/迟到结果仍撤销，request id 高水位不复用，不获取持久授权或添加权限。

另一确定的平台兼容缺口在读包之前：AOSP [API29 libcore](https://android.googlesource.com/platform/libcore/+/refs/tags/android-10.0.0_r47/ojluni/src/main/java/sun/nio/fs/LinuxFileSystemProvider.java) 与 [API35 libcore](https://android.googlesource.com/platform/libcore/+/refs/tags/android-15.0.0_r1/ojluni/src/main/java/sun/nio/fs/LinuxFileSystemProvider.java) 的 `getFileStore(UnixPath)` 因 SELinux 信息不可用明确抛 `SecurityException`，并非本次实际证明的 `UnsupportedOperationException`。旧主机系统不触发此 Android 差异；synthetic denial 回归在真实 Store/Import 路径复现零 provider open、未安装终态。改为私有目录 `File.usableSpace`（[API29 File 实现](https://android.googlesource.com/platform/libcore/+/refs/tags/android-10.0.0_r47/ojluni/src/main/java/java/io/File.java)，项目 ASR 同样使用此 API）；空间不足/不可确定仍 fail closed，不跳过预检。

导入入队即通知「正在校验并安装」，终态再次通知。空间不足、本地 staging/私有路径不可用、包校验不符、提供方不可读使用受控枚举固定文案；不安全的 staging 文件或链接在读包前拒绝并提示私有存储问题，不误称包校验失败；未知存储/平台失败保留笼统提示，不显示 exception、路径或 URI，不记录私人内容，不重复打开读取。完整字节哈希、关闭后发布、取消和原子改名不变。快速失败可能直接显示终态而非肉眼可见进度，不能用未见进度证明根本未入队。维护入口：`tests/melo_picker_contract_test.py`（实际 Activity、主机平台替身）、`tests/melo_kotlin_contract_test.py --pack dist/melotts-zh-en-fp16.melotts`（只允许已锁定公开 pack；不联网）。这些不是 Android Binder/grant、设备或真实朗读验收。

## 前端源码与工程复现

构建不联网。在已有并通过 `prepare-native-sources.py --check` 的 MNN source root 上，单独运行 `python3 -B scripts/prepare-melo-sources.py --cache <固定归档目录> --mnn-sources .work/clq-native/sources --output .work/melo-sources-v2`。仅承认 `native/tts/source-lock.json` 中的确切公开归档和派生树指纹；不得复制研究编译产物替代 prepare。生成 528 个普通源码和许可文件；CMake 只编译列出的 17 个对象（含 JNI 和声学入口），不运行上游 CMake，也不引入其他 Sherpa-MNN 功能或第二份 `.so`。原 ASR/MNN 对象门槛不变，MeloTTS 对象与源码另绑定至最终 native 报告。许可证和 NOTICE 收录在 `android/app/assets/MELOTTS-FRONTEND-NOTICES.txt`；模型包另带原模型 MIT。最终 ELF 源码归因和正式审查待完成。

## Kotlin 与 JNI 来源

新增 JVM 产品与主机测试实现均为 Kotlin。六个 Melo owner 保持原类名；App 层的 `MeloUi.kt` 负责按钮、有限 picker ticket、保存高水位和撤销令牌，`ActivityRefresh.kt` 将 TXT 轮询与终态通知使用不同回调身份。原 `MainActivity.java` 已删除，由相同 package/class 的 `MainActivity.kt` 保持 Manifest 入口与原生命周期、路由和公开 ABI。相对实施基点不新增或修改 Java 源；新导航接线与测试入口也在 Kotlin fixture，不藏在 Python 的 Java 字符串中。`JniMeloSynthesis.kt` 仍归 `asr-runtime`，其余 Melo owner 归 App；公用 coordinator 与 IME 不引入 TTS 依赖。

v36 的 `JniMeloSynthesis` 通过 `@JvmStatic external` 使用 `private static native generateNative(byte[], byte[], int, boolean, BooleanSupplier): short[]`，新增明确的基准停顿毫秒整数；13 个 JNI 符号名不变，只有该Melo descriptor增加停顿整数`I`和有界provider profile `Z`，原 ASR ABI 不变。精确 descriptor、生成头、实际对象及独立当前源重编译门同时维护，不接受旧 ABI 或同 ABI 旧实现。原 ASR 继续 `javac -h`；Melo 由 `scripts/melo_kotlin_compilation.py` 在受控 Kotlin 2.0.21 / JDK17 工具和最小环境中将当前 canonical 源编译成 Java 8 class，保留实际命令终态。`scripts/generate-melo-jni-header.py` 先独立重编译当前源/工具，逐字节核对两个 standalone class，再对实际 `javap -p -s` 的 owner、static/native 形状和 descriptor 严格校验，生成 canonical C 头及绑定回执。C++ 强制包含该头；link 对象绑定与最终 native verifier 均再次独立 replay，并将编译/头回执关联到实际对象与 link provenance。不能通过把同 ABI 旧 class 换进来再更新摘要冒充当前源；负例实际编译旧 body、保持相同 ABI 后验证拒绝。AGP 和 standalone 编译器产出的 class 不要求 raw 字节相同，但必须有相同精确 native owner/ABI。没有新增长期 Java 镜像；旧 Java 候选的编译/审查回执不能替代当前 Kotlin 来源证据。

### 同一 native build-root 重试

受控编译的 `melo-kotlin-compilation/` 不是可复用 class 缓存。`build-native-artifact.sh` 实际持有原 `.artifact-build.lock` 的独占锁后，先调用受控工具的 `--prepare-only --lock-fd 9`，只退役该编译目录及紧邻 `jni-check/`；两个精确路径先递归 `lstat` 核查，发现 symlink/特殊文件即拒绝，不跟随、不删除。旧成功、编译失败或后续 native 失败留下的源码/class/header/stdout/stderr/receipt 一并移到 build-root 内 `.melo-kotlin-history/<独占新ID>/`，记录原路径和逐文件摘要，不覆盖旧归档；再由 ASR/JNI 当前源重新生成，`--compile-only` 不允许残留编译目录或旧 Melo class 冒充新编译。

`native_build_lease.py` 为 builder、header/link replay、standalone native verifier 和 APK/native 报告绑定共用同一 `.artifact-build.lock` 协议。内部调用必须验证继承 FD 与原锁 inode、实际 FLOCK WRITE 状态，不递归另开同锁；无继承 FD 的独立 verifier 取得同一独占锁后才读取、复编或写回执。APK 路径从 native verifier 到读取 link evidence、复制 native 回执和写 APK 绑定报告全程持有同一代 lease，不能中途混代。无效继承 FD 不 fallback 到新锁。

受控工具不凭锁文件存在推断有权处置：验证继承 FD 与原锁 inode、实际 FLOCK WRITE 状态一致。真实 header、link 和 verifier 的 Kotlin 独立 replay 编译子进程也继承经验证的同一锁 FD；lease 退出仅 close、不显式 LOCK_UN，祖先被结束后仍运行的真实编译器继续保护所读代。回归会控制真实 header Kotlin JVM、结束祖先、确认归档竞争拒绝，待实际编译结束后再正常进入第二代，不以合成 reader 代替此证据。编译子进程继承同一锁 FD；父失去控制而读者仍活跃时，新入口不能取得原构建锁，不会覆盖其输入。直接无锁调用、symlink 与 stale compile-only 路径均为拒绝；普通/优化模式回归覆盖同一受控 build-root 连续两次真实编译、实际编译失败残片的归档恢复和仍持锁 reader 的竞争拒绝。重试不跳 canonical source/header/replay/ABI 检查，也不授权更新 native ELF pin 或复用历史对象作为本次证据。

## v36 基准停顿与 Android 文字转语音引擎（设备待验证）

设置→TTS 的 Melo 基准停顿默认 100 ms，可选 0–200 ms、步长 25 ms。仅将整数偏好写入 `melo-tts/pause-ms`；写失败不声称成功，无请求文字或音频落盘。每次合成开始读取一次；应用内 Melo 与 provider 使用同一个轻量 `MeloRuntime`、私有 `MeloModelStore` 与共享任务队列。恢复默认是持久化写回 100。界面显示实际倍率：逗号/顿号及英文逗号 ×1.5，分号/冒号及 ASCII 对应 ×2.5，句末 `. ! ? 。！？`、省略号 `…`/连续点、换行 ×4。连续标点与空格只取最大一次；不在开头、结尾或不可读/OOV 段插入额外静音。`3.14`、`1,000`、`12:30` 保留给真实归一化前端，不因内部 ASCII 分隔拆开。44100 Hz PCM 帧数按正有理数 `floor((baseMs * multiplierHalves * 44100 + 1000) / 2000)`，最近整帧、正好半帧向上；25 ms 逗号为 1654 帧、分号为 2756 帧。设置文案的毫秒值是目标静音时长，实际还含模型自然停顿。

0 走原整段 date/number FST→lexicon→acoustic 路径，不引入重新分句；非零在原文字标点定位后使用同一组已加载的 FST、lexicon 与 acoustic 实例，整次只校验/加载模型一次。原因是现有 lexicon 并不为所有标点返回可定位的 phone span，不能把现有句子数当作原文边界。新增静音和原声音频共同计入 30 秒上限；取消检查覆盖前端分段、声学调用之间及交付，正在运行的 MNN 调用仍要等真实退出。固定模型包、安装协议和文件清单不变。

`MeloTextToSpeechService` 仅导出标准 `android.intent.action.TTS_SERVICE` action、`android.intent.category.DEFAULT` 与 `android.speech.tts`→空 `tts-engine` XML 元数据。没有虚构的 `BIND_TEXT_SERVICE` 权限、新用途权限、独立进程、额外公开 Activity、网络、麦克风、常驻或自动修改默认引擎。用户需先在既有模型页安装固定包，再在 Android 的文字转语音设置手动选择「MeloTTS · 离线朗读」。不实现 RecognitionService。服务初始化不启动 AppGraph、ASR、日志或历史模块。

当前仅公布一个 `zh-CN` 简体中文单音色（固定模型可中英混读，不宣称独立英语 locale 或其他中文地区/方言）。缺包为 `LANG_MISSING_DATA`、无 voices；支持的 ISO3 输入为 `zho`/`chi`、空国家或 `CHN`、空 variant；其他拒绝。加载/合成仍做完整固定字节校验。按 AOSP29/35，正常 rate/pitch 是100，但省略参数时框架会采用用户系统滑块。接受任何正整数参数，**Melo 始终以模型固定语速/音调生成，不应用这两个滑块，不声称调参生效**；0/负数非法。App自身系统客户端的 setSpeechRate/setPitch 行为与第三方引擎不变。坏字符、空白、未知voice、缺包、忙或毁坏安全失败，不回退/重试，不读转写结果。

App本地Melo保留原192 UTF-16单元/576 UTF-8字节、30秒上限，0停顿走原整段前端与24自然句子上限，不改变v35兼容。provider支持最多1024 UTF-16单元/3072 UTF-8字节、120秒完整PCM；不声称接受所有SDK4000上限的请求。该上限控制共享MNN工作时间和完整PCM内存（约10.6MB），不持有无界队列。声学输入优先在空格/自然标点/中文标量边界分段为不超过64 Unicode标量，不切ASCII连续词/数字（如3.14/1,000/12:30）；单个超长不可拆英文/数字run或规范化后单段>256音素明确失败，非成功截断。文字原始字节分段重接必须完全相同，人工分段不加静音；自然标点仍按同一停顿规则。一次provider请求只校验整个模型、初始化FST/lexicon/acoustic一次，整次有界PCM成功后才交付，不将排队/部分结果报成功。非零停顿App最多192phone spans/provider最多1024（并受输入/音素/PCM预算约束），不再因25个短分号句段触发错误的24句门槛。

本方合成实现不自行播放、不创建或选择文字/音频文件、不写历史；作为标准 `TextToSpeechService`，**继承完整框架Binder**，包括 `speak`、`playAudio`、`playSilence` 和调用方明确提供文件描述符的 `synthesizeToFileDescriptor`。action匹配仅为标准绑定入口/发现，不是调用方鉴权。Android框架可播放调用方音频/静音、将合成结果导出到该FD（callback.start亦可能写WAV头）；这是用户请求的标准引擎固有合同，不等于App自己保存文件，不通过重写/替代/隐藏Binder删减，也没有新增网络/文件用途权限。不能保证框架或调用方无额外副作用；本地模式原保障不变。本方仅在Android synthesis线程内同步回传原44100 Hz、单声道PCM16 little-endian。每块长度对齐 2 字节，至多 `getMaxBufferSize()`（本方另限 8192），不重采样。先发布当前请求令牌，再用**同一真实callback.start**早握手；固定AOSP29/35回调已停止时返回ERROR（旧client）或STOPPED（V2），任何非SUCCESS均在模型验包/ASR释放/native之前拒绝；不能用跨代sticky stop误杀下一条。无请求身份的framework `onStop()`只作无副作用提示，绝不撤销current、设置sticky状态或poison下一代；否则A的迟到停止会误杀B。策略B明确接受：已进入native的合成可能继续到本次有界工作结束/下次本请求真实callback操作，**不承诺立即停止native**；Android负责系统消音/停止播放。只有本次实际callback失败/已停与有确定实例身份的onDestroy能撤销本代，App本地Stop精确取消不变。共享worker做一次校验/合成，SDK线程交付PCM，任一start/audioAvailable非SUCCESS（包括legacy含糊的-1、Playback V2也可能返回的-1、V2 STOPPED=-2）立即停止本次交付并撤销其令牌；**已观察到框架拒绝后不再调用error或主动补done**，由框架结束。成功done返回失败或抛异常不重试、不追加error，最后可观察边界后的停止不作端到端成功保证。SDK交付完通知worker，**成功终态及同步方法返回前等本次worker实际释放的专属latch**，不用global awaitFree/忙等，连续QUEUE_ADD无需外部awaitFree。取消/销毁可立即撤销等待，但活跃native仍保有队列；生成等待上限120秒，超时不放行仍活着的worker。真实产品自身故障与框架拒绝分开：start前校验/忙/服务错误通知一次error并在尚未start/finished时补一次done；已成功start后的真实合成/实例销毁故障只error一次，交给固定AOSP `hasStarted && !hasFinished` fallback调用一次done，避免File回调error分支不设置mDone导致两次onError。公开hasFinished仅避免已完成回调的重复操作，不提供STOPPED查询或原子conditional-error。**系统停止和真实引擎故障同时发生时，通知顺序由平台决定**：error(void)仍可能在不可观察竞态中覆盖STOPPED；保留该已知限制，不保证平台全局单一终态，也不通过全面静默真实故障或假成功掩盖。应用不持有 callback 到 `onSynthesizeText` 返回后。

**本包自选处理**：App v35 系统客户端本来持有共享任务 lease；若 Android 恰把它路由到本 provider，服务对同 UID 请求明确失败，不递归/等待/重入。跨 UID 请求若共享 worker 忙也立即失败。App 系统失败文案提醒改选「MeloTTS · 离线」。这不是靠 ContextWrapper 认证引擎，不改变 Android 选择，也不自动劫持到本地。外部调用方仍自行负责其系统播放、权限与持久化；本服务只控制自身合成，不声称能约束 Android/其他 App 的后续处理或系统已有遥测。共享lease覆盖native与PCM交付；成功done在本代lease释放后调用，不代表 Android 音频队列已播完：`TextToSpeechService` 没有向引擎提供播放结束回调；不能以主机无并发合成测试宣称外部系统播放与之后 App 录音绝无重叠。App 内离线朗读仍按 AudioTrack 播放头持有原有 lease 到实际播放结束。

定向入口：`tests/melo_provider_contract_test.py`（实际 owner/service，SDK 形状 Kotlin 替身）、`tests/tts_provider_policy_test.py`（源码及 aapt 形状精确负例）、`tests/melo_pause_probe.cpp`（真实前端/声学 PCM timeline，固定公开缓存模型，无音频文件）。验包另要求APK含`res/xml/melo_tts_engine.xml`，解析resources的唯一包名/包ID与XML资源ID一致，完整目标资源块必须恰一个default文件配置，额外qualified/重复default/外包/乱序配置均拒绝，编译XML根为tts-engine；entry字节数/SHA、APK SHA、manifest/resources/engine解析报告SHA形成`melo-entry-binding.json`，并与两个新解析报告一起进入standalone/joint完整report binding。缺entry/外包/错ID/旧shape/报告漂移均拒绝，不放宽原IME/权限/cert/native检查。这些不能代替实际 SDK35 编译/Lint、fresh native pin 审查、完整 APK 验包或设备听感/Android 设置与 Binder/生命周期验收；各层是否运行以当批 receipt 为准。

## 接入边界

首页「朗读」为独立页面，不依赖 ASR 模型、录音、历史或转写结果。只使用手动输入或粘贴的文字；不自动保存、分享或朗读。文字仅在当前 Activity 的禁用状态保存/自动填充的 editor 内存中，重绘保留同一 editor，重建不恢复；Bundle 只保逻辑路由与既有 WAV 选择高水位，不含文字。转写页不再提供 TTS 控件。最多 192 个 UTF-16 单元（非所有 Unicode 字符都恰好占一个单元）；Melo 音频最多 30 秒。手动选择 MeloTTS 离线或 Android 系统 TTS，不在失败后切换引擎。

朗读页直接进入原共用设置和模型管理页。设置同页分 ASR/TTS；系统语速和音调（pitch，不是情感）各有 0.5/0.75/1/1.25/1.5/2 倍与恢复默认 1 操作，当前 Activity 内存保存，下次显式朗读分别实调并检查 `setSpeechRate` / `setPitch` 返回；失败不提交文字。Melo 不虚报调参，保留已验证离线参数。模型共页分别显示 ASR 与 TTS 文件/状态；首次 Melo 安装需手动选 `.melotts`，v34 已装私有 pack 直接复用、不覆盖重导，与 ASR 权重/证明/删除协议完全分离。原高水位、SAF 单 URI 资格、固定 hash、关闭后原子发布、取消与定向状态文案保持。

独立朗读页的系统 TTS 模式仍是 Android SDK `TextToSpeech` **client**，不提供第三方包身份选择或锁定；v36 另注册下节的 Melo provider，两者不能混为一条资源调用链。Android 管理实际引擎（可能不是默认引擎）；本应用只在 Melo 与 Android 系统两种模式之间手动选择，不在两者之间自动回退。固定 [AOSP29](https://android.googlesource.com/platform/frameworks/base/+/refs/tags/android-10.0.0_r47/core/java/android/speech/tts/TextToSpeech.java) 的直接 Context 绑定与 [AOSP35](https://android.googlesource.com/platform/frameworks/base/+/refs/tags/android-15.0.0_r1/core/java/android/speech/tts/TextToSpeech.java) 的系统管理 session 不同；后者公开构造器绕过 Context.bindService，故不再以 ContextWrapper 冒充精确引擎保证，不使用隐藏接口/反射/Binder。只接受非网络、非空有效且没有未安装/网络/未知能力位的 voice，中文优先、其次默认本地声线、再其他可用本地语言；setVoice 成功且回读一致、语速/音调/音频属性/焦点成功后先显示 READY 与实际声线。用户再点击「确认系统朗读」，同代请求才可发送文字。准备期间或 READY 后实际编辑、清空、再改回原文都会立即撤销本次准备及旧确认动作，不等异步重绘；必须对当前文字重新准备并明确确认。已赢得发送准入的请求仍如实视为已发送，取消不承诺撤回已交给系统的文字。没有本地声线或配置失败不发送，不下载、不安装、不改系统设置。SDK 连接/初始化/提交失败不重试或重放文字；公共 SDK 不能认证第三方引擎内部行为或重连的实际包身份。

系统模式在开始按钮之前明确显示：「文字会交给 Android 系统管理的语音引擎；引擎由 Android 选择，可能不是默认引擎。仅使用系统标记可离线的可用语音，无法保证第三方引擎本身从不联网。」声线准备也不发送实际文字，确认按钮与实际声线同屏。该客户端无新增权限、依赖或额外服务，保留 Android11+ 精确 TTS_SERVICE query；v36 仅增加下节标准 Melo 引擎导出面。

发送使用单调 Submission CAS：取消在 admission 前赢则零 speak；admission 已赢视为授权的一次发送，之后取消不能误报未发送。焦点回调只撤销并唤醒，不调用或等待 SDK；同一共享 worker 串行 init/configure/speak/stop/shutdown，阻塞调用真实返回前保留 owner，避免麦克风重叠。锁屏/后台/离页/手停撤销本代，utteranceId 过滤旧回调；停止未确认隔离新任务，独立朗读页直接显示共享协调器的完整重启提示并禁用/拒绝新开始，不读取 ASR 状态。系统同代同 utterance 的 onError 显示固定朗读失败，而不是用户主动停止；迟到或重复回调不覆盖已接受的合法终态。开始/确认动作绑定已渲染的引擎与意图世代，切换后旧回调（包括切回、跨页、前后台重入）无权发起。独立页渲染先于任何 ASR 录音/模型/转写 getter，不要求 ASR ready 或 Melo 模型；跨页录音保护仍保留。公共 SDK 不能把实际锁状态变化和 Binder 发送做硬件原子事务：以已接收取消和紧邻发送的环境检查作为工程准入，不宣称设备保证。SDK-fake、主机、真实 SDK/Lint 分层留证，不等于 Binder、第三方引擎离线保证或真机听感验收。

TTS 与 ASR/IME 共用一条进程任务队列以避免录音/播放重叠。仅 Melo 离线加载前检查整个私有模型闭包并真实卸载 ASR 驻留模型，后续 ASR 依原规则重载。离页、后台、锁屏、失去音频焦点时停播；未完成的推理不会被假装中断，迟到 PCM 丢弃，只有本次 JNI 和 `AudioTrack` 真正结束才释放任务所有权。播放以读取 `AudioTrack` 播放头到达末尾为完成，不以提交 PCM 数据为完成。朗读轨使用 `ALLOW_CAPTURE_BY_NONE` 明确禁止 Android 播放捕获，不写音频文件或记转写日志。生产 JNI 只接收完整校验返回的私有模型目录。

主机请求控制测试用实际 `TaskCoordinator` 加合成/播放替身，覆盖取消、迟到 PCM、拒绝重入与输入边界。维护入口另外编译无模型的 JNI exception-only stub：由 native 调用的 callback 证明实际进入两条 JNI 路径，分别核 JVM OOM 转安全 IOException 与 native IOException、FAILED/no PCM/worker release；缺库和错符号必须形成精确行为红，不可因捕获 LinkageError 假绿。以上不等同于真机音频焦点或 Android 生命周期验收。完整原生构建、源码/依赖及许可证归档、APK 和 ARM64 真机状态以正式验证为准。
