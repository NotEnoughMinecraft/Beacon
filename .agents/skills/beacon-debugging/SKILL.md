---
name: beacon-debugging
description: >-
  Use when diagnosing Minecraft client issues, crashes, Fabric events, Mixins, network
  packets, chat output, JVM state, options, or class bytecode through Beacon.
---

# 调试与诊断前检查

由 Agent 自行决定使用哪些只读观察、追踪、导出或修改工具；排查前需完成以下检查。

## 基础检查

- 先确认目标客户端版本、已加载模组列表、运行状态与安全状态（即使处于 `ABORTED` 暂停态，只读诊断仍可用）。
- 复现或观察异步现象前，先记录日志、聊天与数据包环形缓冲区的当前最新序号或清空状态，再做增量读取，以免混淆历史记录或因缓冲区覆盖遗漏信息。
- 开启事件追踪会带来额外开销；排查前确认开关状态，完成后按需关闭或清理追踪记录。

## 字节码与运行时修改检查

- 执行实时类字节码抓取或重定义前，先检查 JVM Instrumentation（`-javaagent`）是否已挂载及其能力报告；即使已挂载，也受限于 JVM 规范，不能增删字段、方法或改变继承关系。
- 涉及类重定义时保留恢复路径，并在验证后检查异常日志与游戏状态。

## 选项与文件边界检查

- 调整测试用游戏选项（如音量、静音、视距、亮度、失焦暂停、HUD 显示等）前，先记录原始值，测试结束按需恢复并告知玩家变更。
- 导出日志文件或字节码到磁盘时，确认目标路径位于 MCP 工作区允许目录内，不要使用越界路径。
- 检查或展示 JVM 属性与配置时，避免泄漏认证 Token 或敏感宿主环境变量。
