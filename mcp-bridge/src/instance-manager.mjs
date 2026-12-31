/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

import path from "node:path";
import { IpcClient, IpcRpcError } from "./ipc-client.mjs";

const DEFAULT_PROBE_INTERVAL_MS = 5000;
const MIN_PROBE_INTERVAL_MS = 500;
const DEFAULT_PROBE_TIMEOUT_MS = 2500;
const FRESH_PROBE_WINDOW_MS = 2000;
const EXPLICIT_INSTANCE_ID_RE = /^[a-zA-Z0-9][a-zA-Z0-9._-]{0,63}$/;

export function parseInstanceSpec(rawSpec) {
  if (typeof rawSpec !== "string") {
    throw new IpcRpcError("INVALID_PARAMS", "Instance specification must be a string");
  }
  const trimmed = rawSpec.trim();
  if (trimmed.length === 0) {
    throw new IpcRpcError("INVALID_PARAMS", "Instance specification cannot be empty");
  }
  const eqIdx = trimmed.indexOf("=");
  if (eqIdx > 0 && eqIdx < trimmed.length - 1) {
    const candidateId = trimmed.slice(0, eqIdx).trim();
    const candidateDir = trimmed.slice(eqIdx + 1).trim();
    if (EXPLICIT_INSTANCE_ID_RE.test(candidateId) && candidateDir.length > 0) {
      return { id: candidateId, mcRunDir: candidateDir };
    }
  }
  return { id: null, mcRunDir: trimmed };
}

export function slugifyInstanceId(raw) {
  const cleaned = String(raw || "")
    .toLowerCase()
    .replace(/[^a-z0-9._-]+/g, "-")
    .replace(/^-+|-+$/g, "")
    .slice(0, 64);
  return cleaned.length > 0 ? cleaned : "instance";
}

export function deriveInstanceIdFromRunDir(runDir) {
  const resolved = path.resolve(runDir);
  return slugifyInstanceId(path.basename(resolved));
}

export function deriveInstanceIdFromRuntimeFile(runtimeFile) {
  const resolved = path.resolve(runtimeFile);
  const parent = path.dirname(resolved);
  if (path.basename(parent).toLowerCase() === "config") {
    const gameDir = path.dirname(parent);
    const base = path.basename(gameDir);
    if (base) {
      return slugifyInstanceId(base);
    }
  }
  return slugifyInstanceId(path.basename(resolved, path.extname(resolved)));
}

export function resolveProbeIntervalMs(optValue, env = process.env) {
  const candidate = optValue !== undefined ? Number(optValue) : (env.BEACON_PROBE_INTERVAL_MS !== undefined ? Number(env.BEACON_PROBE_INTERVAL_MS) : NaN);
  if (Number.isFinite(candidate)) {
    if (candidate <= 0) {
      return 0;
    }
    return Math.max(MIN_PROBE_INTERVAL_MS, Math.trunc(candidate));
  }
  return DEFAULT_PROBE_INTERVAL_MS;
}

/**
 * Builds a deduplicated, uniquely-named list of local instance definitions from CLI flags and env vars.
 */
export function resolveInstanceConfigs(cliOpts = {}, env = process.env) {
  const explicitUrl = normalizeNonEmpty(cliOpts.ipcUrl ?? env.BEACON_IPC_URL);
  const explicitToken = normalizeNonEmpty(cliOpts.ipcToken ?? env.BEACON_IPC_TOKEN);

  const rawEntries = [];

  const cliInstances = asArray(cliOpts.instances);
  const cliRunDirs = collectCliPaths(cliOpts.mcRunDirs, cliOpts.mcRunDir);
  const cliRuntimeFiles = collectCliPaths(cliOpts.runtimeFiles, cliOpts.runtimeFile);
  const hasCliSources = cliInstances.length > 0 || cliRunDirs.length > 0 || cliRuntimeFiles.length > 0;

  for (const spec of cliInstances) {
    const parsed = parseInstanceSpec(spec);
    rawEntries.push({
      explicitId: parsed.id,
      mcRunDir: path.resolve(parsed.mcRunDir),
      runtimeFile: path.resolve(parsed.mcRunDir, "config", "beacon-runtime.json"),
      derivedFrom: "run_dir"
    });
  }

  const effectiveRunDirs = hasCliSources
    ? cliRunDirs
    : collectEnvPaths(env.BEACON_MC_RUN_DIR, env.BEACON_MC_RUN_DIRS);
  for (const dir of effectiveRunDirs) {
    rawEntries.push({
      explicitId: null,
      mcRunDir: path.resolve(dir),
      runtimeFile: path.resolve(dir, "config", "beacon-runtime.json"),
      derivedFrom: "run_dir"
    });
  }

  const effectiveRuntimeFiles = hasCliSources
    ? cliRuntimeFiles
    : collectEnvPaths(env.BEACON_RUNTIME_FILE, env.BEACON_RUNTIME_FILES);
  for (const rf of effectiveRuntimeFiles) {
    const resolvedRf = path.resolve(rf);
    const parent = path.dirname(resolvedRf);
    const inferredRunDir = path.basename(parent).toLowerCase() === "config" ? path.dirname(parent) : null;
    rawEntries.push({
      explicitId: null,
      mcRunDir: inferredRunDir,
      runtimeFile: resolvedRf,
      derivedFrom: "runtime_file"
    });
  }

  // Deduplicate by resolved runtimeFile path (handles repeated flags or runDir + matching runtimeFile)
  const deduped = [];
  const byPathKey = new Map();
  for (const item of rawEntries) {
    const key = normalizePathKey(item.runtimeFile);
    if (byPathKey.has(key)) {
      const existing = byPathKey.get(key);
      if (item.explicitId) {
        if (existing.explicitId && existing.explicitId !== item.explicitId) {
          throw new IpcRpcError(
            "INVALID_PARAMS",
            `Conflicting instance IDs ('${existing.explicitId}' vs '${item.explicitId}') for the same runtime file '${item.runtimeFile}'`
          );
        }
        existing.explicitId = item.explicitId;
      }
      if (!existing.mcRunDir && item.mcRunDir) {
        existing.mcRunDir = item.mcRunDir;
      }
      continue;
    }
    byPathKey.set(key, item);
    deduped.push(item);
  }

  if (explicitUrl && deduped.length > 1) {
    throw new IpcRpcError(
      "INVALID_PARAMS",
      "Cannot combine --url / BEACON_IPC_URL with multiple --mc-run-dir, --instance, or --runtime-file entries"
    );
  }

  if (explicitUrl) {
    const single = deduped[0] ?? null;
    return [
      {
        instanceId: single?.explicitId ?? "default",
        mcRunDir: single?.mcRunDir ?? null,
        runtimeFile: single?.runtimeFile ?? null,
        ipcUrl: explicitUrl,
        ipcToken: explicitToken,
        fallbackDisplayName: single?.mcRunDir ? path.basename(single.mcRunDir) : (single?.explicitId ?? "Beacon"),
        fallbackToDefaultUrl: false
      }
    ];
  }

  if (deduped.length === 0) {
    return [
      {
        instanceId: "default",
        mcRunDir: null,
        runtimeFile: null,
        ipcUrl: null,
        ipcToken: explicitToken,
        fallbackDisplayName: "Beacon",
        fallbackToDefaultUrl: true
      }
    ];
  }

  // Reserve explicit IDs first and reject duplicates
  const usedIds = new Set();
  for (const item of deduped) {
    if (item.explicitId) {
      if (usedIds.has(item.explicitId)) {
        throw new IpcRpcError("INVALID_PARAMS", `Duplicate explicit instanceId '${item.explicitId}'`);
      }
      usedIds.add(item.explicitId);
    }
  }

  return deduped.map((item) => {
    let instanceId = item.explicitId;
    if (!instanceId) {
      const base = item.derivedFrom === "runtime_file"
        ? deriveInstanceIdFromRuntimeFile(item.runtimeFile)
        : deriveInstanceIdFromRunDir(item.mcRunDir);
      instanceId = base;
      let suffix = 2;
      while (usedIds.has(instanceId)) {
        instanceId = `${base}-${suffix}`;
        suffix++;
      }
      usedIds.add(instanceId);
    }

    const fallbackDisplayName = item.mcRunDir
      ? path.basename(item.mcRunDir)
      : path.basename(item.runtimeFile, path.extname(item.runtimeFile)) || instanceId;

    return {
      instanceId,
      mcRunDir: item.mcRunDir,
      runtimeFile: item.runtimeFile,
      ipcUrl: null,
      ipcToken: explicitToken,
      fallbackDisplayName,
      fallbackToDefaultUrl: false
    };
  });
}

export function createInstanceManager({
  instances = [],
  defaultBridgeTimeoutMs = undefined,
  probeIntervalMs = DEFAULT_PROBE_INTERVAL_MS,
  probeTimeoutMs = DEFAULT_PROBE_TIMEOUT_MS,
  env = process.env
} = {}) {
  const entries = instances.map((cfg) => {
    const client = cfg.ipcClient ?? new IpcClient({
      ipcUrl: cfg.ipcUrl,
      ipcToken: cfg.ipcToken,
      runtimeFile: cfg.runtimeFile,
      mcRunDir: cfg.mcRunDir,
      defaultBridgeTimeoutMs,
      fallbackToDefaultUrl: cfg.fallbackToDefaultUrl,
      env
    });
    const fallbackDisplayName = normalizeNonEmpty(cfg.displayName)
      ?? normalizeNonEmpty(cfg.fallbackDisplayName)
      ?? cfg.instanceId;
    return {
      instanceId: cfg.instanceId,
      ipcClient: client,
      mcRunDir: cfg.mcRunDir ?? null,
      runtimeFile: cfg.runtimeFile ?? client.runtimeFile ?? null,
      fallbackDisplayName,
      displayName: fallbackDisplayName,
      displayNameSource: normalizeNonEmpty(cfg.displayName) ? "configured" : "fallback",
      status: "unknown",
      online: false,
      pid: null,
      minecraftVersion: null,
      modVersion: null,
      inWorld: null,
      currentScreen: null,
      safety: null,
      ipcUrl: cfg.ipcUrl ?? null,
      latencyMs: null,
      lastProbeAtMs: null,
      lastSeenAtMs: null,
      lastError: null,
      consecutiveFailures: 0,
      inFlightProbe: null
    };
  });

  const byId = new Map();
  for (const entry of entries) {
    if (byId.has(entry.instanceId)) {
      throw new IpcRpcError("INVALID_PARAMS", `Duplicate instanceId '${entry.instanceId}'`);
    }
    byId.set(entry.instanceId, entry);
  }

  const effectiveProbeIntervalMs = Number.isFinite(probeIntervalMs) && probeIntervalMs > 0
    ? Math.max(MIN_PROBE_INTERVAL_MS, Math.trunc(probeIntervalMs))
    : 0;
  const effectiveProbeTimeoutMs = Number.isFinite(probeTimeoutMs) && probeTimeoutMs > 0
    ? Math.trunc(probeTimeoutMs)
    : DEFAULT_PROBE_TIMEOUT_MS;

  let probeTimer = null;
  let probingAll = false;

  function toSummary(entry) {
    return {
      instanceId: entry.instanceId,
      displayName: entry.displayName,
      displayNameSource: entry.displayNameSource,
      online: entry.online,
      status: entry.status,
      mcRunDir: entry.mcRunDir,
      runtimeFile: entry.runtimeFile,
      ipcUrl: entry.ipcUrl,
      pid: entry.pid,
      minecraftVersion: entry.minecraftVersion,
      modVersion: entry.modVersion,
      inWorld: entry.inWorld,
      currentScreen: entry.currentScreen,
      safety: entry.safety,
      latencyMs: entry.latencyMs,
      lastProbeAtMs: entry.lastProbeAtMs,
      lastSeenAtMs: entry.lastSeenAtMs,
      lastError: entry.lastError
    };
  }

  function recordHealth(entry, health, meta = null) {
    const now = Date.now();
    entry.online = health?.ok !== false;
    entry.status = entry.online ? "online" : "offline";
    entry.lastProbeAtMs = now;
    if (entry.online) {
      entry.lastSeenAtMs = now;
      entry.lastError = null;
      entry.consecutiveFailures = 0;
    }
    const liveName = normalizeNonEmpty(health?.displayName);
    if (liveName) {
      entry.displayName = liveName;
      entry.displayNameSource = "health";
    }
    if (typeof health?.pid === "number") entry.pid = health.pid;
    if (typeof health?.minecraftVersion === "string") entry.minecraftVersion = health.minecraftVersion;
    if (typeof health?.modVersion === "string") entry.modVersion = health.modVersion;
    if (typeof health?.inWorld === "boolean") entry.inWorld = health.inWorld;
    if (health && Object.prototype.hasOwnProperty.call(health, "currentScreen")) {
      entry.currentScreen = health.currentScreen ?? null;
    }
    if (health?.safety && typeof health.safety === "object") {
      entry.safety = health.safety;
    }
    if (meta?.ipcUrl) entry.ipcUrl = meta.ipcUrl;
    if (typeof meta?.latencyMs === "number") entry.latencyMs = meta.latencyMs;
  }

  function applyRuntimeHints(entry, runtime) {
    if (!runtime || typeof runtime !== "object") {
      return;
    }
    const runtimeName = normalizeNonEmpty(runtime.displayName);
    if (runtimeName && entry.displayNameSource !== "health") {
      entry.displayName = runtimeName;
      entry.displayNameSource = "runtime_file";
    } else if (runtimeName && !entry.online) {
      entry.displayName = runtimeName;
      entry.displayNameSource = "runtime_file";
    }
    if (!entry.online) {
      if (typeof runtime.pid === "number") entry.pid = runtime.pid;
      if (typeof runtime.minecraftVersion === "string") entry.minecraftVersion = runtime.minecraftVersion;
      if (typeof runtime.modVersion === "string") entry.modVersion = runtime.modVersion;
      if (runtime.port) {
        const host = !runtime.host || runtime.host === "0.0.0.0" || runtime.host === "::"
          ? "127.0.0.1"
          : runtime.host;
        entry.ipcUrl = `http://${host}:${runtime.port}`;
      }
    }
  }

  async function probeInstance(entry) {
    if (entry.inFlightProbe) {
      return await entry.inFlightProbe;
    }
    const promise = (async () => {
      try {
        if (typeof entry.ipcClient.readRuntimeFileSafe === "function") {
          const runtime = await entry.ipcClient.readRuntimeFileSafe();
          applyRuntimeHints(entry, runtime);
        }
        const { health, meta } = await entry.ipcClient.getHealth({ httpTimeoutMs: effectiveProbeTimeoutMs });
        recordHealth(entry, health, meta);
      } catch (err) {
        entry.online = false;
        entry.status = err?.code === "UNAUTHORIZED" ? "unauthorized" : "offline";
        entry.lastProbeAtMs = Date.now();
        entry.latencyMs = null;
        entry.consecutiveFailures++;
        entry.lastError = {
          code: err?.code || "BRIDGE_MOD_UNREACHABLE",
          message: err?.message || String(err)
        };
      } finally {
        entry.inFlightProbe = null;
      }
      return toSummary(entry);
    })();
    entry.inFlightProbe = promise;
    return await promise;
  }

  async function probeAll() {
    if (entries.length === 0) {
      return [];
    }
    return await Promise.all(entries.map((entry) => probeInstance(entry)));
  }

  function startProbing() {
    if (effectiveProbeIntervalMs <= 0 || probeTimer || entries.length === 0) {
      return;
    }
    const runTick = () => {
      if (probingAll) {
        return;
      }
      probingAll = true;
      probeAll()
        .catch(() => {})
        .finally(() => {
          probingAll = false;
        });
    };
    runTick();
    probeTimer = setInterval(runTick, effectiveProbeIntervalMs);
    probeTimer.unref?.();
  }

  function stopProbing() {
    if (probeTimer) {
      clearInterval(probeTimer);
      probeTimer = null;
    }
  }

  function wrapEntry(entry) {
    return {
      instanceId: entry.instanceId,
      get displayName() {
        return entry.displayName;
      },
      ipcClient: entry.ipcClient,
      recordHealth: (health, meta) => recordHealth(entry, health, meta),
      getConnectionMetadata: (target) => ({
        ...entry.ipcClient.getConnectionMetadata(target),
        instanceId: entry.instanceId,
        displayName: entry.displayName
      })
    };
  }

  function formatInstancesForPrompt() {
    return entries
      .map((e) => {
        const parts = [e.status];
        if (e.minecraftVersion) parts.push(`mc ${e.minecraftVersion}`);
        return `"${e.displayName}" (instanceId: "${e.instanceId}", ${parts.join(", ")})`;
      })
      .join(", ");
  }

  function buildSelectionError() {
    const list = entries.map(toSummary);
    return new IpcRpcError(
      "INSTANCE_REQUIRED",
      `Multiple Beacon instances are registered; 'instanceId' cannot be left empty. Ask the user which instance to target using their display names: ${formatInstancesForPrompt()}.`,
      {
        reason: "INSTANCE_REQUIRED",
        instances: list
      }
    );
  }

  function buildNotFoundError(requestedId) {
    const list = entries.map(toSummary);
    return new IpcRpcError(
      "INSTANCE_NOT_FOUND",
      `Unknown Beacon instanceId '${requestedId}'. Ask the user which instance to target using their display names: ${formatInstancesForPrompt()}.`,
      {
        reason: "INSTANCE_NOT_FOUND",
        requestedInstanceId: requestedId,
        instances: list
      }
    );
  }

  function resolveInstance(rawInstanceId) {
    const normalized = normalizeInstanceId(rawInstanceId);
    if (!normalized) {
      if (entries.length === 0) {
        throw new IpcRpcError("BRIDGE_MOD_UNREACHABLE", "No Beacon instances are registered");
      }
      if (entries.length === 1) {
        return wrapEntry(entries[0]);
      }
      throw buildSelectionError();
    }
    const found = byId.get(normalized);
    if (!found) {
      throw buildNotFoundError(normalized);
    }
    return wrapEntry(found);
  }

  async function maybeRefreshStale() {
    const now = Date.now();
    const needsProbe = entries.some((e) => e.lastProbeAtMs === null || now - e.lastProbeAtMs > FRESH_PROBE_WINDOW_MS);
    if (needsProbe) {
      await probeAll();
    }
  }

  async function resolveInstanceFresh(rawInstanceId) {
    const normalized = normalizeInstanceId(rawInstanceId);
    if (!normalized) {
      if (entries.length === 0) {
        throw new IpcRpcError("BRIDGE_MOD_UNREACHABLE", "No Beacon instances are registered");
      }
      if (entries.length === 1) {
        return wrapEntry(entries[0]);
      }
      await maybeRefreshStale();
      throw buildSelectionError();
    }
    const found = byId.get(normalized);
    if (!found) {
      await maybeRefreshStale();
      throw buildNotFoundError(normalized);
    }
    return wrapEntry(found);
  }

  async function listInstances({ refresh = true } = {}) {
    if (refresh) {
      await probeAll();
    }
    return entries.map(toSummary);
  }

  return {
    listInstances,
    getCount: () => entries.length,
    hasMultiple: () => entries.length > 1,
    resolveInstance,
    resolveInstanceFresh,
    probeAll,
    probeInstance: async (instanceId) => {
      const entry = byId.get(instanceId);
      if (!entry) throw buildNotFoundError(instanceId);
      return await probeInstance(entry);
    },
    startProbing,
    stopProbing,
    getEntry: (instanceId) => byId.get(instanceId) ?? null
  };
}

export function createSingleInstanceManager(ipcClient, {
  instanceId = "default",
  displayName = null,
  mcRunDir = null,
  runtimeFile = null
} = {}) {
  return createInstanceManager({
    instances: [
      {
        instanceId,
        displayName,
        mcRunDir,
        runtimeFile: runtimeFile ?? ipcClient?.runtimeFile ?? null,
        ipcClient
      }
    ],
    probeIntervalMs: 0
  });
}

function normalizeInstanceId(raw) {
  if (raw === undefined || raw === null) {
    return null;
  }
  if (typeof raw !== "string") {
    throw new IpcRpcError("INVALID_PARAMS", "Parameter 'instanceId' must be a string");
  }
  const trimmed = raw.trim();
  return trimmed.length > 0 ? trimmed : null;
}

function normalizeNonEmpty(value) {
  if (typeof value !== "string") {
    return null;
  }
  const trimmed = value.trim();
  return trimmed.length > 0 ? trimmed : null;
}

function asArray(val) {
  if (!val) return [];
  return Array.isArray(val) ? val : [val];
}

function splitDelimited(raw) {
  if (typeof raw !== "string" || raw.trim().length === 0) {
    return [];
  }
  return raw
    .split(path.delimiter)
    .map((s) => s.trim())
    .filter((s) => s.length > 0);
}

function collectCliPaths(listOpt, singleOpt) {
  const out = [];
  for (const item of asArray(listOpt)) {
    const n = normalizeNonEmpty(item);
    if (n) out.push(n);
  }
  const sOpt = normalizeNonEmpty(singleOpt);
  if (sOpt) out.push(sOpt);
  return out;
}

function collectEnvPaths(singleEnv, listEnv) {
  const out = [];
  const sEnv = normalizeNonEmpty(singleEnv);
  if (sEnv) out.push(sEnv);
  for (const item of splitDelimited(listEnv)) {
    out.push(item);
  }
  return out;
}

function normalizePathKey(p) {
  const resolved = path.resolve(p);
  return process.platform === "win32" ? resolved.toLowerCase() : resolved;
}
