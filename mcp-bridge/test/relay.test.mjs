/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

import { describe, it, afterEach } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs/promises";
import path from "node:path";
import os from "node:os";
import crypto from "node:crypto";
import { startRelayServer } from "../src/relay.mjs";

const activeRelays = [];
const activeTempDirs = [];

afterEach(async () => {
  while (activeRelays.length > 0) {
    await activeRelays.pop().close();
  }
  while (activeTempDirs.length > 0) {
    await fs.rm(activeTempDirs.pop(), { recursive: true, force: true });
  }
});

async function createTempRelay(overrides = {}) {
  const dir = await fs.mkdtemp(path.join(os.tmpdir(), "beacon-relay-test-"));
  activeTempDirs.push(dir);
  const configPath = path.join(dir, "relay.json");
  if (Object.keys(overrides).length > 0) {
    await fs.writeFile(
      configPath,
      JSON.stringify(
        {
          host: "127.0.0.1",
          port: 0,
          publicUrl: "",
          serverToken: "relay-secret-token",
          skillsDir: "",
          allowRemotePtc: false,
          ...overrides
        },
        null,
        2
      )
    );
  }
  const relay = startRelayServer({ configPath, log: () => {} });
  activeRelays.push(relay);
  const addr = await relay.listen();
  const baseUrl = `http://127.0.0.1:${addr.port}`;
  return { relay, dir, configPath, baseUrl };
}

class FakeBeacon {
  constructor(baseUrl, serverToken, name, handler) {
    this.baseUrl = baseUrl;
    this.serverToken = serverToken;
    this.name = name;
    this.handler = handler;
    this.beaconId = "";
    this.sessionSecret = "";
    this.pairCode = "";
    this.events = [];
    this.stopped = false;
    this.abortController = new AbortController();
  }

  async register() {
    const res = await fetch(`${this.baseUrl}/beacon/register`, {
      method: "POST",
      headers: {
        Authorization: `Bearer ${this.serverToken}`,
        "Content-Type": "application/json"
      },
      body: JSON.stringify({ name: this.name, minecraftVersion: "26.4", modVersion: "1.0.0" })
    });
    if (!res.ok) {
      throw new Error(`Register failed: ${res.status}`);
    }
    const data = await res.json();
    this.beaconId = data.beaconId;
    this.sessionSecret = data.sessionSecret;
    this.pairCode = data.pairCode;
    this.loopPromise = this.pollLoop();
    return data;
  }

  async pollLoop() {
    while (!this.stopped) {
      try {
        const res = await fetch(
          `${this.baseUrl}/beacon/poll?beaconId=${encodeURIComponent(this.beaconId)}`,
          {
            headers: { Authorization: `Bearer ${this.sessionSecret}` },
            signal: this.abortController.signal
          }
        );
        if (res.status === 204) continue;
        if (!res.ok) return;
        const task = await res.json();
        if (task.kind === "paired") {
          this.events.push(task);
        } else if (task.kind === "request") {
          this.handleTask(task);
        }
      } catch {
        if (this.stopped) return;
      }
    }
  }

  async handleTask(task) {
    const reply = await this.handler(task);
    await fetch(`${this.baseUrl}/beacon/reply?beaconId=${encodeURIComponent(this.beaconId)}`, {
      method: "POST",
      headers: {
        Authorization: `Bearer ${this.sessionSecret}`,
        "Content-Type": "application/json"
      },
      body: JSON.stringify({
        reqId: task.reqId,
        status: reply.status ?? 200,
        body: reply.body
      })
    });
  }

  async rotatePairCode() {
    const res = await fetch(`${this.baseUrl}/beacon/pair?beaconId=${encodeURIComponent(this.beaconId)}`, {
      method: "POST",
      headers: { Authorization: `Bearer ${this.sessionSecret}` }
    });
    assert.equal(res.status, 200);
    const data = await res.json();
    this.pairCode = data.pairCode;
    return data;
  }

  async revoke() {
    const res = await fetch(`${this.baseUrl}/beacon/revoke?beaconId=${encodeURIComponent(this.beaconId)}`, {
      method: "POST",
      headers: { Authorization: `Bearer ${this.sessionSecret}` }
    });
    assert.equal(res.status, 200);
    return await res.json();
  }

  async unregister() {
    this.stopped = true;
    this.abortController.abort();
    await fetch(`${this.baseUrl}/beacon/unregister?beaconId=${encodeURIComponent(this.beaconId)}`, {
      method: "POST",
      headers: { Authorization: `Bearer ${this.sessionSecret}` }
    }).catch(() => {});
  }
}

async function performOAuthFlow(baseUrl, pairCode, { clientName = "Test Web AI", redirectUri = "https://ai.example.com/callback", usePkce = true } = {}) {
  const regRes = await fetch(`${baseUrl}/register`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ client_name: clientName, redirect_uris: [redirectUri] })
  });
  assert.equal(regRes.status, 201);
  const reg = await regRes.json();

  const verifier = crypto.randomBytes(32).toString("base64url");
  const challenge = crypto.createHash("sha256").update(verifier).digest("base64url");

  const authQuery = new URLSearchParams({
    client_id: reg.client_id,
    redirect_uri: redirectUri,
    response_type: "code",
    state: "xyz-state",
    ...(usePkce ? { code_challenge: challenge, code_challenge_method: "S256" } : {})
  });
  const pageRes = await fetch(`${baseUrl}/authorize?${authQuery}`);
  assert.equal(pageRes.status, 200);
  const html = await pageRes.text();
  assert.match(html, /<form method="POST" action="\/authorize">/);

  const submitBody = new URLSearchParams({
    ...Object.fromEntries(authQuery),
    code: pairCode
  });
  const authRes = await fetch(`${baseUrl}/authorize`, {
    method: "POST",
    headers: { "Content-Type": "application/x-www-form-urlencoded" },
    body: submitBody,
    redirect: "manual"
  });
  assert.equal(authRes.status, 302);
  const loc = new URL(authRes.headers.get("location"));
  assert.equal(loc.searchParams.get("state"), "xyz-state");
  const code = loc.searchParams.get("code");
  assert.ok(code);

  const tokenRes = await fetch(`${baseUrl}/token`, {
    method: "POST",
    headers: { "Content-Type": "application/x-www-form-urlencoded" },
    body: new URLSearchParams({
      grant_type: "authorization_code",
      code,
      client_id: reg.client_id,
      redirect_uri: redirectUri,
      ...(usePkce ? { code_verifier: verifier } : {})
    })
  });
  assert.equal(tokenRes.status, 200);
  return { clientId: reg.client_id, redirectUri, verifier, challenge, tokens: await tokenRes.json() };
}

async function callMcp(baseUrl, accessToken, payload) {
  return await fetch(`${baseUrl}/mcp`, {
    method: "POST",
    headers: {
      Authorization: `Bearer ${accessToken}`,
      "Content-Type": "application/json"
    },
    body: JSON.stringify(payload)
  });
}

describe("Beacon Relay Server", () => {
  it("auto-creates default config and serves minimal HTML and OAuth discovery", async () => {
    const dir = await fs.mkdtemp(path.join(os.tmpdir(), "beacon-relay-init-"));
    activeTempDirs.push(dir);
    const configPath = path.join(dir, "relay.json");
    const relay = startRelayServer({ configPath, log: () => {} });
    activeRelays.push(relay);
    const cfg = relay.getConfig();
    assert.ok(cfg.serverToken.length >= 16);

    const saved = JSON.parse(await fs.readFile(configPath, "utf8"));
    assert.equal(saved.serverToken, cfg.serverToken);

    // Hot-reload publicUrl without restart
    saved.port = 0;
    saved.publicUrl = "https://relay.example.test";
    await fs.writeFile(configPath, JSON.stringify(saved, null, 2));
    const addr = await relay.listen();
    const baseUrl = `http://127.0.0.1:${addr.port}`;

    const rootRes = await fetch(`${baseUrl}/`);
    assert.equal(rootRes.status, 200);
    const rootHtml = await rootRes.text();
    assert.match(rootHtml, /Beacon Relay/);
    assert.match(rootHtml, /https:\/\/relay\.example\.test\/mcp/);

    const prmRes = await fetch(`${baseUrl}/.well-known/oauth-protected-resource`);
    assert.equal(prmRes.status, 200);
    const prm = await prmRes.json();
    assert.equal(prm.resource, "https://relay.example.test/mcp");
    assert.deepEqual(prm.authorization_servers, ["https://relay.example.test"]);

    const asRes = await fetch(`${baseUrl}/.well-known/oauth-authorization-server`);
    assert.equal(asRes.status, 200);
    const asMeta = await asRes.json();
    assert.equal(asMeta.registration_endpoint, "https://relay.example.test/register");

    const unauth = await fetch(`${baseUrl}/mcp`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ jsonrpc: "2.0", id: 1, method: "ping" })
    });
    assert.equal(unauth.status, 401);
    assert.match(unauth.headers.get("www-authenticate"), /oauth-protected-resource/);

    // Wrong serverToken rejected on /beacon/register
    const badReg = await fetch(`${baseUrl}/beacon/register`, {
      method: "POST",
      headers: { Authorization: "Bearer wrong", "Content-Type": "application/json" },
      body: JSON.stringify({ name: "Intruder" })
    });
    assert.equal(badReg.status, 401);
  });

  it("isolates multiple Beacons and OAuth MCP clients, rotates tokens, and blocks remote file writes", async () => {
    const { baseUrl } = await createTempRelay({ serverToken: "shared-server-token", allowRemotePtc: true });

    const alice = new FakeBeacon(baseUrl, "shared-server-token", "Alice", async (task) => {
      if (task.path === "/health") {
        return { body: { ok: true, owner: "Alice" } };
      }
      if (task.body?.method === "beacon/player/get") {
        return { body: { ok: true, result: { name: "Alice" } } };
      }
      return { body: { ok: true, result: { echo: task.body?.method, owner: "Alice" } } };
    });

    const bob = new FakeBeacon(baseUrl, "shared-server-token", "Bob", async (task) => {
      if (task.path === "/health") {
        return { body: { ok: true, owner: "Bob" } };
      }
      if (task.body?.method === "beacon/player/get") {
        return { body: { ok: true, result: { name: "Bob" } } };
      }
      return { body: { ok: true, result: { echo: task.body?.method, owner: "Bob" } } };
    });

    await alice.register();
    await bob.register();

    try {
      // Cross-session hijack rejected: Bob cannot poll or revoke Alice's beaconId
      const hijackPoll = await fetch(
        `${baseUrl}/beacon/poll?beaconId=${encodeURIComponent(alice.beaconId)}`,
        { headers: { Authorization: `Bearer ${bob.sessionSecret}` } }
      );
      assert.equal(hijackPoll.status, 401);

      const hijackRevoke = await fetch(`${baseUrl}/beacon/revoke?beaconId=${encodeURIComponent(alice.beaconId)}`, {
        method: "POST",
        headers: { Authorization: `Bearer ${bob.sessionSecret}` }
      });
      assert.equal(hijackRevoke.status, 401);

      const unauthReply = await fetch(`${baseUrl}/beacon/reply?beaconId=${encodeURIComponent(alice.beaconId)}`, {
        method: "POST",
        headers: { Authorization: "Bearer wrong", "Content-Type": "application/json" },
        body: JSON.stringify({ reqId: "x", status: 200, body: {} })
      });
      assert.equal(unauthReply.status, 401);

      // Pair two separate OAuth clients
      const aliceAuth = await performOAuthFlow(baseUrl, alice.pairCode, { clientName: "Alice-AI" });
      const bobAuth = await performOAuthFlow(baseUrl, bob.pairCode, { clientName: "Bob-AI" });

      // Single-use pairing code cannot be reused
      const regRes = await fetch(`${baseUrl}/register`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ redirect_uris: ["https://evil.example.com/cb"] })
      });
      const evilClient = await regRes.json();
      const reuseRes = await fetch(`${baseUrl}/authorize`, {
        method: "POST",
        headers: { "Content-Type": "application/x-www-form-urlencoded" },
        body: new URLSearchParams({
          client_id: evilClient.client_id,
          redirect_uri: "https://evil.example.com/cb",
          response_type: "code",
          code_challenge: crypto.createHash("sha256").update("v").digest("base64url"),
          code_challenge_method: "S256",
          code: alice.pairCode
        })
      });
      assert.equal(reuseRes.status, 400);

      // Non-loopback http redirect_uri is rejected
      const httpReg = await fetch(`${baseUrl}/register`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ redirect_uris: ["http://evil.example.com/cb"] })
      });
      assert.equal(httpReg.status, 400);

      // Unregistered redirect_uri is rejected without redirect
      const badRedirect = await fetch(
        `${baseUrl}/authorize?client_id=${encodeURIComponent(evilClient.client_id)}&redirect_uri=${encodeURIComponent("https://other.example.com/cb")}&response_type=code`
      );
      assert.equal(badRedirect.status, 400);

      // Routing isolation for concurrent calls
      const [aHealthRes, bHealthRes] = await Promise.all([
        callMcp(baseUrl, aliceAuth.tokens.access_token, {
          jsonrpc: "2.0",
          id: 1,
          method: "tools/call",
          params: { name: "beacon_health", arguments: {} }
        }),
        callMcp(baseUrl, bobAuth.tokens.access_token, {
          jsonrpc: "2.0",
          id: 2,
          method: "tools/call",
          params: { name: "beacon_health", arguments: {} }
        })
      ]);
      assert.equal(JSON.parse((await aHealthRes.json()).result.content[0].text).owner, "Alice");
      assert.equal(JSON.parse((await bHealthRes.json()).result.content[0].text).owner, "Bob");

      // Persistent PTC state is isolated per Beacon
      await callMcp(baseUrl, aliceAuth.tokens.access_token, {
        jsonrpc: "2.0",
        id: 3,
        method: "tools/call",
        params: { name: "beacon_run", arguments: { code: "state.owner = 'Alice'; return state.owner;" } }
      });
      const bobStateRes = await callMcp(baseUrl, bobAuth.tokens.access_token, {
        jsonrpc: "2.0",
        id: 4,
        method: "tools/call",
        params: { name: "beacon_run", arguments: { code: "return state.owner ?? 'EMPTY';" } }
      });
      assert.equal(JSON.parse((await bobStateRes.json()).result.content[0].text).result, "EMPTY");

      // beacon_read_skill works over remote relay
      const skillRes = await callMcp(baseUrl, aliceAuth.tokens.access_token, {
        jsonrpc: "2.0",
        id: 5,
        method: "tools/call",
        params: { name: "beacon_read_skill", arguments: { file: "SKILL.md" } }
      });
      const skillJson = JSON.parse((await skillRes.json()).result.content[0].text);
      assert.equal(skillJson.file, "SKILL.md");
      assert.match(skillJson.content, /Beacon/);

      // Remote disk writes are rejected
      const logsCopyRes = await callMcp(baseUrl, aliceAuth.tokens.access_token, {
        jsonrpc: "2.0",
        id: 6,
        method: "tools/call",
        params: { name: "beacon_logs_copy", arguments: {} }
      });
      assert.equal((await logsCopyRes.json()).result.isError, true);

      // Notification returns 202 empty body
      const notifRes = await callMcp(baseUrl, aliceAuth.tokens.access_token, {
        jsonrpc: "2.0",
        method: "notifications/initialized"
      });
      assert.equal(notifRes.status, 202);

      // Refresh token rotation works even when client_id is omitted and invalidates old access token
      const refreshRes = await fetch(`${baseUrl}/token`, {
        method: "POST",
        headers: { "Content-Type": "application/x-www-form-urlencoded" },
        body: new URLSearchParams({
          grant_type: "refresh_token",
          refresh_token: aliceAuth.tokens.refresh_token
        })
      });
      assert.equal(refreshRes.status, 200);
      const rotated = await refreshRes.json();
      assert.equal(
        (await callMcp(baseUrl, aliceAuth.tokens.access_token, { jsonrpc: "2.0", id: 7, method: "ping" })).status,
        401
      );
      assert.equal(
        (await callMcp(baseUrl, rotated.access_token, { jsonrpc: "2.0", id: 8, method: "ping" })).status,
        200
      );

      // Revoking Alice clears her PTC state and does not affect Bob
      await alice.revoke();
      assert.equal(
        (await callMcp(baseUrl, rotated.access_token, { jsonrpc: "2.0", id: 9, method: "ping" })).status,
        401
      );
      assert.equal(
        (await callMcp(baseUrl, bobAuth.tokens.access_token, { jsonrpc: "2.0", id: 10, method: "ping" })).status,
        200
      );
      await alice.rotatePairCode();
      const aliceReauth = await performOAuthFlow(baseUrl, alice.pairCode, { clientName: "Alice-AI-2" });
      const aliceStateRes = await callMcp(baseUrl, aliceReauth.tokens.access_token, {
        jsonrpc: "2.0",
        id: 11,
        method: "tools/call",
        params: { name: "beacon_run", arguments: { code: "return state.owner ?? 'CLEARED';" } }
      });
      assert.equal(JSON.parse((await aliceStateRes.json()).result.content[0].text).result, "CLEARED");

      // Persistence & beacon_list_instances returns the single paired Beacon
      const listRes = await (await callMcp(baseUrl, bobAuth.tokens.access_token, {
        jsonrpc: "2.0",
        id: 100,
        method: "tools/call",
        params: { name: "beacon_list_instances", arguments: {} }
      })).json();
      const listJson = JSON.parse(listRes.result.content[0].text);
      assert.equal(listJson.count, 1);
      assert.equal(listJson.multipleRegistered, false);
      assert.equal(listJson.instances[0].displayName, "Bob");
      assert.equal(listJson.instances[0].instanceId, bob.beaconId);

      // Oversized batch is rejected
      const hugeBatch = Array.from({ length: 25 }, (_, i) => ({ jsonrpc: "2.0", id: i + 1, method: "ping" }));
      const batchRes = await (await callMcp(baseUrl, bobAuth.tokens.access_token, hugeBatch)).json();
      assert.equal(batchRes.error.code, -32600);
    } finally {
      await alice.unregister();
      await bob.unregister();
    }
  });

  it("enforces PKCE S256 and invalidates sessions on serverToken hot-reload", async () => {
    const { configPath, baseUrl } = await createTempRelay({ serverToken: "token-v1" });
    const beacon = new FakeBeacon(baseUrl, "token-v1", "Carol", async () => ({ body: { ok: true } }));
    await beacon.register();
    try {
      // Bad PKCE verifier rejected
      const regRes = await fetch(`${baseUrl}/register`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ redirect_uris: ["https://ai.example.com/cb"] })
      });
      const reg = await regRes.json();
      const challenge = crypto.createHash("sha256").update("real-verifier").digest("base64url");
      const authRes = await fetch(`${baseUrl}/authorize`, {
        method: "POST",
        headers: { "Content-Type": "application/x-www-form-urlencoded" },
        body: new URLSearchParams({
          client_id: reg.client_id,
          redirect_uri: "https://ai.example.com/cb",
          response_type: "code",
          code_challenge: challenge,
          code_challenge_method: "S256",
          code: beacon.pairCode
        }),
        redirect: "manual"
      });
      assert.equal(authRes.status, 302);
      const code = new URL(authRes.headers.get("location")).searchParams.get("code");
      const badToken = await fetch(`${baseUrl}/token`, {
        method: "POST",
        headers: { "Content-Type": "application/x-www-form-urlencoded" },
        body: new URLSearchParams({
          grant_type: "authorization_code",
          code,
          client_id: reg.client_id,
          redirect_uri: "https://ai.example.com/cb",
          code_verifier: "wrong-verifier"
        })
      });
      assert.equal(badToken.status, 400);

      // Rotate pair code & authenticate cleanly
      await beacon.rotatePairCode();
      const auth = await performOAuthFlow(baseUrl, beacon.pairCode);
      assert.equal(
        (await callMcp(baseUrl, auth.tokens.access_token, { jsonrpc: "2.0", id: 1, method: "ping" })).status,
        200
      );

      // Hot-reload serverToken -> drops active session & token immediately
      const cfg = JSON.parse(await fs.readFile(configPath, "utf8"));
      cfg.serverToken = "token-v2";
      await fs.writeFile(configPath, JSON.stringify(cfg, null, 2));

      assert.equal(
        (await callMcp(baseUrl, auth.tokens.access_token, { jsonrpc: "2.0", id: 2, method: "ping" })).status,
        401
      );
      const oldReg = await fetch(`${baseUrl}/beacon/register`, {
        method: "POST",
        headers: { Authorization: "Bearer token-v1", "Content-Type": "application/json" },
        body: JSON.stringify({})
      });
      assert.equal(oldReg.status, 401);
      const newReg = await fetch(`${baseUrl}/beacon/register`, {
        method: "POST",
        headers: { Authorization: "Bearer token-v2", "Content-Type": "application/json" },
        body: JSON.stringify({})
      });
      assert.equal(newReg.status, 200);
      const newData = await newReg.json();
      await fetch(`${baseUrl}/beacon/unregister?beaconId=${encodeURIComponent(newData.beaconId)}`, {
        method: "POST",
        headers: { Authorization: `Bearer ${newData.sessionSecret}` }
      });
    } finally {
      await beacon.unregister();
    }
  });

  it("rejects missing PKCE, defaults derived publicUrl to https, and survives malformed request URL", async () => {
    const { baseUrl } = await createTempRelay({ serverToken: "tok", publicUrl: "" });
    // Derived metadata defaults to https even if x-forwarded-proto tries to downgrade to http
    const http = await import("node:http");
    const parsedBase = new URL(baseUrl);
    const metaResp = await new Promise((resolve, reject) => {
      const req = http.request(
        {
          hostname: parsedBase.hostname,
          port: parsedBase.port,
          path: "/.well-known/oauth-protected-resource",
          headers: { Host: "relay.example.org", "X-Forwarded-Proto": "http" }
        },
        (res) => {
          let body = "";
          res.on("data", (d) => (body += d.toString("utf8")));
          res.on("end", () => resolve({ headers: res.headers, body: JSON.parse(body) }));
        }
      );
      req.on("error", reject);
      req.end();
    });
    assert.equal(metaResp.body.resource, "https://relay.example.org/mcp");
    assert.deepEqual(metaResp.body.authorization_servers, ["https://relay.example.org"]);
    assert.match(metaResp.headers["access-control-expose-headers"], /WWW-Authenticate/);

    // Missing PKCE rejected on /authorize
    const reg = await (await fetch(`${baseUrl}/register`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ redirect_uris: ["https://ai.example.com/cb"] })
    })).json();
    const noPkce = await fetch(
      `${baseUrl}/authorize?client_id=${encodeURIComponent(reg.client_id)}&redirect_uri=${encodeURIComponent("https://ai.example.com/cb")}&response_type=code`
    );
    assert.equal(noPkce.status, 400);

    // Malformed request target does not crash the server
    const net = await import("node:net");
    const addr = new URL(baseUrl);
    const rawResp = await new Promise((resolve) => {
      const sock = net.connect(Number(addr.port), addr.hostname, () => {
        sock.write("GET http://[invalid HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n");
      });
      let buf = "";
      sock.on("data", (d) => (buf += d.toString("utf8")));
      sock.on("end", () => resolve(buf));
    });
    assert.match(rawResp, /400/);
    const stillAlive = await fetch(`${baseUrl}/`);
    assert.equal(stillAlive.status, 200);

    // Remote PTC (beacon_eval/beacon_run) is disabled by default on relay
    const beacon = new FakeBeacon(baseUrl, "tok", "Dave", async () => ({ body: { ok: true } }));
    await beacon.register();
    try {
      const auth = await performOAuthFlow(baseUrl, beacon.pairCode);
      const listRes = await (await callMcp(baseUrl, auth.tokens.access_token, {
        jsonrpc: "2.0",
        id: 1,
        method: "tools/list",
        params: {}
      })).json();
      const toolNames = listRes.result.tools.map((t) => t.name);
      assert.equal(toolNames.includes("beacon_eval"), false);
      assert.equal(toolNames.includes("beacon_run"), false);
      assert.equal(toolNames.includes("beacon_read_skill"), true);
      const denied = await (await callMcp(baseUrl, auth.tokens.access_token, {
        jsonrpc: "2.0",
        id: 2,
        method: "tools/call",
        params: { name: "beacon_eval", arguments: { expr: "1+1" } }
      })).json();
      assert.equal(denied.result.isError, true);

      // Oversized /mcp body returns HTTP 413 cleanly
      const bigBody = await callMcp(baseUrl, auth.tokens.access_token, { pad: "x".repeat(17 * 1024 * 1024) });
      assert.equal(bigBody.status, 413);
    } finally {
      await beacon.unregister();
    }
  });
});
