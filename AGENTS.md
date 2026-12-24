# AGENTS.md

Beacon 是面向 Minecraft `26.1`–`26.4`（Fabric）的多版本客户端 Mod 与零外部依赖 Node.js MCP Bridge，用于 AI 辅助探索、调试、UI/输入自动化和实机回归测试。

## 常用流程

- **改动前确认归属**：共用逻辑在 `src/main/`，版本组兼容层在 `src/compat/`，单版本实现在 `versions/26.1`–`26.4/`，MCP 桥接在 `mcp-bridge/`；涉及输入、GUI、容器或命令补全时检查受影响的所有版本。
- **改动后执行校验**：
  - Java 改动：`./gradlew test --no-daemon`（或指定子项目如 `:mc26_4:test`）
  - `mcp-bridge/` 改动：`cd mcp-bridge && npm test`
  - 需要无头实机校验时：`xvfb-run -a -s "-screen 0 1280x720x24" ./gradlew :mc26_4:runAutoTestClient --no-daemon`（任务已内置静音环境变量）
- **通过 MCP 操作游戏时**：遵守 R5 安全机制——遇到 `AI_CONTROL_ABORTED` 立即停止所有写操作（只读工具仍可用），禁止尝试绕过暂停锁（仅限玩家手动执行 `/beacon unlock` 解锁）；结束操控后主动释放控制权。
- **维护文档与技能时**：保持人类可读；引用源码使用带后缀的 `文件名#行号`（含 `.java`、`.mjs` 等）；`.agents/skills/` 下统一使用英文、自包含（禁止引用上层目录）、在入口声明源代码仓库地址，且不写具体示例。

按需查阅：[README.md](README.md)、[快速开始](docs/quickstart.md)、[架构概览](docs/architecture.md)、[工具与资源参考](docs/tools.md)、[PTC 与表达式系统](.agents/skills/beacon/references/ptc-and-expressions.md)、以及 `.agents/skills/`。
