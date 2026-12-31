/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

import { IpcRpcError } from "./ipc-client.mjs";
import { createSingleInstanceManager } from "./instance-manager.mjs";

const SUPPORTED_PROTOCOL_VERSIONS = new Set(["2025-03-26", "2024-11-05"]);
const DEFAULT_PROTOCOL_VERSION = "2025-03-26";

export class McpStdioServer {
  /**
   * @param {object} deps
   * @param {ReturnType<import("./instance-manager.mjs").createInstanceManager>} [deps.instanceManager]
   * @param {import("./ipc-client.mjs").IpcClient} [deps.ipcClient]
   * @param {ReturnType<import("./tools.mjs").createToolRegistry>} deps.toolRegistry
   * @param {ReturnType<import("./resources.mjs").createResourceRegistry>} deps.resourceRegistry
   * @param {NodeJS.ReadableStream} [deps.input]
   * @param {NodeJS.WritableStream} [deps.output]
   * @param {NodeJS.WritableStream} [deps.errOutput]
   * @param {string} [deps.serverName]
   * @param {string} [deps.serverVersion]
   */
  constructor({
    instanceManager,
    ipcClient,
    toolRegistry,
    resourceRegistry,
    input = process.stdin,
    output = process.stdout,
    errOutput = process.stderr,
    serverName = "beacon-mcp-bridge",
    serverVersion = "1.0.0"
  }) {
    this.instanceManager = instanceManager ?? createSingleInstanceManager(ipcClient);
    this.ipcClient = ipcClient ?? null;
    this.toolRegistry = toolRegistry;
    this.resourceRegistry = resourceRegistry;
    this.input = input;
    this.output = output;
    this.errOutput = errOutput;
    this.serverName = serverName;
    this.serverVersion = serverVersion;

    this.buffer = Buffer.alloc(0);
    this.started = false;
    this.closed = false;
    this.initialized = false;
    this.inFlight = new Set();
  }

  start() {
    if (this.started) {
      return;
    }
    this.started = true;
    this.instanceManager.startProbing();

    this.input.on("data", (chunk) => {
      const bufChunk = Buffer.isBuffer(chunk) ? chunk : Buffer.from(chunk, "utf8");
      this.buffer = Buffer.concat([this.buffer, bufChunk]);
      this.drainBuffer();
    });

    this.input.on("end", () => {
      if (this.buffer.length > 0) {
        const trailing = this.buffer.toString("utf8").trim();
        this.buffer = Buffer.alloc(0);
        if (trailing.length > 0) {
          this.dispatchRawMessage(trailing);
        }
      }
      this.instanceManager.stopProbing();
      this.closed = true;
    });

    this.input.on("error", (err) => {
      this.logError(`stdin error: ${err.message}`);
    });
  }

  logError(message) {
    try {
      this.errOutput.write(`[beacon-mcp] ${message}\n`);
    } catch {
      // Ignore stderr write errors
    }
  }

  writeMessage(msg) {
    if (!msg) {
      return;
    }
    const line = `${JSON.stringify(msg)}\n`;
    this.output.write(line);
  }

  drainBuffer() {
    while (this.buffer.length > 0) {
      // Trim leading whitespace/newlines between messages
      let startIdx = 0;
      while (
        startIdx < this.buffer.length &&
        (this.buffer[startIdx] === 0x20 ||
          this.buffer[startIdx] === 0x09 ||
          this.buffer[startIdx] === 0x0d ||
          this.buffer[startIdx] === 0x0a)
      ) {
        startIdx++;
      }
      if (startIdx > 0) {
        this.buffer = this.buffer.subarray(startIdx);
      }
      if (this.buffer.length === 0) {
        break;
      }

      // Check for optional HTTP-style header framing (Content-Length / Content-Type in any order)
      const firstByte = this.buffer[0];
      if (firstByte !== 0x7b /* { */ && firstByte !== 0x5b /* [ */) {
        const headPreview = this.buffer.subarray(0, Math.min(this.buffer.length, 64)).toString("ascii");
        if (/^(content-length|content-type|[a-z0-9-]+)\s*:/i.test(headPreview)) {
          const crlfSep = this.buffer.indexOf("\r\n\r\n");
          const lfSep = this.buffer.indexOf("\n\n");
          let headerEnd = -1;
          let sepLen = 0;

          if (crlfSep !== -1 && (lfSep === -1 || crlfSep < lfSep)) {
            headerEnd = crlfSep;
            sepLen = 4;
          } else if (lfSep !== -1) {
            headerEnd = lfSep;
            sepLen = 2;
          }

          if (headerEnd === -1) {
            // Wait for full header block
            break;
          }

          const headerText = this.buffer.subarray(0, headerEnd).toString("ascii");
          const match = /^content-length\s*:\s*(\d+)\s*$/im.exec(headerText);
          if (!match) {
            // Invalid header block, drop header and send parse error
            this.buffer = this.buffer.subarray(headerEnd + sepLen);
            this.writeMessage(jsonRpcError(null, -32700, "Missing or invalid Content-Length header"));
            continue;
          }

          const bodyLen = Number(match[1]);
          const bodyStart = headerEnd + sepLen;
          if (this.buffer.length < bodyStart + bodyLen) {
            // Wait for full framed payload
            break;
          }

          const bodyText = this.buffer.subarray(bodyStart, bodyStart + bodyLen).toString("utf8");
          this.buffer = this.buffer.subarray(bodyStart + bodyLen);
          this.dispatchRawMessage(bodyText);
          continue;
        }
      }

      // NDJSON line-delimited message
      const nlIdx = this.buffer.indexOf(0x0a);
      if (nlIdx === -1) {
        // Wait for newline
        break;
      }

      const line = this.buffer.subarray(0, nlIdx).toString("utf8").trim();
      this.buffer = this.buffer.subarray(nlIdx + 1);
      if (line.length > 0) {
        this.dispatchRawMessage(line);
      }
    }
  }

  dispatchRawMessage(rawText) {
    let parsed;
    try {
      parsed = JSON.parse(rawText);
    } catch (err) {
      this.writeMessage(jsonRpcError(null, -32700, `Parse error: ${err.message}`));
      return;
    }

    const promise = (async () => {
      try {
        if (Array.isArray(parsed)) {
          if (parsed.length === 0) {
            this.writeMessage(jsonRpcError(null, -32600, "Invalid Request: empty batch"));
            return;
          }
          const responses = await Promise.all(parsed.map((item) => this.handleSingleRequest(item)));
          const nonNull = responses.filter((r) => r !== null);
          if (nonNull.length > 0) {
            this.writeMessage(nonNull);
          }
        } else {
          const response = await this.handleSingleRequest(parsed);
          if (response !== null) {
            this.writeMessage(response);
          }
        }
      } catch (err) {
        this.logError(`Unhandled request dispatch error: ${err?.stack || err}`);
      }
    })();

    this.inFlight.add(promise);
    promise.finally(() => {
      this.inFlight.delete(promise);
    });
  }

  async handleSingleRequest(req) {
    if (!req || typeof req !== "object" || Array.isArray(req)) {
      return jsonRpcError(null, -32600, "Invalid Request");
    }

    const hasId = Object.prototype.hasOwnProperty.call(req, "id") && req.id !== undefined;
    const id = hasId ? req.id : null;

    if (req.jsonrpc !== "2.0" || typeof req.method !== "string" || req.method.length === 0) {
      return jsonRpcError(id, -32600, "Invalid Request: expected JSON-RPC 2.0 object with method");
    }

    const method = req.method;
    const params = req.params ?? {};

    // Notifications (no id)
    if (!hasId) {
      if (method === "notifications/initialized" || method === "initialized") {
        this.initialized = true;
      }
      return null;
    }

    try {
      switch (method) {
        case "initialize": {
          const requestedVersion = typeof params?.protocolVersion === "string"
            ? params.protocolVersion
            : DEFAULT_PROTOCOL_VERSION;
          const negotiatedVersion = SUPPORTED_PROTOCOL_VERSIONS.has(requestedVersion)
            ? requestedVersion
            : DEFAULT_PROTOCOL_VERSION;

          return jsonRpcResult(id, {
            protocolVersion: negotiatedVersion,
            capabilities: {
              tools: { listChanged: false },
              resources: { subscribe: false, listChanged: false }
            },
            serverInfo: {
              name: this.serverName,
              version: this.serverVersion
            }
          });
        }

        case "notifications/initialized":
        case "initialized": {
          this.initialized = true;
          return jsonRpcResult(id, {});
        }

        case "ping": {
          return jsonRpcResult(id, {});
        }

        case "tools/list": {
          return jsonRpcResult(id, {
            tools: this.toolRegistry.listTools()
          });
        }

        case "tools/call": {
          if (!params || typeof params !== "object" || typeof params.name !== "string" || params.name.length === 0) {
            return jsonRpcError(id, -32602, "Invalid params: 'name' string is required for tools/call");
          }
          try {
            const toolResult = await this.toolRegistry.callTool(params.name, params.arguments, this.instanceManager);
            return jsonRpcResult(id, toolResult);
          } catch (err) {
            const payload = err instanceof IpcRpcError
              ? err.toPayload()
              : {
                  code: "EXECUTION_ERROR",
                  message: err?.message || String(err)
                };
            return jsonRpcResult(id, {
              content: [
                {
                  type: "text",
                  text: JSON.stringify(payload, null, 2)
                }
              ],
              isError: true
            });
          }
        }

        case "resources/list": {
          return jsonRpcResult(id, {
            resources: this.resourceRegistry.listResources()
          });
        }

        case "resources/read": {
          if (!params || typeof params !== "object" || typeof params.uri !== "string" || params.uri.length === 0) {
            return jsonRpcError(id, -32602, "Invalid params: 'uri' string is required for resources/read");
          }
          try {
            const readResult = await this.resourceRegistry.readResource(params.uri, this.instanceManager);
            return jsonRpcResult(id, readResult);
          } catch (err) {
            if (err instanceof IpcRpcError) {
              if (err.code === "METHOD_NOT_FOUND") {
                return jsonRpcError(id, -32002, err.message, err.toPayload());
              }
              if (err.code === "INVALID_PARAMS") {
                return jsonRpcError(id, -32602, err.message, err.toPayload());
              }
              return jsonRpcError(id, -32000, err.message, err.toPayload());
            }
            return jsonRpcError(id, -32603, err?.message || "Resource read failed");
          }
        }

        default: {
          return jsonRpcError(id, -32601, `Method not found: ${method}`);
        }
      }
    } catch (err) {
      this.logError(`Error handling '${method}': ${err?.stack || err}`);
      return jsonRpcError(id, -32603, err?.message || "Internal error");
    }
  }
}

function jsonRpcResult(id, result) {
  return {
    jsonrpc: "2.0",
    id,
    result
  };
}

function jsonRpcError(id, code, message, data = undefined) {
  const error = { code, message };
  if (data !== undefined) {
    error.data = data;
  }
  return {
    jsonrpc: "2.0",
    id,
    error
  };
}
