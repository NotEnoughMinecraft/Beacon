/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.ipc;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.akkariin.beacon.compat.BeaconCompat;
import dev.akkariin.beacon.config.BeaconConfig;
import dev.akkariin.beacon.safety.SafetyController;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class IpcServerTest {

    @TempDir
    Path tempDir;

    private IpcServer server;
    private SafetyController safetyController;
    private ClientThreadExecutor clientExecutor;

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop();
        }
        if (safetyController != null) {
            safetyController.shutdown();
        }
        if (clientExecutor != null) {
            clientExecutor.shutdown();
        }
    }

    private IpcServer startServer(BeaconConfig config) throws Exception {
        safetyController = new SafetyController(config);
        clientExecutor = ClientThreadExecutor.directForTest();
        RpcDispatcher dispatcher = new RpcDispatcher(safetyController);
        server = new IpcServer(config, dispatcher, clientExecutor, tempDir);
        server.setHealthSnapshotSupplier(() -> new IpcServer.HealthSnapshot(true, "net.minecraft.client.gui.screens.PauseScreen"));
        server.start();
        return server;
    }

    @Test
    void healthAndDiscoveryFileLifecycle() throws Exception {
        BeaconConfig config = BeaconConfig.createForTest("127.0.0.1", 0, "test-secret-token", true);
        startServer(config);

        assertTrue(server.isRunning());
        int port = server.getPort();
        assertTrue(port > 0);

        Path runtimeFile = tempDir.resolve(RuntimeDiscoveryFile.FILE_NAME);
        assertTrue(Files.isRegularFile(runtimeFile));
        JsonObject runtimeJson = JsonParser.parseString(Files.readString(runtimeFile)).getAsJsonObject();
        assertEquals("127.0.0.1", runtimeJson.get("host").getAsString());
        assertEquals(port, runtimeJson.get("port").getAsInt());
        assertEquals("test-secret-token", runtimeJson.get("token").getAsString());
        assertTrue(runtimeJson.get("authEnabled").getAsBoolean());

        HttpClient client = HttpClient.newHttpClient();
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + "/health"))
                .GET()
                .build();
        HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, resp.statusCode());

        JsonObject health = JsonParser.parseString(resp.body()).getAsJsonObject();
        assertTrue(health.get("ok").getAsBoolean());
        assertEquals("beacon", health.get("modId").getAsString());
        assertEquals(BeaconCompat.get().minecraftVersion(), health.get("minecraftVersion").getAsString());
        assertEquals("Beacon", health.get("displayName").getAsString());
        assertTrue(health.get("inWorld").getAsBoolean());
        assertEquals("net.minecraft.client.gui.screens.PauseScreen", health.get("currentScreen").getAsString());
        assertFalse(health.getAsJsonObject("safety").get("aborted").getAsBoolean());

        server.stop();
        assertFalse(Files.exists(runtimeFile), "beacon-runtime.json must be deleted on clean shutdown");
    }

    @Test
    void reportsConfiguredDisplayNameInHealthAndDiscoveryFile() throws Exception {
        BeaconConfig config = new BeaconConfig(
                "127.0.0.1", 0, "tok", true, "F8", 15_000L, 10_000L,
                false, false, true, true, 0,
                false, "", "", "", "Survival Main"
        );
        safetyController = new SafetyController(config);
        clientExecutor = ClientThreadExecutor.directForTest();
        RpcDispatcher dispatcher = new RpcDispatcher(safetyController);
        server = new IpcServer(config, dispatcher, clientExecutor, tempDir);
        server.setDisplayNameSupplier(() -> "FallbackPlayer");
        server.start();

        Path runtimeFile = tempDir.resolve(RuntimeDiscoveryFile.FILE_NAME);
        JsonObject runtimeJson = JsonParser.parseString(Files.readString(runtimeFile)).getAsJsonObject();
        assertEquals("Survival Main", runtimeJson.get("displayName").getAsString());

        HttpClient client = HttpClient.newHttpClient();
        HttpResponse<String> resp = client.send(HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + server.getPort() + "/health"))
                .GET()
                .build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, resp.statusCode());
        assertEquals("Survival Main", JsonParser.parseString(resp.body()).getAsJsonObject().get("displayName").getAsString());
    }

    @Test
    void postRpcBearerAuthAndErrorResponses() throws Exception {
        BeaconConfig config = BeaconConfig.createForTest("127.0.0.1", 0, "secret-123", true);
        startServer(config);
        String rpcUrl = "http://127.0.0.1:" + server.getPort() + "/rpc";
        HttpClient client = HttpClient.newHttpClient();

        // 1. Missing Authorization header -> 401 UNAUTHORIZED
        HttpResponse<String> noAuth = client.send(HttpRequest.newBuilder()
                .uri(URI.create(rpcUrl))
                .POST(HttpRequest.BodyPublishers.ofString("{\"id\":\"1\",\"method\":\"beacon/safety/status\"}"))
                .build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(401, noAuth.statusCode());
        assertEquals(RpcErrorCode.UNAUTHORIZED.name(),
                JsonParser.parseString(noAuth.body()).getAsJsonObject()
                        .getAsJsonObject("error").get("code").getAsString());

        // 2. Wrong Bearer token -> 401 UNAUTHORIZED
        HttpResponse<String> badAuth = client.send(HttpRequest.newBuilder()
                .uri(URI.create(rpcUrl))
                .header("Authorization", "Bearer wrong-token")
                .POST(HttpRequest.BodyPublishers.ofString("{\"id\":\"2\",\"method\":\"beacon/safety/status\"}"))
                .build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(401, badAuth.statusCode());

        // 3. Malformed JSON -> 400 INVALID_PARAMS
        HttpResponse<String> badJson = client.send(HttpRequest.newBuilder()
                .uri(URI.create(rpcUrl))
                .header("Authorization", "Bearer secret-123")
                .POST(HttpRequest.BodyPublishers.ofString("{not-json"))
                .build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(400, badJson.statusCode());
        assertEquals(RpcErrorCode.INVALID_PARAMS.name(),
                JsonParser.parseString(badJson.body()).getAsJsonObject()
                        .getAsJsonObject("error").get("code").getAsString());

        // 4. Unknown method -> 200 ok=false METHOD_NOT_FOUND
        HttpResponse<String> unknownMethod = client.send(HttpRequest.newBuilder()
                .uri(URI.create(rpcUrl))
                .header("Authorization", "Bearer secret-123")
                .POST(HttpRequest.BodyPublishers.ofString("{\"id\":\"4\",\"method\":\"beacon/does/not/exist\"}"))
                .build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, unknownMethod.statusCode());
        JsonObject unknownObj = JsonParser.parseString(unknownMethod.body()).getAsJsonObject();
        assertFalse(unknownObj.get("ok").getAsBoolean());
        assertEquals(RpcErrorCode.METHOD_NOT_FOUND.name(), unknownObj.getAsJsonObject("error").get("code").getAsString());

        // 5. Valid authorized call -> 200 ok=true
        HttpResponse<String> okResp = client.send(HttpRequest.newBuilder()
                .uri(URI.create(rpcUrl))
                .header("Authorization", "Bearer secret-123")
                .POST(HttpRequest.BodyPublishers.ofString("{\"id\":\"5\",\"method\":\"beacon/safety/status\"}"))
                .build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, okResp.statusCode());
        JsonObject okObj = JsonParser.parseString(okResp.body()).getAsJsonObject();
        assertTrue(okObj.get("ok").getAsBoolean());
        assertEquals("5", okObj.get("id").getAsString());
        assertFalse(okObj.getAsJsonObject("result").get("aborted").getAsBoolean());
    }

    @Test
    void safetySessionAndAsyncMutatingGuardAndNonBlockingHealth() throws Exception {
        BeaconConfig config = BeaconConfig.createForTest("127.0.0.1", 0, "tok", true);
        safetyController = new SafetyController(config);
        clientExecutor = ClientThreadExecutor.directForTest();
        RpcDispatcher dispatcher = new RpcDispatcher(safetyController);

        CountDownLatch startedLatch = new CountDownLatch(1);
        CountDownLatch releaseLatch = new CountDownLatch(1);
        dispatcher.register("beacon/test/slow_mutating", ControlMode.MUTATING, ctx -> {
            startedLatch.countDown();
            return CompletableFuture.supplyAsync(() -> {
                try {
                    if (!releaseLatch.await(5, TimeUnit.SECONDS)) {
                        throw new RuntimeException("latch timeout");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                JsonObject res = new JsonObject();
                res.addProperty("done", true);
                return res;
            });
        });

        server = new IpcServer(config, dispatcher, clientExecutor, tempDir);
        server.start();

        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
        String base = "http://127.0.0.1:" + server.getPort();

        // Launch slow MUTATING RPC asynchronously
        CompletableFuture<HttpResponse<String>> slowFuture = client.sendAsync(
                HttpRequest.newBuilder()
                        .uri(URI.create(base + "/rpc"))
                        .header("Authorization", "Bearer tok")
                        .POST(HttpRequest.BodyPublishers.ofString("{\"id\":\"s1\",\"method\":\"beacon/test/slow_mutating\",\"timeoutMs\":5000}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );

        assertTrue(startedLatch.await(2, TimeUnit.SECONDS));

        // While slow MUTATING call is in flight, GET /health must NOT be head-of-line blocked
        // and must report inputBlocked == true.
        HttpResponse<String> healthWhileBusy = client.send(
                HttpRequest.newBuilder().uri(URI.create(base + "/health")).timeout(Duration.ofSeconds(1)).GET().build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(200, healthWhileBusy.statusCode());
        assertTrue(JsonParser.parseString(healthWhileBusy.body()).getAsJsonObject()
                .getAsJsonObject("safety").get("inputBlocked").getAsBoolean());

        releaseLatch.countDown();
        HttpResponse<String> slowResp = slowFuture.get(3, TimeUnit.SECONDS);
        assertTrue(JsonParser.parseString(slowResp.body()).getAsJsonObject().get("ok").getAsBoolean());
        // Sticky control lease keeps inputBlocked == true after any MUTATING call until explicit end/release or timeout
        assertTrue(safetyController.isInputBlocked());

        // Exercise beacon/safety/session begin -> end over HTTP
        HttpResponse<String> beginResp = client.send(
                HttpRequest.newBuilder()
                        .uri(URI.create(base + "/rpc"))
                        .header("Authorization", "Bearer tok")
                        .POST(HttpRequest.BodyPublishers.ofString(
                                "{\"id\":\"sess1\",\"method\":\"beacon/safety/session\",\"params\":{\"action\":\"begin\",\"label\":\"UI Flow\"}}"
                        )).build(),
                HttpResponse.BodyHandlers.ofString()
        );
        JsonObject beginJson = JsonParser.parseString(beginResp.body()).getAsJsonObject();
        assertTrue(beginJson.get("ok").getAsBoolean());
        String sid = beginJson.getAsJsonObject("result").get("activeSessionId").getAsString();
        assertTrue(safetyController.isInputBlocked());

        HttpResponse<String> endResp = client.send(
                HttpRequest.newBuilder()
                        .uri(URI.create(base + "/rpc"))
                        .header("Authorization", "Bearer tok")
                        .POST(HttpRequest.BodyPublishers.ofString(
                                "{\"id\":\"sess2\",\"method\":\"beacon/safety/session\",\"params\":{\"action\":\"end\",\"sessionId\":\"" + sid + "\"}}"
                        )).build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertTrue(JsonParser.parseString(endResp.body()).getAsJsonObject().get("ok").getAsBoolean());
        assertFalse(safetyController.isInputBlocked());
    }

    @Test
    void asyncMutatingTimeoutReleasesControlGuardImmediately() throws Exception {
        BeaconConfig config = BeaconConfig.createForTest("127.0.0.1", 0, "tok", true);
        safetyController = new SafetyController(config);
        clientExecutor = ClientThreadExecutor.directForTest();
        RpcDispatcher dispatcher = new RpcDispatcher(safetyController);

        CountDownLatch startedLatch = new CountDownLatch(1);
        dispatcher.register("beacon/test/hanging_mutating", ControlMode.MUTATING, ctx -> {
            startedLatch.countDown();
            return new CompletableFuture<>();
        });

        server = new IpcServer(config, dispatcher, clientExecutor, tempDir);
        server.start();

        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
        String base = "http://127.0.0.1:" + server.getPort();

        HttpResponse<String> resp = client.send(
                HttpRequest.newBuilder()
                        .uri(URI.create(base + "/rpc"))
                        .header("Authorization", "Bearer tok")
                        .timeout(Duration.ofSeconds(5))
                        .POST(HttpRequest.BodyPublishers.ofString(
                                "{\"id\":\"t1\",\"method\":\"beacon/test/hanging_mutating\",\"timeoutMs\":100}"
                        )).build(),
                HttpResponse.BodyHandlers.ofString()
        );

        assertTrue(startedLatch.await(1, TimeUnit.SECONDS));
        assertEquals(200, resp.statusCode());
        JsonObject body = JsonParser.parseString(resp.body()).getAsJsonObject();
        assertFalse(body.get("ok").getAsBoolean());
        assertEquals(RpcErrorCode.CLIENT_THREAD_TIMEOUT.name(),
                body.getAsJsonObject("error").get("code").getAsString());
        // Sticky control lease stays active after the call, but the in-flight ControlGuard must NOT leak:
        // explicit release immediately returns to IDLE.
        assertTrue(safetyController.isInputBlocked());
        safetyController.endSession(null);
        assertFalse(safetyController.isInputBlocked(),
                "ControlGuard must not leak after async MUTATING timeout; explicit release must return to IDLE");
        assertEquals(SafetyController.State.IDLE, safetyController.getState());
    }
}
