---
name: beacon-dev-and-release
description: >-
  Use when modifying, extending, refactoring, testing, or documenting the Beacon
  repository itself (Fabric mod, multi-version compat layers, MCP bridge, or docs).
---

# Beacon 仓库开发与变更检查

由 Agent 自行决定实现方式与验证命令顺序；修改与提交前需完成以下检查。

## 改动范围与多版本检查

- 先确认改动归属：共用核心（`src/main/`）、版本组兼容层（`src/compat/`）、单版本实现（`versions/26.1`–`26.4/`）或 Node MCP Bridge（`mcp-bridge/`）。
- 涉及输入后端、GUI 提取、容器屏幕、`KeyEvent` 或命令补全时，同步检查 `input-glfw` / `input-sdl3`、`gui-26_1` / `gui-26_2plus`、`container-legacy` / `container-26_4` 与全部四个 `PlatformCompat` 实现是否编译且行为一致。

## 安全与配置不变量

- 禁止破坏 R5 安全约束：不得新增任何能通过 MCP、RPC 或快捷键自动解除 `ABORTED` 状态的接口；解锁必须保留为玩家本地手动执行 `/beacon unlock`（`SafetyController.java#329`）。
- 不得让客户端 Mod 读取 `-Dbeacon.*` JVM 属性或环境变量；所有客户端配置均通过 `config/beacon.json` 与配置界面管理，改动配置项时同步更新默认值、边界校验与中英文语言文件。
- 变更 MCP 工具或 RPC 方法时，同步核对工具 schema、控制模式（`READ_ONLY` / `MUTATING`）、PTC 白名单与门面、资源定义以及 `docs/tools.md`。

## 验证与文档检查

- Java 改动需覆盖受影响子项目的单元测试；`mcp-bridge/` 改动需覆盖 stdio E2E 测试。
- 需要无头实机验证时，确保启用静音环境变量（`ALSOFT_DRIVERS=null`、`SDL_AUDIO_DRIVER=dummy`）并核对自动验证报告，确认未残留临时改动。
- 文档与技能需保持人类可读且不写死本机绝对路径；引用源码统一使用带文件后缀的 `文件名#行号`（含 `.java`、`.mjs` 等）；技能内不得包含具体示例。
