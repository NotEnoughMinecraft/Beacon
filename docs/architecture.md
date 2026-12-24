# Beacon 架构概览

Beacon 是面向 Minecraft `26.1`–`26.4`（Fabric）的多版本一体化 MCP 桥接与调试/自动化系统，由 **Java 25 客户端 Mod** 和 **零外部依赖 Node.js MCP Bridge** 两部分组成。

## 目录结构

| 路径 | 职责 |
|---|---|
| `src/main/java/dev/akkariin/beacon/` | 四版本共用的核心逻辑：IPC 服务器、R5 安全状态机、R1–R5 服务、表达式/快照/等待原语、虚拟视口与虚拟输入隔离、配置 UI |
| `src/compat/` | 按版本组拆分的薄兼容层（`input-glfw` / `input-sdl3`、`gui-26_1` / `gui-26_2plus`、`container-legacy` / `container-26_4`） |
| `versions/26.1`–`26.4/` | 各子版本 `PlatformCompat` 实现与独立 Gradle 子项目（`:mc26_1`–`:mc26_4`） |
| `mcp-bridge/src/` | 零依赖 Node.js (`>=22`) MCP stdio 服务器，含 `ipc-client.mjs`、`tools.mjs`、`resources.mjs`、`ptc-runtime.mjs` |
| `src/test/` & `mcp-bridge/test/` | Java JUnit 5 单元测试/实机桥接 E2E 与 Node E2E 测试 |
| `docs/` | 架构与专题使用文档（见 [PTC 与表达式系统指南](./ptc-and-expressions.md)） |

## 通信与线程模型

1. **嵌入 HTTP/1.1 IPC（`IpcServer`）**：默认监听 `127.0.0.1:25580`，基于 Java 25 virtual threads；启动后将端口、Bearer Token（可选随机生成）等写入 `<gameDir>/config/beacon-runtime.json`，供 `mcp-bridge` 自动发现与重启恢复。
2. **线程编组（`ClientThreadExecutor`）**：RPC 调用不阻塞客户端主线程，耗时交互（按键保持、拖拽、聊天反馈采集、`wait_until`）通过调度器或 `ClientTickEvents.END_CLIENT_TICK` 异步推进。
3. **分发与鉴权（`RpcDispatcher`）**：常量时间 Bearer Token 校验，按 `ControlMode.READ_ONLY` / `ControlMode.MUTATING` 统一接入 `SafetyController`。

## R5 安全状态机

```mermaid
stateDiagram-v2
  [*] --> IDLE
  IDLE --> ACTIVE_CONTROL: MUTATING RPC 或 session begin
  ACTIVE_CONTROL --> IDLE: 租约过期 / session end
  ACTIVE_CONTROL --> ABORTED: F8 或 /beacon abort
  IDLE --> ABORTED: F8 或 /beacon abort
  ABORTED --> IDLE: 仅玩家本地 /beacon unlock
```

- 任何 `MUTATING` 调用会激活滚动控制租约（默认 `15000` ms，可在 `config/beacon.json` 调整），期间开启防干扰红框遮罩并隔离本地键鼠干扰。
- 一旦进入 `ABORTED`，所有 `MUTATING` RPC 返回 `AI_CONTROL_ABORTED`；**不存在任何 MCP 解锁接口**，`READ_ONLY` 观测/表达式工具（包括 `beacon_eval`、`beacon_observe`、`beacon_wait_until`）保持可用。

## 常用验证命令

```bash
# 全版本单元测试
./gradlew test --no-daemon

# Node MCP Bridge E2E 测试
cd mcp-bridge && npm test

# 无头单人实机自检（MC 26.4）
xvfb-run -a -s "-screen 0 1280x720x24" ./gradlew :mc26_4:runAutoTestClient --no-daemon
```
