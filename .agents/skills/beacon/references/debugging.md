# Debugging & Diagnostics Pre-Checks

The agent decides which read-only observation, tracing, export, or patching tools to use; complete the checks below before investigating.

## Baseline Checks

- Verify the target Minecraft version, loaded mod list, runtime state, and safety state first (read-only diagnostics remain available even while paused in `ABORTED`).
- Before reproducing or observing asynchronous behavior, record the current sequence cursor or clear state of the log, chat, and packet ring buffers, then read incrementally to avoid confusing historical entries or missing data due to wrap-around.
- Enabling event tracing incurs overhead; check its state before investigating, and disable or clear traces when finished.

## Bytecode & Runtime Modification Checks

- Before capturing live class bytecode or redefining classes, verify whether JVM Instrumentation (`-javaagent`) is attached and inspect its capability report; even when attached, JVM constraints forbid adding/removing fields or methods or changing class hierarchy.
- When redefining classes, keep a restore path available, and inspect error logs and game state after verification.

## Options & File Boundary Checks

- Before changing test-oriented game options (such as volume, mute, render distance, brightness, pause-on-lost-focus, or HUD visibility), record the original values; restore them after testing as needed and inform the player of any changes.
- When exporting logs or bytecode to disk, verify the destination stays within the allowed MCP workspace directory and never uses out-of-bounds paths.
- Avoid leaking authentication tokens or sensitive host environment variables when inspecting or displaying JVM properties and configuration.
