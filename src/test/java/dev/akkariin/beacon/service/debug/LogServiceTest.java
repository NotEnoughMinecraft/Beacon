/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.service.debug;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.akkariin.beacon.config.BeaconConfig;
import dev.akkariin.beacon.ipc.ClientThreadExecutor;
import dev.akkariin.beacon.ipc.RpcDispatcher;
import dev.akkariin.beacon.ipc.RpcErrorCode;
import dev.akkariin.beacon.ipc.RpcRequest;
import dev.akkariin.beacon.ipc.RpcResponse;
import dev.akkariin.beacon.safety.SafetyController;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;

import static org.junit.jupiter.api.Assertions.*;

class LogServiceTest {

    @TempDir
    Path tempDir;

    private SafetyController safetyController;
    private ClientThreadExecutor clientExecutor;

    @AfterEach
    void tearDown() {
        if (safetyController != null) {
            safetyController.shutdown();
        }
        if (clientExecutor != null) {
            clientExecutor.shutdown();
        }
    }

    private RpcDispatcher dispatcherWith(LogService logService) {
        safetyController = new SafetyController(BeaconConfig.createDefault());
        clientExecutor = ClientThreadExecutor.directForTest();
        RpcDispatcher dispatcher = new RpcDispatcher(safetyController);
        new DebugRpcRegistrar(
                logService,
                new PacketCaptureService(),
                new BytecodeService(),
                new ChatService(),
                new FabricEventService(),
                new MixinAuditService(),
                new JvmInspectService(),
                new OptionsDebugService()
        ).registerAll(dispatcher);
        return dispatcher;
    }

    @Test
    void bufferRingEvictionLevelAndSubstringFiltering() {
        LogService service = new LogService(5, () -> tempDir);
        RpcDispatcher dispatcher = dispatcherWith(service);

        for (int i = 1; i <= 8; i++) {
            String lvl = (i % 3 == 0) ? "WARN" : (i == 8 ? "ERROR" : "INFO");
            service.record(1_700_000_000_000L + i, lvl, "dev.akkariin.beacon.Test", "main", "event message #" + i);
        }

        assertEquals(5, service.getBufferSize()); // holds #4..#8

        JsonObject params = new JsonObject();
        params.addProperty("source", "buffer");
        params.addProperty("lines", 10);
        params.addProperty("level", "WARN");

        RpcResponse warnResp = dispatcher.dispatch(
                new RpcRequest("1", "beacon/logs/read", params, 5000),
                clientExecutor
        ).join();
        assertTrue(warnResp.ok());
        JsonArray lines = warnResp.result().getAsJsonObject().getAsJsonArray("lines");
        assertEquals(1, lines.size()); // only #6 in #4..#8 is WARN
        assertTrue(lines.get(0).getAsString().contains("#6"));

        JsonObject subParams = new JsonObject();
        subParams.addProperty("source", "buffer");
        subParams.addProperty("filter", "#8");
        RpcResponse subResp = dispatcher.dispatch(
                new RpcRequest("2", "beacon/logs/read", subParams, 5000),
                clientExecutor
        ).join();
        assertTrue(subResp.ok());
        assertEquals(1, subResp.result().getAsJsonObject().getAsJsonArray("lines").size());
    }

    @Test
    void fileReadAndCopyPathTraversalAndTruncation() throws Exception {
        Path logsDir = tempDir.resolve("logs");
        Files.createDirectories(logsDir);
        Path secretOutside = tempDir.resolve("secret.txt");
        Files.writeString(secretOutside, "TOP_SECRET", StandardCharsets.UTF_8);

        Path latest = logsDir.resolve("latest.log");
        String logContent = "[10:00:00] [Render thread/INFO]: Starting client\n"
                + "[10:00:01] [Render thread/WARN]: Minor warning\n"
                + "[10:00:02] [Render thread/ERROR]: Simulated error\n";
        Files.writeString(latest, logContent, StandardCharsets.UTF_8);

        LogService service = new LogService(100, () -> logsDir);
        RpcDispatcher dispatcher = dispatcherWith(service);

        // Read from file
        JsonObject readFileParams = new JsonObject();
        readFileParams.addProperty("source", "file");
        readFileParams.addProperty("level", "ERROR");
        RpcResponse readResp = dispatcher.dispatch(
                new RpcRequest("r1", "beacon/logs/read", readFileParams, 5000),
                clientExecutor
        ).join();
        assertTrue(readResp.ok());
        JsonArray fileLines = readResp.result().getAsJsonObject().getAsJsonArray("lines");
        assertEquals(1, fileLines.size());
        assertTrue(fileLines.get(0).getAsString().contains("Simulated error"));

        // Copy full file
        JsonObject copyParams = new JsonObject();
        copyParams.addProperty("logFile", "latest.log");
        RpcResponse copyResp = dispatcher.dispatch(
                new RpcRequest("c1", "beacon/logs/copy", copyParams, 5000),
                clientExecutor
        ).join();
        assertTrue(copyResp.ok());
        JsonObject copyJson = copyResp.result().getAsJsonObject();
        assertEquals("latest.log", copyJson.get("fileName").getAsString());
        assertEquals("base64", copyJson.get("encoding").getAsString());
        assertFalse(copyJson.get("truncated").getAsBoolean());
        String decoded = new String(Base64.getDecoder().decode(copyJson.get("contentBase64").getAsString()), StandardCharsets.UTF_8);
        assertEquals(logContent, decoded);
        assertEquals(LogService.sha256Hex(logContent.getBytes(StandardCharsets.UTF_8)), copyJson.get("sha256").getAsString());

        // Copy truncated
        JsonObject truncParams = new JsonObject();
        truncParams.addProperty("logFile", "latest.log");
        truncParams.addProperty("maxBytes", 16);
        RpcResponse truncResp = dispatcher.dispatch(
                new RpcRequest("c2", "beacon/logs/copy", truncParams, 5000),
                clientExecutor
        ).join();
        assertTrue(truncResp.ok());
        assertTrue(truncResp.result().getAsJsonObject().get("truncated").getAsBoolean());
        assertEquals(16, truncResp.result().getAsJsonObject().get("bytes").getAsInt());

        // Reject traversal & absolute path
        for (String badPath : new String[]{"../secret.txt", "sub/../../secret.txt", "/etc/passwd"}) {
            JsonObject badParams = new JsonObject();
            badParams.addProperty("logFile", badPath);
            RpcResponse badResp = dispatcher.dispatch(
                    new RpcRequest("bad", "beacon/logs/copy", badParams, 5000),
                    clientExecutor
            ).join();
            assertFalse(badResp.ok(), "Should reject path: " + badPath);
            assertEquals(RpcErrorCode.INVALID_PARAMS.name(), badResp.error().code());
        }
    }

    @Test
    void fileReadReplacesMalformedUtf8BytesWithoutThrowing() throws Exception {
        Path logsDir = tempDir.resolve("logs-malformed");
        Files.createDirectories(logsDir);
        Path latest = logsDir.resolve("latest.log");
        byte[] prefix = "[10:00:00] [Render thread/INFO]: valid prefix\n[10:00:01] [Render thread/WARN]: bad bytes "
                .getBytes(StandardCharsets.UTF_8);
        byte[] invalid = new byte[]{(byte) 0xFF, (byte) 0xFE};
        byte[] suffix = " end\n[10:00:02] [Render thread/INFO]: after invalid\n"
                .getBytes(StandardCharsets.UTF_8);
        byte[] combined = new byte[prefix.length + invalid.length + suffix.length];
        System.arraycopy(prefix, 0, combined, 0, prefix.length);
        System.arraycopy(invalid, 0, combined, prefix.length, invalid.length);
        System.arraycopy(suffix, 0, combined, prefix.length + invalid.length, suffix.length);
        Files.write(latest, combined);

        LogService service = new LogService(100, () -> logsDir);
        RpcDispatcher dispatcher = dispatcherWith(service);

        JsonObject params = new JsonObject();
        params.addProperty("source", "file");
        params.addProperty("lines", 50);
        RpcResponse resp = dispatcher.dispatch(
                new RpcRequest("m1", "beacon/logs/read", params, 5000),
                clientExecutor
        ).join();

        assertTrue(resp.ok(), "Malformed UTF-8 bytes must be replaced instead of failing RPC");
        JsonArray lines = resp.result().getAsJsonObject().getAsJsonArray("lines");
        assertEquals(3, lines.size());
        assertTrue(lines.get(1).getAsString().contains("\uFFFD"));
        assertTrue(lines.get(2).getAsString().contains("after invalid"));
    }
}
