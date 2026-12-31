# Beacon

阿卡琳姐姐要控制月宝

让 AI Agent 安全操控你的**真实** Minecraft 客户端（Fabric `26.1`–`26.4`）。

## 为什么做 Beacon？

如今的前沿模型已经具备出色的多模态理解与空间推理能力——它们看得懂界面，也理解三维空间，但往往还缺一座能把这些能力带进 Minecraft 的桥。

相比能力受限、很难覆盖日常玩法的无头机器人，Beacon 直接桥接你正在运行的 Minecraft 客户端，让 Agent 能像人一样处理各类**无需毫秒级即时响应**的任务：准确点击菜单与容器、调整视频与光影设置、排查日志与网络包、验收自己编写的插件或模组，或是其他你平时在游戏里会亲自做的事。

## 核心特点

- **真实客户端桥接（支持多实例）**：通过本地 HTTP/1.1 IPC 与零外部依赖 Node.js MCP Bridge 连接运行中的客户端（支持 Minecraft `26.1`–`26.4`）；本地 Bridge 可注册多个工作目录并后台探测保活（Relay 保持一对一配对）。
- **不打扰你的桌面**：支持独立于物理窗口的虚拟视口与后台运行，控制期间不抢占宿主鼠标、隔离本地键鼠轮询。
- **随时可接管的安全锁**：控制态显示可视化流光边框、虚拟光标与状态卡片；按 `F8`（或 `/beacon abort`）可立即暂停并释放按键，且**必须由玩家手动执行 `/beacon unlock` 恢复**，只读工具不受影响。
- **观察、调试与编排一体**：内建单 tick 一致性快照、条件等待、只读/多步 JS 沙盒，以及日志、抓包、事件、Mixin、命令补全、字节码导出与可选热重定义。

## 文档

- [快速开始](docs/quickstart.md) — 支持版本、构建与测试、MCP Bridge 接入、`config/beacon.json`、安全控制与 `-javaagent`
- [架构概览](docs/architecture.md) — 目录分层、多版本兼容矩阵、IPC/线程模型与 R5 安全状态机
- [MCP 工具与资源参考](docs/tools.md) — 41 个 MCP 工具、8 个 `beacon://*` 资源、多实例 `instanceId` 规则与错误码
- [PTC 与表达式系统指南](.agents/skills/beacon/references/ptc-and-expressions.md) — `beacon_observe`、`beacon_wait_until`、`beacon_eval`、`beacon_run` 与隔离边界
- [AGENTS.md](AGENTS.md) — 面向 AI Agent 的极简工作流约定（场景检查清单见 `.agents/skills/`）
