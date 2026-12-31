# Beacon MCP 工具与资源参考

`mcp-bridge` 共暴露 **41 个 MCP 工具**与 **8 个只读资源**（定义见 `tools.mjs#258` 与 `resources.mjs#8`）。标记为 `MUTATING` 的工具受 R5 安全状态机约束，在玩家暂停（`ABORTED`）时会被拒绝并返回 `AI_CONTROL_ABORTED`；`READ_ONLY` 工具始终可用。

## 多实例 `instanceId` 规则

- 除桥接级工具 `beacon_list_instances` 与 `beacon_read_skill` 外，其余 **39 个**实例工具（含 `beacon_eval`、`beacon_run`）均接受可选参数 `instanceId`（默认留空）。
- **仅注册 1 个实例时**：`instanceId` 可留空，自动路由到该唯一实例。
- **注册 ≥ 2 个实例时**（即使部分实例离线）：`instanceId` 禁止留空，否则返回 `INSTANCE_REQUIRED`，消息与 `details.instances` 会列出全部实例的 `displayName` 与 `instanceId`，供 Agent 使用实例名称向用户确认。
- **PTC 内规则**：仅在顶层 `beacon_eval` / `beacon_run` 传入 `instanceId`；脚本内调用的任何工具都不支持传入 `instanceId`（传入会返回 `INVALID_PARAMS`），且所有调用均固定在该实例上执行，`state` 按实例隔离。

## 多实例发现

| 工具 | 模式 | 说明 |
|---|---|---|
| `beacon_list_instances` | `READ_ONLY` | 列出所有已注册 Beacon 实例的 `displayName`、`instanceId`、在线状态、版本、世界内状态与安全摘要（默认 `refresh: true` 主动探测） |

## R1 — 观察、查询与基础操控

| 工具 | 模式 | 说明 |
|---|---|---|
| `beacon_health` | `READ_ONLY` | IPC 健康状态、版本、当前 `Screen`、安全状态与桥接延迟 |
| `beacon_get_player` | `READ_ONLY` | 坐标、速度、朝向、生命/饥饿/氧气/摔落、冷却、骑乘/使用/着火/水中标志、手持/光标物品、经验与药水效果 |
| `beacon_get_world` | `READ_ONLY` | 维度、时间、天气、已加载区块、准星 `hitResult` 与附近实体（半径 `1..128`，默认 `32`；上限 `500`，默认 `50`） |
| `beacon_get_blocks` | `READ_ONLY` | 读取客户端已加载方块：单点、包围盒（最大体积 `4096`）或立方体（半径 `0..8`，默认 `3`，结果上限 `512`） |
| `beacon_get_inventory` | `READ_ONLY` | 背包槽位 `0..40`、护甲、副手、当前快捷栏及已打开容器槽位 |
| `beacon_get_performance` | `READ_ONLY` | FPS、帧耗时、集成服务端 MSPT/TPS、JVM 内存与线程数 |
| `beacon_get_mods` | `READ_ONLY` | 已加载 Fabric 模组列表与动态模组工具注册摘要 |
| `beacon_get_registries` | `READ_ONLY` | 分页/过滤查询 `block`、`item`、`entity_type`、`biome`、`mob_effect`、`enchantment`、`data_component_type`（`biome`/`enchantment` 需世界或连接，`RegistryService.java#34`） |
| `beacon_player_control` | `MUTATING` | `set_hotbar_slot`、`look_at`、`attack_entity`、`interact_entity`、`swing_hand`、`disconnect` |

## R2 — 截图、视口、UI 与输入隔离

| 工具 | 模式 | 说明 |
|---|---|---|
| `beacon_screenshot` | `READ_ONLY` | 帧同步 PNG 截图；支持 `includeOverlay`（默认 `false`）、`crop`（`pixel`/`gui`）、`scale`（`(0,1]`）、`maxWidth`/`maxHeight`（等比缩小，`ScreenshotOptions.java#25`）与工作区内 `savePath` |
| `beacon_screen_inspect` | `READ_ONLY` | 检查当前活动 `Screen`、控件树（含嵌套容器控件）与槽位；设 `includeScreenshot=true` 可附带同帧截图及裁剪/缩放参数 |
| `beacon_screen_action` | `MUTATING` | `click_widget`、`set_text`、`focus_widget`、`click_slot`（`PICKUP`/`QUICK_MOVE`/`THROW`/`SWAP`）、`close` |
| `beacon_input_mouse` | `MUTATING` | 合成鼠标事件（`move`、`move_relative`、`click`、`down`、`up`、`scroll`、`drag`、`release_all`）；支持 `gui`/`window` 坐标、修饰键布尔标志、`holdMs`（`0..15000`）与 `steps`（`1..100`）；逻辑按钮 `0/1/2` 自动映射至 GLFW `0/1/2` 或 SDL3 `1/3/2` |
| `beacon_input_keyboard` | `MUTATING` | 合成键盘事件（`press`、`release`、`tap`、`type_text`、`release_all`）；支持 `name` / `sdl_scancode` / `glfw` 编码、修饰键布尔标志、`holdMs`（`0..15000`）与可选 `submit` |
| `beacon_viewport` | 按 `action` | `get` 为 `READ_ONLY`，`set`/`reset` 为 `MUTATING`；默认 `mode: "virtual"`（`320..3840` × `240..2160`，可选 `guiScale` `0..8`），不改变宿主窗口尺寸（`ViewportController.java#20`） |
| `beacon_runtime_control` | 按 `action` | `get` 为 `READ_ONLY`，`set`/`release_all` 为 `MUTATING`；控制 `noHostMouseGrab`、`runInBackground`、`backgroundFps`（`0` 或 `10..260`）、释放宿主鼠标抓取及释放全部 AI 虚拟输入 |
| `beacon_keybindings_list` | `READ_ONLY` | 列出 `KeyMapping` 绑定、默认键、按下状态与受保护标记 |
| `beacon_keybinding_control` | `MUTATING` | `set_down`、`click`、`rebind`（禁止修改或触发受保护的 `key.beacon.abort_ai`，`BeaconKeyMappings.java#95`） |

## R3 — 日志、抓包、字节码、聊天/命令与调试

| 工具 | 模式 | 说明 |
|---|---|---|
| `beacon_logs_read` | `READ_ONLY` | 读取 Log4j2 内存环形缓冲区（容量 `2000` 行，`LogService.java#57`）或 `logs/latest.log`，支持级别与文本过滤 |
| `beacon_logs_copy` | `READ_ONLY` | 校验路径后复制 `<gameDir>/logs/*` 到 MCP 日志目录并计算 SHA-256（默认上限 `10 MiB`，最大 `100 MiB`） |
| `beacon_packet_capture` | `READ_ONLY` | `start`、`stop`、`status`、`inspect`、`clear` Netty 数据包环形缓冲区（容量 `2000`，单次查询上限 `1000`，`PacketCaptureService.java#28`） |
| `beacon_bytecode_export` | `READ_ONLY` | 导出 JVM/Mixin/ClassLoader 类字节码与 ASM 反汇编；可选 `saveToMcpDir` 落盘到工作区字节码目录 |
| `beacon_bytecode_patch` | `MUTATING` | `capabilities`、`redefine`、`restore`；需 `-javaagent` 挂载 `BeaconAgent`，否则返回 `BYTECODE_MODIFY_UNAVAILABLE` |
| `beacon_chat_send` | `MUTATING` | 发送聊天或 `/command`，在 `waitForFeedbackMs`（`0..3000`，默认 `200`）内采集异步反馈 |
| `beacon_chat_read` | `READ_ONLY` | 按 `sinceSeq` 增量读取传入聊天与系统消息缓冲区（容量 `500`，`ChatService.java#29`） |
| `beacon_command_complete` | `READ_ONLY` | 查询命令建议补全、`apply` 文本、Tooltip 与 smart usage；支持 `source: "auto" | "client" | "server"`，与玩家聊天框隔离（`CommandCompletionService.java#135`） |
| `beacon_fabric_events` | `READ_ONLY` | `list`、`inspect`、`trace_enable`、`trace_disable`、`clear_trace` Fabric `ArrayBackedEvent` |
| `beacon_mixin_audit` | `READ_ONLY` | 检查活动 Mixin 环境、阶段、配置文件与目标类 |
| `beacon_jvm_inspect` | `READ_ONLY` | `summary`、`threads`、`gc`（已脱敏敏感属性） |
| `beacon_options_control` | 按 `action` | `get` 为 `READ_ONLY`，`set` 为 `MUTATING`；仅允许安全测试项：`pauseOnLostFocus`、`fov`（`30..110`）、`renderDistance`（`2..32`）、`guiScale`（`0..8`）、`gamma`（`0..5`）、`maxFps`（`10..260`）、`hideGui`、`masterVolume`/`musicVolume`（`0..1`）、`muteAudio`（`OptionsDebugService.java#107`） |

## R4 — 服务器列表与动态模组工具

| 工具 | 模式 | 说明 |
|---|---|---|
| `beacon_servers_list` | `READ_ONLY` | 读取 `servers.dat` 中的多人服务器条目 |
| `beacon_server_connect` | `MUTATING` | `connect`、`disconnect`、`cancel` |
| `beacon_mod_tool` | 按目标工具 | `list`、`describe` 为 `READ_ONLY`；`call` 原子校验并执行目标动态工具声明的 `READ_ONLY` / `MUTATING` 模式（`ModToolRegistry.java#244`、`ModToolRegistry.java#263`）。第三方模组通过 `ModToolRegistry` 或 Fabric `"beacon"` entrypoint（`ModToolRegistrar`）按需注册，不再内置固定第三方模组工具 |

## R5 — 安全状态与控制会话

| 工具 | 模式 | 说明 |
|---|---|---|
| `beacon_safety_status` | `READ_ONLY` | 查看 `state`（`IDLE` / `ACTIVE_CONTROL` / `ABORTED`）、`aborted`、`inputBlocked`、当前会话与暂停快捷键 |
| `beacon_control_session` | `MUTATING` | `begin`、`heartbeat`、`end`、`release`；管理显式多步会话或主动立即释放控制租约与输入（无解锁接口，`SafetyController.java#349`） |

## 观察、等待与 PTC 编排

详见 [PTC 与表达式系统指南](../.agents/skills/beacon/references/ptc-and-expressions.md)：

| 工具 | 模式 | 说明 |
|---|---|---|
| `beacon_observe` | `READ_ONLY` | 单 tick 一致性多分组快照 |
| `beacon_wait_until` | `READ_ONLY` | 客户端 tick 驱动的零反射只读表达式等待器 |
| `beacon_eval` | `READ_ONLY` | 隔离沙盒内的单条只读 JS 表达式求值（暂停态下仍可用） |
| `beacon_run` | `MUTATING` | 隔离沙盒内的多步 async JS 编排，支持持久 `state`、截图附带、自动会话租约与输入清理 |
| `beacon_read_skill` | `READ_ONLY` | 读取 Beacon 技能目录中的 Markdown 文档（`SKILL.md` 及 `references/*.md`）并返回可用文件列表 |

## MCP 资源（`beacon://*`）

| URI | 内容 |
|---|---|
| `beacon://instances` | 全部已注册实例的 `displayName`、`instanceId`、在线状态与安全摘要 |
| `beacon://status` | 实时 `/health`（含 `displayName`）、活动 `Screen`、安全状态与桥接元数据 |
| `beacon://logs/latest` | 内存缓冲区最新 `200` 行日志 |
| `beacon://packets/recent` | 最近 `100` 条捕获的 Netty 数据包 |
| `beacon://events/recent` | 最近 `100` 条已追踪的 Fabric 事件调用 |
| `beacon://mods` | 已加载 Fabric 模组与动态模组工具注册摘要 |
| `beacon://servers` | `servers.dat` 保存的服务器列表 |
| `beacon://viewport` | 虚拟视口、GUI 缩放、窗口聚焦/最小化与后台运行状态 |

## 标准错误码（`RpcErrorCode.java#11`）

| 错误码 | 含义 |
|---|---|
| `UNAUTHORIZED` | Bearer Token 缺失或无效 |
| `METHOD_NOT_FOUND` | 未知 MCP 工具、资源或 RPC 方法 |
| `INVALID_PARAMS` | 参数缺失、类型/范围错误、路径越界或表达式语法错误 |
| `AI_CONTROL_ABORTED` | 玩家已暂停 AI 控制，须等待玩家手动 `/beacon unlock` |
| `NOT_IN_WORLD` | 需要在世界内或已连接服务器时才能执行 |
| `NO_ACTIVE_SCREEN` | 当前没有打开的 `Screen` |
| `WIDGET_NOT_FOUND` | 目标控件不存在或不可匹配 |
| `BYTECODE_MODIFY_UNAVAILABLE` | 未挂载 `-javaagent` 或不支持类重定义 |
| `BYTECODE_PATCH_FAILED` | `redefineClasses` 或恢复失败 |
| `MOD_NOT_AVAILABLE` | 软依赖模组未安装或不可用 |
| `CLIENT_THREAD_TIMEOUT` | 客户端主线程未在超时内完成任务 |
| `EXECUTION_ERROR` | 运行时执行异常（含沙盒崩溃或序列化失败） |
| `BRIDGE_MOD_UNREACHABLE` | Bridge 无法连接 Mod IPC 服务（或配置的发现文件缺失/无效） |
| `BRIDGE_TIMEOUT` | Bridge 到 Mod 的 HTTP 请求超时 |
| `INSTANCE_REQUIRED` | 已注册多个实例且工具调用/资源读取未指定 `instanceId`（含全部实例的 `displayName`） |
| `INSTANCE_NOT_FOUND` | 指定的 `instanceId` 未注册（含可用实例的 `displayName`） |

*注：`ptc-runtime.mjs` 还会产生沙盒专用错误码 `PTC_TIMEOUT`、`PTC_BUDGET_EXCEEDED` 与 `READ_ONLY_VIOLATION`（`ptc-runtime.mjs#824`、`ptc-runtime.mjs#920`、`ptc-runtime.mjs#968`、`ptc-runtime.mjs#1141`）。*
