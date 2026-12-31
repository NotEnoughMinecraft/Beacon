# Beacon Repository Development & Change Checks

> Source markers (`FileName.ext#line`) and repository-relative paths below refer to the Beacon repository (`https://github.com/NotEnoughMinecraft/Beacon`) or the user's local checkout.

The agent decides the implementation approach and validation command order; complete the checks below before modifying or committing.

## Scope & Multi-Version Checks

- Confirm change ownership first: shared core (`src/main/`), version-group compatibility layers (`src/compat/`), per-version implementations (`versions/26.1`–`26.4/`), or the Node.js MCP Bridge (`mcp-bridge/`).
- For changes involving input backends, GUI extraction, container screens, `KeyEvent`, or command completion, verify compilation and consistent behavior across `input-glfw` / `input-sdl3`, `gui-26_1` / `gui-26_2plus`, `container-legacy` / `container-26_4`, and all four `PlatformCompat` implementations.

## Safety & Configuration Invariants

- Do not weaken R5 safety guarantees: never add any MCP, RPC, or hotkey interface that automatically clears the `ABORTED` state; unlocking must remain restricted to the player manually running `/beacon unlock` (`SafetyController.java#334`).
- Do not make the client mod read `-Dbeacon.*` JVM properties or environment variables; manage all client configuration through `config/beacon.json` and the in-game config screen, updating defaults, bounds validation, and both English and Chinese localization files when changing options.
- When adding or modifying MCP tools or RPC methods, keep tool schemas, `instanceId` routing semantics (optional when one instance is registered, forbidden when multiple are registered, disallowed inside PTC tool calls), control modes (`READ_ONLY` / `MUTATING`), PTC allowlists and facade methods, resource definitions, `references/ptc-and-expressions.md`, and `docs/tools.md` in sync.
- Keep instance identity consistent: each client reports its sanitized `displayName` via `config/beacon.json`, `beacon-runtime.json`, and `/health`; the local bridge manages multi-work-dir discovery and keep-alive probing (never falling back to the default port when a configured runtime file is missing), while the relay server remains one-to-one paired per session.
- Do not add hardcoded MCP tools or reflective adapters for specific third-party mods; expose mod-specific capabilities dynamically through `ModToolRegistry` (and the `beacon` Fabric entrypoint contract in `ModToolRegistrar.java`), ensuring each registered tool declares an accurate `ControlMode` so R5 safety and read-only enforcement apply atomically (`ModToolRegistry.java#263`).

## Validation & Documentation Checks

- Java changes must cover unit tests in affected subprojects; `mcp-bridge/` changes must cover stdio E2E tests.
- When headless live verification is needed, enable the silent audio environment variables (`ALSOFT_DRIVERS=null`, `SDL_AUDIO_DRIVER=dummy`), inspect the auto-test report, and confirm no temporary changes remain.
- Keep documentation and skills human-readable without hardcoded local absolute paths; reference source code using `FileName.ext#line` (including `.java`, `.mjs`, etc.). Keep skill files in English, self-contained with no parent-directory references, backed by an upfront repository source declaration, and free of concrete examples.
