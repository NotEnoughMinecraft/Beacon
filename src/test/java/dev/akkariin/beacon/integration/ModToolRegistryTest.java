/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.integration;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.akkariin.beacon.config.BeaconConfig;
import dev.akkariin.beacon.ipc.ClientThreadExecutor;
import dev.akkariin.beacon.ipc.ControlMode;
import dev.akkariin.beacon.ipc.RpcDispatcher;
import dev.akkariin.beacon.ipc.RpcErrorCode;
import dev.akkariin.beacon.ipc.RpcException;
import dev.akkariin.beacon.ipc.RpcRequest;
import dev.akkariin.beacon.ipc.RpcResponse;
import dev.akkariin.beacon.safety.SafetyController;
import dev.akkariin.beacon.service.server.ServerAndIntegrationRpcRegistrar;
import dev.akkariin.beacon.service.server.ServerConnectionService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.*;

class ModToolRegistryTest {

    private SafetyController safetyController;
    private ClientThreadExecutor clientExecutor;

    @AfterEach
    void tearDown() {
        ModToolRegistry.getInstance().clear();
        if (safetyController != null) {
            safetyController.shutdown();
        }
        if (clientExecutor != null) {
            clientExecutor.shutdown();
        }
    }

    private RpcDispatcher createDispatcher(ModToolRegistry registry) {
        safetyController = new SafetyController(BeaconConfig.createDefault());
        clientExecutor = ClientThreadExecutor.directForTest();
        RpcDispatcher dispatcher = new RpcDispatcher(safetyController);
        new ServerAndIntegrationRpcRegistrar(registry, new ServerConnectionService()).registerAll(dispatcher);
        return dispatcher;
    }

    private static JsonObject schemaWithRequired(String... requiredFields) {
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");
        JsonObject props = new JsonObject();
        JsonArray req = new JsonArray();
        for (String field : requiredFields) {
            JsonObject p = new JsonObject();
            p.addProperty("type", "string");
            props.add(field, p);
            req.add(field);
        }
        schema.add("properties", props);
        schema.add("required", req);
        return schema;
    }

    @Test
    void validatesDefinitionsAndDefensiveCopiesSchema() {
        assertThrows(IllegalArgumentException.class,
                () -> new ModToolDefinition("bad:id", "tool", "desc", ControlMode.READ_ONLY, null));
        assertThrows(IllegalArgumentException.class,
                () -> new ModToolDefinition("mod", "bad:name", "desc", ControlMode.READ_ONLY, null));
        assertThrows(IllegalArgumentException.class,
                () -> new ModToolDefinition("UPPER", "tool", "desc", ControlMode.READ_ONLY, null));

        JsonObject nonObjectSchema = new JsonObject();
        nonObjectSchema.addProperty("type", "array");
        assertThrows(IllegalArgumentException.class,
                () -> new ModToolDefinition("mod", "tool", "desc", ControlMode.READ_ONLY, nonObjectSchema));

        JsonObject mutableSchema = schemaWithRequired("target");
        ModToolDefinition def = new ModToolDefinition("mod", "tool", "desc", ControlMode.READ_ONLY, mutableSchema);
        mutableSchema.addProperty("mutated", true);
        assertFalse(def.inputSchema().has("mutated"));

        JsonObject exported = def.inputSchema();
        exported.addProperty("mutated2", true);
        assertFalse(def.inputSchema().has("mutated2"));
    }

    @Test
    void registersListsFiltersDescribesAndUnregistersCleanly() {
        ModToolRegistry registry = new ModToolRegistry();
        registry.registerSync(
                new ModToolDefinition("alpha", "status", "Read Alpha status", ControlMode.READ_ONLY, schemaWithRequired()),
                ctx -> {
                    JsonObject out = new JsonObject();
                    out.addProperty("ok", true);
                    return out;
                }
        );
        registry.registerSync(
                new ModToolDefinition("alpha", "apply", "Apply Alpha change", ControlMode.MUTATING, schemaWithRequired("mode")),
                ctx -> {
                    JsonObject out = new JsonObject();
                    out.addProperty("mode", ctx.reqString("mode"));
                    return out;
                }
        );
        registry.registerSync(
                new ModToolDefinition("beta", "status", "Read Beta status", ControlMode.READ_ONLY, schemaWithRequired()),
                ctx -> new JsonObject()
        );

        RpcDispatcher dispatcher = createDispatcher(registry);

        // beacon/mods/list includes dynamicTools summary
        RpcResponse modsResp = dispatcher.dispatch(
                new RpcRequest("m1", "beacon/mods/list", new JsonObject(), 5000),
                clientExecutor
        ).join();
        assertTrue(modsResp.ok());
        JsonObject summary = modsResp.result().getAsJsonObject().getAsJsonObject("dynamicTools");
        assertEquals(3, summary.get("count").getAsInt());
        assertEquals(2, summary.getAsJsonArray("modIds").size());

        // Compact list omits inputSchema by default
        RpcResponse listResp = dispatcher.dispatch(
                new RpcRequest("l1", "beacon/mod_tools/list", new JsonObject(), 5000),
                clientExecutor
        ).join();
        assertTrue(listResp.ok());
        JsonObject listJson = listResp.result().getAsJsonObject();
        assertEquals(3, listJson.get("count").getAsInt());
        assertEquals(3, listJson.get("totalCount").getAsInt());
        JsonArray tools = listJson.getAsJsonArray("tools");
        assertFalse(tools.get(0).getAsJsonObject().has("inputSchema"));

        // Filter by modId + text + includeSchema
        JsonObject filterParams = new JsonObject();
        filterParams.addProperty("modId", "alpha");
        filterParams.addProperty("filter", "CHANGE");
        filterParams.addProperty("includeSchema", true);
        RpcResponse filteredResp = dispatcher.dispatch(
                new RpcRequest("l2", "beacon/mod_tools/list", filterParams, 5000),
                clientExecutor
        ).join();
        assertTrue(filteredResp.ok());
        JsonObject filteredJson = filteredResp.result().getAsJsonObject();
        assertEquals(1, filteredJson.get("count").getAsInt());
        assertEquals(3, filteredJson.get("totalCount").getAsInt());
        JsonObject matched = filteredJson.getAsJsonArray("tools").get(0).getAsJsonObject();
        assertEquals("alpha:apply", matched.get("name").getAsString());
        assertTrue(matched.has("inputSchema"));

        // Describe by canonical name
        JsonObject descParams = new JsonObject();
        descParams.addProperty("name", "alpha:apply");
        RpcResponse descResp = dispatcher.dispatch(
                new RpcRequest("d1", "beacon/mod_tools/list", descParams, 5000),
                clientExecutor
        ).join();
        assertTrue(descResp.ok());
        assertEquals("MUTATING", descResp.result().getAsJsonObject().get("mode").getAsString());
        assertTrue(descResp.result().getAsJsonObject().has("inputSchema"));

        // Ambiguous bare name fails cleanly
        JsonObject ambigParams = new JsonObject();
        ambigParams.addProperty("name", "status");
        RpcResponse ambigResp = dispatcher.dispatch(
                new RpcRequest("d2", "beacon/mod_tools/list", ambigParams, 5000),
                clientExecutor
        ).join();
        assertFalse(ambigResp.ok());
        assertEquals(RpcErrorCode.INVALID_PARAMS.name(), ambigResp.error().code());
        assertEquals(2, ambigResp.error().details().getAsJsonArray("matches").size());

        // Disambiguating with modId works
        ambigParams.addProperty("modId", "beta");
        RpcResponse disambigResp = dispatcher.dispatch(
                new RpcRequest("d3", "beacon/mod_tools/list", ambigParams, 5000),
                clientExecutor
        ).join();
        assertTrue(disambigResp.ok());
        assertEquals("beta:status", disambigResp.result().getAsJsonObject().get("name").getAsString());

        // modId mismatch with canonical name fails
        JsonObject mismatchParams = new JsonObject();
        mismatchParams.addProperty("name", "alpha:apply");
        mismatchParams.addProperty("modId", "beta");
        RpcResponse mismatchResp = dispatcher.dispatch(
                new RpcRequest("d4", "beacon/mod_tools/list", mismatchParams, 5000),
                clientExecutor
        ).join();
        assertFalse(mismatchResp.ok());
        assertEquals(RpcErrorCode.INVALID_PARAMS.name(), mismatchResp.error().code());

        // Unregister all for alpha
        assertEquals(2, registry.unregisterAll("alpha"));
        assertEquals(1, registry.size());
        assertTrue(registry.unregister("beta", "status"));
        assertTrue(registry.isEmpty());
    }

    @Test
    void enforcesPerToolSafetyModesReadOnlyOnlyAndRequiredArgs() {
        ModToolRegistry registry = new ModToolRegistry();
        registry.register(
                new ModToolDefinition("demo", "read", "Read async value", ControlMode.READ_ONLY, schemaWithRequired()),
                ctx -> CompletableFuture.supplyAsync(() -> {
                    JsonObject out = new JsonObject();
                    out.addProperty("n", ctx.optInt("n", 7));
                    out.addProperty("flag", ctx.optBoolean("flag", true));
                    return out;
                })
        );
        registry.registerSync(
                new ModToolDefinition("demo", "write", "Mutate state", ControlMode.MUTATING, schemaWithRequired("value")),
                ctx -> {
                    String value = ctx.reqString("value");
                    if ("boom".equals(value)) {
                        throw new RpcException(RpcErrorCode.EXECUTION_ERROR, "Simulated failure");
                    }
                    JsonObject out = new JsonObject();
                    out.addProperty("written", value);
                    return out;
                }
        );

        RpcDispatcher dispatcher = createDispatcher(registry);

        // Unknown tool returns METHOD_NOT_FOUND without starting control lease
        JsonObject unknownCall = new JsonObject();
        unknownCall.addProperty("name", "demo:missing");
        RpcResponse unknownResp = dispatcher.dispatch(
                new RpcRequest("c0", "beacon/mod_tools/call", unknownCall, 5000),
                clientExecutor
        ).join();
        assertFalse(unknownResp.ok());
        assertEquals(RpcErrorCode.METHOD_NOT_FOUND.name(), unknownResp.error().code());
        assertFalse(safetyController.getSnapshot().inputBlocked());

        // readOnlyOnly allows READ_ONLY tool and does not enter ACTIVE_CONTROL
        JsonObject roCall = new JsonObject();
        roCall.addProperty("name", "read"); // unique bare name
        roCall.addProperty("readOnlyOnly", true);
        JsonObject roArgs = new JsonObject();
        roArgs.addProperty("n", 42);
        roCall.add("args", roArgs);
        RpcResponse roResp = dispatcher.dispatch(
                new RpcRequest("c1", "beacon/mod_tools/call", roCall, 5000),
                clientExecutor
        ).join();
        assertTrue(roResp.ok());
        assertEquals("READ_ONLY", roResp.result().getAsJsonObject().get("mode").getAsString());
        assertEquals(42, roResp.result().getAsJsonObject().getAsJsonObject("result").get("n").getAsInt());
        assertFalse(safetyController.getSnapshot().inputBlocked());

        // readOnlyOnly rejects MUTATING tool atomically without acquiring control
        JsonObject blockedCall = new JsonObject();
        blockedCall.addProperty("name", "demo:write");
        blockedCall.addProperty("readOnlyOnly", true);
        JsonObject blockedArgs = new JsonObject();
        blockedArgs.addProperty("value", "nope");
        blockedCall.add("args", blockedArgs);
        RpcResponse blockedResp = dispatcher.dispatch(
                new RpcRequest("c2", "beacon/mod_tools/call", blockedCall, 5000),
                clientExecutor
        ).join();
        assertFalse(blockedResp.ok());
        assertEquals(RpcErrorCode.INVALID_PARAMS.name(), blockedResp.error().code());
        assertEquals("READ_ONLY_VIOLATION", blockedResp.error().details().get("reason").getAsString());
        assertFalse(safetyController.getSnapshot().inputBlocked());

        // Required args validated before invoking handler
        JsonObject missingReq = new JsonObject();
        missingReq.addProperty("name", "demo:write");
        missingReq.add("args", new JsonObject());
        RpcResponse missingReqResp = dispatcher.dispatch(
                new RpcRequest("c3", "beacon/mod_tools/call", missingReq, 5000),
                clientExecutor
        ).join();
        assertFalse(missingReqResp.ok());
        assertEquals(RpcErrorCode.INVALID_PARAMS.name(), missingReqResp.error().code());
        assertEquals("value", missingReqResp.error().details().get("missingArg").getAsString());
        assertFalse(safetyController.getSnapshot().inputBlocked());

        // MUTATING call enters ACTIVE_CONTROL and attaches mode metadata on failure
        JsonObject boomCall = new JsonObject();
        boomCall.addProperty("name", "demo:write");
        JsonObject boomArgs = new JsonObject();
        boomArgs.addProperty("value", "boom");
        boomCall.add("args", boomArgs);
        RpcResponse boomResp = dispatcher.dispatch(
                new RpcRequest("c4", "beacon/mod_tools/call", boomCall, 5000),
                clientExecutor
        ).join();
        assertFalse(boomResp.ok());
        assertEquals(RpcErrorCode.EXECUTION_ERROR.name(), boomResp.error().code());
        assertEquals("MUTATING", boomResp.error().details().get("mode").getAsString());
        assertTrue(safetyController.getSnapshot().inputBlocked());

        // MUTATING call succeeds when unlocked
        JsonObject writeCall = new JsonObject();
        writeCall.addProperty("name", "demo:write");
        JsonObject writeArgs = new JsonObject();
        writeArgs.addProperty("value", "ok");
        writeCall.add("args", writeArgs);
        RpcResponse writeResp = dispatcher.dispatch(
                new RpcRequest("c5", "beacon/mod_tools/call", writeCall, 5000),
                clientExecutor
        ).join();
        assertTrue(writeResp.ok());
        assertEquals("ok", writeResp.result().getAsJsonObject().getAsJsonObject("result").get("written").getAsString());

        // After player abort, READ_ONLY dynamic tool still works while MUTATING is blocked
        safetyController.triggerAbort("hotkey");
        RpcResponse roWhileAborted = dispatcher.dispatch(
                new RpcRequest("c6", "beacon/mod_tools/call", roCall, 5000),
                clientExecutor
        ).join();
        assertTrue(roWhileAborted.ok());

        RpcResponse mutWhileAborted = dispatcher.dispatch(
                new RpcRequest("c7", "beacon/mod_tools/call", writeCall, 5000),
                clientExecutor
        ).join();
        assertFalse(mutWhileAborted.ok());
        assertEquals(RpcErrorCode.AI_CONTROL_ABORTED.name(), mutWhileAborted.error().code());
    }
}
