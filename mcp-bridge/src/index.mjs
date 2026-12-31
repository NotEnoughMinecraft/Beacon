#!/usr/bin/env node

/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

import path from "node:path";
import { fileURLToPath } from "node:url";
import { createInstanceManager, resolveInstanceConfigs, resolveProbeIntervalMs } from "./instance-manager.mjs";
import { createToolRegistry } from "./tools.mjs";
import { createResourceRegistry } from "./resources.mjs";
import { McpStdioServer } from "./mcp-server.mjs";

export function parseCliArgs(argv) {
  const opts = {
    mcRunDirs: [],
    runtimeFiles: [],
    instances: []
  };
  for (let i = 0; i < argv.length; i++) {
    const arg = argv[i];
    if (arg === "--help" || arg === "-h") {
      opts.help = true;
    } else if (arg === "--version" || arg === "-v") {
      opts.version = true;
    } else if (arg === "--url" && i + 1 < argv.length) {
      opts.ipcUrl = argv[++i];
    } else if (arg.startsWith("--url=")) {
      opts.ipcUrl = arg.slice("--url=".length);
    } else if (arg === "--token" && i + 1 < argv.length) {
      opts.ipcToken = argv[++i];
    } else if (arg.startsWith("--token=")) {
      opts.ipcToken = arg.slice("--token=".length);
    } else if (arg === "--runtime-file" && i + 1 < argv.length) {
      opts.runtimeFiles.push(argv[++i]);
    } else if (arg.startsWith("--runtime-file=")) {
      opts.runtimeFiles.push(arg.slice("--runtime-file=".length));
    } else if (arg === "--mc-run-dir" && i + 1 < argv.length) {
      opts.mcRunDirs.push(argv[++i]);
    } else if (arg.startsWith("--mc-run-dir=")) {
      opts.mcRunDirs.push(arg.slice("--mc-run-dir=".length));
    } else if (arg === "--instance" && i + 1 < argv.length) {
      opts.instances.push(argv[++i]);
    } else if (arg.startsWith("--instance=")) {
      opts.instances.push(arg.slice("--instance=".length));
    } else if (arg === "--probe-interval-ms" && i + 1 < argv.length) {
      opts.probeIntervalMs = Number(argv[++i]);
    } else if (arg.startsWith("--probe-interval-ms=")) {
      opts.probeIntervalMs = Number(arg.slice("--probe-interval-ms=".length));
    } else if (arg === "--timeout-ms" && i + 1 < argv.length) {
      opts.defaultBridgeTimeoutMs = Number(argv[++i]);
    } else if (arg.startsWith("--timeout-ms=")) {
      opts.defaultBridgeTimeoutMs = Number(arg.slice("--timeout-ms=".length));
    } else if (arg === "--log-dir" && i + 1 < argv.length) {
      opts.logDir = argv[++i];
    } else if (arg.startsWith("--log-dir=")) {
      opts.logDir = arg.slice("--log-dir=".length);
    } else if (arg === "--workspace-dir" && i + 1 < argv.length) {
      opts.workspaceDir = argv[++i];
    } else if (arg.startsWith("--workspace-dir=")) {
      opts.workspaceDir = arg.slice("--workspace-dir=".length);
    } else if (arg === "--bytecode-dir" && i + 1 < argv.length) {
      opts.bytecodeDir = argv[++i];
    } else if (arg.startsWith("--bytecode-dir=")) {
      opts.bytecodeDir = arg.slice("--bytecode-dir=".length);
    } else if (arg === "--skills-dir" && i + 1 < argv.length) {
      opts.skillsDir = argv[++i];
    } else if (arg.startsWith("--skills-dir=")) {
      opts.skillsDir = arg.slice("--skills-dir=".length);
    }
  }
  return opts;
}

function printHelp() {
  process.stderr.write(
    [
      "beacon-mcp — MCP stdio bridge for the Beacon Minecraft 26.1-26.4 Fabric mod",
      "",
      "Options:",
      "  --url <url>              IPC base URL (overrides BEACON_IPC_URL; single instance only)",
      "  --token <token>          IPC bearer token (overrides BEACON_IPC_TOKEN)",
      "  --runtime-file <path>    Path to beacon-runtime.json (repeatable; BEACON_RUNTIME_FILE / BEACON_RUNTIME_FILES)",
      "  --mc-run-dir <dir>       Minecraft run dir containing config/beacon-runtime.json (repeatable; BEACON_MC_RUN_DIR / BEACON_MC_RUN_DIRS)",
      "  --instance <id=dir>      Register a named Minecraft run dir with an explicit instanceId (repeatable)",
      "  --probe-interval-ms <ms> Keep-alive health probe interval in ms (default 5000, 0 disables; BEACON_PROBE_INTERVAL_MS)",
      "  --timeout-ms <ms>        Default bridge HTTP timeout in ms (overrides BEACON_BRIDGE_TIMEOUT_MS)",
      "  --workspace-dir <dir>    Workspace root for saved screenshots/artifacts",
      "  --log-dir <dir>          Target directory for beacon_logs_copy (overrides BEACON_MCP_LOG_DIR)",
      "  --bytecode-dir <dir>     Target directory for beacon_bytecode_export saveToMcpDir",
      "  --skills-dir <dir>       Skill directory for beacon_read_skill (overrides BEACON_SKILLS_DIR)",
      "  -h, --help               Show this help",
      "  -v, --version            Show version",
      ""
    ].join("\n")
  );
}

export function main(argv = process.argv.slice(2)) {
  const cli = parseCliArgs(argv);

  if (cli.help) {
    printHelp();
    process.exit(0);
  }
  if (cli.version) {
    process.stderr.write("beacon-mcp-bridge 1.0.0\n");
    process.exit(0);
  }

  let instanceConfigs;
  try {
    instanceConfigs = resolveInstanceConfigs(cli);
  } catch (err) {
    process.stderr.write(`[beacon-mcp] Configuration error: ${err?.message || err}\n`);
    process.exit(1);
  }

  const instanceManager = createInstanceManager({
    instances: instanceConfigs,
    defaultBridgeTimeoutMs: cli.defaultBridgeTimeoutMs,
    probeIntervalMs: resolveProbeIntervalMs(cli.probeIntervalMs)
  });

  const toolRegistry = createToolRegistry({
    workspaceDir: cli.workspaceDir,
    logDir: cli.logDir,
    bytecodeDir: cli.bytecodeDir,
    skillsDir: cli.skillsDir
  });

  const resourceRegistry = createResourceRegistry();

  const server = new McpStdioServer({
    instanceManager,
    toolRegistry,
    resourceRegistry
  });

  server.start();
  return server;
}

function isMainModule(metaUrl) {
  if (!process.argv[1]) return false;
  const entry = path.resolve(process.argv[1]);
  const self = path.resolve(fileURLToPath(metaUrl));
  return process.platform === "win32" ? entry.toLowerCase() === self.toLowerCase() : entry === self;
}

if (isMainModule(import.meta.url)) {
  main();
}
