/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

import { spawn } from "node:child_process";
import crypto from "node:crypto";
import { IpcRpcError } from "./ipc-client.mjs";

const MAX_STATE_BYTES = 256 * 1024;
const MAX_ATTACHED_IMAGES = 4;
const MAX_STDERR_CHARS = 2000;
const MAX_SINGLE_LOG_CHARS = 500;
const HEARTBEAT_INTERVAL_MS = 5000;
const SESSION_TTL_MS = 15000;

const BLOCKED_PTC_TOOLS = new Set(["beacon_eval", "beacon_run", "beacon_list_instances"]);

const STRICT_READ_ONLY_TOOLS = new Set([
  "beacon_health",
  "beacon_get_player",
  "beacon_get_world",
  "beacon_get_blocks",
  "beacon_get_inventory",
  "beacon_get_performance",
  "beacon_get_mods",
  "beacon_get_registries",
  "beacon_observe",
  "beacon_wait_until",
  "beacon_screenshot",
  "beacon_screen_inspect",
  "beacon_keybindings_list",
  "beacon_logs_read",
  "beacon_packet_capture",
  "beacon_bytecode_export",
  "beacon_chat_read",
  "beacon_command_complete",
  "beacon_fabric_events",
  "beacon_mixin_audit",
  "beacon_jvm_inspect",
  "beacon_servers_list",
  "beacon_safety_status",
  "beacon_read_skill"
]);

const ACTION_GATED_READ_ONLY_TOOLS = new Set([
  "beacon_viewport",
  "beacon_runtime_control",
  "beacon_options_control"
]);

const MUTATING_TOOLS = new Set([
  "beacon_player_control",
  "beacon_screen_action",
  "beacon_input_mouse",
  "beacon_input_keyboard",
  "beacon_keybinding_control",
  "beacon_bytecode_patch",
  "beacon_chat_send",
  "beacon_server_connect",
  "beacon_control_session"
]);

// Self-contained ES module executed inside a zero-env `node --permission` child process.
// All IPC handles stay in module closure; user code runs inside a locked-down `node:vm` context.
const SANDBOX_BOOTSTRAP = `
import vm from "node:vm";

const ipcSend = typeof process.send === "function" ? (msg) => process.send(msg) : null;
const onParentMessage = (handler) => process.on("message", handler);
const exitChild = (code) => process.exit(code);

// Remove high-level network globals on outer child global too (belt & suspenders).
for (const k of ["fetch", "WebSocket", "XMLHttpRequest", "EventSource"]) {
  try {
    Object.defineProperty(globalThis, k, { value: undefined, configurable: false, writable: false });
  } catch {
    // Ignore read-only properties
  }
}

let reqSeq = 0;
const pending = new Map();
let started = false;

function safeJsonClone(value) {
  const seen = new WeakSet();
  const str = JSON.stringify(value, (_key, v) => {
    if (typeof v === "bigint") {
      const n = Number(v);
      return Number.isSafeInteger(n) ? n : String(v);
    }
    if (typeof v === "number" && !Number.isFinite(v)) {
      return null;
    }
    const tag = Object.prototype.toString.call(v);
    if (tag === "[object Map]") {
      return Object.fromEntries(v.entries());
    }
    if (tag === "[object Set]") {
      return Array.from(v.values());
    }
    if (v && typeof v === "object") {
      if (seen.has(v)) {
        return "[Circular]";
      }
      seen.add(v);
    }
    return v;
  });
  return str === undefined ? undefined : JSON.parse(str);
}

function formatLogArg(arg) {
  if (typeof arg === "string") return arg;
  if (arg === null) return "null";
  if (arg === undefined) return "undefined";
  if (typeof arg === "number" || typeof arg === "boolean" || typeof arg === "bigint") return String(arg);
  if (Object.prototype.toString.call(arg) === "[object Error]" || (arg && typeof arg === "object" && typeof arg.message === "string" && typeof arg.stack === "string")) {
    return arg.stack || arg.message || String(arg);
  }
  try {
    return JSON.stringify(safeJsonClone(arg));
  } catch {
    return String(arg);
  }
}

function sendLog(level, args) {
  if (!ipcSend) return;
  const text = args.map(formatLogArg).join(" ").slice(0, ${MAX_SINGLE_LOG_CHARS});
  ipcSend({ type: "log", level, text });
}

function rpcCall(toolName, args = {}, extra = undefined) {
  return new Promise((resolve, reject) => {
    if (!ipcSend) {
      reject(new Error("Sandbox IPC channel unavailable"));
      return;
    }
    if (args && typeof args === "object" && !Array.isArray(args) && Object.prototype.hasOwnProperty.call(args, "instanceId")) {
      reject(invalidParamsError("Tools called inside PTC cannot accept 'instanceId'; pass 'instanceId' to beacon_eval or beacon_run instead"));
      return;
    }
    const id = ++reqSeq;
    let safeArgs = {};
    try {
      safeArgs = args === undefined || args === null ? {} : safeJsonClone(args);
    } catch (err) {
      reject(new Error("Failed to serialize tool arguments: " + (err?.message || String(err))));
      return;
    }
    pending.set(id, { resolve, reject });
    ipcSend({ type: "call", id, tool: toolName, args: safeArgs, extra });
  });
}

function attachImageById(imageId) {
  if (!ipcSend) return Promise.resolve({ attached: false });
  return new Promise((resolve, reject) => {
    const id = ++reqSeq;
    pending.set(id, { resolve, reject });
    ipcSend({ type: "attach_image", id, imageId: String(imageId || "") });
  });
}

function isPlainObject(v) {
  return v !== null && typeof v === "object" && !Array.isArray(v);
}

function invalidParamsError(message) {
  const err = new Error(message);
  err.code = "INVALID_PARAMS";
  return err;
}

function toFiniteCoord(val) {
  return typeof val === "number" && Number.isFinite(val) ? val : null;
}

function normalizeVec(v) {
  if (!v) return null;
  if (Array.isArray(v) && v.length >= 2) {
    const x = toFiniteCoord(v[0]);
    const y = v.length >= 3 ? toFiniteCoord(v[1]) : 0;
    const z = v.length >= 3 ? toFiniteCoord(v[2]) : toFiniteCoord(v[1]);
    return x !== null && y !== null && z !== null ? { x, y, z } : null;
  }
  if (typeof v === "object") {
    const x = toFiniteCoord(v.x);
    const y = v.y === undefined ? 0 : toFiniteCoord(v.y);
    const z = toFiniteCoord(v.z);
    return x !== null && y !== null && z !== null ? { x, y, z } : null;
  }
  return null;
}

function wrapYaw(deg) {
  let y = ((Number(deg) + 180) % 360 + 360) % 360 - 180;
  return y === 180 ? -180 : y;
}

function yawDiff(fromYaw, toYaw) {
  return wrapYaw(Number(toYaw) - Number(fromYaw));
}

function dist(a, b) {
  const va = normalizeVec(a);
  const vb = normalizeVec(b);
  if (!va || !vb) return NaN;
  return Math.hypot(va.x - vb.x, va.y - vb.y, va.z - vb.z);
}

function distXZ(a, b) {
  const va = normalizeVec(a);
  const vb = normalizeVec(b);
  if (!va || !vb) return NaN;
  return Math.hypot(va.x - vb.x, va.z - vb.z);
}

function anglesTo(from, to, opts = {}) {
  const va = normalizeVec(from);
  const vb = normalizeVec(to);
  if (!va || !vb) return null;
  const eyeOffset = Number(opts?.eyeHeight || 0);
  const dx = vb.x - va.x;
  const dy = vb.y - (va.y + eyeOffset);
  const dz = vb.z - va.z;
  const horizontalDistance = Math.hypot(dx, dz);
  const yaw = wrapYaw(Math.atan2(-dx, dz) * (180 / Math.PI));
  const pitch = -Math.atan2(dy, horizontalDistance) * (180 / Math.PI);
  return {
    yaw,
    pitch,
    distance: Math.hypot(dx, dy, dz),
    horizontalDistance
  };
}

function computeDiff(before, after, maxEntries = 80) {
  const changes = [];
  function walk(a, b, p, depth) {
    if (changes.length >= maxEntries || depth > 8) return;
    if (Object.is(a, b)) return;
    if (a === null || b === null || typeof a !== "object" || typeof b !== "object") {
      changes.push({ path: p || "$", before: a, after: b });
      return;
    }
    if (Array.isArray(a) !== Array.isArray(b)) {
      changes.push({ path: p || "$", before: a, after: b });
      return;
    }
    if (Array.isArray(a)) {
      const len = Math.max(a.length, b.length);
      for (let i = 0; i < len && changes.length < maxEntries; i++) {
        walk(a[i], b[i], p + "[" + i + "]", depth + 1);
      }
      return;
    }
    const keys = new Set([...Object.keys(a), ...Object.keys(b)]);
    for (const k of keys) {
      if (changes.length >= maxEntries) break;
      const next = p ? p + "." + k : k;
      if (!(k in a)) {
        changes.push({ path: next, before: undefined, after: b[k] });
      } else if (!(k in b)) {
        changes.push({ path: next, before: a[k], after: undefined });
      } else {
        walk(a[k], b[k], next, depth + 1);
      }
    }
  }
  walk(before, after, "", 0);
  return changes;
}

function sleep(ms) {
  const delay = Math.max(0, Math.min(Number(ms) || 0, 60000));
  return new Promise((resolve) => setTimeout(resolve, delay));
}

async function waitFor(fn, opts = {}) {
  const timeoutMs = Math.max(0, Math.min(Number(opts?.timeoutMs ?? 10000), 60000));
  const intervalMs = Math.max(10, Math.min(Number(opts?.intervalMs ?? 100), 5000));
  const startedAt = Date.now();
  let attempts = 0;
  let lastValue = null;
  while (true) {
    attempts++;
    lastValue = await fn(attempts);
    if (lastValue) {
      return { matched: true, value: lastValue, attempts, elapsedMs: Date.now() - startedAt };
    }
    const elapsedMs = Date.now() - startedAt;
    if (elapsedMs >= timeoutMs) {
      return { matched: false, value: lastValue, attempts, elapsedMs };
    }
    await sleep(Math.min(intervalMs, Math.max(1, timeoutMs - elapsedMs)));
  }
}

function buildBeaconApi(mode) {
  const api = {
    call: (toolName, args = {}) => {
      if (typeof toolName !== "string" || toolName.length === 0) {
        return Promise.reject(invalidParamsError("Invalid toolName: expected non-empty string. Usage: beacon.call(toolName, args?)"));
      }
      return rpcCall(toolName, args);
    },
    health: (args = {}) => rpcCall("beacon_health", args),
    player: () => rpcCall("beacon_get_player", {}),
    world: (args = {}) => rpcCall("beacon_get_world", args),
    blocks: (args = {}) => rpcCall("beacon_get_blocks", args),
    inventory: () => rpcCall("beacon_get_inventory", {}),
    inv: () => rpcCall("beacon_get_inventory", {}),
    performance: () => rpcCall("beacon_get_performance", {}),
    perf: () => rpcCall("beacon_get_performance", {}),
    mods: () => rpcCall("beacon_get_mods", {}),
    registries: (args) => rpcCall("beacon_get_registries", args),
    observe: (args = {}) => rpcCall("beacon_observe", args),
    waitUntil: (exprOrOpts, opts = {}) => {
      if (typeof exprOrOpts === "string") {
        return rpcCall("beacon_wait_until", { ...(isPlainObject(opts) ? opts : {}), expr: exprOrOpts });
      }
      if (isPlainObject(exprOrOpts)) {
        return rpcCall("beacon_wait_until", exprOrOpts);
      }
      return Promise.reject(invalidParamsError("Invalid waitUntil argument: expected expr string or options object. Usage: beacon.waitUntil(expr, opts?) or beacon.waitUntil({ expr, ... })"));
    },
    screen: (args = {}) => {
      const { attach, ...rest } = args || {};
      return rpcCall("beacon_screen_inspect", rest, { attachImage: attach === true });
    },
    keybindings: (args = {}) => rpcCall("beacon_keybindings_list", args),
    logs: (args = {}) => rpcCall("beacon_logs_read", args),
    packets: (args = {}) => rpcCall("beacon_packet_capture", args),
    chatRead: (args = {}) => rpcCall("beacon_chat_read", args),
    commandComplete: (argsOrInput = {}) => {
      if (typeof argsOrInput === "string") {
        return rpcCall("beacon_command_complete", { input: argsOrInput });
      }
      if (argsOrInput === undefined || argsOrInput === null || isPlainObject(argsOrInput)) {
        return rpcCall("beacon_command_complete", argsOrInput || {});
      }
      return Promise.reject(invalidParamsError("Invalid commandComplete argument: expected input string or options object. Usage: beacon.commandComplete(input) or beacon.commandComplete({ input, ... })"));
    },
    fabricEvents: (args) => rpcCall("beacon_fabric_events", args),
    mixinAudit: () => rpcCall("beacon_mixin_audit", {}),
    jvmInspect: (args) => rpcCall("beacon_jvm_inspect", args),
    optionsGet: () => rpcCall("beacon_options_control", { action: "get" }),
    viewportGet: () => rpcCall("beacon_viewport", { action: "get" }),
    runtimeGet: () => rpcCall("beacon_runtime_control", { action: "get" }),
    servers: () => rpcCall("beacon_servers_list", {}),
    modTool: (args) => rpcCall("beacon_mod_tool", args),
    safety: () => rpcCall("beacon_safety_status", {}),
    screenshot: (args = {}) => {
      const { attach, ...rest } = args || {};
      return rpcCall("beacon_screenshot", rest, { attachImage: attach === true });
    },
    attachImage: (shotOrId) => attachImageById(
      typeof shotOrId === "string" ? shotOrId : shotOrId?.imageId
    )
  };

  if (mode === "run") {
    Object.assign(api, {
      playerControl: (args) => rpcCall("beacon_player_control", args),
      hotbar: (slot) => {
        if (typeof slot !== "number" || !Number.isFinite(slot)) {
          return Promise.reject(invalidParamsError("Invalid hotbar slot: expected integer 0..8. Usage: beacon.hotbar(slot)"));
        }
        return rpcCall("beacon_player_control", { action: "set_hotbar_slot", slot });
      },
      lookAt: (targetOrYaw, pitch) => {
        const v = normalizeVec(targetOrYaw);
        if (v) {
          return rpcCall("beacon_player_control", { action: "look_at", x: v.x, y: v.y, z: v.z });
        }
        if (isPlainObject(targetOrYaw) && (targetOrYaw.yaw !== undefined || targetOrYaw.pitch !== undefined)) {
          return rpcCall("beacon_player_control", {
            action: "look_at",
            ...(targetOrYaw.yaw !== undefined ? { yaw: targetOrYaw.yaw } : {}),
            ...(targetOrYaw.pitch !== undefined ? { pitch: targetOrYaw.pitch } : {})
          });
        }
        if (typeof targetOrYaw === "number" && Number.isFinite(targetOrYaw) && typeof pitch === "number" && Number.isFinite(pitch)) {
          return rpcCall("beacon_player_control", { action: "look_at", yaw: targetOrYaw, pitch });
        }
        return Promise.reject(invalidParamsError("Invalid lookAt arguments. Usage: beacon.lookAt({ x, y, z }) | beacon.lookAt([x, y, z]) | beacon.lookAt(yaw, pitch)"));
      },
      attack: (entityId) => {
        if (typeof entityId !== "number" || !Number.isFinite(entityId)) {
          return Promise.reject(invalidParamsError("Invalid attack entityId: expected integer. Usage: beacon.attack(entityId)"));
        }
        return rpcCall("beacon_player_control", { action: "attack_entity", entityId });
      },
      interact: (entityId, hand) => {
        if (typeof entityId !== "number" || !Number.isFinite(entityId)) {
          return Promise.reject(invalidParamsError("Invalid interact entityId: expected integer. Usage: beacon.interact(entityId, hand?)"));
        }
        return rpcCall("beacon_player_control", {
          action: "interact_entity",
          entityId,
          ...(hand ? { hand } : {})
        });
      },
      swing: (hand) => rpcCall("beacon_player_control", {
        action: "swing_hand",
        ...(hand ? { hand } : {})
      }),
      screenAction: (args) => rpcCall("beacon_screen_action", args),
      clickWidget: (matchOrIndex) => {
        if (typeof matchOrIndex === "number" && Number.isFinite(matchOrIndex)) {
          return rpcCall("beacon_screen_action", { action: "click_widget", index: matchOrIndex });
        }
        if (typeof matchOrIndex === "string") {
          return rpcCall("beacon_screen_action", { action: "click_widget", textMatch: matchOrIndex });
        }
        if (isPlainObject(matchOrIndex)) {
          return rpcCall("beacon_screen_action", { ...matchOrIndex, action: "click_widget" });
        }
        return Promise.reject(invalidParamsError("Invalid clickWidget argument: expected index number, textMatch string, or object. Usage: beacon.clickWidget(index | textMatch | { index | textMatch })"));
      },
      setText: (matchOrIndex, text) => {
        if (isPlainObject(matchOrIndex)) {
          if (typeof matchOrIndex.text !== "string") {
            return Promise.reject(invalidParamsError("Invalid setText object: 'text' must be a string. Usage: beacon.setText({ index | textMatch, text })"));
          }
          return rpcCall("beacon_screen_action", { ...matchOrIndex, action: "set_text" });
        }
        if (typeof text !== "string") {
          return Promise.reject(invalidParamsError("Invalid setText 'text' argument: expected string. Usage: beacon.setText(index | textMatch, text)"));
        }
        if (typeof matchOrIndex === "number" && Number.isFinite(matchOrIndex)) {
          return rpcCall("beacon_screen_action", { action: "set_text", index: matchOrIndex, text });
        }
        if (typeof matchOrIndex === "string") {
          return rpcCall("beacon_screen_action", { action: "set_text", textMatch: matchOrIndex, text });
        }
        return Promise.reject(invalidParamsError("Invalid setText target: expected index number, textMatch string, or object. Usage: beacon.setText(index | textMatch, text)"));
      },
      focusWidget: (matchOrIndex, focused = true) => {
        if (isPlainObject(matchOrIndex)) {
          return rpcCall("beacon_screen_action", { ...matchOrIndex, action: "focus_widget", focused: Boolean(matchOrIndex.focused ?? true) });
        }
        const effectiveFocused = focused ?? true;
        if (typeof matchOrIndex === "number" && Number.isFinite(matchOrIndex)) {
          return rpcCall("beacon_screen_action", { action: "focus_widget", index: matchOrIndex, focused: Boolean(effectiveFocused) });
        }
        if (typeof matchOrIndex === "string") {
          return rpcCall("beacon_screen_action", { action: "focus_widget", textMatch: matchOrIndex, focused: Boolean(effectiveFocused) });
        }
        return Promise.reject(invalidParamsError("Invalid focusWidget target: expected index number, textMatch string, or object. Usage: beacon.focusWidget(index | textMatch, focused?)"));
      },
      clickSlot: (slotIndex, opts = {}) => {
        if (typeof slotIndex !== "number" || !Number.isFinite(slotIndex)) {
          return Promise.reject(invalidParamsError("Invalid clickSlot slotIndex: expected integer. Usage: beacon.clickSlot(slotIndex, opts?)"));
        }
        return rpcCall("beacon_screen_action", {
          action: "click_slot",
          slotIndex,
          ...(isPlainObject(opts) ? opts : {})
        });
      },
      closeScreen: () => rpcCall("beacon_screen_action", { action: "close" }),
      mouse: (args) => rpcCall("beacon_input_mouse", args),
      key: (args) => rpcCall("beacon_input_keyboard", args),
      pressKey: (key, holdMs = 0) => rpcCall("beacon_input_keyboard", {
        action: "press",
        key,
        ...(typeof holdMs === "number" && holdMs > 0 ? { holdMs } : {})
      }),
      releaseKey: (key) => rpcCall("beacon_input_keyboard", { action: "release", key }),
      tapKey: (key, holdMs = 40) => rpcCall("beacon_input_keyboard", { action: "tap", key, holdMs: holdMs ?? 40 }),
      typeText: (text, submit = false) => {
        if (isPlainObject(text)) {
          if (typeof text.text !== "string") {
            return Promise.reject(invalidParamsError("Invalid typeText object: 'text' must be a string. Usage: beacon.typeText({ text, submit? })"));
          }
          return rpcCall("beacon_input_keyboard", { ...text, action: "type_text", submit: Boolean(text.submit ?? false) });
        }
        if (typeof text !== "string") {
          return Promise.reject(invalidParamsError("Invalid typeText 'text' argument: expected string. Usage: beacon.typeText(text, submit?) or beacon.typeText({ text, submit? })"));
        }
        return rpcCall("beacon_input_keyboard", {
          action: "type_text",
          text,
          submit: Boolean(submit ?? false)
        });
      },
      releaseAll: () => rpcCall("beacon_runtime_control", { action: "release_all" }),
      viewportSet: (args) => rpcCall("beacon_viewport", { ...(isPlainObject(args) ? args : {}), action: "set" }),
      viewportReset: () => rpcCall("beacon_viewport", { action: "reset" }),
      runtimeSet: (args) => rpcCall("beacon_runtime_control", { ...(isPlainObject(args) ? args : {}), action: "set" }),
      keybindControl: (args) => rpcCall("beacon_keybinding_control", args),
      chatSend: (message, waitForFeedbackMs) => {
        if (isPlainObject(message)) {
          if (typeof message.message !== "string") {
            return Promise.reject(invalidParamsError("Invalid chatSend object: 'message' must be a string. Usage: beacon.chatSend(message, waitForFeedbackMs?) or beacon.chatSend({ message, waitForFeedbackMs? })"));
          }
          const params = { ...message };
          if (params.waitForFeedbackMs === undefined || params.waitForFeedbackMs === null) {
            delete params.waitForFeedbackMs;
          }
          return rpcCall("beacon_chat_send", params);
        }
        if (typeof message !== "string") {
          return Promise.reject(invalidParamsError("Invalid chatSend 'message' argument: expected string. Usage: beacon.chatSend(message, waitForFeedbackMs?) or beacon.chatSend({ message, waitForFeedbackMs? })"));
        }
        return rpcCall("beacon_chat_send", {
          message,
          ...(waitForFeedbackMs !== undefined && waitForFeedbackMs !== null ? { waitForFeedbackMs } : {})
        });
      },
      optionsSet: (options) => rpcCall("beacon_options_control", { action: "set", options }),
      serverConnect: (args) => rpcCall("beacon_server_connect", args),
      bytecodePatch: (args) => rpcCall("beacon_bytecode_patch", args),
      controlSession: (args) => rpcCall("beacon_control_session", args)
    });
  }

  return Object.freeze(api);
}

onParentMessage(async (msg) => {
  if (!msg || typeof msg !== "object") return;
  if (msg.type === "call_result" || msg.type === "attach_result") {
    const entry = pending.get(msg.id);
    if (!entry) return;
    pending.delete(msg.id);
    if (msg.ok) {
      entry.resolve(msg.result);
    } else {
      const err = new Error(msg.error?.message || "Tool call failed");
      err.code = msg.error?.code || "EXECUTION_ERROR";
      err.details = msg.error?.details;
      entry.reject(err);
    }
    return;
  }

  if (msg.type === "start" && !started) {
    started = true;
    const { mode, code, data, state } = msg;
    const sandboxGlobals = Object.create(null);
    const beaconApi = buildBeaconApi(mode);
    const consoleProxy = Object.freeze({
      log: (...a) => sendLog("log", a),
      info: (...a) => sendLog("info", a),
      warn: (...a) => sendLog("warn", a),
      error: (...a) => sendLog("error", a)
    });

    sandboxGlobals.beacon = beaconApi;
    sandboxGlobals.console = consoleProxy;
    sandboxGlobals.state = state && typeof state === "object" ? state : {};
    sandboxGlobals.data = data && typeof data === "object" ? data : null;
    sandboxGlobals.sleep = sleep;
    sandboxGlobals.waitFor = waitFor;
    sandboxGlobals.dist = dist;
    sandboxGlobals.distXZ = distXZ;
    sandboxGlobals.anglesTo = anglesTo;
    sandboxGlobals.yawDiff = yawDiff;
    sandboxGlobals.wrapYaw = wrapYaw;
    sandboxGlobals.vec = (x, y, z) => ({ x: Number(x), y: Number(y), z: Number(z) });
    sandboxGlobals.diff = computeDiff;

    if (data && typeof data === "object") {
      for (const key of [
        "player", "world", "blocks", "inventory", "screen",
        "chat", "packets", "performance", "safety",
        "inWorld", "gameTime", "timestampMs", "latestChatSeq", "latestPacketSeq"
      ]) {
        if (Object.prototype.hasOwnProperty.call(data, key)) {
          sandboxGlobals[key] = data[key];
        }
      }
      if (Object.prototype.hasOwnProperty.call(data, "inventory")) {
        sandboxGlobals.inv = data.inventory;
      }
      if (Object.prototype.hasOwnProperty.call(data, "performance")) {
        sandboxGlobals.perf = data.performance;
      }
    }

    const context = vm.createContext(sandboxGlobals, {
      codeGeneration: { strings: false, wasm: false }
    });

    let wrapped;
    if (mode === "eval") {
      const expr = String(code).trim().replace(/;+\\s*$/, "");
      wrapped = "(async () => {\\n  return (\\n" + expr + "\\n  );\\n})()";
    } else {
      wrapped = "(async () => {\\n" + String(code) + "\\n})()";
    }

    try {
      const script = new vm.Script(wrapped, {
        filename: mode === "eval" ? "beacon_eval.js" : "beacon_run.js",
        importModuleDynamically: () => {
          throw new Error("Dynamic import is disabled in Beacon PTC sandbox");
        }
      });
      const result = await script.runInContext(context);
      let safeResult = null;
      let safeState = null;
      try {
        safeResult = result === undefined ? null : safeJsonClone(result);
      } catch (serErr) {
        throw new Error("Return value is not JSON-serializable: " + (serErr?.message || String(serErr)));
      }
      try {
        safeState = safeJsonClone(sandboxGlobals.state);
      } catch {
        safeState = undefined;
      }
      ipcSend({ type: "done", ok: true, result: safeResult, state: safeState });
      exitChild(0);
    } catch (err) {
      ipcSend({
        type: "done",
        ok: false,
        error: {
          code: err?.code || "EXECUTION_ERROR",
          message: err?.message || String(err),
          details: err?.details
        }
      });
      exitChild(0);
    }
  }
});
`;

export function createPtcRuntime() {
  const persistentStates = new Map();

  function getStateFor(instanceKey) {
    return persistentStates.get(instanceKey) ?? {};
  }

  function resetState(instanceId = undefined) {
    if (instanceId === undefined) {
      persistentStates.clear();
      return;
    }
    persistentStates.delete(normalizeInstanceKey(instanceId));
  }

  function getStateKeys(instanceId = undefined) {
    return Object.keys(getStateFor(normalizeInstanceKey(instanceId)));
  }

  async function execute({
    mode,
    code,
    sources,
    observeParams,
    timeoutMs,
    maxToolCalls,
    maxOutputChars,
    maxLogEntries = 50,
    resetState: shouldResetState = false,
    persistState = true,
    autoReleaseInputs = true,
    manageSession = true,
    instanceId = "default",
    displayName = null,
    toolRegistry,
    ipcClient
  }) {
    const stateKey = normalizeInstanceKey(instanceId);
    if (typeof code !== "string" || code.trim().length === 0) {
      throw new IpcRpcError("INVALID_PARAMS", "Parameter 'code' (or 'expr') must be a non-empty string");
    }
    if (code.length > 64 * 1024) {
      throw new IpcRpcError("INVALID_PARAMS", "Code exceeds maximum size of 65536 characters");
    }

    const isEval = mode === "eval";
    const effectiveTimeoutMs = clampInt(timeoutMs, isEval ? 5000 : 10000, 100, isEval ? 15000 : 60000);
    const effectiveMaxCalls = clampInt(maxToolCalls, isEval ? 16 : 64, 1, isEval ? 64 : 256);
    const effectiveMaxOutputChars = clampInt(maxOutputChars, 16000, 500, 64000);
    const effectiveMaxLogs = clampInt(maxLogEntries, 50, 0, 200);

    if (shouldResetState) {
      persistentStates.delete(stateKey);
    }

    const startedAt = Date.now();
    const callCounts = {};
    let totalToolCalls = 0;
    let usedMutating = false;
    let aborted = false;
    let skipCleanup = false;
    let timedOut = false;
    let managedSessionId = null;
    let heartbeatTimer = null;
    let logs = [];
    let logsTruncated = 0;
    const capturedImages = new Map();
    const attachedImageIds = [];
    let stderrPreview = "";
    let stateWarning = null;

    // Optional single-RTT pre-fetch via beacon/observe
    let prefetchedData = null;
    if (Array.isArray(sources) && sources.length > 0) {
      const obsParams = {
        ...(observeParams && typeof observeParams === "object" && !Array.isArray(observeParams) ? observeParams : {}),
        include: sources
      };
      prefetchedData = await ipcClient.callRpc("beacon/observe", obsParams);
      callCounts.beacon_observe = (callCounts.beacon_observe || 0) + 1;
      totalToolCalls++;
    }

    const permFlag = resolvePermissionFlag();
    let child;
    try {
      child = spawn(
        process.execPath,
        [permFlag, "--input-type=module"],
        {
          env: buildSandboxEnv(),
          stdio: ["pipe", "ignore", "pipe", "ipc"]
        }
      );
    } catch (err) {
      throw new IpcRpcError(
        "EXECUTION_ERROR",
        `Failed to launch PTC sandbox: ${err?.message || String(err)}`
      );
    }

    if (child.stdin) {
      child.stdin.on("error", () => {
        // Ignore EPIPE/EOF errors if the child exits early; exit/error handlers report the failure.
      });
      child.stdin.end(SANDBOX_BOOTSTRAP, "utf8");
    }

    if (child.stderr) {
      child.stderr.on("data", (chunk) => {
        if (stderrPreview.length < MAX_STDERR_CHARS) {
          stderrPreview += chunk.toString("utf8").slice(0, MAX_STDERR_CHARS - stderrPreview.length);
        }
      });
    }

    const stopHeartbeat = () => {
      if (heartbeatTimer) {
        clearInterval(heartbeatTimer);
        heartbeatTimer = null;
      }
    };

    const ensureManagedSession = async () => {
      if (isEval || !manageSession || managedSessionId || aborted) {
        return;
      }
      try {
        const res = await ipcClient.callRpc("beacon/safety/session", {
          action: "begin",
          label: "beacon_run",
          ttlMs: SESSION_TTL_MS
        });
        if (res && typeof res.activeSessionId === "string" && res.activeSessionId.length > 0) {
          managedSessionId = res.activeSessionId;
          heartbeatTimer = setInterval(() => {
            if (!managedSessionId || aborted) {
              stopHeartbeat();
              return;
            }
            ipcClient.callRpc("beacon/safety/session", {
              action: "heartbeat",
              sessionId: managedSessionId,
              ttlMs: SESSION_TTL_MS
            }).catch((err) => {
              if (err?.code === "AI_CONTROL_ABORTED") {
                aborted = true;
                stopHeartbeat();
                try {
                  child.kill("SIGKILL");
                } catch {
                  // Already exited
                }
              }
            });
          }, HEARTBEAT_INTERVAL_MS);
          heartbeatTimer.unref?.();
        }
      } catch (err) {
        if (err?.code === "AI_CONTROL_ABORTED") {
          aborted = true;
        }
        throw err;
      }
    };

    const runOutcome = await new Promise((resolve) => {
      let settled = false;
      const finish = (outcome) => {
        if (settled) return;
        settled = true;
        clearTimeout(timeoutHandle);
        stopHeartbeat();
        if (child.exitCode === null && !child.killed) {
          try {
            child.kill("SIGKILL");
          } catch {
            // Already exited
          }
        }
        resolve(outcome);
      };

      const timeoutHandle = setTimeout(() => {
        timedOut = true;
        finish({
          ok: false,
          error: {
            code: "PTC_TIMEOUT",
            message: `${isEval ? "beacon_eval" : "beacon_run"} exceeded timeout of ${effectiveTimeoutMs}ms`
          }
        });
      }, effectiveTimeoutMs);
      timeoutHandle.unref?.();

      child.on("error", (err) => {
        finish({
          ok: false,
          error: {
            code: "EXECUTION_ERROR",
            message: `Failed to launch PTC sandbox: ${err?.message || String(err)}`
          }
        });
      });

      child.on("exit", (exitCode, signal) => {
        if (!settled) {
          finish({
            ok: false,
            error: {
              code: aborted ? "AI_CONTROL_ABORTED" : (timedOut ? "PTC_TIMEOUT" : "EXECUTION_ERROR"),
              message: aborted
                ? "Execution aborted by player safety lock"
                : `PTC sandbox exited unexpectedly (code=${exitCode}, signal=${signal})${stderrPreview ? ": " + stderrPreview.trim() : ""}`
            }
          });
        }
      });

      child.on("message", async (msg) => {
        if (settled || !msg || typeof msg !== "object") {
          return;
        }

        if (msg.type === "log") {
          if (logs.length < effectiveMaxLogs) {
            logs.push({ level: msg.level || "log", text: String(msg.text ?? "").slice(0, MAX_SINGLE_LOG_CHARS) });
          } else {
            logsTruncated++;
          }
          return;
        }

        if (msg.type === "attach_image") {
          const imgId = String(msg.imageId || "");
          const ok = capturedImages.has(imgId) && (attachedImageIds.includes(imgId) || attachedImageIds.length < MAX_ATTACHED_IMAGES);
          if (ok && !attachedImageIds.includes(imgId)) {
            attachedImageIds.push(imgId);
          }
          safeSendChild(child, {
            type: "attach_result",
            id: msg.id,
            ok,
            result: ok ? { attached: true, imageId: imgId } : undefined,
            error: ok ? undefined : {
              code: "INVALID_PARAMS",
              message: !capturedImages.has(imgId)
                ? `Unknown screenshot imageId '${imgId}'`
                : `Maximum of ${MAX_ATTACHED_IMAGES} attached images reached`
            }
          });
          return;
        }

        if (msg.type === "done") {
          if (msg.ok) {
            finish({ ok: true, result: msg.result, state: msg.state });
          } else {
            finish({
              ok: false,
              error: msg.error || { code: "EXECUTION_ERROR", message: "Sandbox execution failed" }
            });
          }
          return;
        }

        if (msg.type === "call") {
          const toolName = String(msg.tool || "");
          const toolArgs = msg.args && typeof msg.args === "object" && !Array.isArray(msg.args) ? msg.args : {};
          try {
            if (aborted) {
              throw new IpcRpcError("AI_CONTROL_ABORTED", "Execution aborted by player safety lock");
            }
            if (BLOCKED_PTC_TOOLS.has(toolName)) {
              throw new IpcRpcError("INVALID_PARAMS", `Tool '${toolName}' is not allowed inside PTC sandbox`);
            }
            if (Object.prototype.hasOwnProperty.call(toolArgs, "instanceId")) {
              throw new IpcRpcError(
                "INVALID_PARAMS",
                "Tools called inside PTC cannot accept 'instanceId'; pass 'instanceId' to beacon_eval or beacon_run instead",
                { tool: toolName, forbiddenField: "instanceId" }
              );
            }
            if (totalToolCalls >= effectiveMaxCalls) {
              throw new IpcRpcError("PTC_BUDGET_EXCEEDED", `Exceeded maxToolCalls budget of ${effectiveMaxCalls}`);
            }
            if (isEval) {
              assertReadOnlyToolCall(toolName, toolArgs);
            } else if (isMutatingToolCall(toolName, toolArgs)) {
              await ensureManagedSession();
              usedMutating = true;
            }

            totalToolCalls++;
            callCounts[toolName] = (callCounts[toolName] || 0) + 1;

            const callCtx = {
              insidePtc: true,
              instanceId: stateKey,
              displayName,
              ...(isEval && toolName === "beacon_mod_tool" && toolArgs.action === "call"
                ? { readOnlyOnly: true }
                : {})
            };
            const toolResult = await toolRegistry.callTool(
              toolName,
              toolArgs,
              ipcClient,
              callCtx
            );
            if (toolName === "beacon_control_session" && (toolArgs.action === "end" || toolArgs.action === "release")) {
              if (!toolArgs.sessionId || toolArgs.sessionId === managedSessionId) {
                managedSessionId = null;
                stopHeartbeat();
              }
            }

            const unwrapped = unwrapToolResult(toolName, toolResult, capturedImages, attachedImageIds, msg.extra);
            if (!isEval && toolName === "beacon_mod_tool" && toolArgs.action === "call" && unwrapped?.mode === "MUTATING") {
              usedMutating = true;
              if (manageSession && !managedSessionId && !aborted && !skipCleanup) {
                await ensureManagedSession();
              }
            }
            safeSendChild(child, {
              type: "call_result",
              id: msg.id,
              ok: true,
              result: unwrapped
            });
          } catch (err) {
            if (err?.details?.reason === "READ_ONLY_VIOLATION" && err?.code !== "READ_ONLY_VIOLATION") {
              err = new IpcRpcError("READ_ONLY_VIOLATION", err.message, err.details);
            }
            if (!isEval && toolName === "beacon_mod_tool" && toolArgs.action === "call" && err?.details?.mode === "MUTATING") {
              usedMutating = true;
              if (
                manageSession &&
                !managedSessionId &&
                !aborted &&
                !skipCleanup &&
                err?.code !== "AI_CONTROL_ABORTED" &&
                err?.code !== "UNAUTHORIZED"
              ) {
                try {
                  await ensureManagedSession();
                } catch (sessionErr) {
                  if (sessionErr?.code === "AI_CONTROL_ABORTED") {
                    aborted = true;
                    finish({
                      ok: false,
                      error: sessionErr instanceof IpcRpcError
                        ? sessionErr.toPayload()
                        : { code: sessionErr.code, message: sessionErr.message }
                    });
                    return;
                  }
                }
              }
            }
            if (err?.code === "AI_CONTROL_ABORTED" || err?.code === "UNAUTHORIZED") {
              if (err.code === "AI_CONTROL_ABORTED") {
                aborted = true;
              } else {
                skipCleanup = true;
              }
              finish({
                ok: false,
                error: err instanceof IpcRpcError ? err.toPayload() : { code: err.code, message: err.message }
              });
              return;
            }
            const payload = err instanceof IpcRpcError
              ? err.toPayload()
              : { code: err?.code || "EXECUTION_ERROR", message: err?.message || String(err) };
            safeSendChild(child, {
              type: "call_result",
              id: msg.id,
              ok: false,
              error: payload
            });
          }
        }
      });

      safeSendChild(child, {
        type: "start",
        mode: isEval ? "eval" : "run",
        code,
        data: prefetchedData,
        state: structuredCloneSafe(getStateFor(stateKey))
      });
    });

    // Best-effort safety cleanup for mutating runs
    const shouldRelease = !isEval && !aborted && !skipCleanup && usedMutating && (autoReleaseInputs || !runOutcome.ok || timedOut);
    if (shouldRelease) {
      try {
        await ipcClient.callRpc("beacon/runtime/set", { releaseAllInputs: true });
      } catch {
        // Ignore cleanup failures (e.g. player aborted mid-teardown or client closed)
      }
    }
    if (managedSessionId && !aborted && !skipCleanup) {
      try {
        await ipcClient.callRpc("beacon/safety/session", { action: "end", sessionId: managedSessionId });
      } catch {
        // Ignore cleanup failures
      }
    }

    // Commit persistent state only on clean success within size limit
    if (runOutcome.ok && persistState && runOutcome.state !== undefined) {
      if (runOutcome.state && typeof runOutcome.state === "object" && !Array.isArray(runOutcome.state)) {
        const serialized = JSON.stringify(runOutcome.state);
        if (Buffer.byteLength(serialized, "utf8") <= MAX_STATE_BYTES) {
          persistentStates.set(stateKey, JSON.parse(serialized));
        } else {
          stateWarning = `State exceeded ${MAX_STATE_BYTES} bytes and was not persisted`;
        }
      } else {
        stateWarning = "state must remain a plain object to persist; keeping previous state";
      }
    }

    const durationMs = Date.now() - startedAt;
    const stats = {
      mode: isEval ? "eval" : "run",
      instanceId: stateKey,
      ...(displayName ? { displayName } : {}),
      durationMs,
      toolCalls: totalToolCalls,
      callCounts,
      aborted,
      timedOut,
      releasedInputs: shouldRelease,
      attachedImages: attachedImageIds.length
    };

    const envelope = {
      ok: runOutcome.ok,
      stats
    };

    if (runOutcome.ok) {
      const resultJson = JSON.stringify(runOutcome.result ?? null);
      if (resultJson.length > effectiveMaxOutputChars) {
        envelope.result = {
          truncated: true,
          originalChars: resultJson.length,
          maxOutputChars: effectiveMaxOutputChars,
          preview: resultJson.slice(0, effectiveMaxOutputChars)
        };
      } else {
        envelope.result = runOutcome.result ?? null;
      }
    } else {
      envelope.error = runOutcome.error;
    }

    if (logs.length > 0 || logsTruncated > 0) {
      envelope.logs = logs;
      if (logsTruncated > 0) {
        envelope.logsTruncated = logsTruncated;
      }
    }
    if (persistState) {
      envelope.stateKeys = Object.keys(getStateFor(stateKey));
    }
    if (stateWarning) {
      envelope.stateWarning = stateWarning;
    }

    const content = [];
    for (const imgId of attachedImageIds) {
      const img = capturedImages.get(imgId);
      if (img) {
        content.push({
          type: "image",
          data: img.data,
          mimeType: img.mimeType
        });
      }
    }
    content.push({
      type: "text",
      text: JSON.stringify(envelope, null, 2)
    });

    return {
      content,
      isError: !runOutcome.ok
    };
  }

  return {
    execute,
    resetState,
    getStateKeys
  };
}

function assertReadOnlyToolCall(toolName, args) {
  if (STRICT_READ_ONLY_TOOLS.has(toolName)) {
    if (toolName === "beacon_bytecode_export" && args.saveToMcpDir === true) {
      throw new IpcRpcError("READ_ONLY_VIOLATION", "beacon_eval forbids saveToMcpDir=true on beacon_bytecode_export");
    }
    if (toolName === "beacon_screenshot" && args.savePath !== undefined && args.savePath !== null) {
      throw new IpcRpcError("READ_ONLY_VIOLATION", "beacon_eval forbids savePath on beacon_screenshot");
    }
    return;
  }
  if (ACTION_GATED_READ_ONLY_TOOLS.has(toolName)) {
    if (args.action === "get") {
      return;
    }
    throw new IpcRpcError(
      "READ_ONLY_VIOLATION",
      `beacon_eval only permits action='get' for '${toolName}' (got '${args.action}')`
    );
  }
  if (toolName === "beacon_mod_tool") {
    if (args.action === "list" || args.action === "describe" || args.action === "call") {
      return;
    }
    throw new IpcRpcError(
      "READ_ONLY_VIOLATION",
      `beacon_eval only permits action='list', 'describe', or 'call' for '${toolName}' (got '${args.action}')`
    );
  }
  throw new IpcRpcError(
    "READ_ONLY_VIOLATION",
    `Tool '${toolName}' is not permitted inside read-only beacon_eval; use beacon_run instead`
  );
}

function isMutatingToolCall(toolName, args) {
  if (MUTATING_TOOLS.has(toolName)) {
    return true;
  }
  if (ACTION_GATED_READ_ONLY_TOOLS.has(toolName)) {
    return args.action !== "get";
  }
  return false;
}

function unwrapToolResult(toolName, toolResult, capturedImages, attachedImageIds, extra) {
  const blocks = Array.isArray(toolResult?.content) ? toolResult.content : [];
  let textPayload = null;
  let imageBlock = null;
  for (const block of blocks) {
    if (block?.type === "text" && textPayload === null) {
      textPayload = block.text;
    } else if (block?.type === "image" && imageBlock === null) {
      imageBlock = block;
    }
  }

  let parsed = null;
  if (typeof textPayload === "string") {
    try {
      parsed = JSON.parse(textPayload);
    } catch {
      parsed = textPayload;
    }
  }

  if (toolResult?.isError) {
    const code = parsed?.code || "EXECUTION_ERROR";
    const message = parsed?.message || (typeof parsed === "string" ? parsed : `Tool '${toolName}' failed`);
    throw new IpcRpcError(code, message, parsed?.details);
  }

  if (imageBlock && typeof imageBlock.data === "string") {
    const imageId = `img_${crypto.randomBytes(4).toString("hex")}`;
    capturedImages.set(imageId, {
      data: imageBlock.data,
      mimeType: imageBlock.mimeType || "image/png"
    });
    let attached = false;
    if (extra?.attachImage === true && attachedImageIds.length < MAX_ATTACHED_IMAGES) {
      attachedImageIds.push(imageId);
      attached = true;
    }
    return {
      ...(parsed && typeof parsed === "object" ? parsed : {}),
      imageId,
      attached
    };
  }

  return parsed ?? {};
}

function resolvePermissionFlag() {
  if (process.allowedNodeEnvironmentFlags?.has("--permission")) {
    return "--permission";
  }
  if (process.allowedNodeEnvironmentFlags?.has("--experimental-permission")) {
    return "--experimental-permission";
  }
  return "--permission";
}

function safeSendChild(child, msg) {
  try {
    if (child.connected) {
      child.send(msg);
    }
  } catch {
    // Child already disconnected
  }
}

function structuredCloneSafe(obj) {
  try {
    return JSON.parse(JSON.stringify(obj ?? {}));
  } catch {
    return {};
  }
}

function normalizeInstanceKey(instanceId) {
  return typeof instanceId === "string" && instanceId.trim().length > 0 ? instanceId.trim() : "default";
}

function buildSandboxEnv() {
  if (process.platform !== "win32") {
    return {};
  }
  const env = {};
  for (const key of ["SystemRoot", "WINDIR"]) {
    if (typeof process.env[key] === "string" && process.env[key].length > 0) {
      env[key] = process.env[key];
    }
  }
  return env;
}

function clampInt(raw, fallback, min, max) {
  if (typeof raw !== "number" || !Number.isFinite(raw)) {
    return fallback;
  }
  return Math.max(min, Math.min(max, Math.trunc(raw)));
}
