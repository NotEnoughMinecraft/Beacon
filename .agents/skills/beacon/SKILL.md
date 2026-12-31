---
name: beacon
description: >-
  Use when controlling, inspecting, automating, or debugging a live Minecraft client
  through Beacon, or when modifying, testing, or documenting the Beacon repository.
---

# Beacon

The agent decides which tools and orchestration patterns to use. Follow the baseline constraints below when controlling a live Minecraft client; read the reference files on demand and **do not preload unrelated files**.

## Source Code & Documentation

- **Repository**: `https://github.com/NotEnoughMinecraft/Beacon` (or the user's local Beacon checkout/workspace, if present).
- Inline source markers used across this skill and its `references/` files (formatted as `FileName.ext#line`, such as `SafetyController.java#334` or `ptc-runtime.mjs#532`) refer to files in that repository rather than files bundled inside this skill directory.
- Full human-readable documentation (`README.md`, `docs/quickstart.md`, `docs/architecture.md`, and `docs/tools.md`) also resides in that repository or local checkout. This skill is self-contained and does not link to parent directories.

## Pre-Start Checks

- Confirm which Beacon instance(s) are registered and reachable, checking target Minecraft version, runtime state (in-world vs. menu screen), and each instance's `displayName`.
- Leave `instanceId` empty only when a single instance is registered; when multiple instances are registered, never guess or leave `instanceId` empty—ask the user which instance to target using each instance's `displayName`, and include `instanceId` on every instance-scoped tool call (including `beacon_eval` and `beacon_run`, never on tools called inside PTC scripts).
- Check the current R5 safety state: if paused/locked (`ABORTED`), do not execute any mutating operation and do not look for ways to unlock it; read-only inspection remains available, and you must ask the player to run `/beacon unlock` manually.
- Verify runtime control state and viewport mode based on whether the task needs visual confirmation, background execution, or avoiding host mouse grabs; do not assume the window is focused or unminimized.
- Before relying on third-party mods or mod-provided integrations, check the loaded mod list and discover any dynamically registered mod tools along with their schemas and declared control modes.

## Execution & Teardown Constraints

- When a decision depends on multiple volatile state fields, keep observations consistent within a single tick rather than stitching together separate requests.
- Release any held synthetic keyboard or mouse inputs promptly after control finishes; when done controlling the client, end the control session or release control so the player immediately regains local input.
- Respond to `AI_CONTROL_ABORTED` at all times: stop all subsequent mutating operations immediately, without retrying or attempting to bypass the lock.
- After multi-step actions, verify outcomes against world state, player state, or screenshots when needed, instead of assuming commands or clicks succeeded.

## On-Demand References

| Scenario | Reference |
|---|---|
| Running slash commands, querying completions or registries, building, and bulk terrain edits | [commands-and-building.md](./references/commands-and-building.md) |
| Interacting with screens, widgets, container slots, virtual viewports, synthetic input, keybindings, or screenshots | [ui-and-viewport.md](./references/ui-and-viewport.md) |
| Diagnosing issues, reading logs/chat/packets/events/Mixins/JVM, bytecode export or patching, and option changes | [debugging.md](./references/debugging.md) |
| Using `beacon_observe`, `beacon_wait_until` expressions, or `beacon_eval` / `beacon_run` sandbox scripts | [ptc-and-expressions.md](./references/ptc-and-expressions.md) |
| Modifying, extending, testing, or maintaining the Beacon repository code and documentation | [repository-dev.md](./references/repository-dev.md) |
