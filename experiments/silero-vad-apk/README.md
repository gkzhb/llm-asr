# 独立 Silero VAD 实验：仅供请求者手机私测

候选包 `org.llmasr.vadexperiment` `1 / 0.1-experiment`，arm64-v8a / API 29+。不公开、不转发、不覆盖正式 App/IME。此文本批只准备、预检和拒绝测试；未构建 APK 或签名。先做独立 fresh delta review，再由另批授权执行正式命令。

## 离线入口

从规范主树、可信源码调用固定 Python。`input-pins.json` 只固定文件/工具字节，`--inputs` 是 schema 1 的绝对路径 JSON，角色集合必须完全相同，不能提供批准、脚本或额外资产。工具及 Android/JDK/NDK 缓存必须已准备；不下载。以审核交接提供的 `prepared-local.json` 为输入；预检时只把下方 `build` 换成 `preflight` 并选择新的允许输出目录。

```sh
/nix/store/bszqvgwpxb1gq1xpx8s6qv92wgb9dqli-python3-3.12.14/bin/python3.12 -I -B -S \
  experiments/silero-vad-apk/build.py build \
  --inputs "$PWD/.work/pa1-vad-apk-trial-prep/prepared-local.json" \
  --lease "$PWD/.work/coordination/android-heavy.lock" \
  --out "$PWD/.work/pa1-vad-apk-trial-prep/private-trial-build-01"
```

共享租约必须为 canonical device/inode `2052/28855751`，非抢占。入口冻结 exact owned source inventory/SHA，并在锁内对照 pinned Git、最小只读 metadata 视图和 HEAD/index/tracked bytes/mode，禁止链接/altered environment/cache/import。固定只读 source 和 payload、隔离 network/PID namespace、无主仓路径/音频/设备、单 CPU、命令限时。只对成功退出且已回收的直接子，首次仍见同组后最多 50 ms 只读观察。超窗、状态未知、中断或先行异常继续按清理失败处理；不向已回收 PGID 发信号，持锁直至真实收尾。强杀/宿主故障不保证继承租约，不可抢锁。

## 私测归因及字节门

[本次限定归因](TRIAL-REVIEW.md) 与 `license-status.json` 是源码内精确决定，不因 CLI/route 或符号检查单独放行。历史 [旧归因](LICENSE-CLOSURE.md)、旧候选 NOTICE、`FAIL`、`BLOCKED-license` 与 `BLOCKED_JNI_UAPI_REVIEW` 记录不被改写或当批准。批准仅绑定指定 CPU ELF、固定模型、真实 JNI 构建 receipt、源码、工具、完整资产清单。JNI 实测 NEEDED 新 CPU SONAME、libdl.so、libc.so；CPU NEEDED liblog/libdl/libm/libc。CPU ELF 未 strip，保留构建路径，不能推定隐私全覆盖或换最终字节。

正式入口严格比较 reviewed javac/NDK argv、三个 app class、生成头、对象、dep/map 和最终 JNI 大小/SHA；D8 在上述匹配和实际 ELF ABI 检查之后。模板测试只进主机 JVM，不编入包。任何漂移拒绝，不用旧 ELF、路径 fallback 或新期望 hash。打包前重核固定模型/两 DSO/NOTICE，签名前对齐包重核，签后再核 exact ZIP 库存和 bytes/size、真实 DEX 静态库存、无额外权限/组件、API29/16 KiB/ABI 及独立签名 v2/v3。Audit DEX 文本仅静态引用，不证明调用顺序；exported ProbeActivity 声明 MAIN/LAUNCHER filter，不能据此说不能显式启动。

将最终 APK 的 `assets/NOTICE.txt` 及它所引用的九个原始 NOTICE/许可文本一并保留；可用普通 ZIP 查看器读取 APK 内 `assets/`，或打开交接中逐 SHA 相同的 `notice-preview/` 明文副本。没有额外 UI；没有本机绝对路径。后续正式包还须完成项目规定的复审、测试及安全本地提交后才能交付。未验证 Android loader、`/proc/self/fd`、SELinux、合成推理或真实语音质量。
