# Beacon 快速开始

本文涵盖 Beacon 的支持版本、构建测试、MCP Bridge 接入、客户端配置、玩家安全控制与可选 `-javaagent` 挂载方式。项目简介见 [README.md](../README.md)。

## 支持版本

| 子项目 | Minecraft | Fabric API | 输入后端 | GUI / 容器差异 | 最低 Loader |
|---|---|---|---|---|---|
| `:mc26_1` | `26.1.2` (`~26.1`) | `0.150.0+26.1.2` | GLFW | pre-26.2 `Gui` / legacy `Slot` | `0.18.4` |
| `:mc26_2` | `26.2` (`~26.2`) | `0.161.2+26.2` | GLFW | 26.2+ `Gui` / legacy `Slot` | `0.18.4` |
| `:mc26_3` | `26.3` (`~26.3`) | `0.165.0+26.3` | SDL3 | 26.2+ `Gui` / legacy `Slot` | `0.19.3` |
| `:mc26_4` | `26.4` (`~26.4`) | `0.169.4+26.4` | SDL3 | 26.2+ `Gui` / 26.4 `SlotWidget` | `0.20.0` |

*版本定义见 `gradle.properties` 与 `versions/26.1`–`26.4/gradle.properties`；兼容层契约见 `BeaconCompat.java#37`。*

## 环境要求与构建

- **Java**：`25`
- **Node.js**：`>=22`（`package.json#14`，零第三方 npm 依赖）

```bash
# 构建所有版本并收集产物到 build/libs/
./gradlew build

# 运行全部 JUnit 5 测试（或单个子项目，如 :mc26_4:test）
./gradlew test --no-daemon

# 运行 MCP Bridge stdio E2E 测试
cd mcp-bridge && npm test

# 无头单人实机自检（以 26.4 为例，可替换为 mc26_1 / mc26_2 / mc26_3）
xvfb-run -a -s "-screen 0 1280x720x24" ./gradlew :mc26_4:runAutoTestClient --no-daemon
```

> `:mc26_x:runAutoTestClient` 会自动设置静音环境变量（`ALSOFT_DRIVERS=null`、`SDL_AUDIO_DRIVER=dummy`）并将 `run-test-26.x/config/beacon.json` 中的 `autoTest` 与 `autoTestExit` 设为 `true`（`version-project.gradle#136-156`）。在任务之外通过 `xvfb-run` 启动客户端时，请手动传入相同环境变量以避免占用宿主音频设备。

## 接入 MCP Bridge

手动启动桥接器（或交由 MCP 客户端自动拉起）：

```bash
node <Beacon仓库路径>/mcp-bridge/src/index.mjs \
  --mc-run-dir <Minecraft运行目录>

# 多实例示例：可重复传入 --mc-run-dir，或用 --instance 指定自定义 instanceId
node <Beacon仓库路径>/mcp-bridge/src/index.mjs \
  --mc-run-dir <实例A运行目录> \
  --mc-run-dir <实例B运行目录>

# 或显式命名实例并调整保活探测间隔（默认 5000ms，0 禁用）
node <Beacon仓库路径>/mcp-bridge/src/index.mjs \
  --instance survival=<实例A运行目录> \
  --instance creative=<实例B运行目录> \
  --probe-interval-ms 5000
```

> 本地 MCP 支持多工作目录注册、去重与后台保活探测（`instance-manager.mjs#70`、`instance-manager.mjs#221`）；未找到发现文件时不会回退到默认端口 `25580`。**Relay MCP 保持一对一配对**。

MCP 客户端配置模板（Claude Desktop / Cursor / Codex 等）：

```json
{
  "mcpServers": {
    "beacon": {
      "command": "node",
      "args": [
        "<Beacon仓库路径>/mcp-bridge/src/index.mjs",
        "--mc-run-dir",
        "<Minecraft运行目录>"
      ],
      "env": {
        "BEACON_MCP_WORKSPACE_DIR": "<允许保存截图和导出文件的目录>"
      }
    }
  }
}
```

### CLI 参数与环境变量

| CLI 参数 | 环境变量 | 说明 |
|---|---|---|
| `--url <url>` | `BEACON_IPC_URL` | IPC 基础地址（默认 `http://127.0.0.1:25580`；仅限单实例模式） |
| `--token <token>` | `BEACON_IPC_TOKEN` | Bearer Token（未指定时自动从 `beacon-runtime.json` 读取） |
| `--runtime-file <path>` | `BEACON_RUNTIME_FILE` / `BEACON_RUNTIME_FILES` | 显式指定 `beacon-runtime.json` 路径（CLI 可重复，环境变量按系统分隔符分隔） |
| `--mc-run-dir <dir>` | `BEACON_MC_RUN_DIR` / `BEACON_MC_RUN_DIRS` | 包含 `config/beacon-runtime.json` 的游戏目录（CLI 可重复，环境变量按系统分隔符分隔） |
| `--instance <id=dir>` | - | 注册带显式 `instanceId` 的游戏目录（CLI 可重复） |
| `--probe-interval-ms <ms>` | `BEACON_PROBE_INTERVAL_MS` | 后台保活健康探测间隔（毫秒，默认 `5000`，最小 `500`，`0` 禁用） |
| `--workspace-dir <dir>` | `BEACON_MCP_WORKSPACE_DIR` | 截图、日志复制与字节码导出的默认根工作区 |
| `--log-dir <dir>` | `BEACON_MCP_LOG_DIR` | `beacon_logs_copy` 目标目录（默认 `<workspace>/beacon-logs`） |
| `--bytecode-dir <dir>` | `BEACON_MCP_BYTECODE_DIR` | `beacon_bytecode_export` 落盘目录（默认 `<workspace>/beacon-bytecode`） |
| `--timeout-ms <ms>` | `BEACON_BRIDGE_TIMEOUT_MS` | HTTP 默认超时时间（毫秒，默认 `15000`） |

*解析逻辑见 `index.mjs#10`、`instance-manager.mjs#70` 与 `tools.mjs#68`。*

## 客户端配置（`config/beacon.json`）

客户端 Mod **仅**通过 `<gameDir>/config/beacon.json` 与游戏内配置界面（`/beacon config` 或 **Options → Beacon...**）配置，不读取任何 `-Dbeacon.*` JVM 系统属性或环境变量（`BeaconConfig.java#20-26`）。

| 字段 | 默认值 | 说明 |
|---|---|---|
| `displayName` | `""` | 实例显示名称（多实例时供 AI 向用户展示；留空则回退到玩家名或 `"Beacon"`） |
| `host` / `port` | `"127.0.0.1"` / `25580` | 嵌入 IPC 监听地址；`port: 0` 使用随机端口，修改后保存会热重启 IPC（`BeaconClient.java#212`） |
| `token` | `""` | 静态 Bearer Token；留空则每次启动生成随机 Token 并写入 `config/beacon-runtime.json` |
| `authEnabled` | `true` | 是否要求 `/rpc` 携带 `Authorization: Bearer <token>` |
| `abortKey` | `"F8"` | 展示用暂停快捷键标签（与游戏内 `key.beacon.abort_ai` 绑定同步） |
| `defaultSessionTtlMs` | `15000` | 控制租约默认 TTL（`1000`–`30000` ms） |
| `defaultRpcTimeoutMs` | `10000` | RPC 默认超时（`500`–`300000` ms） |
| `noHostMouseGrab` | `true` | AI 控制/租约期间禁止抓取/移动宿主光标并隔离 OS 键盘轮询 |
| `runInBackground` | `true` | AI 控制/租约期间失焦或最小化不暂停、不降到 10 FPS |
| `backgroundFps` | `0` | 后台 FPS 上限（`0` 跟随 `maxFps`，否则 `10`–`260`） |
| `autoTest` / `autoTestExit` | `false` / `false` | 启动时自动执行 R1–R5 单人自检（及完成后自动退出） |

## 玩家安全控制

- **暂停热键**：默认 `F8`（`key.beacon.abort_ai`，见 `BeaconKeyMappings.java#18`，可在按键绑定中修改且受保护禁止 MCP 修改或触发）。
- **控制中状态**：任意 `MUTATING` 调用或控制会话都会激活滚动租约，客户端显示 GPU 着色器流光边框、全息虚拟光标与顶部毛玻璃状态卡片（着色器不可用时回退 2D 边框/光标，`SafetyOverlayRenderer.java#107`），并隔离本地键鼠干扰。
- **暂停与解锁**：按下 `F8` 或执行 `/beacon abort` 会立即暂停 AI 控制并释放按住的按键；此后所有 `MUTATING` MCP 调用返回 `AI_CONTROL_ABORTED`，**只读工具仍可用**。**不存在任何 MCP 解锁接口，也不支持再按一次 `F8` 切换解锁**——恢复控制必须由玩家手动执行 `/beacon unlock`（`SafetyController.java#28-30`、`SafetyController.java#329`）。

### 客户端命令（`BeaconCommands.java#37`）

| 命令 | 作用 |
|---|---|
| `/beacon` 或 `/beacon status` | 查看 IPC 地址、安全状态、暂停键、活动会话与动态模组工具注册摘要 |
| `/beacon abort` | 本地暂停 AI 控制并释放按键 |
| `/beacon unlock` | 玩家手动解除暂停锁定 |
| `/beacon ipc` | 查看 `beacon-runtime.json` 路径与脱敏后的 Token 提示 |
| `/beacon config` | 打开游戏内 Beacon 配置界面 |
| `/beacon test` | 在游戏内执行 R1–R5 实机自检 |

## 可选：实时字节码重定义（`-javaagent`）

`beacon_bytecode_export` 默认即可导出 Mixin / ClassLoader 字节码及 ASM 反汇编。若需采集运行时 Mixin 后真实字节码（`source: "live"`）并使用 `beacon_bytecode_patch` 执行 `redefine` / `restore`，请为 Minecraft JVM 添加：

```text
-javaagent:<path-to>/beacon-1.0.0+mc26.x.jar
```

未挂载时 Beacon 正常运行，`beacon_bytecode_patch` 会返回 `BYTECODE_MODIFY_UNAVAILABLE` 并说明 JVM 限制（即使已挂载，`redefineClasses` 也不允许增删字段/方法或改动继承结构，见 `BeaconAgent.java#44`、`BytecodeService.java#137`）。
