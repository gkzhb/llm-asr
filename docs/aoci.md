# AOCI 代码认知索引

AOCI 是开发工具，不进入 Android 构建，也不参与语音转写。当前用 AOCI-CODE `0.1.0-rc21` 的 Volumes v1；`.aoci/config.json` 采用明确列举文件的 `custom` 范围。首批只管理两个 JNI 阶段契约的 Kotlin 生产文件。三个 AOCI 卷仅做本地指纹观察，不作为摘要输入。未列入的源码、Beads、会话、模型、录音、转写、热词、识别背景、凭据和构建目录不进入摘要批次。

## 本机 Pi 接入

在 Linux 仓库根目录使用已安装并核验的 AOCI 和 bubblewrap。`.pi/mcp.json` 是忽略的本地配置，不提交：

```bash
pi mcp add aoci --local -- bash ./.aoci/aoci-local.sh mcp
pi mcp list
```

如果 `bwrap` 不在 PATH，向 `pi mcp add` 提供 `--env AOCI_BWRAP=/已核验的绝对路径/bwrap`。项目需要处于 Pi 的受信状态；已有会话用 `/reload`，在 `/mcp` 确认服务连接。不要把 API 密钥、个人模型配置或会话内容写进仓库。项目包装器关闭 MCP 的网络访问、清除宿主环境（包括密钥），并在独立挂载命名空间屏蔽模型、构建产物、会话等目录。rc21 在应用精准索引范围之前也会让 Git 枚举某些忽略目录，直接跑 `aoci scope show` 在此工作区可能非常慢；不要取消屏蔽来等它扫完。这个包装器不是通用的文件读取沙箱；摘要输入仍必须单独检查。

## 生成或维护摘要

以下 AOCI CLI 示例均通过 `bash .aoci/aoci-local.sh <参数>` 运行。

1. 先用 `scope show --json` 和 `scan --dry-run` 检查索引范围；只有首次初始化且卷已对 Git 可见时才运行普通 `scan`。不要把重扫当作修理漂移，也不要自动扩大范围。
2. 取得 `aoci_rules`，运行 `aoci index agent guide --agent pi --json`，按实时 Guide 使用 `aoci_maintain` 和 `aoci_update_entry`。保留机器签发的批次身份；不要手工拼接正式条目。首次建好后检查 `aoci verify --json`、`aoci check --json` 和 Guide 的终态。已有对齐索引供日常 Agent 用 `aoci_overview` 读取。
3. **优先选 `newapi/ds-v4-flash` 作为摘要作者**。在专用最小上下文中只给模型当前批次所需的已审生产源码和 AOCI 格式约定；先确认精确路由。本机 `newapi` 的不含源码探测表明，请求 `ds-v4-flash` 时网关返回 `deepseek-v4-1-flash-261017`；这不是另发一次请求，也不是失败后的备用模型。若路由不可用、返回身份与核实结果不一致或调用失败，停报而不自动换模型。任何远程摘要都会把这部分输入发给模型服务；不要使用带私人历史或凭据的会话来创作。Volumes v1 由宿主模型创作，不是给 `.aoci/config.json` 填 `ai.model` 后运行 `aoci index build`。

生成结果按 AOCI 的实时流程验证，并人工核对其职责、关系、契约和约束是否与源码一致。摘要只辅助导航，不能替代源码、测试和构建证据。增加索引范围前先审拟纳入的逐文件内容和远程输入边界。
