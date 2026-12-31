#!/usr/bin/env node

/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

import fs from "node:fs";
import http from "node:http";
import path from "node:path";
import crypto from "node:crypto";
import { fileURLToPath } from "node:url";
import { IpcRpcError, computeHttpTimeoutMs } from "./ipc-client.mjs";
import { createSingleInstanceManager } from "./instance-manager.mjs";
import { McpStdioServer } from "./mcp-server.mjs";
import { createToolRegistry } from "./tools.mjs";
import { createResourceRegistry } from "./resources.mjs";

const MAX_BODY_BYTES = 16 * 1024 * 1024;
const MAX_BATCH_SIZE = 20;
const MAX_PTC_PER_BEACON = 2;
const MAX_PTC_GLOBAL = 8;
const POLL_TIMEOUT_MS = 25_000;
const PAIR_CODE_TTL_MS = 5 * 60_000;
const AUTH_CODE_TTL_MS = 60_000;
const ACCESS_TOKEN_TTL_SEC = 30 * 24 * 3600;
const REFRESH_TOKEN_TTL_SEC = 90 * 24 * 3600;
const BEACON_IDLE_TTL_MS = 30 * 60_000;
const MAX_QUEUE_LEN = 64;
const MAX_CLIENTS = 5_000;
const PAIR_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";

/**
 * Standalone zero-dependency Beacon relay server.
 * Assumed to run behind an HTTPS reverse proxy (e.g. nginx/Caddy).
 */
export function startRelayServer({ configPath, log = (msg) => process.stderr.write(`[beacon-relay] ${msg}\n`) } = {}) {
  const resolvedConfigPath = path.resolve(
    configPath || process.env.BEACON_RELAY_CONFIG || path.join(process.cwd(), "relay.json")
  );

  let config = ensureAndLoadConfig(resolvedConfigPath, log);
  let configSig = readFileSig(resolvedConfigPath);
  if (!config.publicUrl) {
    log("Note: publicUrl is empty in relay.json; deriving https:// URL from Host header (recommended to set publicUrl explicitly)");
  }

  const beacons = new Map();
  const clients = new Map();
  const authCodes = new Map();
  const accessTokens = new Map();
  const refreshTokens = new Map();
  const rateLimits = new Map();
  const resourceRegistry = createResourceRegistry();
  let globalActivePtc = 0;

  const server = http.createServer(handleHttp);

  function maybeReloadConfig() {
    const nextSig = readFileSig(resolvedConfigPath);
    if (!nextSig || nextSig === configSig) {
      return;
    }
    try {
      const next = parseConfigText(fs.readFileSync(resolvedConfigPath, "utf8"));
      configSig = nextSig;
      const tokenChanged = next.serverToken !== config.serverToken;
      const bindChanged = next.host !== config.host || next.port !== config.port;
      config = next;
      if (tokenChanged) {
        for (const id of Array.from(beacons.keys())) {
          removeBeacon(id, 401);
        }
        log("Config reloaded: serverToken changed, cleared active Beacon sessions");
      } else {
        log("Config reloaded");
      }
      if (bindChanged) {
        log("host/port change in relay.json requires server restart");
      }
    } catch (err) {
      log(`Config reload ignored (invalid JSON/file): ${err.message}`);
    }
  }

  function getSkillsDir() {
    return config.skillsDir ? path.resolve(path.dirname(resolvedConfigPath), config.skillsDir) : undefined;
  }

  function getPublicUrl(req) {
    if (config.publicUrl) {
      return config.publicUrl;
    }
    const rawHost = String(req.headers.host || `127.0.0.1:${server.address()?.port || config.port}`);
    const safeHost = /^[a-zA-Z0-9.\-:\[\]]+$/.test(rawHost) ? rawHost : `127.0.0.1:${config.port}`;
    return `https://${safeHost}`;
  }

  function sweepExpired() {
    const now = Date.now();
    for (const [code, entry] of authCodes) {
      if (entry.expiresAt <= now) {
        authCodes.delete(code);
      }
    }
    for (const [token, entry] of accessTokens) {
      if (entry.expiresAt <= now) {
        accessTokens.delete(token);
      }
    }
    for (const [token, entry] of refreshTokens) {
      if (entry.expiresAt <= now) {
        refreshTokens.delete(token);
      }
    }
    for (const [key, entry] of rateLimits) {
      if (entry.resetAt <= now) {
        rateLimits.delete(key);
      }
    }
    for (const [id, session] of beacons) {
      if (now - session.lastSeenMs > BEACON_IDLE_TTL_MS) {
        removeBeacon(id, 401);
      }
    }
    evictUnusedClients(now - 3600_000);
  }

  function evictUnusedClients(olderThanSecMs = Infinity, stopAfterOne = false) {
    const activeClientIds = new Set();
    for (const entry of accessTokens.values()) activeClientIds.add(entry.clientId);
    for (const entry of refreshTokens.values()) activeClientIds.add(entry.clientId);
    for (const entry of authCodes.values()) activeClientIds.add(entry.clientId);
    let removed = 0;
    for (const [clientId, client] of clients) {
      if (activeClientIds.has(clientId)) continue;
      if (client.createdAt * 1000 > olderThanSecMs) continue;
      clients.delete(clientId);
      removed++;
      if (stopAfterOne) break;
    }
    return removed;
  }

  const sweepTimer = setInterval(sweepExpired, 60_000);
  sweepTimer.unref?.();

  function revokeBeaconTokens(beaconId) {
    let revoked = 0;
    for (const [token, entry] of accessTokens) {
      if (entry.beaconId === beaconId) {
        accessTokens.delete(token);
        revoked++;
      }
    }
    for (const [token, entry] of refreshTokens) {
      if (entry.beaconId === beaconId) {
        refreshTokens.delete(token);
      }
    }
    for (const [code, entry] of authCodes) {
      if (entry.beaconId === beaconId) {
        authCodes.delete(code);
      }
    }
    return revoked;
  }

  function resetSessionMcp(session) {
    session.authEpoch++;
    session.queue.length = 0;
    for (const entry of session.pending.values()) {
      clearTimeout(entry.timer);
      entry.reject(new IpcRpcError("UNAUTHORIZED", "MCP token revoked"));
    }
    session.pending.clear();
    const ipcClient = createRelayIpcClient(session, session.authEpoch);
    const instanceManager = createSingleInstanceManager(ipcClient, {
      instanceId: session.id,
      displayName: session.name
    });
    const toolRegistry = createToolRegistry({
      remote: true,
      skillsDir: getSkillsDir,
      allowPtc: () => config.allowRemotePtc
    });
    session.mcpServer = new McpStdioServer({ instanceManager, toolRegistry, resourceRegistry });
  }

  function removeBeacon(beaconId, pollStatus = 204) {
    const session = beacons.get(beaconId);
    if (!session) {
      return;
    }
    beacons.delete(beaconId);
    revokeBeaconTokens(beaconId);
    session.authEpoch++;
    if (session.pollTimer) {
      clearTimeout(session.pollTimer);
      session.pollTimer = null;
    }
    if (session.pollRes && !session.pollRes.writableEnded && !session.pollRes.destroyed) {
      session.pollRes.writeHead(pollStatus);
      session.pollRes.end();
    }
    session.pollRes = null;
    session.queue.length = 0;
    for (const entry of session.pending.values()) {
      clearTimeout(entry.timer);
      entry.reject(new IpcRpcError("BRIDGE_MOD_UNREACHABLE", "Beacon disconnected from relay"));
    }
    session.pending.clear();
  }

  function enqueueTask(session, task) {
    if (session.pollRes && !session.pollRes.writableEnded && !session.pollRes.destroyed) {
      const res = session.pollRes;
      session.pollRes = null;
      if (session.pollTimer) {
        clearTimeout(session.pollTimer);
        session.pollTimer = null;
      }
      sendJson(res, 200, task);
      return true;
    }
    if (session.queue.length >= MAX_QUEUE_LEN) {
      return false;
    }
    session.queue.push(task);
    return true;
  }

  function createRelayIpcClient(session, epoch) {
    const metaBase = () => ({
      instanceId: session.id,
      displayName: session.name,
      ipcUrl: `relay://${session.id}`,
      targetSource: "relay",
      runtimeFile: null,
      authConfigured: true
    });

    function dispatchOverRelay(httpMethod, routePath, bodyObj, httpTimeoutMs) {
      if (!beacons.has(session.id)) {
        return Promise.reject(new IpcRpcError("BRIDGE_MOD_UNREACHABLE", "Beacon is not connected to relay"));
      }
      if (session.authEpoch !== epoch) {
        return Promise.reject(new IpcRpcError("UNAUTHORIZED", "MCP token revoked"));
      }
      if (session.pending.size >= MAX_QUEUE_LEN) {
        return Promise.reject(new IpcRpcError("BRIDGE_TIMEOUT", "Beacon relay pending request limit reached"));
      }
      return new Promise((resolve, reject) => {
        const reqId = crypto.randomUUID();
        const timer = setTimeout(() => {
          session.pending.delete(reqId);
          reject(new IpcRpcError("BRIDGE_TIMEOUT", `Relay request ${httpMethod} ${routePath} timed out after ${httpTimeoutMs}ms`));
        }, httpTimeoutMs);
        timer.unref?.();

        const queued = enqueueTask(session, {
          kind: "request",
          reqId,
          method: httpMethod,
          path: routePath,
          body: bodyObj
        });
        if (!queued) {
          clearTimeout(timer);
          reject(new IpcRpcError("BRIDGE_TIMEOUT", "Beacon relay request queue is full"));
          return;
        }
        session.pending.set(reqId, { resolve, reject, timer });
      });
    }

    function unwrapHttp(reply) {
      const status = Number(reply?.status ?? 0);
      const parsed = reply?.body ?? null;
      if (!Number.isFinite(status) || status < 200 || status >= 300) {
        const err = parsed?.error ?? {};
        throw new IpcRpcError(err.code || "EXECUTION_ERROR", err.message || `Unexpected relay IPC status ${status}`, err.details, status);
      }
      if (!parsed || typeof parsed !== "object") {
        throw new IpcRpcError("EXECUTION_ERROR", "Beacon returned invalid JSON response over relay");
      }
      return parsed;
    }

    return {
      async resolveTarget() {
        return { url: `relay://${session.id}`, token: null, source: "relay", runtimeFile: null };
      },
      getConnectionMetadata() {
        return metaBase();
      },
      async getHealth(callOptions = {}) {
        const startedAt = Date.now();
        const timeoutMs = computeHttpTimeoutMs(15_000, callOptions.rpcTimeoutMs);
        const reply = await dispatchOverRelay("GET", "/health", null, timeoutMs);
        return {
          health: unwrapHttp(reply),
          meta: { ...metaBase(), latencyMs: Date.now() - startedAt }
        };
      },
      async callRpc(method, params = {}, callOptions = {}) {
        const explicitTimeout =
          typeof callOptions.rpcTimeoutMs === "number" && Number.isFinite(callOptions.rpcTimeoutMs) && callOptions.rpcTimeoutMs > 0
            ? callOptions.rpcTimeoutMs
            : (typeof params?.timeoutMs === "number" && Number.isFinite(params.timeoutMs) && params.timeoutMs > 0
              ? params.timeoutMs
              : undefined);
        const httpTimeoutMs = computeHttpTimeoutMs(15_000, explicitTimeout);
        const payloadTimeoutMs = explicitTimeout ?? 10_000;
        const reply = await dispatchOverRelay(
          "POST",
          "/rpc",
          { id: crypto.randomUUID(), method, params: params ?? {}, timeoutMs: payloadTimeoutMs },
          httpTimeoutMs
        );
        const data = unwrapHttp(reply);
        if (data.ok === false) {
          const err = data.error ?? {};
          throw new IpcRpcError(err.code || "EXECUTION_ERROR", err.message || `RPC method '${method}' failed`, err.details);
        }
        if (!("result" in data) && data.ok !== true) {
          throw new IpcRpcError("EXECUTION_ERROR", `Malformed RPC response for '${method}'`);
        }
        return data.result ?? {};
      }
    };
  }

  async function dispatchMcpItem(session, item) {
    const isPtcCall =
      item &&
      typeof item === "object" &&
      item.method === "tools/call" &&
      (item.params?.name === "beacon_run" || item.params?.name === "beacon_eval");
    if (!isPtcCall) {
      return await session.mcpServer.handleSingleRequest(item);
    }
    if (session.activePtc >= MAX_PTC_PER_BEACON || globalActivePtc >= MAX_PTC_GLOBAL) {
      return {
        jsonrpc: "2.0",
        id: Object.prototype.hasOwnProperty.call(item, "id") ? item.id : null,
        error: { code: -32000, message: "Too many concurrent script executions" }
      };
    }
    session.activePtc++;
    globalActivePtc++;
    try {
      return await session.mcpServer.handleSingleRequest(item);
    } finally {
      session.activePtc--;
      globalActivePtc--;
    }
  }

  function assignNewPairCode(session) {
    let code = "";
    for (let attempt = 0; attempt < 8; attempt++) {
      const candidate = generatePairCode();
      const normalized = normalizePairCode(candidate);
      let taken = false;
      for (const other of beacons.values()) {
        if (other.id !== session.id && other.pairExpiresAt > Date.now() && normalizePairCode(other.pairCode) === normalized) {
          taken = true;
          break;
        }
      }
      if (!taken) {
        code = candidate;
        break;
      }
    }
    session.pairCode = code || generatePairCode();
    session.pairExpiresAt = Date.now() + PAIR_CODE_TTL_MS;
    return { pairCode: session.pairCode, expiresAt: session.pairExpiresAt };
  }

  function authenticateBeaconSession(req, beaconId) {
    if (!beaconId) {
      return null;
    }
    const session = beacons.get(beaconId);
    if (!session) {
      return null;
    }
    const token = readBearerToken(req);
    if (!timingSafeEqualStr(token, session.secret)) {
      return null;
    }
    session.lastSeenMs = Date.now();
    return session;
  }

  function issueTokens(beaconId, clientId) {
    const accessToken = crypto.randomBytes(32).toString("base64url");
    const refreshToken = crypto.randomBytes(32).toString("base64url");
    const now = Date.now();
    accessTokens.set(accessToken, {
      beaconId,
      clientId,
      createdAt: now,
      expiresAt: now + ACCESS_TOKEN_TTL_SEC * 1000
    });
    refreshTokens.set(refreshToken, {
      beaconId,
      clientId,
      accessToken,
      createdAt: now,
      expiresAt: now + REFRESH_TOKEN_TTL_SEC * 1000
    });
    return {
      access_token: accessToken,
      token_type: "Bearer",
      expires_in: ACCESS_TOKEN_TTL_SEC,
      refresh_token: refreshToken
    };
  }

  async function handleHttp(req, res) {
    let pathname = "/";
    try {
      maybeReloadConfig();
      let url;
      try {
        url = new URL(req.url || "/", "http://localhost");
      } catch {
        sendJson(res, 400, { error: "bad_request" });
        return;
      }
      pathname = url.pathname;
      const method = (req.method || "GET").toUpperCase();

      // Minimal CORS preflight for browser MCP clients on OAuth/MCP endpoints
      if (method === "OPTIONS" && !pathname.startsWith("/beacon/")) {
        res.writeHead(204, corsHeaders());
        res.end();
        return;
      }

      if (pathname === "/" && method === "GET") {
        const publicUrl = getPublicUrl(req);
        sendHtml(
          res,
          200,
          `<!doctype html><meta charset="utf-8"><title>Beacon Relay</title>` +
          `<h1>Beacon Relay</h1><p>MCP: <code>${escapeHtml(publicUrl)}/mcp</code></p>` +
          `<p>Connected Beacons: ${beacons.size}</p>`
        );
        return;
      }

      // ---- OAuth Discovery & Dynamic Client Registration ----
      if (
        method === "GET" &&
        (pathname === "/.well-known/oauth-protected-resource" ||
          pathname === "/.well-known/oauth-protected-resource/mcp")
      ) {
        const publicUrl = getPublicUrl(req);
        sendJson(res, 200, {
          resource: `${publicUrl}/mcp`,
          authorization_servers: [publicUrl],
          bearer_methods_supported: ["header"]
        }, true);
        return;
      }

      if (
        method === "GET" &&
        (pathname === "/.well-known/oauth-authorization-server" ||
          pathname === "/.well-known/oauth-authorization-server/mcp")
      ) {
        const publicUrl = getPublicUrl(req);
        sendJson(res, 200, {
          issuer: publicUrl,
          authorization_endpoint: `${publicUrl}/authorize`,
          token_endpoint: `${publicUrl}/token`,
          registration_endpoint: `${publicUrl}/register`,
          response_types_supported: ["code"],
          grant_types_supported: ["authorization_code", "refresh_token"],
          code_challenge_methods_supported: ["S256"],
          token_endpoint_auth_methods_supported: ["none"]
        }, true);
        return;
      }

      if (pathname === "/register" && method === "POST") {
        const regKey = `reg:${getClientIp(req)}`;
        if (isRateLimited(regKey, 30) || isRateLimited("reg:global", 120)) {
          sendJson(res, 429, { error: "slow_down", error_description: "Too many registrations" }, true);
          return;
        }
        recordRateHit(regKey);
        recordRateHit("reg:global");
        const body = await readJsonBody(req, 64 * 1024);
        const rawUris = Array.isArray(body?.redirect_uris) ? body.redirect_uris : [];
        if (rawUris.length === 0 || !rawUris.every(isAllowedRedirectUri)) {
          sendJson(res, 400, { error: "invalid_redirect_uri", error_description: "All redirect_uris must be valid https (or loopback http) URLs without fragments" }, true);
          return;
        }
        if (clients.size >= MAX_CLIENTS) {
          evictUnusedClients(Infinity, true);
        }
        if (clients.size >= MAX_CLIENTS) {
          sendJson(res, 503, { error: "temporarily_unavailable", error_description: "Client registry is full" }, true);
          return;
        }
        const redirectUris = [...rawUris];
        const clientId = crypto.randomUUID();
        const clientName = sanitizeDisplayName(body?.client_name, 120);
        const issuedAt = Math.floor(Date.now() / 1000);
        clients.set(clientId, { clientId, redirectUris, clientName, createdAt: issuedAt });
        sendJson(res, 201, {
          client_id: clientId,
          client_id_issued_at: issuedAt,
          redirect_uris: redirectUris,
          grant_types: ["authorization_code", "refresh_token"],
          response_types: ["code"],
          token_endpoint_auth_method: "none",
          ...(clientName ? { client_name: clientName } : {})
        }, true);
        return;
      }

      if (pathname === "/authorize" && method === "GET") {
        const params = {
          client_id: url.searchParams.get("client_id") || "",
          redirect_uri: url.searchParams.get("redirect_uri") || "",
          state: url.searchParams.get("state") || "",
          code_challenge: url.searchParams.get("code_challenge") || "",
          code_challenge_method: url.searchParams.get("code_challenge_method") || "",
          response_type: url.searchParams.get("response_type") || "code",
          scope: url.searchParams.get("scope") || ""
        };
        const validation = validateAuthorizeParams(params);
        if (validation.error) {
          sendHtml(res, 400, renderSimpleError(validation.error));
          return;
        }
        sendHtml(res, 200, renderAuthorizeForm(params, validation.client.clientName, ""));
        return;
      }

      if (pathname === "/authorize" && method === "POST") {
        const raw = await readBodyString(req, 16 * 1024);
        const form = new URLSearchParams(raw);
        const params = {
          client_id: form.get("client_id") || "",
          redirect_uri: form.get("redirect_uri") || "",
          state: form.get("state") || "",
          code_challenge: form.get("code_challenge") || "",
          code_challenge_method: form.get("code_challenge_method") || "",
          response_type: form.get("response_type") || "code",
          scope: form.get("scope") || ""
        };
        const validation = validateAuthorizeParams(params);
        if (validation.error) {
          sendHtml(res, 400, renderSimpleError(validation.error));
          return;
        }

        const authKey = `auth:${getClientIp(req)}`;
        if (isRateLimited(authKey, 15)) {
          sendHtml(res, 429, renderAuthorizeForm(params, validation.client.clientName, "Too many attempts. Wait a minute."));
          return;
        }

        const entered = normalizePairCode(form.get("code") || "");
        const now = Date.now();
        let matched = null;
        if (entered.length > 0) {
          for (const session of beacons.values()) {
            if (session.pairCode && session.pairExpiresAt > now && timingSafeEqualStr(normalizePairCode(session.pairCode), entered)) {
              matched = session;
              break;
            }
          }
        }
        if (!matched) {
          recordRateHit(authKey);
          sendHtml(res, 400, renderAuthorizeForm(params, validation.client.clientName, "Invalid or expired pairing code."));
          return;
        }

        // Single-use pairing code consumed immediately
        matched.pairCode = "";
        matched.pairExpiresAt = 0;
        enqueueTask(matched, {
          kind: "paired",
          clientName: validation.client.clientName || "MCP Client",
          at: now
        });

        const code = crypto.randomBytes(24).toString("base64url");
        authCodes.set(code, {
          beaconId: matched.id,
          clientId: params.client_id,
          redirectUri: params.redirect_uri,
          codeChallenge: params.code_challenge,
          expiresAt: now + AUTH_CODE_TTL_MS
        });

        const redirect = new URL(params.redirect_uri);
        redirect.searchParams.set("code", code);
        if (params.state) {
          redirect.searchParams.set("state", params.state);
        }
        res.writeHead(302, { Location: redirect.toString(), "Cache-Control": "no-store" });
        res.end();
        return;
      }

      if (pathname === "/token" && method === "POST") {
        const contentType = String(req.headers["content-type"] || "").toLowerCase();
        let body;
        if (contentType.includes("application/json")) {
          body = await readJsonBody(req, 32 * 1024);
        } else {
          const raw = await readBodyString(req, 32 * 1024);
          body = Object.fromEntries(new URLSearchParams(raw));
        }

        const grantType = body?.grant_type || "";
        if (grantType === "authorization_code") {
          const code = String(body.code || "");
          const entry = authCodes.get(code);
          authCodes.delete(code);
          if (!entry || entry.expiresAt <= Date.now()) {
            sendJson(res, 400, { error: "invalid_grant", error_description: "Authorization code is invalid or expired" }, true);
            return;
          }
          if (String(body.client_id || "") !== entry.clientId) {
            sendJson(res, 400, { error: "invalid_grant", error_description: "client_id mismatch" }, true);
            return;
          }
          if (String(body.redirect_uri || "") !== entry.redirectUri) {
            sendJson(res, 400, { error: "invalid_grant", error_description: "redirect_uri mismatch" }, true);
            return;
          }
          const verifier = String(body.code_verifier || "");
          const computed = crypto.createHash("sha256").update(verifier).digest("base64url");
          if (!verifier || !timingSafeEqualStr(computed, entry.codeChallenge)) {
            sendJson(res, 400, { error: "invalid_grant", error_description: "PKCE code_verifier mismatch" }, true);
            return;
          }
          if (!beacons.has(entry.beaconId)) {
            sendJson(res, 400, { error: "invalid_grant", error_description: "Paired Beacon is offline" }, true);
            return;
          }
          sendJson(res, 200, issueTokens(entry.beaconId, entry.clientId), true);
          return;
        }

        if (grantType === "refresh_token") {
          const oldRefresh = String(body.refresh_token || "");
          const entry = refreshTokens.get(oldRefresh);
          if (!entry || entry.expiresAt <= Date.now()) {
            if (entry) refreshTokens.delete(oldRefresh);
            sendJson(res, 400, { error: "invalid_grant", error_description: "Invalid or expired refresh_token" }, true);
            return;
          }
          if (body.client_id && String(body.client_id) !== entry.clientId) {
            sendJson(res, 400, { error: "invalid_grant", error_description: "client_id mismatch" }, true);
            return;
          }
          refreshTokens.delete(oldRefresh);
          if (entry.accessToken) {
            accessTokens.delete(entry.accessToken);
          }
          if (!beacons.has(entry.beaconId)) {
            sendJson(res, 400, { error: "invalid_grant", error_description: "Paired Beacon is offline" }, true);
            return;
          }
          sendJson(res, 200, issueTokens(entry.beaconId, entry.clientId), true);
          return;
        }

        sendJson(res, 400, { error: "unsupported_grant_type" }, true);
        return;
      }

      // ---- Remote MCP Streamable HTTP ----
      if (pathname === "/mcp") {
        if (method === "GET") {
          res.writeHead(405, { Allow: "POST, DELETE, OPTIONS", ...corsHeaders() });
          res.end();
          return;
        }
        if (method === "DELETE") {
          res.writeHead(204, corsHeaders());
          res.end();
          return;
        }
        if (method !== "POST") {
          res.writeHead(405, { Allow: "POST, DELETE, OPTIONS", ...corsHeaders() });
          res.end();
          return;
        }

        const token = readBearerToken(req);
        const tokenEntry = token ? accessTokens.get(token) : null;
        const session = tokenEntry && tokenEntry.expiresAt > Date.now() ? beacons.get(tokenEntry.beaconId) : null;
        if (!tokenEntry || !session) {
          if (tokenEntry) {
            accessTokens.delete(token);
          }
          const publicUrl = getPublicUrl(req);
          res.writeHead(401, {
            "Content-Type": "application/json; charset=utf-8",
            "WWW-Authenticate": `Bearer resource_metadata="${publicUrl}/.well-known/oauth-protected-resource"`,
            "Cache-Control": "no-store",
            ...corsHeaders()
          });
          res.end(JSON.stringify({ error: "unauthorized" }));
          return;
        }

        const epoch = session.authEpoch;
        let parsed;
        try {
          parsed = await readJsonBody(req, MAX_BODY_BYTES);
        } catch (err) {
          if (err.httpStatus === 413) {
            res.once("finish", () => req.destroy());
            sendJson(res, 413, { error: err.message }, true, true);
            return;
          }
          sendJson(res, 200, { jsonrpc: "2.0", id: null, error: { code: -32700, message: err.message } }, true);
          return;
        }

        if (Array.isArray(parsed)) {
          if (parsed.length === 0) {
            sendJson(res, 200, { jsonrpc: "2.0", id: null, error: { code: -32600, message: "Invalid Request: empty batch" } }, true);
            return;
          }
          if (parsed.length > MAX_BATCH_SIZE) {
            sendJson(res, 200, { jsonrpc: "2.0", id: null, error: { code: -32600, message: `Batch exceeds limit of ${MAX_BATCH_SIZE}` } }, true);
            return;
          }
          const responses = (await Promise.all(parsed.map((item) => dispatchMcpItem(session, item))))
            .filter((r) => r !== null);
          if (session.authEpoch !== epoch || !accessTokens.has(token)) {
            sendJson(res, 401, { error: "unauthorized" }, true);
            return;
          }
          if (responses.length === 0) {
            res.writeHead(202, corsHeaders());
            res.end();
            return;
          }
          sendJson(res, 200, responses, true);
          return;
        }

        const response = await dispatchMcpItem(session, parsed);
        if (session.authEpoch !== epoch || !accessTokens.has(token)) {
          sendJson(res, 401, { error: "unauthorized" }, true);
          return;
        }
        if (response === null) {
          res.writeHead(202, corsHeaders());
          res.end();
          return;
        }
        sendJson(res, 200, response, true);
        return;
      }

      // ---- Beacon Client Registration & Long-Poll Bridge ----
      if (pathname === "/beacon/register" && method === "POST") {
        const bearer = readBearerToken(req);
        if (!config.serverToken || !timingSafeEqualStr(bearer, config.serverToken)) {
          sendJson(res, 401, { error: "unauthorized", message: "Invalid relay server token" });
          return;
        }
        const body = await readJsonBody(req, 64 * 1024);
        const beaconId = crypto.randomUUID();
        const sessionSecret = crypto.randomBytes(32).toString("hex");
        const session = {
          id: beaconId,
          secret: sessionSecret,
          name: sanitizeDisplayName(body?.name, 64) || "Beacon",
          minecraftVersion: typeof body?.minecraftVersion === "string" ? body.minecraftVersion.slice(0, 32) : "",
          modVersion: typeof body?.modVersion === "string" ? body.modVersion.slice(0, 32) : "",
          pairCode: "",
          pairExpiresAt: 0,
          lastSeenMs: Date.now(),
          authEpoch: 0,
          activePtc: 0,
          queue: [],
          pending: new Map(),
          pollRes: null,
          pollTimer: null,
          mcpServer: null
        };
        resetSessionMcp(session);
        beacons.set(beaconId, session);
        const pair = assignNewPairCode(session);
        sendJson(res, 200, {
          beaconId,
          sessionSecret,
          pairCode: pair.pairCode,
          pairExpiresAt: pair.expiresAt
        });
        return;
      }

      if (pathname === "/beacon/poll" && method === "GET") {
        const session = authenticateBeaconSession(req, url.searchParams.get("beaconId") || "");
        if (!session) {
          sendJson(res, 401, { error: "unauthorized" });
          return;
        }
        if (session.queue.length > 0) {
          sendJson(res, 200, session.queue.shift());
          return;
        }
        if (session.pollTimer) {
          clearTimeout(session.pollTimer);
          session.pollTimer = null;
        }
        if (session.pollRes && !session.pollRes.writableEnded && !session.pollRes.destroyed) {
          session.pollRes.writeHead(204);
          session.pollRes.end();
        }
        session.pollRes = res;
        session.pollTimer = setTimeout(() => {
          if (session.pollRes === res) {
            session.pollRes = null;
            session.pollTimer = null;
            if (!res.writableEnded && !res.destroyed) {
              res.writeHead(204);
              res.end();
            }
          }
        }, POLL_TIMEOUT_MS);
        session.pollTimer.unref?.();
        res.on("close", () => {
          if (session.pollRes === res) {
            clearTimeout(session.pollTimer);
            session.pollTimer = null;
            session.pollRes = null;
          }
        });
        return;
      }

      if (pathname === "/beacon/reply" && method === "POST") {
        const session = authenticateBeaconSession(req, url.searchParams.get("beaconId") || "");
        if (!session) {
          sendJson(res, 401, { error: "unauthorized" });
          return;
        }
        const body = await readJsonBody(req, MAX_BODY_BYTES);
        const reqId = String(body?.reqId || "");
        const waiter = session.pending.get(reqId);
        if (waiter) {
          session.pending.delete(reqId);
          clearTimeout(waiter.timer);
          waiter.resolve({ status: body.status ?? 200, body: body.body ?? null });
        }
        res.writeHead(204);
        res.end();
        return;
      }

      if (pathname === "/beacon/pair" && method === "POST") {
        const session = authenticateBeaconSession(req, url.searchParams.get("beaconId") || "");
        if (!session) {
          sendJson(res, 401, { error: "unauthorized" });
          return;
        }
        sendJson(res, 200, assignNewPairCode(session));
        return;
      }

      if (pathname === "/beacon/revoke" && method === "POST") {
        const session = authenticateBeaconSession(req, url.searchParams.get("beaconId") || "");
        if (!session) {
          sendJson(res, 401, { error: "unauthorized" });
          return;
        }
        session.pairCode = "";
        session.pairExpiresAt = 0;
        const revoked = revokeBeaconTokens(session.id);
        resetSessionMcp(session);
        sendJson(res, 200, { revoked });
        return;
      }

      if (pathname === "/beacon/unregister" && method === "POST") {
        const session = authenticateBeaconSession(req, url.searchParams.get("beaconId") || "");
        if (!session) {
          sendJson(res, 401, { error: "unauthorized" });
          return;
        }
        removeBeacon(session.id, 204);
        res.writeHead(204);
        res.end();
        return;
      }

      res.writeHead(404, { "Content-Type": "text/plain; charset=utf-8" });
      res.end("Not found");
    } catch (err) {
      if (!res.headersSent && !res.writableEnded) {
        const status = err.httpStatus || 500;
        if (status === 413) {
          res.once("finish", () => req.destroy());
        }
        sendJson(res, status, { error: err.message || "Internal error" }, !pathname.startsWith("/beacon/"), status === 413);
      } else {
        res.end();
      }
    }
  }

  function validateAuthorizeParams(params) {
    if (!params.client_id || !params.redirect_uri) {
      return { error: "Missing client_id or redirect_uri." };
    }
    const client = clients.get(params.client_id);
    if (!client) {
      return { error: "Unknown client_id. Re-register via /register." };
    }
    if (!client.redirectUris.includes(params.redirect_uri)) {
      return { error: "redirect_uri is not registered for this client." };
    }
    if (params.response_type !== "code") {
      return { error: "Unsupported response_type; expected 'code'." };
    }
    if (!params.code_challenge || params.code_challenge_method !== "S256") {
      return { error: "PKCE code_challenge with code_challenge_method=S256 is required." };
    }
    return { client };
  }

  function isRateLimited(key, limit) {
    const entry = rateLimits.get(key);
    if (!entry) return false;
    if (entry.resetAt <= Date.now()) {
      rateLimits.delete(key);
      return false;
    }
    return entry.count >= limit;
  }

  function recordRateHit(key) {
    const now = Date.now();
    if (rateLimits.size >= 10_000) {
      for (const [k, v] of rateLimits) {
        if (v.resetAt <= now) {
          rateLimits.delete(k);
        }
      }
      if (rateLimits.size >= 10_000) {
        rateLimits.delete(rateLimits.keys().next().value);
      }
    }
    const entry = rateLimits.get(key);
    if (!entry || entry.resetAt <= now) {
      rateLimits.set(key, { count: 1, resetAt: now + 60_000 });
    } else {
      entry.count++;
    }
  }

  return {
    server,
    configPath: resolvedConfigPath,
    getConfig: () => ({ ...config }),
    listen() {
      return new Promise((resolve, reject) => {
        server.once("error", reject);
        server.listen(config.port, config.host, () => {
          server.off("error", reject);
          const addr = server.address();
          log(`Listening on http://${addr.address}:${addr.port} (config: ${resolvedConfigPath})`);
          resolve(addr);
        });
      });
    },
    close() {
      clearInterval(sweepTimer);
      for (const id of Array.from(beacons.keys())) {
        removeBeacon(id, 204);
      }
      return new Promise((resolve) => {
        server.close(() => resolve());
        server.closeAllConnections?.();
      });
    }
  };
}

function ensureAndLoadConfig(configPath, log) {
  if (!fs.existsSync(configPath)) {
    const defaults = {
      host: "127.0.0.1",
      port: 25581,
      publicUrl: "",
      serverToken: crypto.randomBytes(16).toString("hex"),
      skillsDir: "",
      allowRemotePtc: false
    };
    fs.mkdirSync(path.dirname(configPath), { recursive: true });
    fs.writeFileSync(configPath, `${JSON.stringify(defaults, null, 2)}\n`, { encoding: "utf8", mode: 0o600 });
    log(`Created default config at ${configPath}`);
    return normalizeConfig(defaults);
  }
  return parseConfigText(fs.readFileSync(configPath, "utf8"));
}

function parseConfigText(raw) {
  const parsed = JSON.parse(raw);
  if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
    throw new Error("Config must be a JSON object");
  }
  return normalizeConfig(parsed);
}

function normalizeConfig(obj) {
  const port = Number(obj.port);
  return {
    host: typeof obj.host === "string" && obj.host.trim() ? obj.host.trim() : "127.0.0.1",
    port: Number.isInteger(port) && port >= 0 && port <= 65535 ? port : 25581,
    publicUrl: typeof obj.publicUrl === "string" ? obj.publicUrl.trim().replace(/\/+$/, "") : "",
    serverToken: typeof obj.serverToken === "string" ? obj.serverToken.trim() : "",
    skillsDir: typeof obj.skillsDir === "string" ? obj.skillsDir.trim() : "",
    allowRemotePtc: obj.allowRemotePtc === true
  };
}

function readFileSig(filePath) {
  try {
    const st = fs.statSync(filePath, { bigint: true });
    return `${st.ino}:${st.mtimeNs}:${st.size}`;
  } catch {
    return null;
  }
}

function getClientIp(req) {
  const xff = String(req.headers["x-forwarded-for"] || "").trim();
  if (xff) {
    const parts = xff.split(",").map((s) => s.trim()).filter(Boolean);
    if (parts.length > 0) return parts[parts.length - 1];
  }
  const realIp = String(req.headers["x-real-ip"] || "").trim();
  if (realIp) return realIp;
  return req.socket.remoteAddress || "unknown";
}

function isAllowedRedirectUri(uri) {
  if (typeof uri !== "string" || !uri) return false;
  try {
    const parsed = new URL(uri);
    if (parsed.hash) return false;
    if (parsed.protocol === "https:") return true;
    return (
      parsed.protocol === "http:" &&
      (parsed.hostname === "localhost" || parsed.hostname === "127.0.0.1" || parsed.hostname === "[::1]")
    );
  } catch {
    return false;
  }
}

function sanitizeDisplayName(raw, maxLen) {
  if (typeof raw !== "string") return "";
  return raw.replace(/[\u0000-\u001f\u007f§]/g, "").trim().slice(0, maxLen);
}

function generatePairCode() {
  const bytes = crypto.randomBytes(8);
  let out = "";
  for (let i = 0; i < 8; i++) {
    out += PAIR_ALPHABET[bytes[i] % PAIR_ALPHABET.length];
  }
  return `${out.slice(0, 4)}-${out.slice(4)}`;
}

function normalizePairCode(value) {
  return String(value || "").toUpperCase().replace(/[^A-Z0-9]/g, "");
}

function readBearerToken(req) {
  const header = String(req.headers.authorization || "");
  if (!header.toLowerCase().startsWith("bearer ")) return "";
  return header.slice(7).trim();
}

function timingSafeEqualStr(a, b) {
  if (typeof a !== "string" || typeof b !== "string" || a.length === 0 || b.length === 0) {
    return false;
  }
  const ab = Buffer.from(a, "utf8");
  const bb = Buffer.from(b, "utf8");
  return ab.length === bb.length && crypto.timingSafeEqual(ab, bb);
}

function readBodyString(req, maxBytes) {
  const cl = Number(req.headers["content-length"]);
  if (Number.isFinite(cl) && cl > maxBytes) {
    const err = new Error(`Request body exceeds ${maxBytes} bytes`);
    err.httpStatus = 413;
    return Promise.reject(err);
  }
  return new Promise((resolve, reject) => {
    const chunks = [];
    let total = 0;
    let tooBig = false;
    req.on("data", (chunk) => {
      if (tooBig) return;
      total += chunk.length;
      if (total > maxBytes) {
        tooBig = true;
        chunks.length = 0;
        const err = new Error(`Request body exceeds ${maxBytes} bytes`);
        err.httpStatus = 413;
        reject(err);
        return;
      }
      chunks.push(chunk);
    });
    req.on("end", () => {
      if (!tooBig) resolve(Buffer.concat(chunks).toString("utf8"));
    });
    req.on("error", (err) => {
      if (!tooBig) reject(err);
    });
  });
}

async function readJsonBody(req, maxBytes) {
  const raw = await readBodyString(req, maxBytes);
  if (!raw.trim()) return {};
  try {
    return JSON.parse(raw);
  } catch (err) {
    const e = new Error(`Invalid JSON: ${err.message}`);
    e.httpStatus = 400;
    throw e;
  }
}

function corsHeaders() {
  return {
    "Access-Control-Allow-Origin": "*",
    "Access-Control-Allow-Headers": "Authorization, Content-Type, Mcp-Session-Id, MCP-Protocol-Version",
    "Access-Control-Expose-Headers": "WWW-Authenticate, Mcp-Session-Id",
    "Access-Control-Allow-Methods": "GET, POST, DELETE, OPTIONS"
  };
}

function sendJson(res, status, payload, withCors = false, closeConn = false) {
  const body = JSON.stringify(payload);
  res.writeHead(status, {
    "Content-Type": "application/json; charset=utf-8",
    "Cache-Control": "no-store",
    ...(closeConn ? { Connection: "close" } : {}),
    ...(withCors ? corsHeaders() : {})
  });
  res.end(body);
}

function sendHtml(res, status, html) {
  res.writeHead(status, {
    "Content-Type": "text/html; charset=utf-8",
    "Cache-Control": "no-store"
  });
  res.end(html);
}

function escapeHtml(value) {
  return String(value ?? "")
    .replaceAll("&", "&amp;")
    .replaceAll("<", "&lt;")
    .replaceAll(">", "&gt;")
    .replaceAll('"', "&quot;")
    .replaceAll("'", "&#39;");
}

function renderSimpleError(message) {
  return `<!doctype html><meta charset="utf-8"><title>Beacon Relay</title><h1>Error</h1><p>${escapeHtml(message)}</p>`;
}

function renderAuthorizeForm(params, clientName, errorMsg) {
  const hidden = Object.entries(params)
    .filter(([, v]) => v !== "")
    .map(([k, v]) => `<input type="hidden" name="${escapeHtml(k)}" value="${escapeHtml(v)}">`)
    .join("");
  const who = clientName ? `<p>Client: <strong>${escapeHtml(clientName)}</strong></p>` : "";
  const err = errorMsg ? `<p style="color:#c00">${escapeHtml(errorMsg)}</p>` : "";
  return `<!doctype html><meta charset="utf-8"><title>Authorize Beacon</title>` +
    `<h1>Authorize Beacon</h1>${who}${err}` +
    `<form method="POST" action="/authorize">${hidden}` +
    `<label>Pairing code: <input name="code" placeholder="XXXX-XXXX" autocomplete="off" autofocus required></label> ` +
    `<button type="submit">Authorize</button></form>`;
}

const isMain = (() => {
  if (!process.argv[1]) return false;
  const entry = path.resolve(process.argv[1]);
  const self = path.resolve(fileURLToPath(import.meta.url));
  return process.platform === "win32" ? entry.toLowerCase() === self.toLowerCase() : entry === self;
})();
if (isMain) {
  const args = process.argv.slice(2);
  let configPath;
  for (let i = 0; i < args.length; i++) {
    if (args[i] === "--help" || args[i] === "-h") {
      process.stderr.write("Usage: node src/relay.mjs [--config <path/to/relay.json>]\n");
      process.exit(0);
    } else if (args[i] === "--config" && i + 1 < args.length) {
      configPath = args[++i];
    } else if (args[i].startsWith("--config=")) {
      configPath = args[i].slice("--config=".length);
    }
  }
  const relay = startRelayServer({ configPath });
  relay.listen().catch((err) => {
    process.stderr.write(`[beacon-relay] Failed to start: ${err.message}\n`);
    process.exit(1);
  });
  for (const sig of ["SIGINT", "SIGTERM"]) {
    process.on(sig, () => {
      relay.close().finally(() => process.exit(0));
    });
  }
}
