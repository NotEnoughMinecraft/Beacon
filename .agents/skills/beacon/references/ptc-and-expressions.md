# Beacon PTC & Expression System Reference

> Source markers (`FileName.ext#line`) below refer to the Beacon repository (`https://github.com/NotEnoughMinecraft/Beacon`) or the user's local checkout.

Beacon provides composition primitives on both the **Mod side** and the **Bridge side**, avoiding repeated model round-trips and temporary scripts on disk for multi-step observation, waiting, and loops.

```mermaid
flowchart LR
  AI["AI / MCP Client"] -->|"beacon_eval / beacon_run"| Bridge["mcp-bridge (Node >=22)"]
  Bridge -->|"node --permission + vm"| Sandbox["Isolated Sandbox Process"]
  Sandbox -->|"Allowlist & Budget-Gated Calls"| Bridge
  Bridge -->|"POST /rpc"| Mod["Beacon Mod (Java 25)"]
  Mod -->|"beacon/observe"| Snap["Single-Tick Snapshot"]
  Mod -->|"beacon/wait_until"| Tick["END_CLIENT_TICK Waiter"]
```

- **Mod side (Java 25)**: `ObserveService.java#97` captures consistent multi-section snapshots within a single client tick, and `WaitUntilService.java#67` provides zero-reflection tick-driven condition waiting powered by `ReadOnlyExpr`.
- **Bridge side (Node.js)**: `ptc-runtime.mjs#636` executes `beacon_eval` (read-only expression) and `beacon_run` (multi-step async orchestration) in a minimal-environment isolated process, keeping intermediate data in sandbox memory and returning only a compact result plus up to `4` attached screenshots.
- **Instance pinning**: Pass optional `instanceId` on `beacon_eval` or `beacon_run` itself (omitted only when a single instance is registered). All inner calls (including `sources` prefetch, `beacon.*` helpers, managed session calls, and cleanup) execute against that single pinned instance, persistent `state` is isolated per instance, `beacon_list_instances` is blocked inside PTC, and passing `instanceId` to any tool inside PTC fails with `INVALID_PARAMS` (`ptc-runtime.mjs#909`, `ptc-runtime.mjs#912`).

---

## 1. `beacon_observe` (`READ_ONLY`)

Captures multiple read-only sections inside a single Minecraft client tick, eliminating cross-frame state skew from separate HTTP round-trips.

| Parameter | Type | Default | Description |
|---|---|---|---|
| `include` | `string[]` | `["player","world","screen","safety"]` | Sections: `player`, `world`, `blocks`, `inventory`, `screen`, `chat`, `packets`, `performance`, `safety` (`ObserveService.java#41`) |
| `entityRadius` / `entityLimit` / `entityType` | `number` / `integer` / `string` | `32` / `50` / - | Entity query bounds (radius `1..128`, limit `1..500`) and substring type filter |
| `blockRadius` / `blockCenter` / `blockFrom` / `blockTo` | `integer` / `{x,y,z}` | `3` / - | Block query region (radius `0..8`, max bounding-box volume `4096`) |
| `excludeAir` / `blockFilter` / `blockLimit` | `boolean` / `string` / `integer` | `false` / - / `256` | Block filtering and entry limit (`1..512`) |
| `chatSinceSeq` / `chatLimit` | `integer` | `0` / `20` | Incremental chat read (limit `500`) |
| `packetSinceSeq` / `packetLimit` / `packetDirection` / `packetFilter` | `integer` / `string` | `0` / `50` / `"ALL"` / - | Incremental packet read (limit `1000`) |

Top-level fields always include `timestampMs`, `inWorld`, `gameTime`, `latestChatSeq`, and `latestPacketSeq`. On menu screens (`inWorld: false`), `gameTime`, `player`, `world`, `blocks`, and `inventory` are `null`, while the remaining sections return normally (`ObserveService.java#106-189`).

---

## 2. `beacon_wait_until` (`READ_ONLY`)

Attached to `ClientTickEvents.END_CLIENT_TICK` (`WaitUntilService.java#180`). On registration, it parses `ReadOnlyExpr` and statically computes `referencedSections()` (`ReadOnlyExpr.java#111`) so **only referenced sections are sampled**, evaluating immediately on tick 0.

| Parameter | Type | Default | Description |
|---|---|---|---|
| `expr` | `string` | required | Read-only condition expression (max `4096` chars) |
| `timeoutMs` | `integer` | `10000` | Maximum wait time (`1..60000` ms) |
| `pollEveryTicks` | `integer` | `1` | Evaluate every N client ticks (`1..200`) |
| `stopOnAbort` | `boolean` | `true` | Return immediately with `reason: "ABORTED"` when the player triggers `ABORTED` |
| `includeSnapshot` | `boolean` | `true` | Include the final snapshot in the response |
| `entityRadius` / `entityLimit` | `number` / `integer` | `32` / `50` | Applied when `world` or `hasEntity` is referenced |
| `blockRadius` / `blockFilter` / `excludeAir` | `integer` / `string` / `boolean` | `3` / - / `true` | Applied when `blocks` or `hasBlock` is referenced (`blockLimit` is fixed at `512`) |
| `packetDirection` / `packetFilter` | `string` | `"ALL"` / - | Applied when `packets` or `hasPacket` is referenced |

Responses always include `matched`, `reason` (`MATCHED` / `ABORTED` / `TIMEOUT`), `expr`, `ticks`, `elapsedMs`, `lastValue`, and optional `snapshot`. Syntax errors and unknown functions return `INVALID_PARAMS`.

### `ReadOnlyExpr` Rules & Built-In Functions

- **Limits** (`ReadOnlyExpr.java#33-36`): no reflection, no loops; max length `4096` chars, max nesting depth `24`, max `2000` evaluation steps per tick, max `16` arguments per function call.
- **Syntax**: numbers, single/double-quoted strings, booleans, `null`, arrays, objects; arithmetic, comparison, short-circuit logical, unary, and ternary operators; null-safe property navigation (missing paths evaluate to `null` rather than throwing).
- **Built-in variables** (`ReadOnlyExpr.java#888`): `inWorld`, `gameTime`, `ticks`, `elapsedMs`, `startChatSeq`, `startPacketSeq`, `startGameTime`, and each snapshot section name.
- **Built-in functions** (`ReadOnlyExpr.java#946-1098`):
  - Math: `abs`, `sqrt`, `floor`, `ceil`, `round`, `clamp`, `min`, `max`
  - Geometry: `dist`, `distXZ` (accept `{x,y,z}` or `[x,y,z]`)
  - Strings & collections: `len`, `contains` (case-insensitive for strings), `startsWith`, `endsWith`, `lower`, `upper`
  - Game state: `countItem`, `hasItem`, `hasEffect`, `hasBlock`, `hasEntity`, `hasChat` (defaults to `startChatSeq`), `hasPacket` (defaults to `startPacketSeq`)
  - Baseline diff: `changed(path)`, `delta(path)` (relative to the snapshot captured when waiting started)

---

## 3. `beacon_eval` (`READ_ONLY`)

Evaluates a single JavaScript expression inside the isolated sandbox process (`await` supported; result is implicitly returned). Remains available while AI control is paused (`ABORTED`).

- `expr` (required): JavaScript expression to evaluate.
- `instanceId` (optional): Target Beacon instance ID (required when multiple instances are registered; pinned for the entire evaluation).
- `sources` / `observeParams` (optional): pre-runs `beacon/observe` and injects matching top-level variables (plus aliases `inv`, `perf`, and full `data`).
- Defaults & bounds: `timeoutMs: 5000` (`100..15000`), `maxToolCalls: 16` (`1..64`), `maxOutputChars: 16000` (`500..64000`).

**Read-only allowlist** (`ptc-runtime.mjs#19`, `ptc-runtime.mjs#1138`):
- Permits only allowlisted read-only tools; `beacon_logs_copy` and `beacon_list_instances` are excluded.
- `beacon_viewport`, `beacon_runtime_control`, and `beacon_options_control` permit only `action: "get"`.
- `beacon_mod_tool` permits `list` and `describe`, and allows `call` only with parent-enforced read-only verification (`ModToolRegistry.java#274`); invoking a `MUTATING` dynamic mod tool fails atomically with `READ_ONLY_VIOLATION` (`ptc-runtime.mjs#968`).
- Forbids `savePath` on `beacon_screenshot` and `saveToMcpDir: true` on `beacon_bytecode_export`.
- Forbids recursive calls to `beacon_eval` or `beacon_run`, forbids `beacon_list_instances`, and forbids `instanceId` on any inner tool call.

---

## 4. `beacon_run` (`MUTATING`)

Executes a multi-step `async` JavaScript body inside the isolated sandbox process with loops, conditionals, persistent cross-call `state`, and `console` log capture.

| Parameter | Default | Description |
|---|---|---|
| `code` | required | `async` JS function body (max `65536` chars, `ptc-runtime.mjs#677`) |
| `instanceId` | - | Optional target Beacon instance ID (required when multiple instances are registered; pins all inner calls and isolates `state`) |
| `sources` / `observeParams` | - | Pre-fetches one `beacon/observe` snapshot before execution |
| `timeoutMs` | `10000` | Hard timeout (`100..60000` ms; terminates sandbox with `SIGKILL`) |
| `maxToolCalls` | `64` | Per-run tool call budget (`1..256`) |
| `maxOutputChars` | `16000` | JSON character cap for the returned value (`500..64000`; truncated preview beyond cap) |
| `maxLogEntries` | `50` | Maximum captured `console` entries (`0..200`) |
| `resetState` / `persistState` | `false` / `true` | Cross-call in-memory `state` scoped to the pinned instance; persisted only when execution succeeds and size `<= 256 KB` |
| `autoReleaseInputs` | `true` | Automatically releases AI-held inputs on completion, error, or timeout when not aborted |
| `manageSession` | `true` | Calls `begin` on the first `MUTATING` call, renews every `5s` (TTL `15s`), and calls `end` on exit |

Return a concise summary object instead of raw large snapshots so intermediate data stays in sandbox memory or `state`.

### Sandbox Helpers & `beacon.*` Facade

- **Helpers**: `sleep(ms)`, `waitFor(fn, { timeoutMs, intervalMs })`, `vec(x, y, z)`, `dist(a, b)`, `distXZ(a, b)`, `wrapYaw(deg)`, `yawDiff(from, to)`, `anglesTo(from, to, { eyeHeight })` (Minecraft convention: `+Z` is yaw `0`, `+X` is yaw `-90`, looking up is negative pitch), `diff(before, after, maxEntries)`, `console.log/info/warn/error`.
- **Read-only facade** (available in both `eval` and `run`): `call`, `health`, `player`, `world`, `blocks`, `inventory`/`inv`, `performance`/`perf`, `mods`, `registries`, `observe`, `waitUntil`, `screen`, `keybindings`, `logs`, `packets`, `chatRead`, `commandComplete`, `fabricEvents`, `mixinAudit`, `jvmInspect`, `optionsGet`, `viewportGet`, `runtimeGet`, `servers`, `modTool`, `safety`, `screenshot`, `attachImage`.
- **Mutating facade** (`run` only): `playerControl`, `hotbar`, `lookAt`, `attack`, `interact`, `swing`, `screenAction`, `clickWidget`, `setText`, `focusWidget`, `clickSlot`, `closeScreen`, `mouse`, `key`, `pressKey`, `releaseKey`, `tapKey`, `typeText`, `releaseAll`, `viewportSet`, `viewportReset`, `runtimeSet`, `keybindControl`, `chatSend`, `optionsSet`, `serverConnect`, `bytecodePatch`, `controlSession`.
- **Dynamic mod tools**: `beacon.modTool(args)` delegates to `beacon_mod_tool` (`list`, `describe`, `call`). Read-only tools run in both `eval` and `run` without starting a control session; `MUTATING` tools are blocked in `eval` with `READ_ONLY_VIOLATION` and trigger managed session tracking and safety enforcement in `run`.
- **Argument & null handling**: Shortcut helpers validate parameter types strictly rather than coercing objects to strings or `null` to `0`, and accept either positional or schema-matching object forms for `waitUntil`, `commandComplete`, `lookAt`, `clickWidget`, `setText`, `focusWidget`, `typeText`, and `chatSend` (while `hotbar`, `attack`, `interact`, and `clickSlot` require finite numbers). Optional fields whose JSON Schema omits `"null"` treat `null` as omitted, whereas explicitly nullable schema fields (such as runtime override fields) preserve `null` and required fields reject `null` with `INVALID_PARAMS`.

*Passing `attach: true` to `screenshot` or `screen` (or calling `attachImage`) emits the PNG as an MCP `image` content block while keeping only metadata and `imageId` in the JS object (up to `4` images per run, `ptc-runtime.mjs#11`).*

---

## Isolation & Error Boundaries

- The sandbox spawns via `node --permission --input-type=module` with a tokenless minimal environment (`buildSandboxEnv()` returns `{}` on POSIX and only `SystemRoot`/`WINDIR` when present on Windows, `ptc-runtime.mjs#726`, `ptc-runtime.mjs#1262`), so it cannot read `BEACON_IPC_TOKEN` or user environment variables.
- User code runs inside a `node:vm` context with `codeGeneration` and dynamic `import()` disabled, blocking globals such as `process`, `require`, `fs`, `fetch`, and `WebSocket`.
- On `AI_CONTROL_ABORTED`, the parent immediately sends `SIGKILL` to the sandbox and skips `releaseAllInputs` (the Mod abort flow already releases held inputs).
- **Sandbox error codes**: in addition to standard RPC error codes, `ptc-runtime.mjs` raises `PTC_TIMEOUT` (`ptc-runtime.mjs#824`), `PTC_BUDGET_EXCEEDED` (`ptc-runtime.mjs#920`), and `READ_ONLY_VIOLATION` (`ptc-runtime.mjs#968`, `ptc-runtime.mjs#1141`).
- **Known boundary**: Node 24 `--permission` blocks filesystem, child processes, workers, and native addons, but does not provide a separate network permission flag; network isolation relies on `node:vm`, blocked network globals, and the tokenless empty environment.
