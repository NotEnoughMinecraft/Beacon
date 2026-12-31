/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.e2e;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.akkariin.beacon.agent.BeaconAgent;
import dev.akkariin.beacon.config.BeaconConfig;
import dev.akkariin.beacon.integration.ModToolDefinition;
import dev.akkariin.beacon.integration.ModToolRegistry;
import dev.akkariin.beacon.ipc.ClientThreadExecutor;
import dev.akkariin.beacon.ipc.ControlMode;
import dev.akkariin.beacon.ipc.IpcServer;
import dev.akkariin.beacon.ipc.RpcDispatcher;
import dev.akkariin.beacon.ipc.RuntimeDiscoveryFile;
import dev.akkariin.beacon.safety.SafetyController;
import dev.akkariin.beacon.service.debug.BytecodeService;
import dev.akkariin.beacon.service.debug.ChatService;
import dev.akkariin.beacon.service.debug.DebugRpcRegistrar;
import dev.akkariin.beacon.service.debug.FabricEventService;
import dev.akkariin.beacon.service.debug.JvmInspectService;
import dev.akkariin.beacon.service.debug.LogService;
import dev.akkariin.beacon.service.debug.MixinAuditService;
import dev.akkariin.beacon.service.debug.OptionsDebugService;
import dev.akkariin.beacon.service.debug.PacketCaptureService;
import dev.akkariin.beacon.service.server.ServerAndIntegrationRpcRegistrar;
import dev.akkariin.beacon.service.server.ServerConnectionService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.concurrent.TimeUnit;
import java.util.jar.Attributes;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end black-box acceptance test exercising:
 * real Node mcp-bridge (stdio NDJSON) <-> real Java IpcServer (HTTP + Bearer + beacon-runtime.json)
 * <-> RpcDispatcher + SafetyController + LogService + ModToolRegistry + BytecodeService
 * inside a forked JVM launched with a real {@code -javaagent} ({@link BeaconAgent}).
 */
class LiveBridgeAndAgentE2ETest {

    private static final Gson GSON = new Gson();

    public static class LiveRedefineTarget {
        public int value() {
            return 42;
        }
    }

    /**
     * Forked JVM entrypoint launched with {@code -javaagent:<agent.jar>}.
     */
    public static final class AgentIpcHarnessMain {
        public static void main(String[] args) throws Exception {
            Path configDir = Path.of(args[0]);
            Path logsDir = Path.of(args[1]);
            Files.createDirectories(configDir);
            Files.createDirectories(logsDir);

            BeaconConfig config = BeaconConfig.createForTest("127.0.0.1", 0, "live-e2e-token-123", true);
            SafetyController safety = new SafetyController(config);
            ClientThreadExecutor clientExecutor = ClientThreadExecutor.directForTest();
            RpcDispatcher dispatcher = new RpcDispatcher(safety);

            LogService logService = new LogService(100, () -> logsDir);
            logService.record(System.currentTimeMillis(), "INFO", "BeaconHarness", "main", "Harness boot OK");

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

            ModToolRegistry modToolRegistry = new ModToolRegistry();
            JsonObject readSchema = new JsonObject();
            readSchema.addProperty("type", "object");
            JsonObject readProps = new JsonObject();
            JsonObject msgProp = new JsonObject();
            msgProp.addProperty("type", "string");
            readProps.add("msg", msgProp);
            readSchema.add("properties", readProps);
            modToolRegistry.registerSync(
                    new ModToolDefinition("samplemod", "echo", "Echoes a message", ControlMode.READ_ONLY, readSchema),
                    ctx -> {
                        JsonObject out = new JsonObject();
                        out.addProperty("echo", ctx.optString("msg", "default"));
                        return out;
                    }
            );
            modToolRegistry.registerSync(
                    new ModToolDefinition("samplemod", "mutate", "Performs a sample mutation", ControlMode.MUTATING, null),
                    ctx -> {
                        JsonObject out = new JsonObject();
                        out.addProperty("changed", true);
                        return out;
                    }
            );
            new ServerAndIntegrationRpcRegistrar(
                    modToolRegistry,
                    new ServerConnectionService()
            ).registerAll(dispatcher);

            // Ensure target class is loaded before live export/redefine
            LiveRedefineTarget target = new LiveRedefineTarget();
            dispatcher.registerSync("beacon/test/sample_value", ControlMode.READ_ONLY, ctx -> {
                JsonObject res = new JsonObject();
                res.addProperty("value", target.value());
                res.addProperty("agentAttached", BeaconAgent.isAttached());
                return res;
            });

            IpcServer ipc = new IpcServer(config, dispatcher, clientExecutor, configDir);
            ipc.setHealthSnapshotSupplier(() -> new IpcServer.HealthSnapshot(true, null));
            ipc.start();

            System.out.println("HARNESS_READY port=" + ipc.getPort());
            System.out.flush();

            // Block until stdin closes
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
                reader.readLine();
            } finally {
                ipc.stop();
                safety.shutdown();
                clientExecutor.shutdown();
            }
        }
    }

    @Test
    void nodeMcpBridgeTalksToRealJavaIpcAndRealJavaAgent(@TempDir Path tempDir) throws Exception {
        Path agentJar = tempDir.resolve("beacon-test-agent.jar");
        createAgentManifestJar(agentJar);

        Path configDir = tempDir.resolve("mc-config");
        Path logsDir = tempDir.resolve("mc-logs");
        Path mcpWorkspace = tempDir.resolve("mcp-workspace");
        Files.createDirectories(logsDir);
        Files.createDirectories(mcpWorkspace);
        String latestLogText = "[12:00:00] [main/INFO]: Live E2E log line\n";
        Files.writeString(logsDir.resolve("latest.log"), latestLogText, StandardCharsets.UTF_8);

        Path bridgeDir = resolveMcpBridgeDir();
        Path bridgeEntry = bridgeDir.resolve("src").resolve("index.mjs");
        assertTrue(Files.isRegularFile(bridgeEntry), "Expected mcp-bridge entrypoint at " + bridgeEntry);

        String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String classpath = System.getProperty("java.class.path");

        Process javaProc = new ProcessBuilder(
                javaBin,
                "-javaagent:" + agentJar.toAbsolutePath(),
                "-cp", classpath,
                AgentIpcHarnessMain.class.getName(),
                configDir.toAbsolutePath().toString(),
                logsDir.toAbsolutePath().toString()
        ).redirectErrorStream(false).start();

        Process nodeProc = null;
        try (BufferedReader javaOut = new BufferedReader(new InputStreamReader(javaProc.getInputStream(), StandardCharsets.UTF_8));
             BufferedWriter javaIn = new BufferedWriter(new OutputStreamWriter(javaProc.getOutputStream(), StandardCharsets.UTF_8))) {

            String readyLine = javaOut.readLine();
            assertNotNull(readyLine, "Java harness exited before becoming ready");
            assertTrue(readyLine.startsWith("HARNESS_READY port="), "Unexpected harness line: " + readyLine);

            Path runtimeFile = configDir.resolve(RuntimeDiscoveryFile.FILE_NAME);
            assertTrue(Files.isRegularFile(runtimeFile), "Expected beacon-runtime.json to exist");

            ProcessBuilder nodePb = new ProcessBuilder("node", bridgeEntry.toAbsolutePath().toString());
            nodePb.directory(mcpWorkspace.toFile());
            nodePb.environment().put("BEACON_RUNTIME_FILE", runtimeFile.toAbsolutePath().toString());
            nodePb.environment().put("BEACON_MCP_WORKSPACE_DIR", mcpWorkspace.toAbsolutePath().toString());
            nodeProc = nodePb.start();

            BufferedReader nodeOut = new BufferedReader(new InputStreamReader(nodeProc.getInputStream(), StandardCharsets.UTF_8));
            BufferedWriter nodeIn = new BufferedWriter(new OutputStreamWriter(nodeProc.getOutputStream(), StandardCharsets.UTF_8));

            int seq = 1;
            // 1. Standard MCP initialize + tools/list + resources/list
            JsonObject initResp = sendMcpRequest(nodeIn, nodeOut, seq++, "initialize", jsonObj(
                    "protocolVersion", "2025-03-26",
                    "clientInfo", jsonObj("name", "live-e2e", "version", "1.0"),
                    "capabilities", new JsonObject()
            ));
            assertEquals("2025-03-26", initResp.getAsJsonObject("result").get("protocolVersion").getAsString());
            sendMcpNotification(nodeIn, "notifications/initialized", new JsonObject());

            JsonObject toolsResp = sendMcpRequest(nodeIn, nodeOut, seq++, "tools/list", new JsonObject());
            assertEquals(41, toolsResp.getAsJsonObject("result").getAsJsonArray("tools").size());

            // 2. Real beacon_health + beacon://status via BEACON_RUNTIME_FILE + Bearer auth
            JsonObject healthTool = callTool(nodeIn, nodeOut, seq++, "beacon_health", new JsonObject());
            assertFalse(healthTool.get("isError").getAsBoolean());
            JsonObject healthPayload = parseToolTextJson(healthTool);
            assertTrue(healthPayload.get("ok").getAsBoolean());
            assertTrue(healthPayload.get("inWorld").getAsBoolean());
            assertTrue(healthPayload.getAsJsonObject("bridge").get("authConfigured").getAsBoolean());

            JsonObject statusResource = sendMcpRequest(nodeIn, nodeOut, seq++, "resources/read", jsonObj("uri", "beacon://status"));
            JsonObject statusJson = JsonParser.parseString(
                    statusResource.getAsJsonObject("result").getAsJsonArray("contents").get(0).getAsJsonObject().get("text").getAsString()
            ).getAsJsonObject();
            assertTrue(statusJson.get("ok").getAsBoolean());

            // 3. Real LogService read + copy through Node bridge
            JsonObject logsCopy = callTool(nodeIn, nodeOut, seq++, "beacon_logs_copy", jsonObj("logFile", "latest.log"));
            assertFalse(logsCopy.get("isError").getAsBoolean());
            JsonObject logMeta = parseToolTextJson(logsCopy);
            Path copiedPath = Path.of(logMeta.get("destPath").getAsString());
            assertEquals(latestLogText, Files.readString(copiedPath, StandardCharsets.UTF_8));

            // 4. Real -javaagent capabilities + live export + redefine + live verify + restore
            JsonObject capTool = callTool(nodeIn, nodeOut, seq++, "beacon_bytecode_patch", jsonObj("action", "capabilities"));
            assertFalse(capTool.get("isError").getAsBoolean());
            JsonObject caps = parseToolTextJson(capTool);
            assertTrue(caps.get("instrumentationAttached").getAsBoolean(), "Real -javaagent must be attached");
            assertTrue(caps.get("canRedefine").getAsBoolean());
            assertTrue(caps.get("canRetransform").getAsBoolean());

            JsonObject exportTool = callTool(nodeIn, nodeOut, seq++, "beacon_bytecode_export", jsonObj(
                    "className", LiveRedefineTarget.class.getName(),
                    "source", "live",
                    "format", "both",
                    "saveToMcpDir", true
            ));
            assertFalse(exportTool.get("isError").getAsBoolean());
            JsonObject exportJson = parseToolTextJson(exportTool);
            assertEquals("live", exportJson.get("source").getAsString());
            assertTrue(exportJson.get("hasInstrumentation").getAsBoolean());
            assertTrue(Files.isRegularFile(Path.of(exportJson.get("savedPath").getAsString())));
            assertTrue(Files.isRegularFile(Path.of(exportJson.get("savedAsmPath").getAsString())));

            // Verify baseline live method returns 42
            assertEquals(42, readSampleValueOverHttp(runtimeFile));

            // Redefine LiveRedefineTarget.value() -> 99 via MCP bridge -> Java IpcServer -> BeaconAgent Instrumentation
            byte[] liveOrigBytes = Base64.getDecoder().decode(exportJson.get("base64").getAsString());
            byte[] patchedBytes = patchReturnIntMethod(liveOrigBytes, "value", 99);
            JsonObject redefineTool = callTool(nodeIn, nodeOut, seq++, "beacon_bytecode_patch", jsonObj(
                    "action", "redefine",
                    "className", LiveRedefineTarget.class.getName(),
                    "classBytesBase64", Base64.getEncoder().encodeToString(patchedBytes)
            ));
            assertFalse(redefineTool.get("isError").getAsBoolean(), "redefine failed: " + redefineTool);
            JsonObject redefineJson = parseToolTextJson(redefineTool);
            assertTrue(redefineJson.get("patched").getAsBoolean());
            assertTrue(redefineJson.get("originalSnapshotted").getAsBoolean());
            assertEquals(99, readSampleValueOverHttp(runtimeFile));

            // Invalid bytecode -> BYTECODE_PATCH_FAILED error loop through Node bridge
            JsonObject badRedefine = callTool(nodeIn, nodeOut, seq++, "beacon_bytecode_patch", jsonObj(
                    "action", "redefine",
                    "className", LiveRedefineTarget.class.getName(),
                    "classBytesBase64", Base64.getEncoder().encodeToString(new byte[]{0, 1, 2, 3, 4, 5})
            ));
            assertTrue(badRedefine.get("isError").getAsBoolean());
            assertEquals("BYTECODE_PATCH_FAILED", parseToolTextJson(badRedefine).get("code").getAsString());

            // Restore original bytecode -> returns 42 again
            JsonObject restoreTool = callTool(nodeIn, nodeOut, seq++, "beacon_bytecode_patch", jsonObj(
                    "action", "restore",
                    "className", LiveRedefineTarget.class.getName()
            ));
            assertFalse(restoreTool.get("isError").getAsBoolean(), "restore failed: " + restoreTool);
            assertTrue(parseToolTextJson(restoreTool).get("restored").getAsBoolean());
            assertEquals(42, readSampleValueOverHttp(runtimeFile));

            // 5. Real dynamic mod tool list/describe/call/eval-enforcement & METHOD_NOT_FOUND loop
            JsonObject listedTools = callTool(nodeIn, nodeOut, seq++, "beacon_mod_tool", jsonObj("action", "list"));
            assertFalse(listedTools.get("isError").getAsBoolean(), "list failed: " + listedTools);
            JsonObject listedJson = parseToolTextJson(listedTools);
            assertEquals(2, listedJson.get("count").getAsInt());

            JsonObject described = callTool(nodeIn, nodeOut, seq++, "beacon_mod_tool", jsonObj(
                    "action", "describe",
                    "name", "samplemod:echo"
            ));
            assertFalse(described.get("isError").getAsBoolean(), "describe failed: " + described);
            assertTrue(parseToolTextJson(described).has("inputSchema"));

            JsonObject echoRes = callTool(nodeIn, nodeOut, seq++, "beacon_mod_tool", jsonObj(
                    "action", "call",
                    "name", "samplemod:echo",
                    "args", jsonObj("msg", "hello")
            ));
            assertFalse(echoRes.get("isError").getAsBoolean(), "echo failed: " + echoRes);
            assertEquals("hello", parseToolTextJson(echoRes).getAsJsonObject("result").get("echo").getAsString());

            JsonObject evalReadMod = callTool(nodeIn, nodeOut, seq++, "beacon_eval", jsonObj(
                    "expr", "await beacon.modTool({ action: 'call', name: 'samplemod:echo', args: { msg: 'eval' } })"
            ));
            assertFalse(evalReadMod.get("isError").getAsBoolean(), "eval read mod tool failed: " + evalReadMod);
            assertEquals("eval", parseToolTextJson(evalReadMod).getAsJsonObject("result").getAsJsonObject("result").get("echo").getAsString());

            JsonObject evalMutMod = callTool(nodeIn, nodeOut, seq++, "beacon_eval", jsonObj(
                    "expr", "await beacon.modTool({ action: 'call', name: 'samplemod:mutate', args: {} })"
            ));
            assertTrue(evalMutMod.get("isError").getAsBoolean(), "eval mutating mod tool should fail");
            assertEquals("READ_ONLY_VIOLATION", parseToolTextJson(evalMutMod).getAsJsonObject("error").get("code").getAsString());

            JsonObject missingModTool = callTool(nodeIn, nodeOut, seq++, "beacon_mod_tool", jsonObj(
                    "action", "call",
                    "name", "samplemod:missing"
            ));
            assertTrue(missingModTool.get("isError").getAsBoolean());
            assertEquals("METHOD_NOT_FOUND", parseToolTextJson(missingModTool).get("code").getAsString());

            // 6. Real SafetyController session lock/unlock via MCP bridge
            JsonObject beginSess = callTool(nodeIn, nodeOut, seq++, "beacon_control_session", jsonObj(
                    "action", "begin",
                    "label", "Live Bridge E2E",
                    "ttlMs", 10000
            ));
            assertFalse(beginSess.get("isError").getAsBoolean());
            JsonObject beginJson = parseToolTextJson(beginSess);
            assertTrue(beginJson.get("inputBlocked").getAsBoolean());
            String sid = beginJson.get("activeSessionId").getAsString();

            JsonObject safetyStatus = callTool(nodeIn, nodeOut, seq++, "beacon_safety_status", new JsonObject());
            assertTrue(parseToolTextJson(safetyStatus).get("inputBlocked").getAsBoolean());

            JsonObject endSess = callTool(nodeIn, nodeOut, seq++, "beacon_control_session", jsonObj(
                    "action", "end",
                    "sessionId", sid
            ));
            assertFalse(endSess.get("isError").getAsBoolean());
            assertFalse(parseToolTextJson(endSess).get("sessionActive").getAsBoolean());

            JsonObject statusAfterEnd = callTool(nodeIn, nodeOut, seq++, "beacon_safety_status", new JsonObject());
            assertFalse(parseToolTextJson(statusAfterEnd).get("inputBlocked").getAsBoolean());

            // Clean shutdown of both processes & verify runtime discovery file deleted
            nodeIn.close();
            assertTrue(nodeProc.waitFor(5, TimeUnit.SECONDS));
            javaIn.write("quit\n");
            javaIn.flush();
            assertTrue(javaProc.waitFor(10, TimeUnit.SECONDS));
            assertEquals(0, javaProc.exitValue());
            assertFalse(Files.exists(runtimeFile), "beacon-runtime.json must be removed after Java IPC shutdown");
        } finally {
            if (nodeProc != null && nodeProc.isAlive()) {
                nodeProc.destroyForcibly();
            }
            if (javaProc.isAlive()) {
                javaProc.destroyForcibly();
            }
        }
    }

    private static int readSampleValueOverHttp(Path runtimeFile) throws Exception {
        JsonObject rt = JsonParser.parseString(Files.readString(runtimeFile)).getAsJsonObject();
        String url = "http://" + rt.get("host").getAsString() + ":" + rt.get("port").getAsInt() + "/rpc";
        String token = rt.get("token").getAsString();
        var client = java.net.http.HttpClient.newHttpClient();
        var req = java.net.http.HttpRequest.newBuilder(java.net.URI.create(url))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + token)
                .POST(java.net.http.HttpRequest.BodyPublishers.ofString(
                        "{\"id\":\"sv\",\"method\":\"beacon/test/sample_value\",\"params\":{}}"
                ))
                .build();
        var resp = client.send(req, java.net.http.HttpResponse.BodyHandlers.ofString());
        assertEquals(200, resp.statusCode());
        JsonObject env = JsonParser.parseString(resp.body()).getAsJsonObject();
        assertTrue(env.get("ok").getAsBoolean());
        return env.getAsJsonObject("result").get("value").getAsInt();
    }

    private static JsonObject callTool(BufferedWriter in, BufferedReader out, int id, String name, JsonObject args) throws IOException {
        JsonObject resp = sendMcpRequest(in, out, id, "tools/call", jsonObj("name", name, "arguments", args));
        assertNull(resp.get("error"), "Unexpected JSON-RPC error calling " + name + ": " + resp);
        return resp.getAsJsonObject("result");
    }

    private static JsonObject parseToolTextJson(JsonObject toolResult) {
        JsonArray content = toolResult.getAsJsonArray("content");
        assertNotNull(content);
        assertTrue(content.size() >= 1);
        return JsonParser.parseString(content.get(0).getAsJsonObject().get("text").getAsString()).getAsJsonObject();
    }

    private static JsonObject sendMcpRequest(BufferedWriter in, BufferedReader out, int id, String method, JsonObject params) throws IOException {
        JsonObject req = new JsonObject();
        req.addProperty("jsonrpc", "2.0");
        req.addProperty("id", id);
        req.addProperty("method", method);
        req.add("params", params);
        in.write(GSON.toJson(req));
        in.write('\n');
        in.flush();

        String line = out.readLine();
        assertNotNull(line, "EOF from mcp-bridge waiting for response to " + method);
        return JsonParser.parseString(line).getAsJsonObject();
    }

    private static void sendMcpNotification(BufferedWriter in, String method, JsonObject params) throws IOException {
        JsonObject req = new JsonObject();
        req.addProperty("jsonrpc", "2.0");
        req.addProperty("method", method);
        req.add("params", params);
        in.write(GSON.toJson(req));
        in.write('\n');
        in.flush();
    }

    private static JsonObject jsonObj(Object... kv) {
        JsonObject obj = new JsonObject();
        for (int i = 0; i < kv.length; i += 2) {
            String k = (String) kv[i];
            Object v = kv[i + 1];
            switch (v) {
                case String s -> obj.addProperty(k, s);
                case Number n -> obj.addProperty(k, n);
                case Boolean b -> obj.addProperty(k, b);
                case com.google.gson.JsonElement el -> obj.add(k, el);
                case null -> obj.add(k, com.google.gson.JsonNull.INSTANCE);
                default -> throw new IllegalArgumentException("Unsupported value: " + v);
            }
        }
        return obj;
    }

    private static void createAgentManifestJar(Path jarPath) throws IOException {
        Manifest manifest = new Manifest();
        Attributes attrs = manifest.getMainAttributes();
        attrs.put(Attributes.Name.MANIFEST_VERSION, "1.0");
        attrs.putValue("Premain-Class", BeaconAgent.class.getName());
        attrs.putValue("Agent-Class", BeaconAgent.class.getName());
        attrs.putValue("Can-Redefine-Classes", "true");
        attrs.putValue("Can-Retransform-Classes", "true");
        try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(jarPath), manifest)) {
            // Manifest-only agent jar resolves Premain-Class from system classpath
            jos.flush();
        }
    }

    private static Path resolveMcpBridgeDir() {
        Path current = Path.of("").toAbsolutePath().normalize();
        for (Path dir = current; dir != null; dir = dir.getParent()) {
            Path candidate = dir.resolve("mcp-bridge");
            if (Files.isRegularFile(candidate.resolve("src").resolve("index.mjs"))) {
                return candidate;
            }
        }
        return current.resolve("mcp-bridge");
    }

    private static byte[] patchReturnIntMethod(byte[] origBytes, String methodName, int newReturnValue) {
        org.objectweb.asm.ClassReader cr = new org.objectweb.asm.ClassReader(origBytes);
        ClassWriter cw = new ClassWriter(cr, ClassWriter.COMPUTE_FRAMES);
        cr.accept(new org.objectweb.asm.ClassVisitor(Opcodes.ASM9, cw) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                MethodVisitor mv = super.visitMethod(access, name, descriptor, signature, exceptions);
                if (methodName.equals(name) && "()I".equals(descriptor)) {
                    mv.visitCode();
                    mv.visitIntInsn(Opcodes.BIPUSH, newReturnValue);
                    mv.visitInsn(Opcodes.IRETURN);
                    mv.visitMaxs(1, 1);
                    mv.visitEnd();
                    return null;
                }
                return mv;
            }
        }, 0);
        return cw.toByteArray();
    }
}
