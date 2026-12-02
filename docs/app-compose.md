# 主 App Compose 界面（llm-asr-1d7）

`0.28-debug` 源码迁移范围是主 App 的用户界面，而不是整个 Android 工程迁 Kotlin。四个已登记 Activity 继续拥有各自的生命周期、窗口和平台入口；七个页面使用同一个 `AppScreen`、Material 3 亮／暗色 `MaterialTheme`、排版和纵向滚动布局。

| 页面 | Compose 内容 | 保留的平台／业务边界 |
| --- | --- | --- |
| 首页 | 模型概况、导航、说明、任务状态 | 原 HOME 根、App/IME 入口、返回与录音离开仲裁 |
| 转写 | 语言单选、录音与停止、可选中文本、复制/编辑/分享/TXT、状态 | 系统权限/SAF/分享；原 URI 票据、live eligibility、结果修订、独立 TXT lane；须严格执行的确认/编辑仍由平台 Dialog 管理 |
| 推理设置 | VAD 与 App 实时两个控制式 Switch、CPU/OpenCL 单选、状态 | AppGraph/共享 worker 管理保存；未确认关时安全 OFF，重试原意图；不启动录音或准备模型 |
| 输入法设置 | IME Switch、权限/启用/切换动作、隐私说明 | 仍系统输入法管理页面及 picker；与 App realtime 分开保存 |
| 模型管理 | 列表、详细、维护/导入/校验/准备/释放/删除、状态 | 原确认/模型 identity、SAF、model worker、取消与 IO 真退出 |
| 日志 | 摘要、正文、滚动到最新、导出与状态 | 原日志留存/隐私，原 SAF 请求码、前台准入和单导出 lane |
| 私有浮动编辑器 | 标题、隐私说明、状态和动作 | `FLAG_SECURE` 与原窗口；只有必须产生并标记平台 `InputConnection` 的 `EditText` 走 `AndroidView`；原票据、完成/取消、焦点、时限均属 Activity；原生输入框文字、提示、光标和选择颜色跟随 Compose 表面 |

Compose 渲染只投影当次状态；不因重组、页面重建或系统恢复自动写设置、开麦、导入文件或持久保存文本。四个 Activity 使用 `ComponentActivity` 提供 `ViewTreeLifecycleOwner` 和 saved-state owners，组合随 ViewTree 生命周期销毁。系统 SAF/权限/键盘选择器不改用 Compose。`0.28-debug` 当轮未改键盘；后续 v29 的输入法迁移见[输入法 Compose 界面](ime-compose.md)。对于大字号、TalkBack、真实系统权限/SAF、键盘焦点、切换、旋转与实际磁盘耐久，仍需设备验证。

## 构建和依赖

仅 `:app` 启用 Compose 编译与 AndroidX 运行依赖；没有修改 SDK 35 / minSdk 29、AGP 8.6.1、Gradle 8.7、Kotlin 2.0.21、JDK 17、模型或 NDK。Compose compiler 精确对齐 `2.0.21`；Activity `1.9.3`、Compose UI/Foundation `1.6.8`、Material 3 `1.2.1`。不选 UI `1.7.0`：其实际依赖包含 `graphics-path` 原生库；此处不移除任何正常依赖，也不放宽既有单 DSO 验包规则。已核运行制品无额外顶层原生库或文本资产；个别 AAR 内嵌的 Android Studio `inspector.jar` 含工具原生文件，不是运行时证据，实际 APK 须拒绝混入检查器 JAR/DEX，并独立核唯一原生库。运行库自身只有精确的 `androidx.inspection.compose.ui.ProguardDetection` 标记（不在检查器 DEX），该标记不是检查器实现。无 BOM 或新仓库声明、无升级 Jetifier、无改变 JNI bridge/native 语义。`scripts/compile-android-java.sh` 是历史 SDK-only 工具，不能验证当前 Compose 源码；应使用真实 AGP 模块编译。生成 JNI header 的 bootstrap 专门编译真实 bridge 依赖闭包；产品验包仍从实际编译的所有模块 class 检查原 JNI owner 和 ABI。

Compose 合并 Manifest 允许一个非导出 AndroidX Startup provider，限 EmojiCompat 与进程生命周期初始化；移除额外动态 receiver 权限、Profile Installer receiver 与初始化器；包验证检查实际 APK 的权限和组件清单，仍只允许 `RECORD_AUDIO`。系统 Activity/IME 注册、原包标识和权限不变。坐标／SHA 见 [app 锁](../android/app/gradle.lockfile)、[插件锁](../buildscript-gradle.lockfile) 与 [校验元数据](../gradle/verification-metadata.xml)；编进 APK 的许可归属见 [Compose notices](../android/app/assets/COMPOSE-NOTICES.txt)。首次官方 HTTPS 校验并非签名验证；未运行完整 CVE/SBOM 扫描，不据此宣称无漏洞。
