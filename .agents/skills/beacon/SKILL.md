---
name: beacon
description: >-
  Use when controlling, inspecting, automating, or debugging a live Minecraft client
  through Beacon, or when modifying, testing, or documenting the Beacon repository.
---

# Beacon

由 Agent 自行决定采用哪些工具与编排方式。操控真实 Minecraft 客户端时只需遵守下方基础约束；其余场景按需读取对应文件，**不要预先全量加载无关文件**。

## 启动前检查

- 确认 Mod IPC 可达、目标 Minecraft 版本与当前运行状态（在世界内还是菜单界面）。
- 确认当前 R5 安全状态：若处于暂停锁定（`ABORTED`），不得执行任何写操作，也不要尝试寻找解锁手段；只读检查仍可继续，须提示玩家手动执行 `/beacon unlock`。
- 根据任务是否需要视觉确认、后台运行或避免抢占玩家鼠标，核对运行控制状态与视口模式；不要假定窗口处于聚焦或非最小化状态。
- 依赖第三方模组或软依赖能力前，先检查已加载模组与对应软依赖是否可用。

## 执行与收尾约束

- 需要同时依据多项易变状态作判断时，尽量保持观测同帧一致，避免跨多次请求拼接。
- 操控结束后及时释放持续按下的虚拟键鼠输入；不再继续操控时，主动结束控制会话或释放控制权，让玩家立即恢复本地操作。
- 过程中随时响应 `AI_CONTROL_ABORTED`：一旦收到即刻停止后续写操作，不重试、不绕过。
- 多步操作后通过世界状态、玩家状态或必要的视觉画面核验结果，而非默认指令或点击一定生效。

## 按需读取

| 任务场景 | 读取文件 |
|---|---|
| 执行斜杠命令、查询补全或注册表、建造与批量改地形 | [commands-and-building.md](./references/commands-and-building.md) |
| 操作界面、控件、容器槽位、虚拟视口、合成输入、按键绑定或截图 | [ui-and-viewport.md](./references/ui-and-viewport.md) |
| 诊断故障、读取日志/聊天/抓包/事件/Mixin/JVM、字节码与选项调整 | [debugging.md](./references/debugging.md) |
| 修改、扩展、测试或维护 Beacon 仓库代码与文档 | [repository-dev.md](./references/repository-dev.md) |
| 查询 MCP 工具清单、参数边界、资源 URI 或错误码 | [tools.md](../../../docs/tools.md) |
| 编写 `beacon_wait_until` 表达式或 `beacon_eval` / `beacon_run` 沙盒脚本 | [ptc-and-expressions.md](../../../docs/ptc-and-expressions.md) |
| 查阅支持版本、接入参数、`config/beacon.json`、安全机制或 `-javaagent` | [quickstart.md](../../../docs/quickstart.md) |
| 查阅目录分层、IPC/线程模型与多版本兼容架构 | [architecture.md](../../../docs/architecture.md) |
