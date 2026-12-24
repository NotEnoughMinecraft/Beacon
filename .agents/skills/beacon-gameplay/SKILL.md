---
name: beacon-gameplay
description: >-
  Use when connecting to or playing/automating a live Minecraft client through Beacon,
  before starting observation, movement, interaction, or multi-step autonomous tasks.
---

# Beacon 实机操作与游玩前检查

由 Agent 自行决定采用哪些只读查询、操控、等待或编排方式；执行前与收尾时需完成以下检查。

## 启动前检查

- 确认 Mod IPC 可达、目标 Minecraft 版本与当前状态（在世界内还是菜单界面）。
- 确认当前 R5 安全状态：若处于暂停锁定（`ABORTED`），不得执行任何写操作，也不要尝试寻找解锁手段；只读检查仍可继续，须提示玩家手动执行 `/beacon unlock`。
- 根据当前任务是否需要视觉确认、后台运行或避免抢占玩家鼠标，核对运行控制状态与视口模式；不要假定窗口处于聚焦或非最小化状态。
- 在依赖第三方模组能力之前，先检查已加载模组与软依赖可用性（例如建造前确认是否安装了 WorldEdit，涉及多版本协议或账号切换时确认对应软依赖是否存在）。

## 执行与收尾约束

- 需要同时依据多项状态做判断时，尽量保持观测同帧一致，避免跨多次请求拼接易变状态。
- 操控结束后及时释放持续按下的虚拟键鼠输入；若不再继续操控，主动结束控制会话或释放控制权，让玩家立即恢复本地操作。
- 过程中随时响应 `AI_CONTROL_ABORTED`：一旦收到即刻停止后续写操作，不重试、不绕过。
- 多步操作后通过世界状态、玩家状态或必要的视觉画面核验结果，而非默认指令或点击一定生效。
