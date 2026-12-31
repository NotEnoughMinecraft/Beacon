/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.ipc;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.akkariin.beacon.config.BeaconConfig;
import dev.akkariin.beacon.safety.SafetyController;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class RelayClientTest {

    @Test
    void registersPollsExecutesRpcPairsRevokesAndUnregisters() throws Exception {
        BlockingQueue<String> taskQueue = new LinkedBlockingQueue<>();
        CompletableFuture<JsonObject> healthReply = new CompletableFuture<>();
        CompletableFuture<JsonObject> echoReply = new CompletableFuture<>();
        CompletableFuture<Boolean> unregistered = new CompletableFuture<>();
        List<String> events = new CopyOnWriteArrayList<>();
        AtomicBoolean authOk = new AtomicBoolean(false);

        HttpServer mock = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 16);
        mock.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        mock.createContext("/beacon/register", ex -> {
            String auth = ex.getRequestHeaders().getFirst("Authorization");
            authOk.set("Bearer relay-tok".equals(auth));
            if (!authOk.get()) {
                sendJson(ex, 401, "{\"error\":\"unauthorized\"}");
                return;
            }
            sendJson(ex, 200, "{\"beaconId\":\"b1\",\"sessionSecret\":\"sec1\",\"pairCode\":\"ABCD-2345\",\"pairExpiresAt\":" + (System.currentTimeMillis() + 60_000L) + "}");
        });
        mock.createContext("/beacon/poll", ex -> {
            if (!"Bearer sec1".equals(ex.getRequestHeaders().getFirst("Authorization"))) {
                sendJson(ex, 401, "{\"error\":\"unauthorized\"}");
                return;
            }
            try {
                String task = taskQueue.poll(500, TimeUnit.MILLISECONDS);
                if (task == null) {
                    ex.sendResponseHeaders(204, -1);
                    ex.close();
                    return;
                }
                sendJson(ex, 200, task);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                ex.sendResponseHeaders(204, -1);
                ex.close();
            }
        });
        mock.createContext("/beacon/reply", ex -> {
            assertEquals("b1", ex.getRequestURI().getRawQuery().replace("beaconId=", ""));
            String raw = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            JsonObject obj = JsonParser.parseString(raw).getAsJsonObject();
            String reqId = obj.get("reqId").getAsString();
            if ("r-health".equals(reqId)) {
                healthReply.complete(obj);
            } else if ("r-echo".equals(reqId)) {
                echoReply.complete(obj);
            }
            ex.sendResponseHeaders(204, -1);
            ex.close();
        });
        mock.createContext("/beacon/pair", ex ->
                sendJson(ex, 200, "{\"pairCode\":\"WXYZ-6789\",\"expiresAt\":" + (System.currentTimeMillis() + 60_000L) + "}"));
        mock.createContext("/beacon/revoke", ex ->
                sendJson(ex, 200, "{\"revoked\":2}"));
        mock.createContext("/beacon/unregister", ex -> {
            unregistered.complete(true);
            ex.sendResponseHeaders(204, -1);
            ex.close();
        });
        mock.start();

        String baseUrl = "http://127.0.0.1:" + mock.getAddress().getPort();
        BeaconConfig config = new BeaconConfig(
                "127.0.0.1", 0, "local-tok", true, "F8", 15_000L, 10_000L,
                false, false, true, true, 0,
                true, baseUrl, "relay-tok", "TestPlayer"
        );
        SafetyController safety = new SafetyController(config, () -> {});
        RpcDispatcher dispatcher = new RpcDispatcher(safety);
        dispatcher.registerSync("test/echo", ControlMode.READ_ONLY, ctx -> ctx.params());
        ClientThreadExecutor exec = new ClientThreadExecutor(Runnable::run, () -> true);

        // Production URL validator strictly requires https:// without query/fragment/userinfo
        assertTrue(RelayClient.isValidRelayUrl("https://relay.example.com"));
        assertFalse(RelayClient.isValidRelayUrl("http://127.0.0.1:25581"));
        assertFalse(RelayClient.isValidRelayUrl("https://relay.example.com?foo=bar"));
        assertFalse(RelayClient.isValidRelayUrl("https://user:pass@relay.example.com"));

        RelayClient client = new RelayClient(
                config,
                dispatcher,
                exec,
                () -> {
                    JsonObject h = new JsonObject();
                    h.addProperty("ok", true);
                    h.addProperty("owner", "TestPlayer");
                    return h;
                },
                events::add,
                () -> "DefaultName",
                "1.0.0",
                "26.4",
                true
        );

        try {
            client.start();
            long deadline = System.currentTimeMillis() + 5_000L;
            while (client.getStatus().state() != RelayClient.State.CONNECTED && System.currentTimeMillis() < deadline) {
                Thread.sleep(20);
            }
            assertTrue(authOk.get());
            assertEquals(RelayClient.State.CONNECTED, client.getStatus().state());
            assertEquals("ABCD-2345", client.getStatus().pairCode());

            // Dispatch /health and /rpc tasks
            taskQueue.add("{\"kind\":\"request\",\"reqId\":\"r-health\",\"method\":\"GET\",\"path\":\"/health\",\"body\":null}");
            taskQueue.add("{\"kind\":\"request\",\"reqId\":\"r-echo\",\"method\":\"POST\",\"path\":\"/rpc\",\"body\":{\"id\":\"1\",\"method\":\"test/echo\",\"params\":{\"msg\":\"hi\"}}}");
            taskQueue.add("{\"kind\":\"paired\",\"clientName\":\"WebAI\"}");

            JsonObject hResp = healthReply.get(5, TimeUnit.SECONDS);
            assertEquals(200, hResp.get("status").getAsInt());
            assertEquals("TestPlayer", hResp.getAsJsonObject("body").get("owner").getAsString());

            JsonObject eResp = echoReply.get(5, TimeUnit.SECONDS);
            assertEquals(200, eResp.get("status").getAsInt());
            assertTrue(eResp.getAsJsonObject("body").get("ok").getAsBoolean());
            assertEquals("hi", eResp.getAsJsonObject("body").getAsJsonObject("result").get("msg").getAsString());

            // Pair event clears local pairCode and notifies
            deadline = System.currentTimeMillis() + 5_000L;
            while (events.isEmpty() && System.currentTimeMillis() < deadline) {
                Thread.sleep(20);
            }
            assertEquals(List.of("Authorized MCP client: WebAI"), events);
            assertEquals("", client.getStatus().pairCode());

            // Explicit pair & revoke
            RelayClient.PairResult pair = client.requestNewPairCode();
            assertTrue(pair.ok());
            assertEquals("WXYZ-6789", pair.pairCode());

            RelayClient.RevokeResult rev = client.revokeTokens();
            assertTrue(rev.ok());
            assertEquals(2, rev.revoked());
            assertEquals("", client.getStatus().pairCode());
        } finally {
            client.stop(true);
            assertTrue(unregistered.get(5, TimeUnit.SECONDS));
            safety.shutdown();
            exec.shutdown();
            mock.stop(0);
        }
    }

    private static void sendJson(HttpExchange exchange, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
        exchange.close();
    }
}
