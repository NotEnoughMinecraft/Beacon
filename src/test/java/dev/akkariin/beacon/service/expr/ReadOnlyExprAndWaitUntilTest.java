/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.service.expr;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.akkariin.beacon.config.BeaconConfig;
import dev.akkariin.beacon.ipc.ClientThreadExecutor;
import dev.akkariin.beacon.ipc.ControlMode;
import dev.akkariin.beacon.ipc.RpcContext;
import dev.akkariin.beacon.ipc.RpcDispatcher;
import dev.akkariin.beacon.ipc.RpcErrorCode;
import dev.akkariin.beacon.ipc.RpcException;
import dev.akkariin.beacon.ipc.RpcRequest;
import dev.akkariin.beacon.safety.SafetyController;
import org.junit.jupiter.api.Test;

import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ReadOnlyExprAndWaitUntilTest {

    private static BeaconConfig defaultConfig() {
        return new BeaconConfig(
                BeaconConfig.DEFAULT_HOST,
                BeaconConfig.DEFAULT_PORT,
                "test-token",
                true,
                BeaconConfig.DEFAULT_ABORT_KEY,
                BeaconConfig.DEFAULT_SESSION_TTL_MS,
                BeaconConfig.DEFAULT_RPC_TIMEOUT_MS
        );
    }

    private static JsonObject buildSnapshot(
            double health,
            double x,
            double y,
            double z,
            String screenClass,
            long chatSeq,
            String chatText,
            int diamondCount
    ) {
        JsonObject root = new JsonObject();
        root.addProperty("inWorld", true);
        root.addProperty("gameTime", 100L + chatSeq);
        root.addProperty("latestChatSeq", chatSeq);
        root.addProperty("latestPacketSeq", 5L);

        JsonObject player = new JsonObject();
        player.addProperty("health", health);
        JsonObject pos = new JsonObject();
        pos.addProperty("x", x);
        pos.addProperty("y", y);
        pos.addProperty("z", z);
        player.add("pos", pos);
        JsonObject flags = new JsonObject();
        flags.addProperty("onGround", true);
        player.add("flags", flags);
        JsonArray effects = new JsonArray();
        JsonObject eff = new JsonObject();
        eff.addProperty("id", "minecraft:speed");
        effects.add(eff);
        player.add("activeEffects", effects);
        root.add("player", player);

        JsonObject screen = new JsonObject();
        screen.addProperty("active", screenClass != null);
        if (screenClass != null) {
            screen.addProperty("className", screenClass);
            screen.addProperty("title", "Chest Screen");
        }
        root.add("screen", screen);

        JsonObject inv = new JsonObject();
        JsonArray slots = new JsonArray();
        JsonObject slot = new JsonObject();
        slot.addProperty("empty", diamondCount <= 0);
        slot.addProperty("itemId", "minecraft:diamond");
        slot.addProperty("count", diamondCount);
        slots.add(slot);
        inv.add("slots", slots);
        root.add("inventory", inv);

        JsonObject world = new JsonObject();
        JsonArray entities = new JsonArray();
        JsonObject zombie = new JsonObject();
        zombie.addProperty("type", "minecraft:zombie");
        zombie.addProperty("name", "Zombie");
        zombie.addProperty("distance", 4.5);
        entities.add(zombie);
        world.add("nearbyEntities", entities);
        root.add("world", world);

        JsonObject blocks = new JsonObject();
        JsonArray blockList = new JsonArray();
        JsonObject ore = new JsonObject();
        ore.addProperty("blockId", "minecraft:diamond_ore");
        blockList.add(ore);
        blocks.add("blocks", blockList);
        root.add("blocks", blocks);

        JsonObject chat = new JsonObject();
        JsonArray msgs = new JsonArray();
        if (chatText != null) {
            JsonObject m = new JsonObject();
            m.addProperty("seq", chatSeq);
            m.addProperty("message", chatText);
            msgs.add(m);
        }
        chat.add("messages", msgs);
        root.add("chat", chat);

        JsonObject packets = new JsonObject();
        JsonArray pkts = new JsonArray();
        JsonObject p = new JsonObject();
        p.addProperty("seq", 5L);
        p.addProperty("direction", "INBOUND");
        p.addProperty("packetClass", "ClientboundDamagePacket");
        p.addProperty("summary", "minecraft:damage_event");
        pkts.add(p);
        packets.add("packets", pkts);
        root.add("packets", packets);

        return root;
    }

    @Test
    void parsesAndEvaluatesOperatorsAndHelpers() {
        JsonObject base = buildSnapshot(20, 0, 64, 0, null, 1, "old msg", 2);
        JsonObject cur = buildSnapshot(12, 3, 64, 4, "net.minecraft.ChestScreen", 2, "Saved world!", 5);
        ReadOnlyExpr.EvalContext ctx = new ReadOnlyExpr.EvalContext(cur, base, 4, 200, 1, 0, 101L);

        assertEquals(true, ReadOnlyExpr.parse("player.health < 15 && player.flags.onGround").evaluate(ctx));
        assertEquals(5.0, (Double) ReadOnlyExpr.parse("dist(player.pos, {x: 0, y: 64, z: 0})").evaluate(ctx), 1e-6);
        assertEquals(5.0, (Double) ReadOnlyExpr.parse("distXZ(player.pos, [0, 0, 0])").evaluate(ctx), 1e-6);
        assertEquals(true, ReadOnlyExpr.parse("countItem('diamond') == 5 && hasItem('minecraft:diamond', 4)").evaluate(ctx));
        assertEquals(true, ReadOnlyExpr.parse("hasEffect('speed') && hasBlock('diamond_ore') && hasEntity('zombie', 5)").evaluate(ctx));
        assertEquals(true, ReadOnlyExpr.parse("hasChat('saved')").evaluate(ctx));
        assertEquals(false, ReadOnlyExpr.parse("hasChat('old')").evaluate(ctx));
        assertEquals(true, ReadOnlyExpr.parse("hasPacket('damage', 'INBOUND')").evaluate(ctx));
        assertEquals(false, ReadOnlyExpr.parse("hasPacket('damage', 'OUTBOUND')").evaluate(ctx));
        assertEquals(true, ReadOnlyExpr.parse("changed('screen.className')").evaluate(ctx));
        assertEquals(-8.0, (Double) ReadOnlyExpr.parse("delta('player.health')").evaluate(ctx), 1e-6);
        assertEquals("ok", ReadOnlyExpr.parse("player.health < 15 ? 'ok' : 'no'").evaluate(ctx));
        assertEquals(true, ReadOnlyExpr.parse("missing.nested.prop == null").evaluate(ctx));
        assertEquals(false, ReadOnlyExpr.parse("world.hitResult.blockId == 'minecraft:stone'").evaluate(ctx));
    }

    @Test
    void extractsOnlyReferencedSections() {
        ReadOnlyExpr expr = ReadOnlyExpr.parse("player.health < 10 || hasChat('done') || changed('screen.active')");
        assertEquals(Set.of("player", "chat", "screen"), expr.referencedSections());

        ReadOnlyExpr invExpr = ReadOnlyExpr.parse("countItem('oak_log') >= 4 && hasBlock('crafting_table')");
        assertEquals(Set.of("inventory", "blocks"), invExpr.referencedSections());
    }

    @Test
    void rejectsInvalidSyntaxUnknownFunctionsAndExcessiveDepth() {
        assertThrows(ReadOnlyExpr.ExprException.class, () -> ReadOnlyExpr.parse(""));
        assertThrows(ReadOnlyExpr.ExprException.class, () -> ReadOnlyExpr.parse("player.health = 10"));
        assertThrows(ReadOnlyExpr.ExprException.class, () -> ReadOnlyExpr.parse("exec('rm -rf /')"));
        assertThrows(ReadOnlyExpr.ExprException.class, () -> ReadOnlyExpr.parse("(".repeat(40) + "1" + ")".repeat(40)));
        assertThrows(ReadOnlyExpr.ExprException.class, () -> ReadOnlyExpr.parse("player.health <"));
    }

    @Test
    void waitUntilMatchesOnLaterTickAndRespectsPollInterval() throws Exception {
        BeaconConfig config = defaultConfig();
        SafetyController safety = new SafetyController(config);
        ClientThreadExecutor exec = ClientThreadExecutor.directForTest();
        AtomicReference<JsonObject> state = new AtomicReference<>(buildSnapshot(20, 0, 64, 0, null, 1, null, 1));
        AtomicInteger captures = new AtomicInteger();

        WaitUntilService service = new WaitUntilService(safety, (sections, opts) -> {
            captures.incrementAndGet();
            assertEquals(Set.of("player"), sections);
            return state.get();
        });

        try {
            JsonObject params = new JsonObject();
            params.addProperty("expr", "player.health <= 10");
            params.addProperty("pollEveryTicks", 2);
            params.addProperty("timeoutMs", 5000);
            RpcContext ctx = new RpcContext(new RpcRequest("1", "beacon/wait_until", params, 5000), exec, safety);

            CompletableFuture<JsonObject> fut = service.waitUntil(ctx).thenApply(e -> e.getAsJsonObject());
            assertEquals(1, service.activeWaiterCount());
            assertFalse(fut.isDone());

            // Tick 1: skipped due to pollEveryTicks=2
            service.onClientTick();
            assertFalse(fut.isDone());

            // Tick 2: polled, still health=20
            service.onClientTick();
            assertFalse(fut.isDone());

            // Update health to 8; tick 3 skipped, tick 4 matches
            state.set(buildSnapshot(8, 0, 64, 0, null, 1, null, 1));
            service.onClientTick();
            assertFalse(fut.isDone());
            service.onClientTick();

            JsonObject result = fut.get(2, TimeUnit.SECONDS);
            assertTrue(result.get("matched").getAsBoolean());
            assertEquals("MATCHED", result.get("reason").getAsString());
            assertEquals(4L, result.get("ticks").getAsLong());
            assertEquals(0, service.activeWaiterCount());
            // Baseline + tick 2 + tick 4
            assertEquals(3, captures.get());
        } finally {
            service.shutdown();
            safety.shutdown();
            exec.shutdown();
        }
    }

    @Test
    void waitUntilStopsImmediatelyOnAbortWhenStopOnAbortTrue() throws Exception {
        BeaconConfig config = defaultConfig();
        SafetyController safety = new SafetyController(config);
        ClientThreadExecutor exec = ClientThreadExecutor.directForTest();
        WaitUntilService service = new WaitUntilService(safety, (s, o) -> buildSnapshot(20, 0, 64, 0, null, 1, null, 0));

        try {
            JsonObject params = new JsonObject();
            params.addProperty("expr", "player.health < 5");
            params.addProperty("timeoutMs", 5000);
            params.addProperty("stopOnAbort", true);
            RpcContext ctx = new RpcContext(new RpcRequest("2", "beacon/wait_until", params, 5000), exec, safety);

            CompletableFuture<JsonObject> fut = service.waitUntil(ctx).thenApply(e -> e.getAsJsonObject());
            assertEquals(1, service.activeWaiterCount());

            safety.triggerAbort("F8");
            service.onClientTick();

            JsonObject result = fut.get(2, TimeUnit.SECONDS);
            assertFalse(result.get("matched").getAsBoolean());
            assertEquals("ABORTED", result.get("reason").getAsString());
            assertEquals(0, service.activeWaiterCount());
        } finally {
            service.shutdown();
            safety.shutdown();
            exec.shutdown();
        }
    }

    @Test
    void waitUntilReturnsTimeoutWithoutThrowing() throws Exception {
        BeaconConfig config = defaultConfig();
        SafetyController safety = new SafetyController(config);
        ClientThreadExecutor exec = ClientThreadExecutor.directForTest();
        WaitUntilService service = new WaitUntilService(safety, (s, o) -> buildSnapshot(20, 0, 64, 0, null, 1, null, 0));

        try {
            JsonObject params = new JsonObject();
            params.addProperty("expr", "player.health < 5");
            params.addProperty("timeoutMs", 80);
            RpcContext ctx = new RpcContext(new RpcRequest("3", "beacon/wait_until", params, 2000), exec, safety);

            JsonObject result = service.waitUntil(ctx).get(2, TimeUnit.SECONDS).getAsJsonObject();
            assertFalse(result.get("matched").getAsBoolean());
            assertEquals("TIMEOUT", result.get("reason").getAsString());
            assertEquals(0, service.activeWaiterCount());
        } finally {
            service.shutdown();
            safety.shutdown();
            exec.shutdown();
        }
    }

    @Test
    void waitUntilRejectsInvalidExpressionAsInvalidParams() {
        BeaconConfig config = defaultConfig();
        SafetyController safety = new SafetyController(config);
        ClientThreadExecutor exec = ClientThreadExecutor.directForTest();
        WaitUntilService service = new WaitUntilService(safety, (s, o) -> new JsonObject());
        try {
            JsonObject params = new JsonObject();
            params.addProperty("expr", "unknownFn()");
            RpcContext ctx = new RpcContext(new RpcRequest("4", "beacon/wait_until", params, 2000), exec, safety);
            RpcException ex = assertThrows(RpcException.class, () -> service.waitUntil(ctx));
            assertEquals(RpcErrorCode.INVALID_PARAMS, ex.getCode());
        } finally {
            service.shutdown();
            safety.shutdown();
            exec.shutdown();
        }
    }

    @Test
    void waitUntilMatchesImmediatelyOnTickZeroAndDispatcherSeesReadOnly() throws Exception {
        BeaconConfig config = defaultConfig();
        SafetyController safety = new SafetyController(config);
        ClientThreadExecutor exec = ClientThreadExecutor.directForTest();
        WaitUntilService service = new WaitUntilService(safety, (s, o) -> buildSnapshot(5, 0, 64, 0, null, 1, null, 3));
        RpcDispatcher dispatcher = new RpcDispatcher(safety);
        dispatcher.register("beacon/wait_until", ControlMode.READ_ONLY, service::waitUntil);

        try {
            safety.triggerAbort("F8");
            JsonObject params = new JsonObject();
            params.addProperty("expr", "player.health <= 5 && hasItem('diamond', 3)");
            params.addProperty("stopOnAbort", false);
            var resp = dispatcher.dispatch(new RpcRequest("5", "beacon/wait_until", params, 2000), exec)
                    .get(2, TimeUnit.SECONDS);
            assertTrue(resp.ok());
            JsonObject result = resp.result().getAsJsonObject();
            assertNotNull(result);
            assertTrue(result.get("matched").getAsBoolean());
            assertEquals("MATCHED", result.get("reason").getAsString());
            assertEquals(0L, result.get("ticks").getAsLong());
        } finally {
            service.shutdown();
            safety.shutdown();
            exec.shutdown();
        }
    }
}
