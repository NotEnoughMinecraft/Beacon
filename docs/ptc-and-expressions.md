# Beacon PTC 与表达式系统指南

Beacon 在 **Mod 端**与 **Bridge 端**各提供一层组合原语，避免多步观察/等待/循环逻辑反复往返模型上下文或落盘临时脚本。

```mermaid
flowchart LR
  AI["AI / MCP Client"] -->|"beacon_eval / beacon_run"| Bridge["mcp-bridge (Node >=22)"]
  Bridge -->|"node --permission + vm"| Sandbox["隔离沙盒进程"]
  Sandbox -->|"白名单/预算受控调用"| Bridge
  Bridge -->|"POST /rpc"| Mod["Beacon Mod (Java 25)"]
  Mod -->|"beacon/observe"| Snap["单 tick 快照"]
  Mod -->|"beacon/wait_until"| Tick["END_CLIENT_TICK 等待器"]
```

- **Mod 端（Java 25）**：`ObserveService.java#92` 提供同帧多分组快照，`WaitUntilService.java#62` 提供基于 `ReadOnlyExpr` 的零反射 tick 级条件等待。
- **Bridge 端（Node.js）**：`ptc-runtime.mjs#527` 在零环境变量隔离进程中运行 `beacon_eval`（只读表达式）与 `beacon_run`（完整 async 编排），中间数据留在沙盒内存，只返回精简结果与最多 `4` 张附加截图。

---

## 1. `beacon_observe`（`READ_ONLY`）

在单次 Minecraft client tick 内一次取回多个只读分组，消除多次 HTTP 往返引起的帧间状态撕裂。

| 参数 | 类型 | 默认值 | 说明 |
|---|---|---|---|
| `include` | `string[]` | `["player","world","screen","safety"]` | 可选：`player`、`world`、`blocks`、`inventory`、`screen`、`chat`、`packets`、`performance`、`safety`（`ObserveService.java#36`） |
| `entityRadius` / `entityLimit` / `entityType` | `number` / `integer` / `string` | `32` / `50` / - | 实体查询范围（半径 `1..128`，上限 `1..500`）与类型子串过滤 |
| `blockRadius` / `blockCenter` / `blockFrom` / `blockTo` | `integer` / `{x,y,z}` | `3` / - | 方块查询范围（半径 `0..8`，包围盒最大体积 `4096`） |
| `excludeAir` / `blockFilter` / `blockLimit` | `boolean` / `string` / `integer` | `false` / - / `256` | 方块过滤与数量上限（`1..512`） |
| `chatSinceSeq` / `chatLimit` | `integer` | `0` / `20` | 增量聊天读取（上限 `500`） |
| `packetSinceSeq` / `packetLimit` / `packetDirection` / `packetFilter` | `integer` / `string` | `0` / `50` / `"ALL"` / - | 增量数据包读取（上限 `1000`） |

顶层始终包含 `timestampMs`、`inWorld`、`gameTime`、`latestChatSeq`、`latestPacketSeq`。在菜单界面（`inWorld: false`）下，`gameTime`、`player`、`world`、`blocks`、`inventory` 返回 `null`，其余分组正常返回（`ObserveService.java#101-184`）。

---

## 2. `beacon_wait_until`（`READ_ONLY`）

挂载于 `ClientTickEvents.END_CLIENT_TICK`（`WaitUntilService.java#175`）。注册时先解析 `ReadOnlyExpr` 并静态分析 `referencedSections()`（`ReadOnlyExpr.java#106`），**只采集表达式真正引用的分组**，并在第 0 tick 立即求值一次。

| 参数 | 类型 | 默认值 | 说明 |
|---|---|---|---|
| `expr` | `string` | 必填 | 只读条件表达式（最长 `4096` 字符） |
| `timeoutMs` | `integer` | `10000` | 最长等待时间（`1..60000` ms） |
| `pollEveryTicks` | `integer` | `1` | 每隔多少 client tick 求值一次（`1..200`） |
| `stopOnAbort` | `boolean` | `true` | 玩家触发 `ABORTED` 时是否立即以 `reason: "ABORTED"` 返回 |
| `includeSnapshot` | `boolean` | `true` | 返回结果是否附带最后一次快照 |
| `entityRadius` / `entityLimit` | `number` / `integer` | `32` / `50` | 引用 `world` 或 `hasEntity` 时生效 |
| `blockRadius` / `blockFilter` / `excludeAir` | `integer` / `string` / `boolean` | `3` / - / `true` | 引用 `blocks` 或 `hasBlock` 时生效（`blockLimit` 固定为 `512`） |
| `packetDirection` / `packetFilter` | `string` | `"ALL"` / - | 引用 `packets` 或 `hasPacket` 时生效 |

返回值均包含 `matched`、`reason`（`MATCHED` / `ABORTED` / `TIMEOUT`）、`expr`、`ticks`、`elapsedMs`、`lastValue` 及可选 `snapshot`。语法错误或未知函数直接返回 `INVALID_PARAMS`。

### `ReadOnlyExpr` 规则与内建函数

- **边界限制**（`ReadOnlyExpr.java#28-31`）：无反射、无循环；最大长度 `4096` 字符、最大嵌套深度 `24`、单次求值最多 `2000` 步、函数最多 `16` 个参数。
- **语法**：数字、单/双引号字符串、布尔、`null`、数组、对象；算术/比较/短路逻辑/一元/三元运算符；空安全属性导航（路径缺失时返回 `null` 而非抛错）。
- **内置变量**（`ReadOnlyExpr.java#883`）：`inWorld`、`gameTime`、`ticks`、`elapsedMs`、`startChatSeq`、`startPacketSeq`、`startGameTime` 及各快照分组名。
- **内建函数**（`ReadOnlyExpr.java#941-1085`）：
  - 数学：`abs`、`sqrt`、`floor`、`ceil`、`round`、`clamp`、`min`、`max`
  - 几何：`dist`、`distXZ`（接受 `{x,y,z}` 或 `[x,y,z]`）
  - 字符串/集合：`len`、`contains`（字符串不区分大小写）、`startsWith`、`endsWith`、`lower`、`upper`
  - 游戏状态：`countItem`、`hasItem`、`hasEffect`、`hasBlock`、`hasEntity`、`hasChat`（默认自 `startChatSeq`）、`hasPacket`（默认自 `startPacketSeq`）
  - 基线变化：`changed(path)`、`delta(path)`（相对等待启动时刻的基线快照）

---

## 3. `beacon_eval`（`READ_ONLY`）

在隔离进程内求值单条 JS 表达式（支持 `await`，结果隐式返回）。玩家暂停 AI 后依然可用。

- `expr`（必填）：待求值的 JavaScript 表达式。
- `sources` / `observeParams`（可选）：预执行一次 `beacon/observe` 并注入同名顶层变量（含别名 `inv`、`perf` 与完整 `data`）。
- 默认上限：`timeoutMs: 5000`（`100..15000`）、`maxToolCalls: 16`（`1..64`）、`maxOutputChars: 16000`（`500..64000`）。

**只读白名单**（`ptc-runtime.mjs#14`、`ptc-runtime.mjs#941`）：
- 仅允许白名单内的只读工具；`beacon_logs_copy` 不在白名单内。
- `beacon_viewport`、`beacon_runtime_control`、`beacon_options_control` 仅允许 `action: "get"`。
- 禁止 `beacon_screenshot` 传 `savePath`、禁止 `beacon_bytecode_export` 传 `saveToMcpDir: true`。
- 禁止递归调用 `beacon_eval` 或 `beacon_run`。

---

## 4. `beacon_run`（`MUTATING`）

在隔离进程内执行多步 `async` JavaScript 脚本，支持循环、条件、跨调用 `state` 与 `console` 日志收集。

| 参数 | 默认值 | 说明 |
|---|---|---|
| `code` | 必填 | `async` JS 函数体（最长 `65536` 字符，`ptc-runtime.mjs#557`） |
| `sources` / `observeParams` | - | 执行前预取一次 `beacon/observe` 快照 |
| `timeoutMs` | `10000` | 硬超时（`100..60000` ms，超时 `SIGKILL`） |
| `maxToolCalls` | `64` | 单次工具调用预算（`1..256`） |
| `maxOutputChars` | `16000` | 返回值 JSON 字符上限（`500..64000`，超出截断为预览） |
| `maxLogEntries` | `50` | `console` 捕获条数上限（`0..200`） |
| `resetState` / `persistState` | `false` / `true` | 跨调用内存 `state`；仅成功完成且对象大小 `<= 256 KB` 时持久化 |
| `autoReleaseInputs` | `true` | 完成、报错或超时且未中止时自动释放 AI 按住的输入 |
| `manageSession` | `true` | 首次 `MUTATING` 调用自动 `begin` 并在运行期间每 `5s` 续约（TTL `15s`），结束时 `end` |

### 沙盒内置函数与 `beacon.*` 门面

- **辅助函数**：`sleep(ms)`、`waitFor(fn, { timeoutMs, intervalMs })`、`vec(x, y, z)`、`dist(a, b)`、`distXZ(a, b)`、`wrapYaw(deg)`、`yawDiff(from, to)`、`anglesTo(from, to, { eyeHeight })`（遵循 MC 约定：`+Z` 为 yaw `0`，`+X` 为 yaw `-90`，仰视为负 pitch）、`diff(before, after, maxEntries)`、`console.log/info/warn/error`。
- **只读门面**（`eval` 与 `run` 均可用）：`call`、`health`、`player`、`world`、`blocks`、`inventory`/`inv`、`performance`/`perf`、`mods`、`registries`、`observe`、`waitUntil`、`screen`、`keybindings`、`logs`、`packets`、`chatRead`、`commandComplete`、`fabricEvents`、`mixinAudit`、`jvmInspect`、`optionsGet`、`viewportGet`、`runtimeGet`、`servers`、`integrations`、`accounts`、`viaVersions`、`safety`、`screenshot`、`attachImage`。
- **控制门面**（仅 `run` 可用）：`playerControl`、`hotbar`、`lookAt`、`attack`、`interact`、`swing`、`screenAction`、`clickWidget`、`setText`、`focusWidget`、`clickSlot`、`closeScreen`、`mouse`、`key`、`pressKey`、`releaseKey`、`tapKey`、`typeText`、`releaseAll`、`viewportSet`、`viewportReset`、`runtimeSet`、`keybindControl`、`chatSend`、`optionsSet`、`serverConnect`、`accountSwitch`、`viaSetVersion`、`bytecodePatch`、`controlSession`。

*调用 `screenshot` 或 `screen` 时传入 `attach: true`（或调用 `attachImage`）会把 PNG 作为 MCP `image` 内容块返回，JS 对象内仅保留元数据与 `imageId`（单次运行上限 `4` 张，`ptc-runtime.mjs#6`）。*

---

## 隔离与安全边界

- 沙盒通过 `node --permission --input-type=module` 与空 `env: {}` 启动（`ptc-runtime.mjs#599`、`ptc-runtime.mjs#1024`），沙盒看不到 `BEACON_IPC_TOKEN` 与宿主环境变量。
- 用户代码在禁用 `codeGeneration` 与动态 `import()` 的 `node:vm` 上下文内运行，屏蔽 `process`、`require`、`fs`、`fetch`、`WebSocket` 等全局对象。
- 一旦遇到 `AI_CONTROL_ABORTED`，父进程立即 `SIGKILL` 沙盒且不再下发 `releaseAllInputs`（Mod 端中止流程已释放输入）。
- **已知边界**：Node 24 的 `--permission` 阻断文件系统、子进程、worker 与原生扩展，但不提供独立网络权限开关；网络隔离依赖 `node:vm`、屏蔽全局网络对象及无 Token 的空环境。

---

## 简短示意

以下仅用于人类理解表达形式：

- **筛选附近实体并算角（`beacon_eval`）**：传入 `sources: ["player", "world"]`，表达式中直接访问 `player.pos`、`world.nearbyEntities` 与 `anglesTo(...)`。
- **条件等待（`beacon_wait_until`）**：表达式如 `changed('player.yaw')` 或 `distXZ(player.pos, { x: 10, z: 4 }) < 1.5`。
- **多步编排与截图确认（`beacon_run`）**：在脚本内用 `state` 暂存前后快照、通过 `await beacon.waitUntil(...)` 等状态收敛、以 `await beacon.screenshot({ attach: true })` 附上视觉结果并只 `return` 摘要对象。
