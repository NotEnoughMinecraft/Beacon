# Beacon 架构概览

Beacon 由 **Java 25 多版本 Fabric 客户端 Mod** 和 **零外部依赖 Node.js MCP Bridge** 组成，通过本地 HTTP/1.1 IPC 协议与运行发现文件解耦进程生命周期。

## 目录分层

| 路径 | 职责 |
|---|---|
| `src/main/java/dev/akkariin/beacon/` | 四版本共用核心：IPC、R5 安全状态机、R1–R5 服务、观察/等待/表达式原语、虚拟视口与输入隔离、配置 UI、Java Agent |
| `src/compat/` | 按版本组复用的薄兼容层（`input-glfw` / `input-sdl3`、`gui-26_1` / `gui-26_2plus`、`container-legacy` / `container-26_4`） |
| `versions/26.1`–`26.4/` | 各子版本 `PlatformCompat` 实现与独立 Gradle 子项目（`:mc26_1`–`:mc26_4`） |
| `mcp-bridge/src/` | 零依赖 Node.js (`>=22`) MCP stdio/Relay 服务器：`index.mjs`、`instance-manager.mjs`、`ipc-client.mjs`、`mcp-server.mjs`、`tools.mjs`、`resources.mjs`、`ptc-runtime.mjs`、`relay.mjs` |
| `src/test/` & `mcp-bridge/test/` | Java JUnit 5 单元/实机桥接 E2E 测试与 Node stdio E2E 测试 |
| `docs/` | [快速开始](quickstart.md)、架构与[工具参考](tools.md) |
| `.agents/skills/` | 英文自包含 Agent 技能、场景检查清单与 [PTC/表达式指南](../.agents/skills/beacon/references/ptc-and-expressions.md)（不含具体示例） |

## 通信与线程模型

```mermaid
flowchart LR
  Agent["AI / MCP Client"] <-->|"stdio JSON-RPC"| Bridge["mcp-bridge (Node >=22)"]
  Bridge <-->|"HTTP/1.1 GET /health & POST /rpc"| IPC["IpcServer (Virtual Threads)"]
  IPC -->|"常量时间 Bearer 校验"| Disp["RpcDispatcher"]
  Disp -->|"READ_ONLY / MUTATING"| Safety["SafetyController"]
  Disp -->|"非阻塞投递"| Exec["ClientThreadExecutor"]
  Exec -->|"Minecraft 主线程 / Tick"| Game["Minecraft Client"]
```

1. **自动发现与多实例保活（`RuntimeDiscoveryFile.java#52`、`instance-manager.mjs#226`）**：Mod 启动后将 `pid`、`displayName`、`host`、`port`、`token`、`authEnabled`、`modVersion`、`minecraftVersion` 写入 `<gameDir>/config/beacon-runtime.json`，停止时清理。本地 `InstanceManager` 支持注册多个工作目录/发现文件并周期性执行 `GET /health` 探测保活（发现文件缺失时不会回退到默认端口 `25580`），而 Relay 仍保持一对一配对。
2. **嵌入 HTTP/1.1 IPC（`IpcServer.java#37`）**：默认监听 `127.0.0.1:25580`，使用 Java 25 virtual threads；`/rpc` 强制常量时间 Bearer Token 校验，`GET /health` 返回含 `displayName`（`IpcServer.java#95`、`IpcServer.java#185`）的运行态与安全快照。
3. **非阻塞线程编组（`ClientThreadExecutor.java#75`）**：渲染与交互逻辑投递至 Minecraft 客户端线程；按键保持、拖拽、聊天反馈采集、`beacon/wait_until` 等耗时操作通过守护调度器（`ClientThreadExecutor.java#130`）或 `ClientTickEvents.END_CLIENT_TICK`（`BeaconClient.java#136`）异步完成，不阻塞客户端主线程。
4. **统一分发与错误码（`RpcDispatcher.java#85`、`RpcDispatcher.java#145`）**：按 `ControlMode.READ_ONLY` / `ControlMode.MUTATING` 统一接入 `SafetyController`，并将领域异常与超时归一化为 `RpcErrorCode`（14 个标准错误码）。

## 多版本兼容设计（`BeaconCompat`）

`BeaconCompat.java#42` 集中封装了 26.1–26.4 之间的编译期差异，由四个子项目的 `PlatformCompat` 实现，共享源码通过 `version-project.gradle#32` 按维度组合：

| 兼容维度 | 分组目录 | 对应版本 | 主要差异 |
|---|---|---|---|
| 输入后端 | `input-glfw` | `26.1`, `26.2` | GLFW 键码、鼠标按钮 `0/1/2`、26.1–26.2 `KeyEvent` 与原生光标 API |
| 输入后端 | `input-sdl3` | `26.3`, `26.4` | SDL3 扫描码、鼠标按钮 `1/3/2`、3/4 参 `KeyEvent` 与 SDL3 光标/输入 API |
| GUI 渲染 | `gui-26_1` | `26.1` | pre-26.2 `Gui` / 渲染提取入口 |
| GUI 渲染 | `gui-26_2plus` | `26.2`–`26.4` | 26.2+ `Gui#extractRenderState` 等新接口 |
| 容器屏幕 | `container-legacy` | `26.1`–`26.3` | 传统 `Slot` 容器接口 |
| 容器屏幕 | `container-26_4` | `26.4` | `SlotWidget` / `SlotGroup` 与新控件层级 |

## R5 安全状态机与输入隔离

```mermaid
stateDiagram-v2
  [*] --> IDLE
  IDLE --> ACTIVE_CONTROL: MUTATING RPC 或 session begin
  ACTIVE_CONTROL --> IDLE: 租约到期 / session end 或 release
  ACTIVE_CONTROL --> ABORTED: F8 或 /beacon abort
  IDLE --> ABORTED: F8 或 /beacon abort
  ABORTED --> IDLE: 仅玩家手动 /beacon unlock
```

- **滚动租约（`SafetyController.java#169`）**：任意 `MUTATING` RPC（显式 `end` / `release` 除外）会进入 `ACTIVE_CONTROL` 并刷新滚动租约（默认 `15000` ms，上限 `30000` ms），期间可跨多步工具调用维持连贯的防干扰状态。
- **单向暂停锁（`SafetyController.java#313`、`SafetyController.java#334`）**：玩家按下暂停热键（默认 `F8`，`BeaconKeyMappings.java#23`）或执行 `/beacon abort` 后进入 `ABORTED`，立即取消租约并释放按键。**没有任何 MCP 工具、RPC 方法或快捷键切换能够解除 `ABORTED`**；恢复必须由玩家手动执行 `/beacon unlock`，而 `READ_ONLY` 工具（含 `beacon_observe`、`beacon_wait_until`、`beacon_eval`）保持可用。
- **可视化叠加层（`SafetyOverlayRenderer.java#112`）**：`ACTIVE_CONTROL` 渲染青紫流光 GPU `PostChain` 边框、原生分辨率 SDF 全息光标与顶部毛玻璃状态卡片（`SafetyOverlayRenderer.java#272`）；`ABORTED` 切换为琥珀色提示（`SafetyOverlayRenderer.java#370`）。着色器不可用时自动退回 2D 边框与光标。`ScreenshotService` 默认在截图中抑制该叠加层（`includeOverlay: false`）。
- **无抢占鼠标与后台运行（`BeaconRuntime.java#60`、`BeaconRuntime.java#158`）**：控制期间可抑制 OS 光标抓取/瞬移、隔离本地键鼠轮询并保持后台不暂停；控制结束或中止时自动释放虚拟输入，若游戏窗口此时仍聚焦于世界内则恢复宿主相对鼠标锁定（`BeaconRuntime.java#193`）。

## 相关模块边界

- **虚拟视口（`ViewportController.java#20`）**：允许独立于物理窗口尺寸设置渲染分辨率（`320..3840` × `240..2160`）与 `guiScale` 覆盖，在最小化或超过 Xvfb 分辨率时仍可按目标尺寸渲染与截图。
- **隔离命令补全（`CommandCompletionService.java#135`、`MixinClientPacketListener.java#29`）**：使用独立请求 ID 段与 `ThreadLocal` 拦截会话，向服务端发起 `ASK_SERVER` 或直连补全请求时不会污染玩家打开的聊天框建议。
- **动态模组工具注册**：第三方模组通过 `ModToolRegistry` 或 Fabric `"beacon"` entrypoint（`ModToolRegistrar`、`BeaconClient.java#155`）在运行时注册工具定义与 `ControlMode`，由单一 `beacon_mod_tool` 工具暴露（`list` / `describe` / `call`）；不再内置固定第三方模组适配器。
- **PTC 与表达式系统**：详见 [.agents/skills/beacon/references/ptc-and-expressions.md](../.agents/skills/beacon/references/ptc-and-expressions.md)。
