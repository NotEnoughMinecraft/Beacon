/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.safety;

import com.google.gson.JsonObject;
import dev.akkariin.beacon.config.BeaconConfig;
import dev.akkariin.beacon.ipc.ClientThreadExecutor;
import dev.akkariin.beacon.ipc.ControlMode;
import dev.akkariin.beacon.ipc.RpcDispatcher;
import dev.akkariin.beacon.ipc.RpcErrorCode;
import dev.akkariin.beacon.ipc.RpcRequest;
import dev.akkariin.beacon.ipc.RpcResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class SafetyControllerTest {

    private SafetyController controller;
    private ClientThreadExecutor clientExecutor;

    @AfterEach
    void tearDown() {
        if (controller != null) {
            controller.shutdown();
        }
        if (clientExecutor != null) {
            clientExecutor.shutdown();
        }
    }

    @Test
    void singleControlCallPersistsUntilExplicitReleaseOrTimeout() throws Exception {
        AtomicInteger enterCount = new AtomicInteger();
        AtomicInteger exitCount = new AtomicInteger();
        BeaconConfig cfg = new BeaconConfig(
                BeaconConfig.DEFAULT_HOST,
                BeaconConfig.DEFAULT_PORT,
                "",
                true,
                "F8",
                1_000L, // MIN_SESSION_TTL_MS
                BeaconConfig.DEFAULT_RPC_TIMEOUT_MS
        );
        controller = new SafetyController(cfg, enterCount::incrementAndGet, aborted -> exitCount.incrementAndGet());

        assertEquals(SafetyController.State.IDLE, controller.getState());
        assertFalse(controller.isInputBlocked());
        assertFalse(controller.isAborted());

        try (ControlGuard outer = controller.beginControl("beacon/input/mouse", "click")) {
            assertEquals(SafetyController.State.ACTIVE_CONTROL, controller.getState());
            assertTrue(controller.isInputBlocked());
            assertEquals(1, enterCount.get());
            assertTrue(controller.getSnapshot().controlExpiresAtMs() > System.currentTimeMillis());

            try (ControlGuard inner = controller.beginControl("beacon/input/keyboard", "tap")) {
                assertEquals(SafetyController.State.ACTIVE_CONTROL, controller.getState());
                assertTrue(controller.isInputBlocked());
                assertEquals(1, enterCount.get(), "Nested guard must not re-fire enter callback");
            }

            assertTrue(controller.isInputBlocked());
            outer.close(); // idempotent close
        }

        // Control MUST remain active after the tool call finishes until timeout or explicit release
        assertEquals(SafetyController.State.ACTIVE_CONTROL, controller.getState());
        assertTrue(controller.isInputBlocked());
        assertEquals(0, exitCount.get());

        // Explicit release ends active control immediately
        SafetyStateSnapshot released = controller.endSession(null);
        assertEquals(SafetyController.State.IDLE, released.state());
        assertFalse(released.inputBlocked());
        assertEquals(1, exitCount.get());

        // Heartbeat without explicit sessionId extends sticky auto-control lease, and timeout releases it
        try (ControlGuard ignored = controller.beginControl("beacon/player/control", "swing")) {
            assertEquals(SafetyController.State.ACTIVE_CONTROL, controller.getState());
        }
        SafetyStateSnapshot extended = controller.heartbeatSession(null, 1_000L);
        assertEquals(SafetyController.State.ACTIVE_CONTROL, extended.state());

        long deadline = System.currentTimeMillis() + 3_000L;
        while (controller.isInputBlocked() && System.currentTimeMillis() < deadline) {
            Thread.sleep(25L);
        }
        assertFalse(controller.isInputBlocked(), "Sticky control lease should auto-expire after timeout");
        assertEquals(SafetyController.State.IDLE, controller.getState());
        assertEquals(2, exitCount.get());
    }

    @Test
    void rpcExplicitReleaseEndsStickyControlWithoutRearming() {
        controller = new SafetyController(BeaconConfig.createDefault());
        clientExecutor = ClientThreadExecutor.directForTest();
        RpcDispatcher dispatcher = new RpcDispatcher(controller);

        dispatcher.registerSync("beacon/test/mutate", ControlMode.MUTATING, ctx -> {
            JsonObject res = new JsonObject();
            res.addProperty("mutated", true);
            return res;
        });

        RpcResponse mutateResp = dispatcher.dispatch(
                new RpcRequest("m1", "beacon/test/mutate", new JsonObject(), 5000),
                clientExecutor
        ).join();
        assertTrue(mutateResp.ok());
        assertEquals(SafetyController.State.ACTIVE_CONTROL, controller.getState());
        assertTrue(controller.isInputBlocked());

        JsonObject releaseParams = new JsonObject();
        releaseParams.addProperty("action", "release");
        RpcResponse releaseResp = dispatcher.dispatch(
                new RpcRequest("r1", "beacon/safety/session", releaseParams, 5000),
                clientExecutor
        ).join();
        assertTrue(releaseResp.ok());
        assertFalse(releaseResp.result().getAsJsonObject().get("controlActive").getAsBoolean());
        assertEquals(SafetyController.State.IDLE, controller.getState());
        assertFalse(controller.isInputBlocked());
    }

    @Test
    void exceptionSafeControlGuardDecrementsActiveCount() {
        controller = new SafetyController(BeaconConfig.createDefault());
        assertThrows(IllegalStateException.class, () -> {
            try (ControlGuard ignored = controller.beginControl("beacon/player/control", "swing")) {
                assertTrue(controller.isInputBlocked());
                throw new IllegalStateException("simulated failure");
            }
        });

        // Sticky control remains active until explicit release or timeout, and endSession releases cleanly
        assertEquals(SafetyController.State.ACTIVE_CONTROL, controller.getState());
        controller.endSession(null);
        assertEquals(SafetyController.State.IDLE, controller.getState());
        assertFalse(controller.isInputBlocked());
    }

    @Test
    void abortBlocksMutatingAllowsReadOnlyAndRequiresManualUnlockOnly() {
        AtomicInteger enterCount = new AtomicInteger();
        AtomicInteger abortExitCount = new AtomicInteger();
        controller = new SafetyController(
                BeaconConfig.createDefault(),
                enterCount::incrementAndGet,
                aborted -> {
                    if (aborted) {
                        abortExitCount.incrementAndGet();
                    }
                }
        );
        clientExecutor = ClientThreadExecutor.directForTest();
        RpcDispatcher dispatcher = new RpcDispatcher(controller);

        dispatcher.registerSync("beacon/test/read", ControlMode.READ_ONLY, ctx -> {
            JsonObject res = new JsonObject();
            res.addProperty("readable", true);
            return res;
        });
        dispatcher.registerSync("beacon/test/mutate", ControlMode.MUTATING, ctx -> {
            JsonObject res = new JsonObject();
            res.addProperty("mutated", true);
            return res;
        });

        // Start a session, then pause/abort via hotkey
        SafetyStateSnapshot sessionSnap = controller.beginSession("multi-step", 10_000L);
        assertNotNull(sessionSnap.activeSessionId());
        assertTrue(controller.isInputBlocked());

        assertTrue(controller.triggerAbort("hotkey"));
        assertEquals(SafetyController.State.ABORTED, controller.getState());
        assertTrue(controller.isAborted());
        assertFalse(controller.isInputBlocked());
        assertNull(controller.getSnapshot().activeSessionId());
        assertEquals(1, enterCount.get());
        assertEquals(1, abortExitCount.get());

        // Pressing abort hotkey again MUST NOT unlock
        assertFalse(controller.triggerAbort("hotkey"));
        assertTrue(controller.isAborted());
        assertEquals(SafetyController.State.ABORTED, controller.getState());

        assertThrows(AiControlAbortedException.class, () -> controller.beginControl("beacon/input/mouse", "click"));

        RpcResponse mutatingResp = dispatcher.dispatch(
                new RpcRequest("1", "beacon/test/mutate", new JsonObject(), 5000),
                clientExecutor
        ).join();
        assertFalse(mutatingResp.ok());
        assertEquals(RpcErrorCode.AI_CONTROL_ABORTED.name(), mutatingResp.error().code());
        assertTrue(mutatingResp.error().details().get("aborted").getAsBoolean());
        assertEquals("hotkey", mutatingResp.error().details().get("abortedBy").getAsString());
        assertTrue(mutatingResp.error().details().get("unlockHint").getAsString().contains("/beacon unlock"));

        // Read-only tools remain available
        RpcResponse readResp = dispatcher.dispatch(
                new RpcRequest("2", "beacon/test/read", new JsonObject(), 5000),
                clientExecutor
        ).join();
        assertTrue(readResp.ok());
        assertTrue(readResp.result().getAsJsonObject().get("readable").getAsBoolean());

        // No MCP method can clear abort
        assertFalse(dispatcher.getRegisteredMethods().stream().anyMatch(m -> m.contains("unlock")));
        RpcResponse unknownUnlock = dispatcher.dispatch(
                new RpcRequest("u1", "beacon/safety/unlock", new JsonObject(), 5000),
                clientExecutor
        ).join();
        assertFalse(unknownUnlock.ok());
        assertEquals(RpcErrorCode.METHOD_NOT_FOUND.name(), unknownUnlock.error().code());

        // Only manual clearAbort (/beacon unlock) unlocks
        assertTrue(controller.clearAbort());
        assertFalse(controller.clearAbort());
        assertFalse(controller.isAborted());
        assertEquals(SafetyController.State.IDLE, controller.getState());
    }

    @Test
    void sessionBeginHeartbeatEndAndTtlExpiry() throws Exception {
        controller = new SafetyController(BeaconConfig.createDefault());

        SafetyStateSnapshot began = controller.beginSession("auto-nav", 5_000L);
        String sid = began.activeSessionId();
        assertNotNull(sid);
        assertEquals(SafetyController.State.ACTIVE_CONTROL, began.state());
        assertTrue(began.inputBlocked());
        assertEquals("auto-nav", began.activeAction());

        SafetyStateSnapshot beat = controller.heartbeatSession(sid, 5_000L);
        assertEquals(sid, beat.activeSessionId());
        assertTrue(beat.sessionExpiresAtMs() >= began.sessionExpiresAtMs());

        SafetyStateSnapshot ended = controller.endSession(sid);
        assertNull(ended.activeSessionId());
        assertEquals(SafetyController.State.IDLE, ended.state());
        assertFalse(ended.inputBlocked());

        // Short TTL auto-expiration
        controller.beginSession("short-lease", 80L);
        assertTrue(controller.isInputBlocked());

        long deadline = System.currentTimeMillis() + 2000L;
        while (controller.isInputBlocked() && System.currentTimeMillis() < deadline) {
            Thread.sleep(20L);
        }
        assertFalse(controller.isInputBlocked(), "Session should expire automatically after TTL");
        assertEquals(SafetyController.State.IDLE, controller.getState());
    }

    @Test
    void syntheticInputContextNestedGuards() {
        assertFalse(SyntheticInputContext.isSynthetic());
        assertEquals(0, SyntheticInputContext.depth());

        try (var g1 = SyntheticInputContext.enter()) {
            assertTrue(SyntheticInputContext.isSynthetic());
            assertEquals(1, SyntheticInputContext.depth());

            try (var g2 = SyntheticInputContext.enter()) {
                assertTrue(SyntheticInputContext.isSynthetic());
                assertEquals(2, SyntheticInputContext.depth());
                g2.close();
                assertEquals(1, SyntheticInputContext.depth());
            }
            assertEquals(1, SyntheticInputContext.depth());
        }

        assertFalse(SyntheticInputContext.isSynthetic());
        assertEquals(0, SyntheticInputContext.depth());
    }
}
