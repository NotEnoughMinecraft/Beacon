# Beacon — Minecraft 26.1–26.4 Fabric MCP System

Beacon is an all-in-one Model Context Protocol (MCP) bridge and Minecraft `26.1`–`26.4` Fabric mod (`beacon`) designed for AI-assisted project exploration, debugging, UI/input automation, and automated game testing.

## Documentation
- [Architecture Overview](docs/architecture.md)
- [PTC & Expressions Guide](docs/ptc-and-expressions.md)

## Architecture

- **Multi-Version Fabric Mod (`src/main/`, `src/compat/`, `versions/26.1`–`versions/26.4`)**:
  - Shared core (`src/main/java`, `src/main/resources`) implementing the embedded HTTP/1.1 + Bearer-token IPC server (`127.0.0.1:25580` by default, writing discovery metadata to `<gameDir>/config/beacon-runtime.json`) backed by Java 25 virtual threads, non-blocking `ClientThreadExecutor` / `ScheduledExecutorService` pipelines, R1–R5 services, shared Mixins, optional `-javaagent` (`BeaconAgent`) live bytecode instrumentation, and soft-integration adapters (`AccountSwitch`, `ViaFabricPlus`).
  - Thin `BeaconCompat` SPI (`src/compat/` shared version-group Mixins + `versions/26.x/` `PlatformCompat` subprojects) providing compile-time-verified support across all 26.1–26.4 minor series:
    - `:mc26_1` (`versions/26.1`, `minecraft: ~26.1` — tested on `26.1.2`): GLFW input, pre-26.2 `Gui` API, legacy `Slot` container screen, `fabric-api 0.150.0+26.1.2`
    - `:mc26_2` (`versions/26.2`, `minecraft: ~26.2` — tested on `26.2`): GLFW input, 26.2 `Gui` API, legacy `Slot` container screen, `fabric-api 0.161.2+26.2`
    - `:mc26_3` (`versions/26.3`, `minecraft: ~26.3` — tested on `26.3`): SDL3 input, 3-arg `KeyEvent`, legacy `Slot` container screen, `fabric-api 0.165.0+26.3`
    - `:mc26_4` (`versions/26.4`, `minecraft: ~26.4` — tested on `26.4`): SDL3 input, 4-arg `KeyEvent`, `SlotWidget`/`SlotGroup`, `AbstractCycleButton`, `fabric-api 0.169.4+26.4`
- **Zero-Dependency Node.js MCP Bridge (`mcp-bridge/`)**:
  - Standard MCP stdio server (`node src/index.mjs`, Node.js `>=22`, zero external npm dependencies).
  - Exposes all R1–R5 MCP tools (`tools/list`, `tools/call`) and live MCP resources (`beacon://*`), automatically discovering `beacon-runtime.json` and recovering across Minecraft restarts.

---

## Requirements & Build

- **Java**: `25`
- **Minecraft / Fabric**: `26.1.x` (`fabric-loader >=0.18.4`), `26.2` (`fabric-loader >=0.18.4`), `26.3` (`fabric-loader >=0.19.3`), `26.4.x` (`fabric-loader >=0.20.0`)
- **Node.js**: `>=22` (tested on Node `24.x`)

```bash
# Build, run JUnit 5 tests across all 26.1-26.4 subprojects, and collect jars into build/libs/
./gradlew build

# Run mod unit/integration tests across all versions (or a single subproject like :mc26_1:test)
./gradlew test

# Run MCP bridge stdio E2E test suite
cd mcp-bridge && npm test

# Run unattended singleplayer R1-R5 live client validator for any version
xvfb-run -a -s "-screen 0 1280x720x24" ./gradlew :mc26_1:runAutoTestClient --no-daemon
xvfb-run -a -s "-screen 0 1280x720x24" ./gradlew :mc26_2:runAutoTestClient --no-daemon
xvfb-run -a -s "-screen 0 1280x720x24" ./gradlew :mc26_3:runAutoTestClient --no-daemon
xvfb-run -a -s "-screen 0 1280x720x24" ./gradlew :mc26_4:runAutoTestClient --no-daemon
```

---

## MCP Bridge Usage & Client Configuration

Start the stdio MCP bridge manually (or let your AI client spawn it):

```bash
node /media/akkariin/disk1/Minecraft/Beacon/mcp-bridge/src/index.mjs \
  --mc-run-dir /media/akkariin/disk1/Minecraft/Beacon/run
```

### Supported Environment Variables & CLI Flags

| CLI Flag | Environment Variable | Description |
|---|---|---|
| `--url <url>` | `BEACON_IPC_URL` | IPC base URL (default `http://127.0.0.1:25580`) |
| `--token <token>` | `BEACON_IPC_TOKEN` | Bearer token (auto-read from `beacon-runtime.json` if omitted) |
| `--runtime-file <path>` | `BEACON_RUNTIME_FILE` | Explicit path to `beacon-runtime.json` |
| `--mc-run-dir <dir>` | `BEACON_MC_RUN_DIR` | Minecraft game dir containing `config/beacon-runtime.json` |
| `--workspace-dir <dir>` | `BEACON_MCP_WORKSPACE_DIR` | Root dir for saved screenshots/artifacts |
| `--log-dir <dir>` | `BEACON_MCP_LOG_DIR` | Target dir for `beacon_logs_copy` (default `./beacon-logs/`) |
| `--bytecode-dir <dir>` | `BEACON_MCP_BYTECODE_DIR` | Target dir for `beacon_bytecode_export` (`saveToMcpDir=true`) |
| `--timeout-ms <ms>` | `BEACON_BRIDGE_TIMEOUT_MS` | Default HTTP request timeout in ms |

### Claude Desktop / Cursor / Codex MCP Configuration Example

```json
{
  "mcpServers": {
    "beacon": {
      "command": "node",
      "args": [
        "/media/akkariin/disk1/Minecraft/Beacon/mcp-bridge/src/index.mjs",
        "--mc-run-dir",
        "/media/akkariin/disk1/Minecraft/Beacon/run"
      ],
      "env": {
        "BEACON_MCP_WORKSPACE_DIR": "/media/akkariin/disk1/Minecraft/Beacon"
      }
    }
  }
}
```

---

## Live Bytecode Redefinition (`-javaagent`)

`beacon_bytecode_export` works out of the box using `MixinService` / `ClassLoader` bytes and ASM `TraceClassVisitor`.

To also enable live post-Mixin JVM class capture (`source: "live"`) and runtime `redefine` / `restore` via `beacon_bytecode_patch`, launch Minecraft with your version's `beacon-1.0.0+mc26.x.jar` as a JVM agent:

```bash
-javaagent:/path/to/beacon-1.0.0+mc26.4.jar
```

Without `-javaagent`, Beacon runs normally and `beacon_bytecode_patch` cleanly reports `BYTECODE_MODIFY_UNAVAILABLE` along with JVM `Instrumentation` limits (even with `-javaagent`, `Instrumentation#redefineClasses` forbids adding/removing fields or methods or changing class hierarchy).

---

## MCP Tools & Resources Overview (R1–R5)

### R1 — Observation, State Queries & Core Control
- `beacon_health` (`READ_ONLY`): IPC health, active screen, safety state, bridge latency
- `beacon_get_player` (`READ_ONLY`): Position, velocity, rotation, health, food, air, fall distance, combat cooldown, riding/using/fire/water flags, cursor item, XP, hands, effects
- `beacon_get_world` (`READ_ONLY`): Dimension, time, weather, loaded chunks, crosshair `hitResult`, nearby entities
- `beacon_get_blocks` (`READ_ONLY`): Inspect loaded client-side blocks at `(x, y, z)`, a box (`from`/`to`), or a cube around player/center (`radius <= 8`)
- `beacon_get_inventory` (`READ_ONLY`): Inventory slots `0..40`, armor, offhand, open container menu
- `beacon_get_performance` (`READ_ONLY`): FPS, frame time, integrated server MSPT/TPS, JVM memory/threads
- `beacon_get_mods` (`READ_ONLY`): Loaded Fabric mods & soft-integration status
- `beacon_get_registries` (`READ_ONLY`): Query `block`, `item`, `entity_type`, `biome`, `mob_effect`, `enchantment`, `data_component_type`
- `beacon_player_control` (`MUTATING`): `set_hotbar_slot`, `look_at`, `attack_entity`, `interact_entity`, `swing_hand`, `disconnect`

### R2 — Screenshots, Virtual Viewport, Screen UI, Computer-Use Input & Runtime Isolation
- `beacon_screenshot` (`READ_ONLY`): Frame-synchronized PNG capture (`includeOverlay` defaults to `false` for clean frames; optional `crop { x, y, width, height, coordMode: "pixel" | "gui" }`, `scale` in `(0, 1]`, `maxWidth`, `maxHeight` preserving aspect ratio, viewport/transform metadata, and `savePath`)
- `beacon_viewport` (`READ_ONLY` / `MUTATING`): Browser-like `get`, `set`, `reset` viewport dimensions (`mode: "virtual"` default works even when minimized or larger than Xvfb/desktop without resizing the host window; optional `guiScale` override and `mode: "window"`)
- `beacon_runtime_control` (`READ_ONLY` / `MUTATING`): Inspect/override `noHostMouseGrab`, `runInBackground`, `backgroundFps`, release host mouse grab without warping, or `release_all` AI-held virtual inputs
- `beacon_screen_inspect` (`READ_ONLY`): Inspect active `Screen`, widgets (including bounded nested `ContainerEventHandler` children), and container slots; pass `includeScreenshot: true` to attach a frame-synchronized PNG using the same `includeOverlay`, `crop`, `scale`, `maxWidth`, and `maxHeight` options
- `beacon_screen_action` (`MUTATING`): `click_widget`, `set_text`, `focus_widget`, `click_slot`, `close`
- `beacon_input_mouse` (`MUTATING`): Synthetic `move`, `move_relative` (in-world camera turning via MC sensitivity), `click`, `down`, `up`, `scroll`, `drag`, `release_all` (`gui` or `window` coords; boolean `shift`/`ctrl`/`alt`/`super` flags; `holdMs` up to `15000` ms) — never grabs or warps the host OS cursor during AI control
- `beacon_input_keyboard` (`MUTATING`): Synthetic `press`, `release`, `tap`, `type_text` (optional `submit`), `release_all` (`name`, `sdl_scancode`, or `glfw`; boolean `shift`/`ctrl`/`alt`/`super` flags; `holdMs` up to `15000` ms) — isolated from host OS keyboard polling, persistent across RPC calls
- `beacon_keybindings_list` (`READ_ONLY`): List all `KeyMapping`s and protection status
- `beacon_keybinding_control` (`MUTATING`): `set_down`, `click`, `rebind` (self-protected against modifying/triggering `key.beacon.abort_ai`)

### R3 — Logs, Packet Capture, Bytecode, Chat/Commands, Fabric Events & Debug
- `beacon_logs_read` (`READ_ONLY`): Tail Log4j2 in-memory ring buffer (`2000` lines) or `logs/latest.log`
- `beacon_logs_copy` (`READ_ONLY`): Copy validated `<gameDir>/logs/*` file into MCP log dir with SHA-256 checksum
- `beacon_packet_capture` (`READ_ONLY`): `start`, `stop`, `status`, `inspect`, `clear` Netty packet ring buffer
- `beacon_bytecode_export` (`READ_ONLY`): Export live/Mixin/ClassLoader class bytes and ASM disassembly
- `beacon_bytecode_patch` (`MUTATING`): `capabilities`, `redefine`, `restore` via `BeaconAgent`
- `beacon_chat_send` (`MUTATING`): Send chat or `/command` and collect async feedback
- `beacon_chat_read` (`READ_ONLY`): Read recent incoming chat and system messages from the ring buffer
- `beacon_command_complete` (`READ_ONLY`): Query command completions, applied text, tooltips, and smart usage hints (`source: "auto" | "client" | "server"`; isolated from the player's open chat box)
- `beacon_fabric_events` (`READ_ONLY`): `list`, `inspect`, `trace_enable`, `trace_disable`, `clear_trace` Fabric `ArrayBackedEvent`s
- `beacon_mixin_audit` (`READ_ONLY`): Inspect active Mixin environment, configs, and target classes
- `beacon_jvm_inspect` (`READ_ONLY`): `summary`, `threads`, `gc` (with sensitive properties redacted)
- `beacon_options_control` (`READ_ONLY` / `MUTATING`): Inspect/update safe testing options (`pauseOnLostFocus`, `fov`, `renderDistance`, `guiScale`, `gamma`, `maxFps`, `hideGui`, `masterVolume`, `musicVolume`, `muteAudio`)

### R4 — Server List, Connection & Soft-Integrations
- `beacon_servers_list` (`READ_ONLY`): Read `servers.dat` entries
- `beacon_server_connect` (`MUTATING`): `connect`, `disconnect`, `cancel` (optional `viaVersion`)
- `beacon_integrations_status` (`READ_ONLY`): Availability & adapter details for `accountswitch` and `viafabricplus`
- `beacon_account_list` (`READ_ONLY`) & `beacon_account_switch` (`MUTATING`): Active player + optional `AccountSwitch` integration (`MOD_NOT_AVAILABLE` when absent)
- `beacon_via_versions` (`READ_ONLY`) & `beacon_via_set_version` (`MUTATING`): Optional `ViaFabricPlus` target version control (`MOD_NOT_AVAILABLE` when absent)

### R5 — Player Anti-Interference & Custom Abort Hotkey
- `beacon_safety_status` (`READ_ONLY`): Current state (`IDLE` / `ACTIVE_CONTROL` / `ABORTED`), active session, abort key
- `beacon_control_session` (`MUTATING`): `begin`, `heartbeat`, `end` continuous anti-interference overlay/lock sessions (no MCP unlock endpoint exists by design)

### Expressions, Consistent Observation & PTC Orchestration
- `beacon_observe` (`READ_ONLY`): Single-tick consistent snapshot combining requested sections (`player`, `world`, `blocks`, `inventory`, `screen`, `chat`, `packets`, `performance`, `safety`)
- `beacon_wait_until` (`READ_ONLY`): Client-tick-driven predicate waiter using a zero-reflection, step-bounded expression evaluator (`dist`, `distXZ`, `contains`, `countItem`, `hasItem`, `hasEffect`, `hasBlock`, `hasEntity`, `hasChat`, `hasPacket`, `changed`, `delta`), waking immediately on `MATCHED`, `ABORTED`, or `TIMEOUT`
- `beacon_eval` (`READ_ONLY`): Evaluate read-only JavaScript expressions inside an isolated zero-env Node `--permission` + `node:vm` sandbox (no `fs`/`child_process`/`worker`/`eval`, optional `sources` pre-fetch via `beacon/observe`, remains available after `F8` abort)
- `beacon_run` (`MUTATING`): Programmatic Tool Calling (PTC) runner executing async JavaScript loops in an isolated Node `--permission` sandbox with `beacon.*` helpers, persistent `state`, `sleep`/`waitFor`/`dist`/`anglesTo`/`diff`, screenshot attachment (`attach: true`), automatic R5 session lease + heartbeat, immediate `F8` abort termination, and `releaseAllInputs` cleanup

### MCP Resources
- `beacon://status`
- `beacon://logs/latest`
- `beacon://packets/recent`
- `beacon://events/recent`
- `beacon://mods`
- `beacon://servers`
- `beacon://viewport`

---

## Player Safety Controls (`F8` & `/beacon`)

- **Abort / Unlock Hotkey**: `F8` (`key.beacon.abort_ai`, configurable in Minecraft Controls, universal context so it works both in-world and inside screens).
  - While any `MUTATING` RPC or `beacon_control_session` is active, Beacon draws a red perimeter lock overlay and intercepts local human keyboard/mouse input (except the abort key).
  - Pressing `F8` immediately aborts AI control, releases held keys, and rejects all subsequent `MUTATING` MCP calls with `AI_CONTROL_ABORTED` until unlocked by the human player (`F8` again or `/beacon unlock`). `READ_ONLY` inspection calls continue to work.
- **Client Commands**:
  - `/beacon status` — Show IPC endpoint, safety state, abort key, active session, and soft-integration status
  - `/beacon abort` — Abort AI control locally and release keys
  - `/beacon unlock` — Unlock AI control (human-only local command)
  - `/beacon ipc` — Show `beacon-runtime.json` path and masked bearer token hint
  - `/beacon config` — Open the in-game Beacon configuration screen
  - `/beacon test` — Run the live R1–R5 self-validation suite in-game

---

## Configuration (`config/beacon.json`)

The client mod is configured exclusively via `<gameDir>/config/beacon.json` and the in-game config screen (`/beacon config` or **Options → Beacon...**). No client-mod JVM `-Dbeacon.*` system properties or environment variables are read.

```json
{
  "host": "127.0.0.1",
  "port": 25580,
  "token": "",
  "authEnabled": true,
  "abortKey": "F8",
  "defaultSessionTtlMs": 15000,
  "defaultRpcTimeoutMs": 10000,
  "autoTest": false,
  "autoTestExit": false,
  "noHostMouseGrab": true,
  "runInBackground": true,
  "backgroundFps": 0
}
```

- `host` / `port`: Embedded IPC bind address (`port: 0` selects an ephemeral port; changing host or port restarts the IPC server immediately when saved in the config screen).
- `token`: Optional static Bearer token. Leave empty (`""`) to generate a fresh random token on every launch (always published to `config/beacon-runtime.json` for MCP bridge discovery).
- `authEnabled`: Require `Authorization: Bearer <token>` on `/rpc`.
- `abortKey`: Display label synced from the `key.beacon.abort_ai` binding in Minecraft Controls.
- `defaultSessionTtlMs`: Default control session lease (`1000`–`30000` ms).
- `defaultRpcTimeoutMs`: Default RPC call timeout (`500`–`300000` ms).
- `noHostMouseGrab`: Suppress SDL3/GLFW host cursor grabbing, warping, cursor shape changes, and OS keyboard polling while AI control/lease is active (default `true`).
- `runInBackground`: Keep Minecraft unpaused and unthrottled (not capped to 10 FPS) when unfocused or minimized while AI control/lease is active (default `true`).
- `backgroundFps`: Optional FPS cap while unfocused/minimized during background AI control (`0` follows `maxFps`, or `10`–`260`).
- `autoTest` / `autoTestExit`: Automatically launch the R1–R5 singleplayer validator at startup (and optionally close the client afterward). `./gradlew :mc26_x:runAutoTestClient` automatically sets both to `true` in `run-test-26.x/config/beacon.json` and runs muted with `ALSOFT_DRIVERS=null` and `SDL_AUDIO_DRIVER=dummy`.

> **Muted Headless Launches**: When launching Minecraft via `xvfb-run` outside `runAutoTestClient`, pass `ALSOFT_DRIVERS=null SDL_AUDIO_DRIVER=dummy` so OpenAL Soft and SDL3 do not send audio to the host PulseAudio/PipeWire/ALSA device.
