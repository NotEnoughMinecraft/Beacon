/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

import { describe, it, beforeEach, afterEach } from "node:test";
import assert from "node:assert/strict";
import http from "node:http";
import fs from "node:fs/promises";
import path from "node:path";
import os from "node:os";
import crypto from "node:crypto";
import { spawn } from "node:child_process";
import { fileURLToPath } from "node:url";
import { computeHttpTimeoutMs } from "../src/ipc-client.mjs";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const BRIDGE_DIR = path.resolve(__dirname, "..");
const INDEX_MJS = path.join(BRIDGE_DIR, "src", "index.mjs");

// Minimal 1x1 PNG bytes
const SAMPLE_PNG_BUFFER = Buffer.from(
  "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=",
  "base64"
);

const EXPECTED_TOOLS = [
  "beacon_list_instances",
  "beacon_health",
  "beacon_get_player",
  "beacon_get_world",
  "beacon_get_blocks",
  "beacon_get_inventory",
  "beacon_get_performance",
  "beacon_get_mods",
  "beacon_get_registries",
  "beacon_player_control",
  "beacon_screenshot",
  "beacon_screen_inspect",
  "beacon_screen_action",
  "beacon_input_mouse",
  "beacon_input_keyboard",
  "beacon_viewport",
  "beacon_runtime_control",
  "beacon_keybindings_list",
  "beacon_keybinding_control",
  "beacon_logs_read",
  "beacon_logs_copy",
  "beacon_packet_capture",
  "beacon_bytecode_export",
  "beacon_bytecode_patch",
  "beacon_chat_send",
  "beacon_chat_read",
  "beacon_command_complete",
  "beacon_fabric_events",
  "beacon_mixin_audit",
  "beacon_jvm_inspect",
  "beacon_options_control",
  "beacon_servers_list",
  "beacon_server_connect",
  "beacon_mod_tool",
  "beacon_safety_status",
  "beacon_control_session",
  "beacon_observe",
  "beacon_wait_until",
  "beacon_eval",
  "beacon_run",
  "beacon_read_skill"
];

class MockIpcServer {
  constructor({ token = "test-token-123", handler = null } = {}) {
    this.token = token;
    this.handler = handler;
    this.requests = [];
    this.server = http.createServer(async (req, res) => {
      const chunks = [];
      for await (const chunk of req) {
        chunks.push(chunk);
      }
      const rawBody = Buffer.concat(chunks).toString("utf8");
      const parsedBody = rawBody ? JSON.parse(rawBody) : null;
      this.requests.push({
        method: req.method,
        url: req.url,
        headers: req.headers,
        body: parsedBody
      });

      if (this.token) {
        const auth = req.headers.authorization;
        if (auth !== `Bearer ${this.token}`) {
          res.writeHead(401, { "Content-Type": "application/json" });
          res.end(
            JSON.stringify({
              ok: false,
              error: {
                code: "UNAUTHORIZED",
                message: "Invalid bearer token"
              }
            })
          );
          return;
        }
      }

      if (req.method === "GET" && req.url === "/health") {
        if (this.handler) {
          const custom = await this.handler("GET /health", null, req, res);
          if (custom === "__HANDLED__") return;
          if (custom !== undefined) {
            res.writeHead(200, { "Content-Type": "application/json" });
            res.end(JSON.stringify(custom));
            return;
          }
        }
        res.writeHead(200, { "Content-Type": "application/json" });
        res.end(
          JSON.stringify({
            ok: true,
            modId: "beacon",
            modVersion: "1.0.0",
            minecraftVersion: "26.4",
            pid: 9999,
            uptimeMs: 1234,
            inWorld: true,
            currentScreen: null,
            safety: {
              aborted: false,
              abortedBy: null,
              inputBlocked: false,
              activeAction: null,
              activeSessionId: null,
              abortKey: "F8"
            }
          })
        );
        return;
      }

      if (req.method === "POST" && req.url === "/rpc") {
        const rpcMethod = parsedBody?.method;
        const rpcParams = parsedBody?.params ?? {};
        const rpcId = parsedBody?.id ?? "1";

        if (this.handler) {
          const custom = await this.handler(rpcMethod, rpcParams, req, res, parsedBody);
          if (custom === "__HANDLED__") return;
          if (custom !== undefined) {
            res.writeHead(200, { "Content-Type": "application/json" });
            res.end(JSON.stringify({ id: rpcId, ...custom }));
            return;
          }
        }

        res.writeHead(200, { "Content-Type": "application/json" });
        res.end(
          JSON.stringify({
            id: rpcId,
            ok: false,
            error: {
              code: "METHOD_NOT_FOUND",
              message: `Mock unhandled RPC method: ${rpcMethod}`
            }
          })
        );
        return;
      }

      res.writeHead(404);
      res.end();
    });
  }

  async start(port = 0) {
    await new Promise((resolve) => this.server.listen(port, "127.0.0.1", resolve));
    const addr = this.server.address();
    this.port = addr.port;
    this.url = `http://127.0.0.1:${this.port}`;
    return this.url;
  }

  async close() {
    this.server.closeAllConnections?.();
    await new Promise((resolve) => this.server.close(resolve));
  }
}

class McpStdioClient {
  constructor({ env = {}, args = [], cwd = BRIDGE_DIR } = {}) {
    this.proc = spawn(process.execPath, [INDEX_MJS, ...args], {
      cwd,
      env: { ...process.env, ...env },
      stdio: ["pipe", "pipe", "pipe"]
    });
    this.stderrChunks = [];
    this.pending = new Map();
    this.unsolicitedMessages = [];
    this.rawBuffer = "";
    this.nextId = 1;

    this.proc.stderr.on("data", (chunk) => {
      this.stderrChunks.push(chunk.toString("utf8"));
    });

    this.proc.stdout.on("data", (chunk) => {
      this.rawBuffer += chunk.toString("utf8");
      let nlIdx;
      while ((nlIdx = this.rawBuffer.indexOf("\n")) !== -1) {
        const line = this.rawBuffer.slice(0, nlIdx).trim();
        this.rawBuffer = this.rawBuffer.slice(nlIdx + 1);
        if (!line) continue;
        const msg = JSON.parse(line);
        if (msg.id !== undefined && msg.id !== null && this.pending.has(msg.id)) {
          const { resolve } = this.pending.get(msg.id);
          this.pending.delete(msg.id);
          resolve(msg);
        } else {
          this.unsolicitedMessages.push(msg);
        }
      }
    });
  }

  request(method, params = {}, { useContentLength = false, contentTypeFirst = false } = {}) {
    const id = this.nextId++;
    const payload = JSON.stringify({
      jsonrpc: "2.0",
      id,
      method,
      params
    });

    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => {
        this.pending.delete(id);
        reject(new Error(`Timed out waiting for MCP response to ${method} (stderr: ${this.stderrChunks.join("")})`));
      }, 5000);

      this.pending.set(id, {
        resolve: (msg) => {
          clearTimeout(timer);
          resolve(msg);
        }
      });

      if (useContentLength) {
        const bytes = Buffer.byteLength(payload, "utf8");
        if (contentTypeFirst) {
          this.proc.stdin.write(
            `Content-Type: application/vscode-jsonrpc; charset=utf-8\r\nContent-Length: ${bytes}\r\n\r\n${payload}`
          );
        } else {
          this.proc.stdin.write(`Content-Length: ${bytes}\r\n\r\n${payload}`);
        }
      } else {
        this.proc.stdin.write(`${payload}\n`);
      }
    });
  }

  notify(method, params = {}) {
    const payload = JSON.stringify({
      jsonrpc: "2.0",
      method,
      params
    });
    this.proc.stdin.write(`${payload}\n`);
  }

  async close() {
    if (this.proc.exitCode === null) {
      this.proc.stdin.end();
      await new Promise((resolve) => {
        const t = setTimeout(() => {
          this.proc.kill("SIGKILL");
          resolve();
        }, 1500);
        this.proc.once("exit", () => {
          clearTimeout(t);
          resolve();
        });
      });
    }
  }
}

describe("Beacon MCP Bridge E2E", () => {
  let tempDir;

  beforeEach(async () => {
    const rawTemp = await fs.mkdtemp(path.join(os.tmpdir(), "beacon-mcp-test-"));
    tempDir = await fs.realpath(rawTemp);
  });

  afterEach(async () => {
    await fs.rm(tempDir, { recursive: true, force: true, maxRetries: 3, retryDelay: 50 });
  });

  it("supports initialize (2025-03-26 & 2024-11-05), Content-Length framing, ping, tools/list, and resources/list", async () => {
    const client = new McpStdioClient({
      cwd: tempDir,
      env: { BEACON_IPC_URL: "http://127.0.0.1:1" }
    });

    try {
      // Content-Length framed initialize with 2024-11-05
      const init2024 = await client.request(
        "initialize",
        {
          protocolVersion: "2024-11-05",
          clientInfo: { name: "test-harness", version: "1.0" },
          capabilities: {}
        },
        { useContentLength: true }
      );
      assert.equal(init2024.result.protocolVersion, "2024-11-05");
      assert.equal(init2024.result.serverInfo.name, "beacon-mcp-bridge");

      // NDJSON initialize with 2025-03-26
      const init2025 = await client.request("initialize", {
        protocolVersion: "2025-03-26",
        clientInfo: { name: "test-harness", version: "1.0" },
        capabilities: {}
      });
      assert.equal(init2025.result.protocolVersion, "2025-03-26");

      client.notify("notifications/initialized");

      const pingRes = await client.request("ping");
      assert.deepEqual(pingRes.result, {});

      // tools/list succeeds even when Minecraft is offline
      const toolsRes = await client.request("tools/list");
      const names = toolsRes.result.tools.map((t) => t.name);
      assert.equal(names.length, EXPECTED_TOOLS.length);
      for (const expected of EXPECTED_TOOLS) {
        assert.ok(names.includes(expected), `Missing tool ${expected}`);
      }
      for (const tool of toolsRes.result.tools) {
        const hasInstanceIdProp = Boolean(tool.inputSchema?.properties?.instanceId);
        if (tool.name === "beacon_list_instances" || tool.name === "beacon_read_skill") {
          assert.equal(hasInstanceIdProp, false, `${tool.name} should not expose instanceId`);
        } else {
          assert.equal(hasInstanceIdProp, true, `${tool.name} must expose optional instanceId`);
          assert.equal(tool.inputSchema?.required?.includes("instanceId") ?? false, false);
        }
      }

      const resourcesRes = await client.request("resources/list");
      const uris = resourcesRes.result.resources.map((r) => r.uri);
      assert.deepEqual(uris, [
        "beacon://instances",
        "beacon://status",
        "beacon://logs/latest",
        "beacon://packets/recent",
        "beacon://events/recent",
        "beacon://mods",
        "beacon://servers",
        "beacon://viewport"
      ]);
    } finally {
      await client.close();
    }
  });

  it("handles beacon_health, resources/read, beacon_screenshot image+savePath, beacon_logs_copy, beacon_bytecode_export, and beacon_options_control routing", async () => {
    const rpcCalls = [];
    const logContent = "[12:00:00] [Render thread/INFO]: Beacon initialized\n";
    const logBase64 = Buffer.from(logContent, "utf8").toString("base64");
    const logSha = crypto.createHash("sha256").update(logContent, "utf8").digest("hex");

    const mockServer = new MockIpcServer({
      token: "secret-abc",
      handler: async (method, params) => {
        rpcCalls.push({ method, params });
        switch (method) {
          case "beacon/screenshot":
            return {
              ok: true,
              result: {
                imageBase64: SAMPLE_PNG_BUFFER.toString("base64"),
                mimeType: "image/png",
                width: params.maxWidth ? Math.min(1, params.maxWidth) : 1,
                height: params.maxHeight ? Math.min(1, params.maxHeight) : 1,
                originalWidth: 1280,
                originalHeight: 720,
                scaled: Boolean(params.scale || params.maxWidth || params.maxHeight),
                scaleFactor: params.scale ?? 0.5,
                cropped: Boolean(params.crop),
                ...(params.crop ? { crop: { coordMode: params.crop.coordMode ?? "pixel", ...params.crop, clamped: false } } : {}),
                guiScaledWidth: 640,
                guiScaledHeight: 360,
                guiScale: 2,
                screenClass: "net.minecraft.client.gui.screens.TitleScreen"
              }
            };
          case "beacon/screen/inspect":
            if (params.includeScreenshot === true) {
              return {
                ok: true,
                result: {
                  active: true,
                  className: "net.minecraft.client.gui.screens.PauseScreen",
                  widgets: [{ index: 0, x: 100, y: 50, width: 200, height: 20 }],
                  screenshot: {
                    imageBase64: SAMPLE_PNG_BUFFER.toString("base64"),
                    mimeType: "image/png",
                    width: 200,
                    height: 100,
                    originalWidth: 1280,
                    originalHeight: 720,
                    scaled: Boolean(params.scale || params.maxWidth || params.maxHeight),
                    scaleFactor: params.scale ?? 0.5,
                    cropped: Boolean(params.crop),
                    ...(params.crop ? { crop: { coordMode: params.crop.coordMode ?? "pixel", ...params.crop, clamped: false } } : {}),
                    guiScaledWidth: 640,
                    guiScaledHeight: 360,
                    guiScale: 2,
                    screenClass: "net.minecraft.client.gui.screens.PauseScreen"
                  }
                }
              };
            }
            return {
              ok: true,
              result: {
                active: true,
                className: "net.minecraft.client.gui.screens.PauseScreen",
                widgets: [{ index: 0, x: 100, y: 50, width: 200, height: 20 }]
              }
            };
          case "beacon/logs/copy":
            return {
              ok: true,
              result: {
                fileName: params.logFile || "latest.log",
                mimeType: "text/plain",
                encoding: "base64",
                contentBase64: logBase64,
                bytes: Buffer.byteLength(logContent),
                sha256: logSha,
                truncated: false
              }
            };
          case "beacon/logs/read":
            return { ok: true, result: { lines: [logContent.trim()], total: 1 } };
          case "beacon/packets/capture":
            return { ok: true, result: { capturing: true, packets: [{ seq: 1, direction: "INBOUND", packetClass: "ClientboundLoginPacket" }] } };
          case "beacon/events/fabric":
            return { ok: true, result: { traced: [{ seq: 1, eventName: "ClientTickEvents.END_CLIENT_TICK" }] } };
          case "beacon/mods/list":
            return { ok: true, result: { mods: [{ id: "beacon", version: "1.0.0" }] } };
          case "beacon/servers/list":
            return { ok: true, result: { servers: [{ index: 0, name: "Local", ip: "127.0.0.1:25565" }] } };
          case "beacon/viewport/get":
            return { ok: true, result: { virtualActive: false, width: 1280, height: 720 } };
          case "beacon/viewport/set":
            return { ok: true, result: { virtualActive: params.mode !== "window", width: params.width, height: params.height } };
          case "beacon/viewport/reset":
            return { ok: true, result: { virtualActive: false, width: 1280, height: 720 } };
          case "beacon/runtime/get":
            return { ok: true, result: { noHostMouseGrabActive: true, runInBackgroundActive: true } };
          case "beacon/runtime/set":
            return { ok: true, result: { updated: params } };
          case "beacon/world/blocks":
            return { ok: true, result: { count: 1, blocks: [{ x: 0, y: 64, z: 0, blockId: "minecraft:stone" }] } };
          case "beacon/chat/read":
            return { ok: true, result: { latestSeq: 1, returned: 0, messages: [] } };
          case "beacon/commands/complete":
            return {
              ok: true,
              result: {
                input: params.input,
                cursor: params.cursor ?? params.input.length,
                queryInput: params.input.slice(0, params.cursor ?? params.input.length),
                source: params.source ?? "auto",
                effectiveSource: params.source === "server" ? "server" : "client",
                serverQueried: params.source === "server",
                serverQuerySkipped: false,
                timedOut: false,
                range: { start: 1, end: 3 },
                total: 1,
                returned: 1,
                truncated: false,
                suggestions: [{ text: "beacon", apply: "/beacon" }],
                usage: []
              }
            };
          case "beacon/bytecode/export":
            return {
              ok: true,
              result: {
                className: params.className,
                source: "classloader",
                sizeBytes: 4,
                sha256: "abcd",
                hasInstrumentation: false,
                base64: Buffer.from([0xca, 0xfe, 0xba, 0xbe]).toString("base64"),
                disassembly: "// class version 69.0\npublic class Test {}"
              }
            };
          case "beacon/debug/options/get":
            return { ok: true, result: { fov: 70, pauseOnLostFocus: true } };
          case "beacon/debug/options/set":
            return { ok: true, result: { updated: params.options } };
          default:
            return undefined;
        }
      }
    });

    const url = await mockServer.start();
    const client = new McpStdioClient({
      cwd: tempDir,
      env: {
        BEACON_IPC_URL: url,
        BEACON_IPC_TOKEN: "secret-abc",
        BEACON_MCP_WORKSPACE_DIR: tempDir
      }
    });

    try {
      await client.request("initialize", { protocolVersion: "2025-03-26" });

      // 1. beacon_health
      const healthCall = await client.request("tools/call", {
        name: "beacon_health",
        arguments: {}
      });
      assert.equal(healthCall.result.isError, false);
      const healthJson = JSON.parse(healthCall.result.content[0].text);
      assert.equal(healthJson.ok, true);
      assert.equal(healthJson.minecraftVersion, "26.4");
      assert.equal(healthJson.bridge.ipcUrl, url);
      assert.equal(typeof healthJson.bridge.latencyMs, "number");

      // 2. All 8 MCP resources
      for (const uri of [
        "beacon://instances",
        "beacon://status",
        "beacon://logs/latest",
        "beacon://packets/recent",
        "beacon://events/recent",
        "beacon://mods",
        "beacon://servers",
        "beacon://viewport"
      ]) {
        const res = await client.request("resources/read", { uri });
        assert.equal(res.result.contents[0].uri, uri);
        assert.equal(res.result.contents[0].mimeType, "application/json");
        JSON.parse(res.result.contents[0].text);
      }

      // Unknown resource URI -> JSON-RPC error -32002
      const badResource = await client.request("resources/read", { uri: "beacon://unknown" });
      assert.equal(badResource.error.code, -32002);

      // 3. beacon_screenshot image block + savePath + crop/scale forwarding
      const shotRes = await client.request("tools/call", {
        name: "beacon_screenshot",
        arguments: {
          savePath: "shots/frame.png",
          includeOverlay: false,
          scale: 0.5,
          maxWidth: 320,
          crop: { x: 10, y: 20, width: 400, height: 200, coordMode: "gui" }
        }
      });
      assert.equal(shotRes.result.isError, false);
      assert.equal(shotRes.result.content[0].type, "image");
      assert.equal(shotRes.result.content[0].mimeType, "image/png");
      const decodedPng = Buffer.from(shotRes.result.content[0].data, "base64");
      assert.deepEqual(decodedPng.subarray(0, 4), Buffer.from([0x89, 0x50, 0x4e, 0x47]));
      const shotMeta = JSON.parse(shotRes.result.content[1].text);
      assert.equal(shotMeta.savedPath, path.join(tempDir, "shots", "frame.png"));
      assert.equal(shotMeta.originalWidth, 1280);
      assert.equal(shotMeta.originalHeight, 720);
      assert.equal(shotMeta.scaled, true);
      assert.equal(shotMeta.cropped, true);
      assert.equal(shotMeta.crop.coordMode, "gui");
      const savedFile = await fs.readFile(shotMeta.savedPath);
      assert.deepEqual(savedFile, SAMPLE_PNG_BUFFER);
      const lastShotRpc = rpcCalls.findLast((c) => c.method === "beacon/screenshot");
      assert.equal(lastShotRpc.params.scale, 0.5);
      assert.equal(lastShotRpc.params.maxWidth, 320);
      assert.deepEqual(lastShotRpc.params.crop, { x: 10, y: 20, width: 400, height: 200, coordMode: "gui" });

      // 3b. beacon_screen_inspect JSON-only default, includeScreenshot=true, and validation
      const inspectJsonOnly = await client.request("tools/call", {
        name: "beacon_screen_inspect",
        arguments: {}
      });
      assert.equal(inspectJsonOnly.result.isError, false);
      assert.equal(inspectJsonOnly.result.content.length, 1);
      assert.equal(inspectJsonOnly.result.content[0].type, "text");
      assert.equal(JSON.parse(inspectJsonOnly.result.content[0].text).active, true);

      const inspectWithShot = await client.request("tools/call", {
        name: "beacon_screen_inspect",
        arguments: {
          includeScreenshot: true,
          scale: 0.5,
          crop: { x: 100, y: 50, width: 200, height: 20, coordMode: "gui" }
        }
      });
      assert.equal(inspectWithShot.result.isError, false);
      assert.equal(inspectWithShot.result.content[0].type, "image");
      assert.equal(inspectWithShot.result.content[0].mimeType, "image/png");
      const inspectPayload = JSON.parse(inspectWithShot.result.content[1].text);
      assert.equal(inspectPayload.active, true);
      assert.equal(inspectPayload.screenshot.imageBase64, undefined);
      assert.equal(inspectPayload.screenshot.originalWidth, 1280);
      assert.equal(inspectPayload.screenshot.scaled, true);
      assert.equal(inspectPayload.screenshot.cropped, true);
      assert.equal(inspectPayload.screenshot.crop.coordMode, "gui");

      const inspectBadCombo = await client.request("tools/call", {
        name: "beacon_screen_inspect",
        arguments: { scale: 0.5 }
      });
      assert.equal(inspectBadCombo.result.isError, true);
      assert.equal(JSON.parse(inspectBadCombo.result.content[0].text).code, "INVALID_PARAMS");

      for (const badArgs of [
        { scale: 0 },
        { scale: 1.5 },
        { crop: { x: 0, y: 0, width: 100 } },
        { crop: { x: 0, y: 0, width: 0, height: 100 } },
        { crop: { x: 0, y: 0, width: 100, height: 100, coordMode: "window" } },
        { crop: { x: 0, y: 0, width: 100, height: 100, bogus: 1 } }
      ]) {
        const bad = await client.request("tools/call", { name: "beacon_screenshot", arguments: badArgs });
        assert.equal(bad.result.isError, true);
        assert.equal(JSON.parse(bad.result.content[0].text).code, "INVALID_PARAMS");
      }

      // Reject path traversal on screenshot savePath
      const badShot = await client.request("tools/call", {
        name: "beacon_screenshot",
        arguments: { savePath: "../outside.png" }
      });
      assert.equal(badShot.result.isError, true);
      assert.equal(JSON.parse(badShot.result.content[0].text).code, "INVALID_PARAMS");

      // 4. beacon_logs_copy write + path traversal rejection
      const logCopyRes = await client.request("tools/call", {
        name: "beacon_logs_copy",
        arguments: { logFile: "latest.log", destDir: "copied-logs" }
      });
      assert.equal(logCopyRes.result.isError, false);
      const logMeta = JSON.parse(logCopyRes.result.content[0].text);
      assert.equal(logMeta.destPath, path.join(tempDir, "copied-logs", "latest.log"));
      assert.equal(logMeta.sha256, logSha);
      assert.equal(await fs.readFile(logMeta.destPath, "utf8"), logContent);

      const badLogDest = await client.request("tools/call", {
        name: "beacon_logs_copy",
        arguments: { destDir: "../../etc" }
      });
      assert.equal(badLogDest.result.isError, true);
      assert.equal(JSON.parse(badLogDest.result.content[0].text).code, "INVALID_PARAMS");

      const badLogFile = await client.request("tools/call", {
        name: "beacon_logs_copy",
        arguments: { logFile: "../config/beacon-runtime.json" }
      });
      assert.equal(badLogFile.result.isError, true);
      assert.equal(JSON.parse(badLogFile.result.content[0].text).code, "INVALID_PARAMS");

      // 5. beacon_bytecode_export with saveToMcpDir
      const bcRes = await client.request("tools/call", {
        name: "beacon_bytecode_export",
        arguments: { className: "dev.akkariin.Test", saveToMcpDir: true }
      });
      assert.equal(bcRes.result.isError, false);
      const bcJson = JSON.parse(bcRes.result.content[0].text);
      assert.equal(bcJson.savedPath, path.join(tempDir, "beacon-bytecode", "dev.akkariin.Test.class"));
      assert.equal(bcJson.savedAsmPath, path.join(tempDir, "beacon-bytecode", "dev.akkariin.Test.asm.txt"));
      assert.deepEqual(await fs.readFile(bcJson.savedPath), Buffer.from([0xca, 0xfe, 0xba, 0xbe]));
      assert.ok((await fs.readFile(bcJson.savedAsmPath, "utf8")).includes("public class Test"));

      // 6. beacon_options_control get/set routing
      const optGet = await client.request("tools/call", {
        name: "beacon_options_control",
        arguments: { action: "get" }
      });
      assert.equal(optGet.result.isError, false);
      assert.equal(JSON.parse(optGet.result.content[0].text).fov, 70);

      const optSet = await client.request("tools/call", {
        name: "beacon_options_control",
        arguments: { action: "set", options: { fov: 90 } }
      });
      assert.equal(optSet.result.isError, false);
      assert.equal(JSON.parse(optSet.result.content[0].text).updated.fov, 90);

      assert.ok(rpcCalls.some((c) => c.method === "beacon/debug/options/get"));
      assert.ok(rpcCalls.some((c) => c.method === "beacon/debug/options/set" && c.params.options.fov === 90));

      // 7. beacon_viewport get/set/reset, beacon_runtime_control, beacon_get_blocks, beacon_chat_read
      const vpSet = await client.request("tools/call", {
        name: "beacon_viewport",
        arguments: { action: "set", width: 854, height: 480, mode: "virtual" }
      });
      assert.equal(vpSet.result.isError, false);
      assert.equal(JSON.parse(vpSet.result.content[0].text).width, 854);

      const vpBad = await client.request("tools/call", {
        name: "beacon_viewport",
        arguments: { action: "set", width: 100, height: 100 }
      });
      assert.equal(vpBad.result.isError, true);
      assert.equal(JSON.parse(vpBad.result.content[0].text).code, "INVALID_PARAMS");

      const vpReset = await client.request("tools/call", {
        name: "beacon_viewport",
        arguments: { action: "reset" }
      });
      assert.equal(vpReset.result.isError, false);

      const rtSet = await client.request("tools/call", {
        name: "beacon_runtime_control",
        arguments: { action: "release_all" }
      });
      assert.equal(rtSet.result.isError, false);
      assert.ok(rpcCalls.some((c) => c.method === "beacon/runtime/set" && c.params.releaseAllInputs === true));

      const blocksRes = await client.request("tools/call", {
        name: "beacon_get_blocks",
        arguments: { x: 0, y: 64, z: 0 }
      });
      assert.equal(blocksRes.result.isError, false);
      assert.equal(JSON.parse(blocksRes.result.content[0].text).count, 1);

      const chatReadRes = await client.request("tools/call", {
        name: "beacon_chat_read",
        arguments: { limit: 10 }
      });
      assert.equal(chatReadRes.result.isError, false);

      // 8. beacon_command_complete (including empty input "" and parameter forwarding/validation)
      const cmdEmptyRes = await client.request("tools/call", {
        name: "beacon_command_complete",
        arguments: { input: "" }
      });
      assert.equal(cmdEmptyRes.result.isError, false);
      assert.equal(JSON.parse(cmdEmptyRes.result.content[0].text).suggestions[0].text, "beacon");

      const cmdOptsRes = await client.request("tools/call", {
        name: "beacon_command_complete",
        arguments: { input: "/be extra", cursor: 3, source: "server", limit: 25, timeoutMs: 3000 }
      });
      assert.equal(cmdOptsRes.result.isError, false);
      const cmdOptsPayload = JSON.parse(cmdOptsRes.result.content[0].text);
      assert.equal(cmdOptsPayload.effectiveSource, "server");
      assert.equal(cmdOptsPayload.queryInput, "/be");
      const lastCmdRpc = rpcCalls.findLast((c) => c.method === "beacon/commands/complete");
      assert.equal(lastCmdRpc.params.cursor, 3);
      assert.equal(lastCmdRpc.params.source, "server");
      assert.equal(lastCmdRpc.params.limit, 25);
      assert.equal(lastCmdRpc.params.timeoutMs, 3000);

      const badCmdSource = await client.request("tools/call", {
        name: "beacon_command_complete",
        arguments: { input: "/", source: "invalid" }
      });
      assert.equal(badCmdSource.result.isError, true);
      assert.equal(JSON.parse(badCmdSource.result.content[0].text).code, "INVALID_PARAMS");
    } finally {
      await client.close();
      await mockServer.close();
    }
  });

  it("reloads beacon-runtime.json transparently across Minecraft port/token rotations and BEACON_MC_RUN_DIR", async () => {
    const mcRunDir = path.join(tempDir, "mc-run");
    const configDir = path.join(mcRunDir, "config");
    const runtimeFile = path.join(configDir, "beacon-runtime.json");
    await fs.mkdir(configDir, { recursive: true });

    const server1 = new MockIpcServer({ token: "token-run-1" });
    await server1.start();
    await fs.writeFile(
      runtimeFile,
      JSON.stringify({ host: "127.0.0.1", port: server1.port, token: "token-run-1", authEnabled: true })
    );

    const client = new McpStdioClient({
      cwd: tempDir,
      env: {
        BEACON_MC_RUN_DIR: mcRunDir
      }
    });

    let server2 = null;
    try {
      await client.request("initialize", { protocolVersion: "2025-03-26" });

      const res1 = await client.request("tools/call", { name: "beacon_health", arguments: {} });
      assert.equal(res1.result.isError, false);
      assert.equal(JSON.parse(res1.result.content[0].text).bridge.ipcUrl, server1.url);

      // Simulate MC restart on a new port with a new token
      await server1.close();
      server2 = new MockIpcServer({ token: "token-run-2" });
      await server2.start();
      await fs.writeFile(
        runtimeFile,
        JSON.stringify({ host: "127.0.0.1", port: server2.port, token: "token-run-2", authEnabled: true })
      );

      const res2 = await client.request("tools/call", { name: "beacon_health", arguments: {} });
      assert.equal(res2.result.isError, false);
      assert.equal(JSON.parse(res2.result.content[0].text).bridge.ipcUrl, server2.url);

      // Simulate token rotation in-place while running (401 -> reload -> retry)
      server2.token = "token-run-3";
      await fs.writeFile(
        runtimeFile,
        JSON.stringify({ host: "127.0.0.1", port: server2.port, token: "token-run-3", authEnabled: true })
      );

      const res3 = await client.request("tools/call", { name: "beacon_health", arguments: {} });
      assert.equal(res3.result.isError, false);
    } finally {
      await client.close();
      await server1.close().catch(() => {});
      if (server2) await server2.close().catch(() => {});
    }
  });

  it("handles full error loops: BRIDGE_MOD_UNREACHABLE, BRIDGE_TIMEOUT, AI_CONTROL_ABORTED, MOD_NOT_AVAILABLE, BYTECODE_MODIFY_UNAVAILABLE, unknown tool, invalid params", async () => {
    // Verify timeout calculation invariant
    assert.equal(computeHttpTimeoutMs(15000, undefined), 15000);
    assert.equal(computeHttpTimeoutMs(15000, 10000), 15000);
    assert.equal(computeHttpTimeoutMs(15000, 20000), 22000);

    // 1. Offline mod -> BRIDGE_MOD_UNREACHABLE without crashing stdio server
    const unusedServer = http.createServer();
    await new Promise((r) => unusedServer.listen(0, "127.0.0.1", r));
    const deadPort = unusedServer.address().port;
    await new Promise((r) => unusedServer.close(r));

    const offlineClient = new McpStdioClient({
      cwd: tempDir,
      env: { BEACON_IPC_URL: `http://127.0.0.1:${deadPort}` }
    });

    try {
      await offlineClient.request("initialize", { protocolVersion: "2025-03-26" });

      const unreachable = await offlineClient.request("tools/call", {
        name: "beacon_get_player",
        arguments: {}
      });
      assert.equal(unreachable.result.isError, true);
      assert.equal(JSON.parse(unreachable.result.content[0].text).code, "BRIDGE_MOD_UNREACHABLE");

      // Unknown tool
      const unknownTool = await offlineClient.request("tools/call", {
        name: "beacon_does_not_exist",
        arguments: {}
      });
      assert.equal(unknownTool.result.isError, true);
      assert.equal(JSON.parse(unknownTool.result.content[0].text).code, "METHOD_NOT_FOUND");

      // Invalid params (missing required field / bad enum / unknown arg)
      const missingParam = await offlineClient.request("tools/call", {
        name: "beacon_options_control",
        arguments: { action: "set" }
      });
      assert.equal(missingParam.result.isError, true);
      assert.equal(JSON.parse(missingParam.result.content[0].text).code, "INVALID_PARAMS");

      const badEnum = await offlineClient.request("tools/call", {
        name: "beacon_input_keyboard",
        arguments: { action: "explode" }
      });
      assert.equal(badEnum.result.isError, true);
      assert.equal(JSON.parse(badEnum.result.content[0].text).code, "INVALID_PARAMS");
    } finally {
      await offlineClient.close();
    }

    // 2. Mod RPC errors + BRIDGE_TIMEOUT
    const slowAndErrorServer = new MockIpcServer({
      token: null,
      handler: async (method, _params, _req, res) => {
        if (method === "beacon/player/control") {
          return {
            ok: false,
            error: {
              code: "AI_CONTROL_ABORTED",
              message: "AI control is aborted by player (trigger=hotkey).",
              details: { aborted: true, unlockHint: "Press [F8] or run /beacon unlock" }
            }
          };
        }
        if (method === "beacon/mod_tools/call") {
          return {
            ok: false,
            error: {
              code: "METHOD_NOT_FOUND",
              message: "Unknown dynamic mod tool: demo:missing",
              details: { name: "demo:missing", registeredCount: 0, modIds: [] }
            }
          };
        }
        if (method === "beacon/bytecode/patch") {
          return {
            ok: false,
            error: {
              code: "BYTECODE_MODIFY_UNAVAILABLE",
              message: "Instrumentation absent; start JVM with -javaagent",
              details: { instrumentationAttached: false, canRedefine: false }
            }
          };
        }
        if (method === "beacon/world/get") {
          // Stall longer than 200ms bridge timeout; will be aborted by client
          await new Promise((r) => setTimeout(r, 800));
          if (!res.writableEnded) {
            res.writeHead(200, { "Content-Type": "application/json" });
            res.end(JSON.stringify({ id: "1", ok: true, result: {} }));
          }
          return "__HANDLED__";
        }
        return undefined;
      }
    });

    const url = await slowAndErrorServer.start();
    const errClient = new McpStdioClient({
      cwd: tempDir,
      env: {
        BEACON_IPC_URL: url,
        BEACON_BRIDGE_TIMEOUT_MS: "200"
      }
    });

    try {
      await errClient.request("initialize", { protocolVersion: "2025-03-26" });

      const aborted = await errClient.request("tools/call", {
        name: "beacon_player_control",
        arguments: { action: "swing_hand", hand: "main" }
      });
      assert.equal(aborted.result.isError, true);
      const abortedPayload = JSON.parse(aborted.result.content[0].text);
      assert.equal(abortedPayload.code, "AI_CONTROL_ABORTED");
      assert.equal(abortedPayload.details.aborted, true);

      const modMissing = await errClient.request("tools/call", {
        name: "beacon_mod_tool",
        arguments: { action: "call", name: "demo:missing" }
      });
      assert.equal(modMissing.result.isError, true);
      assert.equal(JSON.parse(modMissing.result.content[0].text).code, "METHOD_NOT_FOUND");

      const bcUnavail = await errClient.request("tools/call", {
        name: "beacon_bytecode_patch",
        arguments: { action: "capabilities" }
      });
      assert.equal(bcUnavail.result.isError, true);
      assert.equal(JSON.parse(bcUnavail.result.content[0].text).code, "BYTECODE_MODIFY_UNAVAILABLE");

      const timeoutRes = await errClient.request("tools/call", {
        name: "beacon_get_world",
        arguments: {}
      });
      assert.equal(timeoutRes.result.isError, true);
      assert.equal(JSON.parse(timeoutRes.result.content[0].text).code, "BRIDGE_TIMEOUT");
    } finally {
      await errClient.close();
      await slowAndErrorServer.close();
    }
  });

  it("rejects symlink escapes in beacon_screenshot and beacon_logs_copy, supports Content-Type before Content-Length, and enforces schema type/minimum/maximum", async () => {
    const workspaceDir = path.join(tempDir, "workspace");
    const outsideDir = path.join(tempDir, "outside");
    await fs.mkdir(workspaceDir, { recursive: true });
    await fs.mkdir(outsideDir, { recursive: true });

    await fs.symlink(outsideDir, path.join(workspaceDir, "escape_link"), process.platform === "win32" ? "junction" : "dir");
    let createdDanglingFileSymlink = false;
    try {
      await fs.symlink(path.join(outsideDir, "dangling.png"), path.join(workspaceDir, "dangling_link.png"));
      createdDanglingFileSymlink = true;
    } catch (err) {
      if (process.platform === "win32" && err?.code === "EPERM") {
        // File symlinks require admin or Developer Mode on Windows; directory junction above still verifies traversal blocking.
      } else {
        throw err;
      }
    }

    const logContent = "line1\n";
    const mockServer = new MockIpcServer({
      token: null,
      handler: async (method) => {
        if (method === "beacon/screenshot") {
          return {
            ok: true,
            result: {
              imageBase64: SAMPLE_PNG_BUFFER.toString("base64"),
              mimeType: "image/png",
              width: 1,
              height: 1
            }
          };
        }
        if (method === "beacon/logs/copy") {
          return {
            ok: true,
            result: {
              fileName: "latest.log",
              mimeType: "text/plain",
              encoding: "base64",
              contentBase64: Buffer.from(logContent, "utf8").toString("base64"),
              bytes: logContent.length,
              truncated: false
            }
          };
        }
        if (method === "beacon/input/keyboard") {
          return { ok: true, result: { ok: true } };
        }
        return undefined;
      }
    });

    const url = await mockServer.start();
    const client = new McpStdioClient({
      cwd: workspaceDir,
      env: {
        BEACON_IPC_URL: url,
        BEACON_MCP_WORKSPACE_DIR: workspaceDir
      }
    });

    try {
      // 1. Content-Type header before Content-Length must not emit spurious -32700 parse errors
      const initRes = await client.request(
        "initialize",
        { protocolVersion: "2025-03-26" },
        { useContentLength: true, contentTypeFirst: true }
      );
      assert.equal(initRes.result.protocolVersion, "2025-03-26");

      const pingRes = await client.request("ping", {}, { useContentLength: true, contentTypeFirst: true });
      assert.deepEqual(pingRes.result, {});
      assert.deepEqual(client.unsolicitedMessages, []);

      // 2. Symlink escape rejection on beacon_screenshot (existing dir symlink + dangling symlink)
      const symShot = await client.request("tools/call", {
        name: "beacon_screenshot",
        arguments: { savePath: "escape_link/out.png" }
      });
      assert.equal(symShot.result.isError, true);
      assert.equal(JSON.parse(symShot.result.content[0].text).code, "INVALID_PARAMS");
      await assert.rejects(fs.stat(path.join(outsideDir, "out.png")), { code: "ENOENT" });

      if (createdDanglingFileSymlink) {
        const danglingShot = await client.request("tools/call", {
          name: "beacon_screenshot",
          arguments: { savePath: "dangling_link.png" }
        });
        assert.equal(danglingShot.result.isError, true);
        assert.equal(JSON.parse(danglingShot.result.content[0].text).code, "INVALID_PARAMS");
        await assert.rejects(fs.stat(path.join(outsideDir, "dangling.png")), { code: "ENOENT" });
      }

      // 3. Symlink escape rejection on beacon_logs_copy
      const symLogs = await client.request("tools/call", {
        name: "beacon_logs_copy",
        arguments: { destDir: "escape_link" }
      });
      assert.equal(symLogs.result.isError, true);
      assert.equal(JSON.parse(symLogs.result.content[0].text).code, "INVALID_PARAMS");
      await assert.rejects(fs.stat(path.join(outsideDir, "latest.log")), { code: "ENOENT" });

      // 4. Schema type / integer / minimum / maximum / union type validation
      const badType = await client.request("tools/call", {
        name: "beacon_get_world",
        arguments: { entityRadius: "far" }
      });
      assert.equal(badType.result.isError, true);
      assert.equal(JSON.parse(badType.result.content[0].text).code, "INVALID_PARAMS");

      const nonInteger = await client.request("tools/call", {
        name: "beacon_get_world",
        arguments: { entityLimit: 12.5 }
      });
      assert.equal(nonInteger.result.isError, true);
      assert.equal(JSON.parse(nonInteger.result.content[0].text).code, "INVALID_PARAMS");

      const belowMin = await client.request("tools/call", {
        name: "beacon_get_world",
        arguments: { entityRadius: 0 }
      });
      assert.equal(belowMin.result.isError, true);
      assert.equal(JSON.parse(belowMin.result.content[0].text).code, "INVALID_PARAMS");

      const aboveMax = await client.request("tools/call", {
        name: "beacon_get_world",
        arguments: { entityRadius: 999 }
      });
      assert.equal(aboveMax.result.isError, true);
      assert.equal(JSON.parse(aboveMax.result.content[0].text).code, "INVALID_PARAMS");

      const badUnion = await client.request("tools/call", {
        name: "beacon_input_keyboard",
        arguments: { action: "press", key: true }
      });
      assert.equal(badUnion.result.isError, true);
      assert.equal(JSON.parse(badUnion.result.content[0].text).code, "INVALID_PARAMS");

      const validUnion = await client.request("tools/call", {
        name: "beacon_input_keyboard",
        arguments: { action: "press", key: 26, keyEncoding: "sdl_scancode" }
      });
      assert.equal(validUnion.result.isError, false);
    } finally {
      await client.close();
      await mockServer.close();
    }
  });

  it("supports beacon_observe, beacon_wait_until, isolated beacon_eval, and beacon_run PTC workflows", async () => {
    let abortNextMutating = false;
    const rpcLog = [];

    const mockServer = new MockIpcServer({
      token: "secret-ptc-token",
      handler: (method, params) => {
        rpcLog.push({ method, params });

        if (method === "beacon/observe") {
          return {
            ok: true,
            result: {
              inWorld: true,
              gameTime: 250,
              latestChatSeq: 3,
              latestPacketSeq: 9,
              player: { health: 14, pos: { x: 3, y: 64, z: 4 }, yaw: 0, pitch: 0 },
              inventory: { slots: [{ slotId: 0, empty: false, itemId: "minecraft:oak_log", count: 6 }] },
              screen: { active: false },
              safety: { state: "IDLE", aborted: false }
            }
          };
        }
        if (method === "beacon/wait_until") {
          return {
            ok: true,
            result: {
              matched: true,
              reason: "MATCHED",
              expr: params.expr,
              ticks: 2,
              elapsedMs: 100,
              lastValue: true
            }
          };
        }
        if (method === "beacon/screenshot") {
          return {
            ok: true,
            result: {
              mimeType: "image/png",
              width: 1,
              height: 1,
              guiScaledWidth: 1,
              guiScaledHeight: 1,
              guiScale: 1,
              screenClass: null,
              imageBase64: SAMPLE_PNG_BUFFER.toString("base64")
            }
          };
        }
        if (method === "beacon/screen/inspect") {
          return {
            ok: true,
            result: params.includeScreenshot
              ? {
                  active: true,
                  className: "net.minecraft.client.gui.screens.PauseScreen",
                  screenshot: {
                    mimeType: "image/png",
                    width: 640,
                    height: 360,
                    originalWidth: 1280,
                    originalHeight: 720,
                    scaled: true,
                    scaleFactor: 0.5,
                    cropped: false,
                    guiScaledWidth: 640,
                    guiScaledHeight: 360,
                    guiScale: 2,
                    screenClass: "net.minecraft.client.gui.screens.PauseScreen",
                    imageBase64: SAMPLE_PNG_BUFFER.toString("base64")
                  }
                }
              : { active: false }
          };
        }
        if (method === "beacon/safety/session") {
          if (abortNextMutating) {
            return {
              ok: false,
              error: { code: "AI_CONTROL_ABORTED", message: "Aborted by player F8" }
            };
          }
          return {
            ok: true,
            result: {
              state: params.action === "end" ? "IDLE" : "ACTIVE_CONTROL",
              aborted: false,
              activeSessionId: params.action === "end" ? null : "sess-ptc-1"
            }
          };
        }
        if (method === "beacon/player/control") {
          if (abortNextMutating) {
            return {
              ok: false,
              error: { code: "AI_CONTROL_ABORTED", message: "Aborted by player F8" }
            };
          }
          return { ok: true, result: { action: params.action, applied: true } };
        }
        if (method === "beacon/runtime/set") {
          return { ok: true, result: { released: true } };
        }
        if (method === "beacon/commands/complete") {
          return {
            ok: true,
            result: {
              input: params.input,
              cursor: params.cursor ?? params.input.length,
              queryInput: params.input,
              source: params.source ?? "auto",
              effectiveSource: "client",
              total: 1,
              returned: 1,
              truncated: false,
              suggestions: [{ text: "status", apply: "/beacon status" }],
              usage: []
            }
          };
        }
        return undefined;
      }
    });
    const url = await mockServer.start();
    const client = new McpStdioClient({
      env: {
        BEACON_IPC_URL: url,
        BEACON_IPC_TOKEN: "secret-ptc-token"
      }
    });

    try {
      // 1. beacon_observe & beacon_wait_until pass-through
      const obsRes = await client.request("tools/call", {
        name: "beacon_observe",
        arguments: { include: ["player", "inventory"] }
      });
      assert.equal(obsRes.result.isError, false);
      assert.equal(JSON.parse(obsRes.result.content[0].text).player.health, 14);

      const waitRes = await client.request("tools/call", {
        name: "beacon_wait_until",
        arguments: { expr: "player.health < 15", timeoutMs: 2000 }
      });
      assert.equal(waitRes.result.isError, false);
      assert.equal(JSON.parse(waitRes.result.content[0].text).matched, true);

      // 2. beacon_eval pre-fetches sources and runs pure JS math/helpers
      const evalRes = await client.request("tools/call", {
        name: "beacon_eval",
        arguments: {
          sources: ["player", "inventory"],
          expr: "{ d: dist(player.pos, [0, 64, 0]), logs: inventory.slots[0].count, aim: anglesTo(player.pos, [3, 64, 14]), cmd: (await beacon.commandComplete('/beacon ')).suggestions[0].text }"
        }
      });
      assert.equal(evalRes.result.isError, false);
      const evalPayload = JSON.parse(evalRes.result.content[0].text);
      assert.equal(evalPayload.ok, true);
      assert.equal(evalPayload.result.d, 5);
      assert.equal(evalPayload.result.logs, 6);
      assert.equal(evalPayload.result.aim.yaw, 0);
      assert.equal(evalPayload.result.cmd, "status");
      assert.equal(evalPayload.stats.toolCalls, 2);

      // 3. beacon_eval rejects mutating tools, action-gated setters, recursive calls, and dynamic imports/env
      const evalMut = await client.request("tools/call", {
        name: "beacon_eval",
        arguments: { expr: "await beacon.call('beacon_player_control', { action: 'swing_hand' })" }
      });
      assert.equal(evalMut.result.isError, true);
      assert.equal(JSON.parse(evalMut.result.content[0].text).error.code, "READ_ONLY_VIOLATION");

      const evalOptSet = await client.request("tools/call", {
        name: "beacon_eval",
        arguments: { expr: "await beacon.call('beacon_options_control', { action: 'set', options: { fov: 90 } })" }
      });
      assert.equal(evalOptSet.result.isError, true);
      assert.equal(JSON.parse(evalOptSet.result.content[0].text).error.code, "READ_ONLY_VIOLATION");

      const evalRecurse = await client.request("tools/call", {
        name: "beacon_eval",
        arguments: { expr: "await beacon.call('beacon_run', { code: 'return 1' })" }
      });
      assert.equal(evalRecurse.result.isError, true);
      assert.equal(JSON.parse(evalRecurse.result.content[0].text).error.code, "INVALID_PARAMS");

      const evalEscape = await client.request("tools/call", {
        name: "beacon_eval",
        arguments: { expr: "({ hasProcess: typeof process, hasFetch: typeof fetch, hasRequire: typeof require })" }
      });
      assert.equal(evalEscape.result.isError, false);
      assert.deepEqual(JSON.parse(evalEscape.result.content[0].text).result, {
        hasProcess: "undefined",
        hasFetch: "undefined",
        hasRequire: "undefined"
      });

      const evalDynImport = await client.request("tools/call", {
        name: "beacon_eval",
        arguments: { expr: "await import('node:fs')" }
      });
      assert.equal(evalDynImport.result.isError, true);

      // 4. beacon_eval enforces maxOutputChars truncation and hard-kills infinite loops
      const evalTrunc = await client.request("tools/call", {
        name: "beacon_eval",
        arguments: { expr: "'x'.repeat(2000)", maxOutputChars: 500 }
      });
      assert.equal(evalTrunc.result.isError, false);
      const truncPayload = JSON.parse(evalTrunc.result.content[0].text);
      assert.equal(truncPayload.result.truncated, true);
      assert.equal(truncPayload.result.maxOutputChars, 500);

      const evalLoop = await client.request("tools/call", {
        name: "beacon_eval",
        arguments: { expr: "(() => { while (true) {} })()", timeoutMs: 250 }
      });
      assert.equal(evalLoop.result.isError, true);
      assert.equal(JSON.parse(evalLoop.result.content[0].text).error.code, "PTC_TIMEOUT");

      // 5. beacon_run: multi-step PTC, logs, attached screenshot, persistent state, session lifecycle, releaseAllInputs
      rpcLog.length = 0;
      const run1 = await client.request("tools/call", {
        name: "beacon_run",
        arguments: {
          code: `
            const obs = await beacon.observe({ include: ["player", "inventory"] });
            state.startHealth = obs.player.health;
            console.log("health", obs.player.health);
            const aim = anglesTo(obs.player.pos, [10, 64, 4]);
            await beacon.lookAt(aim.yaw, aim.pitch);
            const shot = await beacon.screenshot({ attach: true });
            const scr = await beacon.screen({ includeScreenshot: true, scale: 0.5, attach: true });
            return { yaw: aim.yaw, attached: shot.attached, screenAttached: scr.attached, screenActive: scr.active };
          `
        }
      });
      assert.equal(run1.result.isError, false);
      assert.equal(run1.result.content[0].type, "image");
      assert.equal(run1.result.content[0].mimeType, "image/png");
      assert.equal(run1.result.content[1].type, "image");
      assert.equal(run1.result.content[1].mimeType, "image/png");
      const run1Json = JSON.parse(run1.result.content[2].text);
      assert.equal(run1Json.result.yaw, -90);
      assert.equal(run1Json.result.attached, true);
      assert.equal(run1Json.result.screenAttached, true);
      assert.equal(run1Json.result.screenActive, true);
      assert.equal(run1Json.logs[0].text, "health 14");
      assert.equal(run1Json.stats.releasedInputs, true);
      assert.deepEqual(run1Json.stateKeys, ["startHealth"]);
      assert.ok(rpcLog.some((r) => r.method === "beacon/safety/session" && r.params.action === "begin"));
      assert.ok(rpcLog.some((r) => r.method === "beacon/runtime/set" && r.params.releaseAllInputs === true));
      assert.ok(rpcLog.some((r) => r.method === "beacon/safety/session" && r.params.action === "end"));

      // State persists across calls and clears with resetState
      const run2 = await client.request("tools/call", {
        name: "beacon_run",
        arguments: { code: "return state.startHealth;" }
      });
      assert.equal(JSON.parse(run2.result.content[0].text).result, 14);

      const run3 = await client.request("tools/call", {
        name: "beacon_run",
        arguments: { resetState: true, code: "return state.startHealth ?? null;" }
      });
      assert.equal(JSON.parse(run3.result.content[0].text).result, null);

      // 6. beacon_run terminates immediately on AI_CONTROL_ABORTED without trailing mutating releaseAllInputs
      rpcLog.length = 0;
      abortNextMutating = true;
      const runAborted = await client.request("tools/call", {
        name: "beacon_run",
        arguments: {
          code: `
            try {
              await beacon.swing("main");
            } catch (e) {
              console.log("should not catch abort");
            }
            return "unreachable";
          `
        }
      });
      assert.equal(runAborted.result.isError, true);
      const abortJson = JSON.parse(runAborted.result.content[0].text);
      assert.equal(abortJson.error.code, "AI_CONTROL_ABORTED");
      assert.equal(abortJson.stats.aborted, true);
      assert.equal(abortJson.stats.releasedInputs, false);
      assert.equal(rpcLog.some((r) => r.method === "beacon/runtime/set"), false);
    } finally {
      await client.close();
      await mockServer.close();
    }
  });

  it("normalizes optional nulls per schema, preserves explicit nullable fields, and prevents [object Object] coercion in PTC facade", async () => {
    const rpcLog = [];
    const mockServer = new MockIpcServer({
      token: null,
      handler: (method, params) => {
        rpcLog.push({ method, params });
        if (method === "beacon/safety/session") {
          return {
            ok: true,
            result: {
              state: params.action === "end" ? "IDLE" : "ACTIVE_CONTROL",
              aborted: false,
              activeSessionId: params.action === "end" ? null : "sess-null-test"
            }
          };
        }
        if (method === "beacon/screenshot") {
          return {
            ok: true,
            result: {
              mimeType: "image/png",
              width: 1,
              height: 1,
              guiScaledWidth: 1,
              guiScaledHeight: 1,
              guiScale: 1,
              screenClass: null,
              imageBase64: SAMPLE_PNG_BUFFER.toString("base64")
            }
          };
        }
        if (method === "beacon/screen/inspect") {
          return { ok: true, result: { active: true } };
        }
        if (method === "beacon/world/get") {
          return { ok: true, result: { entities: [] } };
        }
        if (method === "beacon/chat/send") {
          return { ok: true, result: { sent: true, message: params.message } };
        }
        if (method === "beacon/screen/action") {
          return { ok: true, result: { ok: true, received: params } };
        }
        if (method === "beacon/input/keyboard") {
          return { ok: true, result: { ok: true, received: params } };
        }
        if (method === "beacon/mod_tools/list") {
          if (params.name === "demo:echo") {
            return {
              ok: true,
              result: {
                name: "demo:echo",
                modId: "demo",
                toolName: "echo",
                description: "Echo message",
                mode: "READ_ONLY",
                readOnly: true,
                inputSchema: { type: "object", properties: { msg: { type: "string" } } }
              }
            };
          }
          return {
            ok: true,
            result: {
              count: 2,
              totalCount: 2,
              modIds: ["demo"],
              tools: [
                { name: "demo:echo", modId: "demo", toolName: "echo", description: "Echo message", mode: "READ_ONLY", readOnly: true },
                { name: "demo:mutate", modId: "demo", toolName: "mutate", description: "Mutate state", mode: "MUTATING", readOnly: false }
              ]
            }
          };
        }
        if (method === "beacon/mod_tools/call") {
          if (params.readOnlyOnly === true && params.name === "demo:mutate") {
            return {
              ok: false,
              error: {
                code: "INVALID_PARAMS",
                message: "Mod tool 'demo:mutate' is MUTATING and cannot be called from a read-only context",
                details: { reason: "READ_ONLY_VIOLATION", tool: "demo:mutate", modId: "demo", mode: "MUTATING" }
              }
            };
          }
          if (params.name === "demo:mutate") {
            return {
              ok: true,
              result: { name: "demo:mutate", modId: "demo", toolName: "mutate", mode: "MUTATING", result: { changed: true } }
            };
          }
          return {
            ok: true,
            result: { name: "demo:echo", modId: "demo", toolName: "echo", mode: "READ_ONLY", result: { echo: params.args?.msg ?? null } }
          };
        }
        if (method === "beacon/safety/session") {
          if (params.action === "begin") {
            return { ok: true, result: { sessionActive: true, activeSessionId: "sess-mod-1" } };
          }
          return { ok: true, result: { sessionActive: false } };
        }
        if (method === "beacon/runtime/set") {
          return { ok: true, result: { ok: true, received: params } };
        }
        if (method === "beacon/player/control") {
          return { ok: true, result: { ok: true, received: params } };
        }
        return undefined;
      }
    });

    const url = await mockServer.start();
    const client = new McpStdioClient({
      env: { BEACON_IPC_URL: url }
    });

    try {
      await client.request("initialize", { protocolVersion: "2025-03-26" });

      // 1. Optional non-nullable fields passed as null are stripped (including nested optional fields)
      const worldNull = await client.request("tools/call", {
        name: "beacon_get_world",
        arguments: { entityRadius: null, entityLimit: null, entityType: null }
      });
      assert.equal(worldNull.result.isError, false);
      const worldRpc = rpcLog.findLast((r) => r.method === "beacon/world/get");
      assert.deepEqual(worldRpc.params, {});

      const inspectNull = await client.request("tools/call", {
        name: "beacon_screen_inspect",
        arguments: { includeScreenshot: null, scale: null, crop: null }
      });
      assert.equal(inspectNull.result.isError, false);

      // Nested optional null stripped; required null still rejected
      const shotNullCropOpt = await client.request("tools/call", {
        name: "beacon_screenshot",
        arguments: {
          savePath: null,
          crop: { x: 0, y: 0, width: 100, height: 100, coordMode: null }
        }
      });
      assert.equal(shotNullCropOpt.result.isError, false);
      const shotRpc = rpcLog.findLast((r) => r.method === "beacon/screenshot");
      assert.equal("savePath" in shotRpc.params, false);
      assert.equal("coordMode" in shotRpc.params.crop, false);

      const shotNullCropReq = await client.request("tools/call", {
        name: "beacon_screenshot",
        arguments: { crop: { x: 0, y: 0, width: null, height: 100 } }
      });
      assert.equal(shotNullCropReq.result.isError, true);
      assert.equal(JSON.parse(shotNullCropReq.result.content[0].text).code, "INVALID_PARAMS");

      // Required top-level null and unknown null field are still rejected
      const chatNullMsg = await client.request("tools/call", {
        name: "beacon_chat_send",
        arguments: { message: null }
      });
      assert.equal(chatNullMsg.result.isError, true);
      assert.equal(JSON.parse(chatNullMsg.result.content[0].text).code, "INVALID_PARAMS");

      const unknownNull = await client.request("tools/call", {
        name: "beacon_get_world",
        arguments: { bogusField: null }
      });
      assert.equal(unknownNull.result.isError, true);
      assert.equal(JSON.parse(unknownNull.result.content[0].text).code, "INVALID_PARAMS");

      // 2. Explicitly nullable schema fields preserve null (beacon_runtime_control)
      const rtNullable = await client.request("tools/call", {
        name: "beacon_runtime_control",
        arguments: { action: "set", noHostMouseGrab: null, runInBackground: null, backgroundFps: null }
      });
      assert.equal(rtNullable.result.isError, false);
      const rtRpc = rpcLog.findLast((r) => r.method === "beacon/runtime/set");
      assert.deepEqual(rtRpc.params, {
        noHostMouseGrab: null,
        runInBackground: null,
        backgroundFps: null
      });

      // 3. beacon_eval allows savePath: null on beacon_screenshot and handles null coordinates safely
      const evalShotNull = await client.request("tools/call", {
        name: "beacon_eval",
        arguments: {
          expr: "({ shot: await beacon.screenshot({ savePath: null }), dBad: dist({ x: null, y: 64, z: 0 }, [0, 64, 0]) })"
        }
      });
      assert.equal(evalShotNull.result.isError, false);
      const evalJson = JSON.parse(evalShotNull.result.content[0].text);
      assert.equal(evalJson.result.shot.width, 1);
      assert.equal(evalJson.result.dBad, null); // NaN serialized as null

      // 4. beacon_run facade accepts object forms and null optional params cleanly
      rpcLog.length = 0;
      const runFacadeOk = await client.request("tools/call", {
        name: "beacon_run",
        arguments: {
          code: `
            const c1 = await beacon.chatSend("/time set day", null);
            const c2 = await beacon.chatSend({ message: "/say hi", waitForFeedbackMs: null });
            await beacon.clickWidget({ textMatch: "Done" });
            await beacon.setText({ index: 0, text: "seed" });
            await beacon.focusWidget("Search", null);
            await beacon.typeText({ text: "hello", submit: null });
            await beacon.modTool({ action: "call", name: "demo:echo", args: { msg: "ok" } });
            await beacon.tapKey("key.keyboard.space", null);
            await beacon.lookAt({ yaw: 45, pitch: -10 });
            await beacon.runtimeSet({ noHostMouseGrab: null });
            return { c1: c1.message, c2: c2.message };
          `
        }
      });
      assert.equal(runFacadeOk.result.isError, false);
      const runOkJson = JSON.parse(runFacadeOk.result.content[0].text);
      assert.deepEqual(runOkJson.result, { c1: "/time set day", c2: "/say hi" });

      const chatCalls = rpcLog.filter((r) => r.method === "beacon/chat/send");
      assert.deepEqual(chatCalls.map((c) => c.params), [
        { message: "/time set day" },
        { message: "/say hi" }
      ]);
      const screenCalls = rpcLog.filter((r) => r.method === "beacon/screen/action");
      assert.deepEqual(screenCalls[0].params, { textMatch: "Done", action: "click_widget" });
      assert.deepEqual(screenCalls[1].params, { index: 0, text: "seed", action: "set_text" });
      assert.deepEqual(screenCalls[2].params, { action: "focus_widget", textMatch: "Search", focused: true });
      const kbCalls = rpcLog.filter((r) => r.method === "beacon/input/keyboard");
      assert.deepEqual(kbCalls[0].params, { action: "type_text", text: "hello", submit: false });
      assert.deepEqual(kbCalls[1].params, { action: "tap", key: "key.keyboard.space", holdMs: 40 });
      assert.deepEqual(rpcLog.find((r) => r.method === "beacon/mod_tools/call").params, {
        name: "demo:echo",
        args: { msg: "ok" }
      });
      assert.deepEqual(rpcLog.find((r) => r.method === "beacon/player/control").params, {
        action: "look_at",
        yaw: 45,
        pitch: -10
      });
      assert.deepEqual(
        rpcLog.find((r) => r.method === "beacon/runtime/set" && "noHostMouseGrab" in r.params).params,
        { noHostMouseGrab: null }
      );

      // 5. Invalid non-string / null arguments fail loudly with INVALID_PARAMS instead of coercing to [object Object] or 0
      rpcLog.length = 0;
      const runRejects = await client.request("tools/call", {
        name: "beacon_run",
        arguments: {
          code: `
            const results = {};
            for (const [name, fn] of [
              ["chatSendObjNoMsg", () => beacon.chatSend({ text: "/say oops" })],
              ["chatSendNull", () => beacon.chatSend(null)],
              ["typeTextObjNoText", () => beacon.typeText({ value: "abc" })],
              ["setTextBad", () => beacon.setText(0, { bad: true })],
              ["hotbarNull", () => beacon.hotbar(null)],
              ["attackNull", () => beacon.attack(null)],
              ["lookAtNullCoord", () => beacon.lookAt({ x: null, y: 64, z: 0 })],
              ["callObj", () => beacon.call({ name: "beacon_health" })]
            ]) {
              try {
                await fn();
                results[name] = "OK";
              } catch (e) {
                results[name] = e.code;
              }
            }
            return results;
          `
        }
      });
      assert.equal(runRejects.result.isError, false);
      assert.deepEqual(JSON.parse(runRejects.result.content[0].text).result, {
        chatSendObjNoMsg: "INVALID_PARAMS",
        chatSendNull: "INVALID_PARAMS",
        typeTextObjNoText: "INVALID_PARAMS",
        setTextBad: "INVALID_PARAMS",
        hotbarNull: "INVALID_PARAMS",
        attackNull: "INVALID_PARAMS",
        lookAtNullCoord: "INVALID_PARAMS",
        callObj: "INVALID_PARAMS"
      });
      assert.equal(rpcLog.some((r) => r.method === "beacon/chat/send"), false);
      assert.equal(rpcLog.some((r) => r.method === "beacon/input/keyboard"), false);
      assert.equal(rpcLog.some((r) => r.method === "beacon/player/control"), false);

      // 6. Dynamic mod tool discovery, eval read-only gating, and run session lifecycle
      rpcLog.length = 0;
      const modList = await client.request("tools/call", {
        name: "beacon_mod_tool",
        arguments: { action: "list" }
      });
      assert.equal(modList.result.isError, false);
      assert.equal(JSON.parse(modList.result.content[0].text).count, 2);

      const modDescribe = await client.request("tools/call", {
        name: "beacon_mod_tool",
        arguments: { action: "describe", name: "demo:echo" }
      });
      assert.equal(modDescribe.result.isError, false);
      assert.equal(JSON.parse(modDescribe.result.content[0].text).mode, "READ_ONLY");

      const modMissingName = await client.request("tools/call", {
        name: "beacon_mod_tool",
        arguments: { action: "call" }
      });
      assert.equal(modMissingName.result.isError, true);
      assert.equal(JSON.parse(modMissingName.result.content[0].text).code, "INVALID_PARAMS");

      // beacon_eval forwards readOnlyOnly=true for dynamic mod tool calls and maps READ_ONLY_VIOLATION
      const evalModRead = await client.request("tools/call", {
        name: "beacon_eval",
        arguments: { expr: "await beacon.modTool({ action: 'call', name: 'demo:echo', args: { msg: 'ro' } })" }
      });
      assert.equal(evalModRead.result.isError, false);
      assert.equal(JSON.parse(evalModRead.result.content[0].text).result.result.echo, "ro");
      assert.equal(rpcLog.findLast((r) => r.method === "beacon/mod_tools/call").params.readOnlyOnly, true);

      const evalModWrite = await client.request("tools/call", {
        name: "beacon_eval",
        arguments: { expr: "await beacon.modTool({ action: 'call', name: 'demo:mutate', args: {} })" }
      });
      assert.equal(evalModWrite.result.isError, true);
      assert.equal(JSON.parse(evalModWrite.result.content[0].text).error.code, "READ_ONLY_VIOLATION");

      // beacon_run does not start a managed session for READ_ONLY mod tools
      rpcLog.length = 0;
      const runModRo = await client.request("tools/call", {
        name: "beacon_run",
        arguments: { code: "return (await beacon.modTool({ action: 'call', name: 'demo:echo', args: { msg: 'run-ro' } })).result.echo;" }
      });
      assert.equal(runModRo.result.isError, false);
      assert.equal(JSON.parse(runModRo.result.content[0].text).result, "run-ro");
      assert.equal(rpcLog.some((r) => r.method === "beacon/safety/session"), false);
      assert.equal(rpcLog.some((r) => r.method === "beacon/runtime/set"), false);

      // beacon_run starts and cleans up a managed session once a MUTATING mod tool runs
      rpcLog.length = 0;
      const runModMut = await client.request("tools/call", {
        name: "beacon_run",
        arguments: { code: "return (await beacon.modTool({ action: 'call', name: 'demo:mutate', args: {} })).result.changed;" }
      });
      assert.equal(runModMut.result.isError, false);
      assert.equal(JSON.parse(runModMut.result.content[0].text).result, true);
      assert.equal(rpcLog.some((r) => r.method === "beacon/safety/session" && r.params.action === "begin"), true);
      assert.equal(rpcLog.some((r) => r.method === "beacon/safety/session" && r.params.action === "end"), true);
      assert.equal(rpcLog.some((r) => r.method === "beacon/runtime/set" && r.params.releaseAllInputs === true), true);
    } finally {
      await client.close();
      await mockServer.close();
    }
  });

  it("reads Beacon skill files and blocks path traversal", async () => {
    const mockServer = new MockIpcServer();
    await mockServer.start();
    const client = new McpStdioClient({
      args: ["--url", mockServer.url, "--token", mockServer.token]
    });
    try {
      await client.request("initialize", {
        protocolVersion: "2025-03-26",
        clientInfo: { name: "test", version: "1.0.0" },
        capabilities: {}
      });

      const root = await client.request("tools/call", {
        name: "beacon_read_skill",
        arguments: {}
      });
      assert.equal(root.result.isError, false);
      const parsedRoot = JSON.parse(root.result.content[0].text);
      assert.equal(parsedRoot.file, "SKILL.md");
      assert.match(parsedRoot.content, /name:\s*beacon/);
      assert.ok(parsedRoot.availableFiles.includes("SKILL.md"));
      assert.ok(parsedRoot.availableFiles.includes("references/ptc-and-expressions.md"));

      const ref = await client.request("tools/call", {
        name: "beacon_read_skill",
        arguments: { file: "references/ptc-and-expressions.md" }
      });
      assert.equal(ref.result.isError, false);
      const parsedRef = JSON.parse(ref.result.content[0].text);
      assert.equal(parsedRef.file, "references/ptc-and-expressions.md");
      assert.ok(parsedRef.content.length > 50);

      const traversal = await client.request("tools/call", {
        name: "beacon_read_skill",
        arguments: { file: "../../../README.md" }
      });
      assert.equal(traversal.result.isError, true);
      assert.equal(JSON.parse(traversal.result.content[0].text).code, "INVALID_PARAMS");

      const nonMd = await client.request("tools/call", {
        name: "beacon_read_skill",
        arguments: { file: "package.json" }
      });
      assert.equal(nonMd.result.isError, true);
      assert.equal(JSON.parse(nonMd.result.content[0].text).code, "INVALID_PARAMS");
    } finally {
      await client.close();
      await mockServer.close();
    }
  });

  it("supports multiple work dirs, keep-alive probing, displayName disambiguation, and pinned PTC instanceId rules", async () => {
    const runDirA = path.join(tempDir, "inst-a");
    const runDirB = path.join(tempDir, "inst-b");
    const cfgA = path.join(runDirA, "config");
    const cfgB = path.join(runDirB, "config");
    await fs.mkdir(cfgA, { recursive: true });
    await fs.mkdir(cfgB, { recursive: true });

    const rpcLogA = [];
    const rpcLogB = [];
    let displayNameA = "Survival Realm";
    let displayNameB = "Creative Sandbox";

    const makeHandler = (label, log, getName) => (method, params) => {
      if (method === "GET /health") {
        return {
          ok: true,
          modId: "beacon",
          modVersion: "1.0.0",
          minecraftVersion: label === "A" ? "26.4" : "26.3",
          displayName: getName(),
          pid: label === "A" ? 1001 : 1002,
          inWorld: true,
          currentScreen: null,
          safety: { state: "IDLE", aborted: false, inputBlocked: false }
        };
      }
      log.push({ method, params });
      if (method === "beacon/player/get") {
        return { ok: true, result: { name: label, displayName: getName(), pos: { x: label === "A" ? 10 : 20, y: 64, z: 0 } } };
      }
      if (method === "beacon/observe") {
        return { ok: true, result: { inWorld: true, player: { name: label, displayName: getName() } } };
      }
      if (method === "beacon/safety/session") {
        return {
          ok: true,
          result: {
            state: params.action === "end" ? "IDLE" : "ACTIVE_CONTROL",
            aborted: false,
            activeSessionId: params.action === "end" ? null : `sess-${label}`
          }
        };
      }
      if (method === "beacon/player/control") {
        return { ok: true, result: { ok: true, target: label, action: params.action } };
      }
      if (method === "beacon/runtime/set") {
        return { ok: true, result: { released: true, target: label } };
      }
      return undefined;
    };

    const serverA = new MockIpcServer({ token: "tok-a", handler: makeHandler("A", rpcLogA, () => displayNameA) });
    const serverB = new MockIpcServer({ token: "tok-b", handler: makeHandler("B", rpcLogB, () => displayNameB) });
    await serverA.start();

    // Write only instance A's runtime file initially; B starts offline
    await fs.writeFile(
      path.join(cfgA, "beacon-runtime.json"),
      JSON.stringify({ host: "127.0.0.1", port: serverA.port, token: "tok-a", authEnabled: true, displayName: displayNameA })
    );

    const client = new McpStdioClient({
      cwd: tempDir,
      args: [
        "--instance", `alpha=${runDirA}`,
        "--instance", `beta=${runDirB}`,
        "--probe-interval-ms", "500"
      ]
    });

    try {
      await client.request("initialize", { protocolVersion: "2025-03-26" });

      // 1. beacon_list_instances shows both instances (A online, B offline) with display names
      const list1 = await client.request("tools/call", { name: "beacon_list_instances", arguments: {} });
      assert.equal(list1.result.isError, false);
      const list1Json = JSON.parse(list1.result.content[0].text);
      assert.equal(list1Json.count, 2);
      assert.equal(list1Json.multipleRegistered, true);
      const alpha1 = list1Json.instances.find((i) => i.instanceId === "alpha");
      const beta1 = list1Json.instances.find((i) => i.instanceId === "beta");
      assert.equal(alpha1.online, true);
      assert.equal(alpha1.displayName, "Survival Realm");
      assert.equal(beta1.online, false);
      assert.equal(beta1.status, "offline");

      // 2. Calling offline B explicitly fails with BRIDGE_MOD_UNREACHABLE (must NOT hit A!)
      const callOfflineB = await client.request("tools/call", {
        name: "beacon_get_player",
        arguments: { instanceId: "beta" }
      });
      assert.equal(callOfflineB.result.isError, true);
      const offErr = JSON.parse(callOfflineB.result.content[0].text);
      assert.equal(offErr.code, "BRIDGE_MOD_UNREACHABLE");
      assert.equal(offErr.details.instanceId, "beta");
      assert.equal(rpcLogA.length, 0);

      // 3. Even while only A is online, omitting/emptying/nulling instanceId is FORBIDDEN and returns displayNames
      for (const badArgs of [{}, { instanceId: "" }, { instanceId: "   " }, { instanceId: null }]) {
        const missing = await client.request("tools/call", { name: "beacon_get_player", arguments: badArgs });
        assert.equal(missing.result.isError, true);
        const errPayload = JSON.parse(missing.result.content[0].text);
        assert.equal(errPayload.code, "INSTANCE_REQUIRED");
        assert.match(errPayload.message, /Survival Realm/);
        assert.ok(errPayload.details.instances.some((i) => i.instanceId === "alpha" && i.displayName === "Survival Realm"));
        assert.ok(errPayload.details.instances.some((i) => i.instanceId === "beta"));
      }

      // 4. Unknown instanceId returns INSTANCE_NOT_FOUND with displayNames
      const unknown = await client.request("tools/call", {
        name: "beacon_get_player",
        arguments: { instanceId: "gamma" }
      });
      assert.equal(unknown.result.isError, true);
      const unknownErr = JSON.parse(unknown.result.content[0].text);
      assert.equal(unknownErr.code, "INSTANCE_NOT_FOUND");
      assert.match(unknownErr.message, /Survival Realm/);

      // 5. beacon_read_skill and beacon://instances work with no instanceId even with 2 instances registered
      const skillRes = await client.request("tools/call", { name: "beacon_read_skill", arguments: {} });
      assert.equal(skillRes.result.isError, false);
      const instResource = await client.request("resources/read", { uri: "beacon://instances" });
      assert.equal(JSON.parse(instResource.result.contents[0].text).count, 2);
      const statusResource = await client.request("resources/read", { uri: "beacon://status" });
      assert.equal(statusResource.error.data.code, "INSTANCE_REQUIRED");

      // 6. Start instance B later and rename A -> keep-alive probing picks up both automatically
      await serverB.start();
      displayNameA = "Survival Realm v2";
      await fs.writeFile(
        path.join(cfgB, "beacon-runtime.json"),
        JSON.stringify({ host: "127.0.0.1", port: serverB.port, token: "tok-b", authEnabled: true, displayName: displayNameB })
      );

      let betaOnline = false;
      const deadline = Date.now() + 4000;
      while (Date.now() < deadline) {
        const cached = await client.request("tools/call", {
          name: "beacon_list_instances",
          arguments: { refresh: false }
        });
        const cachedJson = JSON.parse(cached.result.content[0].text);
        const a = cachedJson.instances.find((i) => i.instanceId === "alpha");
        const b = cachedJson.instances.find((i) => i.instanceId === "beta");
        if (b?.online && b.displayName === "Creative Sandbox" && a?.displayName === "Survival Realm v2") {
          betaOnline = true;
          break;
        }
        await new Promise((r) => setTimeout(r, 100));
      }
      assert.equal(betaOnline, true, "Keep-alive probing should discover B coming online and A displayName update");

      // 7. Explicit instanceId routes accurately and is NOT leaked into RPC params
      rpcLogA.length = 0;
      rpcLogB.length = 0;
      const pA = await client.request("tools/call", { name: "beacon_get_player", arguments: { instanceId: "alpha" } });
      const pB = await client.request("tools/call", { name: "beacon_get_player", arguments: { instanceId: "beta" } });
      assert.equal(JSON.parse(pA.result.content[0].text).name, "A");
      assert.equal(JSON.parse(pB.result.content[0].text).name, "B");
      assert.equal("instanceId" in rpcLogA[0].params, false);
      assert.equal("instanceId" in rpcLogB[0].params, false);

      // 8. PTC (beacon_eval & beacon_run) require instanceId when 2 instances exist, pin all calls, and isolate state
      const evalNoInst = await client.request("tools/call", { name: "beacon_eval", arguments: { expr: "1 + 1" } });
      assert.equal(evalNoInst.result.isError, true);
      assert.equal(JSON.parse(evalNoInst.result.content[0].text).code, "INSTANCE_REQUIRED");

      rpcLogA.length = 0;
      rpcLogB.length = 0;
      const evalA = await client.request("tools/call", {
        name: "beacon_eval",
        arguments: { instanceId: "alpha", sources: ["player"], expr: "({ pre: player.name, direct: (await beacon.player()).name })" }
      });
      assert.equal(evalA.result.isError, false);
      const evalAJson = JSON.parse(evalA.result.content[0].text);
      assert.deepEqual(evalAJson.result, { pre: "A", direct: "A" });
      assert.equal(evalAJson.stats.instanceId, "alpha");
      assert.equal(evalAJson.stats.displayName, "Survival Realm v2");
      assert.equal(rpcLogB.length, 0);

      // State is isolated per instance across beacon_run calls
      rpcLogA.length = 0;
      rpcLogB.length = 0;
      await client.request("tools/call", {
        name: "beacon_run",
        arguments: { instanceId: "alpha", code: "state.tag = 'from-A'; await beacon.swing('main'); return state.tag;" }
      });
      const runB = await client.request("tools/call", {
        name: "beacon_run",
        arguments: { instanceId: "beta", code: "const prev = state.tag ?? 'EMPTY'; state.tag = 'from-B'; await beacon.swing('main'); return { prev, now: state.tag };" }
      });
      assert.equal(runB.result.isError, false);
      assert.deepEqual(JSON.parse(runB.result.content[0].text).result, { prev: "EMPTY", now: "from-B" });
      assert.ok(rpcLogA.some((r) => r.method === "beacon/safety/session" && r.params.action === "begin"));
      assert.ok(rpcLogA.some((r) => r.method === "beacon/runtime/set" && r.params.releaseAllInputs === true));
      assert.ok(rpcLogB.some((r) => r.method === "beacon/safety/session" && r.params.action === "begin"));
      assert.ok(rpcLogB.some((r) => r.method === "beacon/runtime/set" && r.params.releaseAllInputs === true));

      // 9. Tools inside PTC MUST reject instanceId (string, empty, null, undefined) and block beacon_list_instances
      const ptcReject = await client.request("tools/call", {
        name: "beacon_run",
        arguments: {
          instanceId: "alpha",
          code: `
            const out = {};
            for (const [k, fn] of [
              ["healthStr", () => beacon.health({ instanceId: "beta" })],
              ["callEmpty", () => beacon.call("beacon_get_player", { instanceId: "" })],
              ["callNull", () => beacon.call("beacon_get_player", { instanceId: null })],
              ["callUndef", () => beacon.call("beacon_get_player", { instanceId: undefined })],
              ["observeInst", () => beacon.observe({ instanceId: "alpha" })],
              ["listInst", () => beacon.call("beacon_list_instances", {})]
            ]) {
              try {
                await fn();
                out[k] = "OK";
              } catch (e) {
                out[k] = e.code;
              }
            }
            return out;
          `
        }
      });
      assert.equal(ptcReject.result.isError, false);
      assert.deepEqual(JSON.parse(ptcReject.result.content[0].text).result, {
        healthStr: "INVALID_PARAMS",
        callEmpty: "INVALID_PARAMS",
        callNull: "INVALID_PARAMS",
        callUndef: "INVALID_PARAMS",
        observeInst: "INVALID_PARAMS",
        listInst: "INVALID_PARAMS"
      });
    } finally {
      await client.close();
      await serverA.close();
      await serverB.close();
    }
  });
});
