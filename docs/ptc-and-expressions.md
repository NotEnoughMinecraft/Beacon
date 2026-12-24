# Beacon PTC 与表达式系统指南

本文说明 Beacon 的两层表达式与 Programmatic Tool Calling（PTC）能力，避免 AI 在常规玩法、UI 自动化和回归测试中频繁编写外部脚本或把大量中间 JSON 塞进上下文。

---

## 总体分工

```mermaid
flowchart LR
  AI["AI / MCP Client"] -->|"beacon_eval / beacon_run"| Bridge["mcp-bridge (Node >=22)"]
  Bridge -->|"node --permission + vm"| Sandbox["Isolated Sandbox Process"]
  Sandbox -->|"IPC tool calls"| Bridge
  Bridge -->|"HTTP/1.1 POST /rpc"| Mod["Beacon Fabric Mod (Java 25)"]
  Mod -->|"beacon/observe"| Snapshot["Single-tick Snapshot"]
  Mod -->|"beacon/wait_until"| Tick["ClientTickEvents END_CLIENT_TICK"]
  Mod -->|"RpcDispatcher + SafetyController"| Game["Minecraft Client"]
```

- **Mod 端（Java 25，26.1–26.4 共用）**：提供低开销、零反射的 `beacon/observe` 同帧快照与 `beacon/wait_until` client tick 条件等待。
- **Bridge 端（Node.js 零外部依赖）**：提供 `beacon_eval`（只读表达式）与 `beacon_run`（完整 async PTC 编排），中间数据留在隔离进程内存里，只返回精简结果与可选截图。

---

## 1. `beacon_observe`（`READ_ONLY`）

在单次 Minecraft client tick 内一次取回多个只读分组，避免多次 HTTP 往返带来的帧间状态撕裂。

### 参数
| 字段 | 类型 | 默认值 | 说明 |
|---|---|---|---|
| `include` | `string[]` | `["player","world","screen","safety"]` | 可选：`player`, `world`, `blocks`, `inventory`, `screen`, `chat`, `packets`, `performance`, `safety` |
| `entityRadius` | `number` | `32` | 实体搜索半径（`1..128`） |
| `entityLimit` | `integer` | `50` | 实体数量上限（`1..500`） |
| `entityType` | `string` | - | 实体类型子串过滤 |
| `blockRadius` | `integer` | `3` | 方块立方体半径（`0..8`） |
| `blockCenter` / `blockFrom` / `blockTo` | `{x,y,z}` | - | 可选方块查询范围（与 `beacon_get_blocks` 相同） |
| `excludeAir` | `boolean` | `false` | 是否过滤空气方块 |
| `blockFilter` | `string` | - | 方块 ID 子串过滤 |
| `blockLimit` | `integer` | `256` | 方块数量上限（`1..512`） |
| `chatSinceSeq` / `chatLimit` | `integer` | `0` / `20` | 增量聊天读取 |
| `packetSinceSeq` / `packetLimit` | `integer` | `0` / `50` | 增量数据包读取 |
| `packetDirection` | `string` | `"ALL"` | `ALL` / `INBOUND` / `OUTBOUND` |
| `packetFilter` | `string` | - | 数据包类名/摘要子串过滤 |

顶层始终返回 `timestampMs`、`inWorld`、`gameTime`、`latestChatSeq`、`latestPacketSeq`。在标题/菜单界面（`inWorld: false`）时，世界相关分组安全返回 `null`，`screen`/`chat`/`packets`/`performance`/`safety` 仍正常返回。

---

## 2. `beacon_wait_until`（`READ_ONLY`）

挂载在 `ClientTickEvents.END_CLIENT_TICK` 上的条件等待器。注册时会先解析并校验表达式，再根据 AST 静态分析出的 `referencedSections()` **只采集表达式用到的快照分组**。

### 参数
| 字段 | 类型 | 默认值 | 说明 |
|---|---|---|---|
| `expr` | `string` | 必填 | 只读条件表达式（最大 `4096` 字符） |
| `timeoutMs` | `integer` | `10000` | 最长等待毫秒（`1..60000`） |
| `pollEveryTicks` | `integer` | `1` | 每隔多少 client tick 求值一次（`1..200`） |
| `stopOnAbort` | `boolean` | `true` | 玩家按 `F8` 中止后是否立即以 `reason: "ABORTED"` 返回 |
| `includeSnapshot` | `boolean` | `true` | 返回体是否附带最后一次快照 |
| `entityRadius` / `entityLimit` | `number`/`integer` | `32` / `50` | 引用 `world` 或 `hasEntity` 时生效 |
| `blockRadius` / `blockFilter` / `excludeAir` | `integer`/`string`/`boolean` | `3` / - / `true` | 引用 `blocks` 或 `hasBlock` 时生效（`blockLimit` 自动取 `512`） |
| `packetDirection` / `packetFilter` | `string` | `"ALL"` / - | 引用 `packets` 或 `hasPacket` 时生效 |

### 返回值
条件满足、中止或超时均以正常 JSON 返回（便于 PTC 脚本直接分支）：
```json
{
  "matched": true,
  "reason": "MATCHED",
  "expr": "changed('player.yaw')",
  "ticks": 2,
  "elapsedMs": 103,
  "lastValue": true,
  "snapshot": { "...": "..." }
}
```
`reason` 取值为 `MATCHED`、`ABORTED` 或 `TIMEOUT`。语法错误或未知函数会立即返回 `INVALID_PARAMS`。

### `ReadOnlyExpr` 语法与内建函数
- **限制**：无反射、无循环、最大长度 `4096` 字符、最大真实递归嵌套深度 `24`、单次求值最多 `2000` 步、函数最多 `16` 个参数。
- **字面量与运算符**：数字、单/双引号字符串、布尔、`null`、数组 `[...]`、对象 `{x, y, z}`；`+ - * / %`、`== != === !==`、`< <= > >=`、`&& ||`（短路）、`! - +`、三元 `a ? b : c`。
- **Null-safe 导航**：`world.hitResult.blockId == 'minecraft:stone'` 在未对准方块时返回 `false` 而非抛错。
- **内置变量**：`inWorld`、`gameTime`、`ticks`、`elapsedMs`、`startChatSeq`、`startPacketSeq`、`startGameTime`，以及各快照分组名。
- **内建函数**：
  - 数学：`abs(x)`、`min(...)`、`max(...)`、`floor(x)`、`ceil(x)`、`round(x)`、`sqrt(x)`、`clamp(x, lo, hi)`
  - 几何：`dist(a, b)`、`distXZ(a, b)`（支持 `{x,y,z}` 或 `[x,y,z]`）
  - 字符串/集合：`len(x)`、`contains(haystack, needle)`（字符串大小写不敏感）、`startsWith(s, p)`、`endsWith(s, p)`、`lower(s)`、`upper(s)`
  - 游戏状态：`countItem(id)`、`hasItem(id, minCount?)`、`hasEffect(id)`、`hasBlock(id)`、`hasEntity(substr, maxDist?)`、`hasChat(substr, sinceSeq?)`（默认从 `startChatSeq` 起）、`hasPacket(substr, dir?, sinceSeq?)`（默认从 `startPacketSeq` 起）
  - 基线变化：`changed(path)`、`delta(path)`（对比 `wait_until` 启动时刻的基线快照）

---

## 3. `beacon_eval`（`READ_ONLY`）

在隔离进程内求值单条 JS 表达式（支持 `await`，结果隐式返回）。玩家按 `F8` 中止 AI 后依然可用。

### 关键参数
- `expr`（必填）：JavaScript 表达式。
- `sources`（可选）：预先通过一次 `beacon/observe` 拉取并注入为顶层同名变量（如 `player`, `world`, `blocks`, `inventory`/`inv`, `screen`, `chat`, `packets`, `performance`/`perf`, `safety`, `data`）。
- `observeParams`（可选）：透传给 `beacon/observe` 的额外参数。
- `timeoutMs`（默认 `5000`，上限 `15000`）、`maxToolCalls`（默认 `16`，上限 `64`）、`maxOutputChars`（默认 `16000`，上限 `64000`）。

### 只读强约束
- 仅允许调用只读工具白名单；`beacon_viewport`、`beacon_runtime_control`、`beacon_options_control` 仅允许 `action: "get"`。
- 禁止 `beacon_screenshot` 使用 `savePath`、禁止 `beacon_bytecode_export` 使用 `saveToMcpDir: true`、禁止 `beacon_logs_copy` 写盘。
- 禁止递归调用 `beacon_eval` 或 `beacon_run`。

---

## 4. `beacon_run`（`MUTATING`）

在隔离进程内执行多步 `async` JavaScript PTC 编排脚本，支持循环、条件分支、局部变量、跨调用 `state` 与 `return` 摘要。

### 关键参数
| 字段 | 默认值 | 说明 |
|---|---|---|
| `code` | 必填 | async JS 函数体（支持 `await`、`console.log`、`state`、`return`） |
| `sources` / `observeParams` | - | 执行前单次预取快照 |
| `timeoutMs` | `10000` | 硬超时（`100..60000` ms，超时立即 `SIGKILL`） |
| `maxToolCalls` | `64` | 单次运行工具调用预算（`1..256`） |
| `maxOutputChars` | `16000` | 返回值 JSON 字符上限（超出返回 `truncated: true` 预览） |
| `maxLogEntries` | `50` | `console` 捕获条数上限（`0..200`） |
| `resetState` / `persistState` | `false` / `true` | 管理跨调用内存 `state`（仅成功完成且 `<= 256 KB` 时持久化） |
| `autoReleaseInputs` | `true` | 完成/报错/超时且未 abort 时自动释放 AI 按住的键鼠 |
| `manageSession` | `true` | 首次 mutating 调用时自动 `begin` 并每 5s `heartbeat` R5 控制会话 |

### 沙盒内置工具函数
- 流程与时间：`sleep(ms)`、`waitFor(fn, { timeoutMs, intervalMs })`
- 数学与几何：`vec(x, y, z)`、`dist(a, b)`、`distXZ(a, b)`、`wrapYaw(deg)`、`yawDiff(from, to)`、`anglesTo(from, to, { eyeHeight })`（遵循 Minecraft yaw/pitch 约定：+Z 为 yaw 0、+X 为 yaw -90、仰视为负 pitch）
- 差异对比：`diff(before, after, maxEntries = 80)`
- 日志：`console.log / info / warn / error`（截断返回在 `logs` 字段）

### `beacon.*` 门面方法
- **只读（`beacon_eval` & `beacon_run`）**：`call(toolName, args)`、`health()`、`player()`、`world(args)`、`blocks(args)`、`inventory()`/`inv()`、`performance()`/`perf()`、`mods()`、`registries(args)`、`observe(args)`、`waitUntil(exprOrOpts, opts)`、`screen({ includeScreenshot, attach, ... })`、`keybindings(args)`、`logs(args)`、`packets(args)`、`chatRead(args)`、`commandComplete(argsOrInput)`、`fabricEvents(args)`、`mixinAudit()`、`jvmInspect(args)`、`optionsGet()`、`viewportGet()`、`runtimeGet()`、`servers()`、`integrations()`、`accounts()`、`viaVersions()`、`safety()`、`screenshot({ attach, scale, maxWidth, maxHeight, crop, ... })`、`attachImage(shotOrId)`
- **控制（仅 `beacon_run`）**：`playerControl(args)`、`hotbar(slot)`、`lookAt(targetOrYaw, pitch?)`、`attack(entityId)`、`interact(entityId, hand?)`、`swing(hand?)`、`screenAction(args)`、`clickWidget(matchOrIndex)`、`setText(matchOrIndex, text)`、`focusWidget(matchOrIndex, focused?)`、`clickSlot(slotIndex, opts?)`、`closeScreen()`、`mouse(args)`、`key(args)`、`pressKey(key, holdMs?)`、`releaseKey(key)`、`tapKey(key, holdMs?)`、`typeText(text, submit?)`、`releaseAll()`、`viewportSet(args)`、`viewportReset()`、`runtimeSet(args)`、`keybindControl(args)`、`chatSend(message, waitForFeedbackMs?)`、`optionsSet(options)`、`serverConnect(args)`、`accountSwitch(args)`、`viaSetVersion(version)`、`bytecodePatch(args)`、`controlSession(args)`

*(调用 `beacon.screenshot({ attach: true })` 或 `beacon.attachImage(shot)` 会把 PNG 作为 MCP `image` content block 附带返回，JS 对象里只保留元数据与 `imageId`，不会把 base64 塞进返回值。最多附带 4 张。)*

---

## 安全与隔离说明

- 子进程使用 `node --permission --input-type=module` 启动，传入空 `env: {}`（沙盒不可见 `BEACON_IPC_TOKEN` 与宿主环境变量），并通过 IPC 通道与父进程通信。
- 用户代码运行于 `node:vm`（`codeGeneration: { strings: false, wasm: false }`），禁止动态 `import()`，不注入 `process`、`require`、`fs`、`fetch`、`WebSocket`。
- 遇 `AI_CONTROL_ABORTED`（玩家按下 `F8` 或执行 `/beacon abort`）时，父进程立即 `SIGKILL` 沙盒且不再发送 mutating 的 `releaseAllInputs`（Mod 端中止流程已释放输入）。
- **已知边界**：Node 24 的 `--permission` 阻断文件系统、子进程、worker 和原生扩展，但目前不包含独立网络权限开关；因此网络隔离依赖 `node:vm`、屏蔽全局网络对象及无 Token 的空环境变量。

---

## 常用示例

### 筛选附近僵尸并计算瞄准角度（`beacon_eval`）
```json
{
  "sources": ["player", "world"],
  "expr": "world.nearbyEntities.filter(e => e.type.includes('zombie')).map(e => ({ id: e.id, d: e.distance, aim: anglesTo(player.pos, e.pos, { eyeHeight: 1.62 }) }))"
}
```

### 按住前进直到靠近目标并截图确认（`beacon_run`）
```js
const start = await beacon.observe({ include: ["player", "inventory"] });
state.beforeInv = start.inventory;
const aim = anglesTo(start.player.pos, [10, 64, 4]);
await beacon.lookAt(aim.yaw, aim.pitch);
await beacon.pressKey("KEY_W");
const arrived = await beacon.waitUntil(
  "distXZ(player.pos, { x: 10, z: 4 }) < 1.5",
  { timeoutMs: 8000, includeSnapshot: false }
);
await beacon.releaseKey("KEY_W");
const shot = await beacon.screenshot({ attach: true });
return { arrived: arrived.matched, reason: arrived.reason, ticks: arrived.ticks, shot: shot.imageId };
```

### 对比操作前后背包差异（`beacon_run`）
```js
const after = await beacon.inv();
return diff(state.beforeInv?.slots, after.slots, 30);
```
