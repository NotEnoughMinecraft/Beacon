/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

import fs from "node:fs/promises";
import http from "node:http";
import https from "node:https";
import path from "node:path";
import crypto from "node:crypto";

const NETWORK_ERROR_CODES = new Set([
  "ECONNREFUSED",
  "ECONNRESET",
  "EHOSTUNREACH",
  "ENETUNREACH",
  "ENOTFOUND",
  "EAI_AGAIN",
  "EPIPE",
  "ECONNABORTED",
  "ERR_SOCKET_CLOSED"
]);

export class IpcRpcError extends Error {
  constructor(code, message, details = undefined, httpStatus = undefined) {
    super(message);
    this.name = "IpcRpcError";
    this.code = code || "EXECUTION_ERROR";
    this.details = details;
    this.httpStatus = httpStatus;
  }

  toPayload() {
    const payload = {
      code: this.code,
      message: this.message
    };
    if (this.details !== undefined) {
      payload.details = this.details;
    }
    return payload;
  }
}

export class IpcClient {
  /**
   * @param {object} [options]
   * @param {string} [options.ipcUrl]
   * @param {string} [options.ipcToken]
   * @param {string} [options.runtimeFile]
   * @param {string} [options.mcRunDir]
   * @param {number} [options.defaultBridgeTimeoutMs]
   * @param {boolean} [options.fallbackToDefaultUrl]
   * @param {NodeJS.ProcessEnv} [options.env]
   */
  constructor(options = {}) {
    const env = options.env ?? process.env;
    this.explicitUrl = normalizeNonEmpty(options.ipcUrl ?? env.BEACON_IPC_URL);
    this.explicitToken = normalizeNonEmpty(options.ipcToken ?? env.BEACON_IPC_TOKEN);

    const runtimeFileOpt = normalizeNonEmpty(options.runtimeFile ?? env.BEACON_RUNTIME_FILE);
    const mcRunDirOpt = normalizeNonEmpty(options.mcRunDir ?? env.BEACON_MC_RUN_DIR);

    this.runtimeFile = runtimeFileOpt
      ?? (mcRunDirOpt ? path.join(mcRunDirOpt, "config", "beacon-runtime.json") : null);
    this.fallbackToDefaultUrl = options.fallbackToDefaultUrl !== undefined
      ? Boolean(options.fallbackToDefaultUrl)
      : !this.runtimeFile;

    const envTimeout = Number(env.BEACON_BRIDGE_TIMEOUT_MS);
    const optTimeout = Number(options.defaultBridgeTimeoutMs);
    if (Number.isFinite(optTimeout) && optTimeout > 0) {
      this.defaultBridgeTimeoutMs = optTimeout;
    } else if (Number.isFinite(envTimeout) && envTimeout > 0) {
      this.defaultBridgeTimeoutMs = envTimeout;
    } else {
      this.defaultBridgeTimeoutMs = 15000;
    }

    this.defaultUrl = "http://127.0.0.1:25580";
    this.lastTarget = {
      url: this.explicitUrl ?? this.defaultUrl,
      token: this.explicitToken ?? null,
      source: this.explicitUrl ? "explicit" : "default",
      runtimeFile: this.runtimeFile
    };
  }

  /**
   * Resolves the current IPC target, reloading runtime discovery file on each call
   * when BEACON_IPC_URL is not explicitly pinned.
   */
  async resolveTarget() {
    if (this.explicitUrl) {
      let token = this.explicitToken;
      if (!token && this.runtimeFile) {
        const runtime = await this.readRuntimeFileSafe();
        if (runtime && runtime.authEnabled !== false && runtime.token) {
          token = runtime.token;
        }
      }
      this.lastTarget = {
        url: stripTrailingSlash(this.explicitUrl),
        token: token ?? null,
        source: "explicit",
        runtimeFile: this.runtimeFile
      };
      return this.lastTarget;
    }

    if (this.runtimeFile) {
      const runtime = await this.readRuntimeFileSafe();
      if (runtime && runtime.port) {
        const host = normalizeHostForClient(runtime.host || "127.0.0.1");
        const url = `http://${host}:${runtime.port}`;
        const token = runtime.authEnabled === false ? null : normalizeNonEmpty(runtime.token);
        this.lastTarget = {
          url,
          token: token ?? this.explicitToken ?? null,
          source: "runtime_file",
          runtimeFile: this.runtimeFile
        };
        return this.lastTarget;
      }
      if (!this.fallbackToDefaultUrl) {
        this.lastTarget = {
          url: null,
          token: this.explicitToken ?? null,
          source: "runtime_file_missing",
          runtimeFile: this.runtimeFile
        };
        return this.lastTarget;
      }
    }

    this.lastTarget = {
      url: this.defaultUrl,
      token: this.explicitToken ?? null,
      source: "default",
      runtimeFile: this.runtimeFile
    };
    return this.lastTarget;
  }

  async readRuntimeFileSafe() {
    if (!this.runtimeFile) {
      return null;
    }
    try {
      const raw = await fs.readFile(this.runtimeFile, "utf8");
      const parsed = JSON.parse(raw);
      if (parsed && typeof parsed === "object") {
        return parsed;
      }
      return null;
    } catch {
      return null;
    }
  }

  getConnectionMetadata(target = this.lastTarget) {
    return {
      ipcUrl: target?.url ?? (this.fallbackToDefaultUrl ? this.defaultUrl : null),
      targetSource: target?.source ?? (this.fallbackToDefaultUrl ? "default" : "runtime_file_missing"),
      runtimeFile: target?.runtimeFile ?? null,
      authConfigured: Boolean(target?.token)
    };
  }

  /**
   * Calls GET /health on the Minecraft mod IPC server.
   */
  async getHealth(callOptions = {}) {
    const startedAt = Date.now();
    const httpTimeoutMs = typeof callOptions.httpTimeoutMs === "number" && Number.isFinite(callOptions.httpTimeoutMs) && callOptions.httpTimeoutMs > 0
      ? callOptions.httpTimeoutMs
      : computeHttpTimeoutMs(this.defaultBridgeTimeoutMs, callOptions.rpcTimeoutMs);
    const { data, target } = await this.executeWithRuntimeReload("GET", "/health", null, httpTimeoutMs);
    const latencyMs = Date.now() - startedAt;
    return {
      health: data,
      meta: {
        ...this.getConnectionMetadata(target),
        latencyMs
      }
    };
  }

  /**
   * Calls POST /rpc on the Minecraft mod IPC server.
   */
  async callRpc(method, params = {}, callOptions = {}) {
    const explicitRpcTimeout =
      typeof callOptions.rpcTimeoutMs === "number" && Number.isFinite(callOptions.rpcTimeoutMs) && callOptions.rpcTimeoutMs > 0
        ? callOptions.rpcTimeoutMs
        : (typeof params?.timeoutMs === "number" && Number.isFinite(params.timeoutMs) && params.timeoutMs > 0
          ? params.timeoutMs
          : undefined);

    const httpTimeoutMs = computeHttpTimeoutMs(this.defaultBridgeTimeoutMs, explicitRpcTimeout);
    const payloadTimeoutMs = explicitRpcTimeout ?? Math.max(1000, Math.min(10000, this.defaultBridgeTimeoutMs - 2000));

    const requestBody = {
      id: crypto.randomUUID(),
      method,
      params: params ?? {},
      timeoutMs: payloadTimeoutMs
    };

    const { data } = await this.executeWithRuntimeReload("POST", "/rpc", requestBody, httpTimeoutMs);

    if (!data || typeof data !== "object") {
      throw new IpcRpcError("EXECUTION_ERROR", `Invalid JSON-RPC envelope received for ${method}`);
    }

    if (data.ok === false) {
      const err = data.error ?? {};
      throw new IpcRpcError(
        err.code || "EXECUTION_ERROR",
        err.message || `RPC method '${method}' failed`,
        err.details
      );
    }

    if (!("result" in data) && data.ok !== true) {
      throw new IpcRpcError("EXECUTION_ERROR", `Malformed RPC response for '${method}'`);
    }

    return data.result ?? {};
  }

  async executeWithRuntimeReload(httpMethod, routePath, bodyObj, httpTimeoutMs) {
    let target = await this.resolveTarget();
    if (!target.url) {
      throw new IpcRpcError(
        "BRIDGE_MOD_UNREACHABLE",
        `Beacon runtime discovery file not found or invalid at ${this.runtimeFile}`,
        { runtimeFile: this.runtimeFile, causeCode: "RUNTIME_FILE_MISSING" }
      );
    }
    try {
      const data = await this.sendHttpRequest(target, httpMethod, routePath, bodyObj, httpTimeoutMs);
      return { data, target };
    } catch (err) {
      const canReloadRetry =
        this.runtimeFile &&
        !this.explicitUrl &&
        err instanceof IpcRpcError &&
        (err.code === "BRIDGE_MOD_UNREACHABLE" || err.code === "UNAUTHORIZED");

      if (!canReloadRetry) {
        throw err;
      }

      const reloaded = await this.resolveTarget();
      if (!reloaded.url || (reloaded.url === target.url && reloaded.token === target.token)) {
        throw err;
      }
      const data = await this.sendHttpRequest(reloaded, httpMethod, routePath, bodyObj, httpTimeoutMs);
      return { data, target: reloaded };
    }
  }

  sendHttpRequest(target, httpMethod, routePath, bodyObj, httpTimeoutMs) {
    return new Promise((resolve, reject) => {
      let parsedUrl;
      try {
        parsedUrl = new URL(routePath, target.url);
      } catch (err) {
        reject(new IpcRpcError("INVALID_PARAMS", `Invalid IPC URL '${target.url}': ${err.message}`));
        return;
      }

      const transport = parsedUrl.protocol === "https:" ? https : http;
      const bodyStr = bodyObj !== null ? JSON.stringify(bodyObj) : null;

      const headers = {
        Accept: "application/json"
      };
      if (target.token) {
        headers.Authorization = `Bearer ${target.token}`;
      }
      if (bodyStr !== null) {
        headers["Content-Type"] = "application/json; charset=utf-8";
        headers["Content-Length"] = String(Buffer.byteLength(bodyStr, "utf8"));
      }

      let settled = false;
      let timedOut = false;

      const finishReject = (error) => {
        if (!settled) {
          settled = true;
          clearTimeout(timer);
          reject(error);
        }
      };

      const finishResolve = (value) => {
        if (!settled) {
          settled = true;
          clearTimeout(timer);
          resolve(value);
        }
      };

      const req = transport.request(
        parsedUrl,
        {
          method: httpMethod,
          headers
        },
        (res) => {
          const chunks = [];
          res.on("data", (chunk) => chunks.push(chunk));
          res.on("end", () => {
            if (timedOut || settled) {
              return;
            }
            const rawText = Buffer.concat(chunks).toString("utf8");
            const status = res.statusCode ?? 0;

            let parsed = null;
            if (rawText.length > 0) {
              try {
                parsed = JSON.parse(rawText);
              } catch {
                parsed = null;
              }
            }

            if (status === 401) {
              const errObj = parsed?.error ?? {};
              finishReject(
                new IpcRpcError(
                  errObj.code || "UNAUTHORIZED",
                  errObj.message || "IPC authentication failed (HTTP 401)",
                  errObj.details,
                  401
                )
              );
              return;
            }

            if (status === 400) {
              const errObj = parsed?.error ?? {};
              finishReject(
                new IpcRpcError(
                  errObj.code || "INVALID_PARAMS",
                  errObj.message || "Bad IPC request (HTTP 400)",
                  errObj.details,
                  400
                )
              );
              return;
            }

            if (status < 200 || status >= 300) {
              const errObj = parsed?.error ?? {};
              finishReject(
                new IpcRpcError(
                  errObj.code || "EXECUTION_ERROR",
                  errObj.message || `Unexpected IPC HTTP status ${status}`,
                  errObj.details,
                  status
                )
              );
              return;
            }

            if (parsed === null) {
              finishReject(
                new IpcRpcError(
                  "EXECUTION_ERROR",
                  `IPC returned non-JSON response (HTTP ${status})`,
                  { bodyPreview: rawText.slice(0, 200) },
                  status
                )
              );
              return;
            }

            finishResolve(parsed);
          });
        }
      );

      const timer = setTimeout(() => {
        timedOut = true;
        req.destroy();
        finishReject(
          new IpcRpcError(
            "BRIDGE_TIMEOUT",
            `IPC request ${httpMethod} ${routePath} timed out after ${httpTimeoutMs}ms`,
            { url: target.url, route: routePath, timeoutMs: httpTimeoutMs }
          )
        );
      }, httpTimeoutMs);
      timer.unref?.();

      req.on("error", (err) => {
        if (timedOut) {
          return;
        }
        const code = err?.code;
        if (code === "ETIMEDOUT") {
          finishReject(
            new IpcRpcError(
              "BRIDGE_TIMEOUT",
              `IPC request ${httpMethod} ${routePath} timed out: ${err.message}`,
              { url: target.url, route: routePath, timeoutMs: httpTimeoutMs }
            )
          );
          return;
        }
        if (NETWORK_ERROR_CODES.has(code) || !code) {
          finishReject(
            new IpcRpcError(
              "BRIDGE_MOD_UNREACHABLE",
              `Cannot reach Beacon Minecraft mod IPC at ${target.url} (${code || err.message})`,
              { url: target.url, causeCode: code || "NETWORK_ERROR" }
            )
          );
          return;
        }
        finishReject(
          new IpcRpcError(
            "BRIDGE_MOD_UNREACHABLE",
            `IPC connection error at ${target.url}: ${err.message}`,
            { url: target.url, causeCode: code }
          )
        );
      });

      if (bodyStr !== null) {
        req.write(bodyStr);
      }
      req.end();
    });
  }
}

export function computeHttpTimeoutMs(defaultBridgeTimeoutMs, rpcTimeoutMs) {
  if (typeof rpcTimeoutMs === "number" && Number.isFinite(rpcTimeoutMs) && rpcTimeoutMs > 0) {
    return Math.max(defaultBridgeTimeoutMs, rpcTimeoutMs + 2000);
  }
  return defaultBridgeTimeoutMs;
}

function normalizeNonEmpty(value) {
  if (typeof value !== "string") {
    return null;
  }
  const trimmed = value.trim();
  return trimmed.length > 0 ? trimmed : null;
}

function stripTrailingSlash(url) {
  return url.endsWith("/") ? url.slice(0, -1) : url;
}

function normalizeHostForClient(host) {
  if (!host || host === "0.0.0.0" || host === "::") {
    return "127.0.0.1";
  }
  return host;
}
