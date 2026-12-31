/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

import { describe, it } from "node:test";
import assert from "node:assert/strict";
import path from "node:path";
import { parseCliArgs } from "../src/index.mjs";
import {
  parseInstanceSpec,
  resolveInstanceConfigs,
  resolveProbeIntervalMs
} from "../src/instance-manager.mjs";
import { IpcClient } from "../src/ipc-client.mjs";

describe("Beacon InstanceManager config & routing", () => {
  it("parses repeatable CLI flags and resolves unique instance IDs with deduplication", () => {
    const cli = parseCliArgs([
      "--mc-run-dir", "/games/minecraft",
      "--mc-run-dir=/other/minecraft",
      "--instance", "custom=/games/custom",
      "--mc-run-dir", "/games/minecraft",
      "--probe-interval-ms", "2000"
    ]);
    assert.equal(cli.mcRunDirs.length, 3);
    assert.deepEqual(cli.instances, ["custom=/games/custom"]);
    assert.equal(cli.probeIntervalMs, 2000);

    const configs = resolveInstanceConfigs(cli, {});
    assert.equal(configs.length, 3);
    assert.deepEqual(configs.map((c) => c.instanceId), ["custom", "minecraft", "minecraft-2"]);
    assert.equal(configs.every((c) => c.fallbackToDefaultUrl === false), true);
  });

  it("handles env multi-dir lists, CLI overrides env, and rejects invalid combinations", () => {
    const dirA = path.resolve("inst-a");
    const dirB = path.resolve("inst-b");
    const fromEnv = resolveInstanceConfigs({}, {
      BEACON_MC_RUN_DIRS: `${dirA}${path.delimiter}${dirB}`
    });
    assert.equal(fromEnv.length, 2);
    assert.deepEqual(fromEnv.map((c) => c.instanceId), ["inst-a", "inst-b"]);

    // CLI instance source overrides env vars rather than merging unexpectedly
    const overridden = resolveInstanceConfigs(
      { mcRunDirs: [dirA] },
      { BEACON_MC_RUN_DIR: dirB }
    );
    assert.equal(overridden.length, 1);
    assert.equal(overridden[0].instanceId, "inst-a");

    // --url combined with multiple dirs throws
    assert.throws(
      () => resolveInstanceConfigs({ ipcUrl: "http://127.0.0.1:25580", mcRunDirs: [dirA, dirB] }, {}),
      (err) => err?.code === "INVALID_PARAMS"
    );

    // Duplicate explicit IDs throw
    assert.throws(
      () => resolveInstanceConfigs({ instances: [`dup=${dirA}`, `dup=${dirB}`] }, {}),
      (err) => err?.code === "INVALID_PARAMS"
    );

    // Zero config falls back to single default instance
    const singleDefault = resolveInstanceConfigs({}, {});
    assert.equal(singleDefault.length, 1);
    assert.equal(singleDefault[0].instanceId, "default");
    assert.equal(singleDefault[0].fallbackToDefaultUrl, true);
  });

  it("parses instance specs safely and clamps probe intervals", () => {
    assert.deepEqual(parseInstanceSpec("srv1=/tmp/a=b"), { id: "srv1", mcRunDir: "/tmp/a=b" });
    assert.deepEqual(parseInstanceSpec("/tmp/plain"), { id: null, mcRunDir: "/tmp/plain" });
    assert.equal(resolveProbeIntervalMs(undefined, {}), 5000);
    assert.equal(resolveProbeIntervalMs(0, {}), 0);
    assert.equal(resolveProbeIntervalMs(100, {}), 500);
    assert.equal(resolveProbeIntervalMs(undefined, { BEACON_PROBE_INTERVAL_MS: "1200" }), 1200);
  });

  it("refuses to fall back to 127.0.0.1:25580 when a runtimeFile is configured but missing", async () => {
    const missing = path.resolve("does-not-exist", "config", "beacon-runtime.json");
    const client = new IpcClient({ runtimeFile: missing });
    const target = await client.resolveTarget();
    assert.equal(target.url, null);
    assert.equal(target.source, "runtime_file_missing");
    await assert.rejects(
      () => client.getHealth(),
      (err) => err?.code === "BRIDGE_MOD_UNREACHABLE"
    );
  });
});
