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
    void idleToActiveControlAndBackOnGuardClose() {
        AtomicInteger releaseCount = new AtomicInteger();
        controller = new SafetyController(BeaconConfig.createDefault(), releaseCount::incrementAndGet);

        assertEquals(SafetyController.State.IDLE, controller.getState());
        assertFalse(controller.isInputBlocked());
        assertFalse(controller.isAborted());

        try (ControlGuard outer = controller.beginControl("beacon/input/mouse", "click")) {
            assertEquals(SafetyController.State.ACTIVE_CONTROL, controller.getState());
            assertTrue(controller.isInputBlocked());
            assertEquals(1, releaseCount.get());

            try (ControlGuard inner = controller.beginControl("beacon/input/keyboard", "tap")) {
                assertEquals(SafetyController.State.ACTIVE_CONTROL, controller.getState());
                assertTrue(controller.isInputBlocked());
                assertEquals(1, releaseCount.get(), "Nested guard must not re-fire enter callback");
            }

            assertTrue(controller.isInputBlocked());
            outer.close(); // explicit close before try-with-resources end to verify idempotency
            assertFalse(controller.isInputBlocked());
        }

        assertEquals(SafetyController.State.IDLE, controller.getState());
        assertFalse(controller.isInputBlocked());
    }

    @Test
    void exceptionSafeControlGuardRelease() {
        controller = new SafetyController(BeaconConfig.createDefault());
        assertThrows(IllegalStateException.class, () -> {
            try (ControlGuard ignored = controller.beginControl("beacon/player/control", "swing")) {
                assertTrue(controller.isInputBlocked());
                throw new IllegalStateException("simulated failure");
            }
        });

        assertEquals(SafetyController.State.IDLE, controller.getState());
        assertFalse(controller.isInputBlocked());
    }

    @Test
    void abortBlocksMutatingAndAllowsReadOnly() {
        AtomicInteger releaseCount = new AtomicInteger();
        controller = new SafetyController(BeaconConfig.createDefault(), releaseCount::incrementAndGet);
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

        // Start a session, then abort via hotkey
        SafetyStateSnapshot sessionSnap = controller.beginSession("multi-step", 10_000L);
        assertNotNull(sessionSnap.activeSessionId());
        assertTrue(controller.isInputBlocked());

        assertTrue(controller.triggerAbort("hotkey"));
        assertEquals(SafetyController.State.ABORTED, controller.getState());
        assertTrue(controller.isAborted());
        assertFalse(controller.isInputBlocked());
        assertNull(controller.getSnapshot().activeSessionId());
        assertTrue(releaseCount.get() >= 2);

        assertThrows(AiControlAbortedException.class, () -> controller.beginControl("beacon/input/mouse", "click"));

        RpcResponse mutatingResp = dispatcher.dispatch(
                new RpcRequest("1", "beacon/test/mutate", new JsonObject(), 5000),
                clientExecutor
        ).join();
        assertFalse(mutatingResp.ok());
        assertEquals(RpcErrorCode.AI_CONTROL_ABORTED.name(), mutatingResp.error().code());
        assertTrue(mutatingResp.error().details().get("aborted").getAsBoolean());
        assertEquals("hotkey", mutatingResp.error().details().get("abortedBy").getAsString());

        RpcResponse readResp = dispatcher.dispatch(
                new RpcRequest("2", "beacon/test/read", new JsonObject(), 5000),
                clientExecutor
        ).join();
        assertTrue(readResp.ok());
        assertTrue(readResp.result().getAsJsonObject().get("readable").getAsBoolean());
    }

    @Test
    void toggleAbortAndNoMcpUnlockInvariant() {
        controller = new SafetyController(BeaconConfig.createDefault());
        clientExecutor = ClientThreadExecutor.directForTest();
        RpcDispatcher dispatcher = new RpcDispatcher(controller);

        // No MCP method can clear abort
        assertFalse(dispatcher.getRegisteredMethods().stream().anyMatch(m -> m.contains("unlock")));
        RpcResponse unknownUnlock = dispatcher.dispatch(
                new RpcRequest("u1", "beacon/safety/unlock", new JsonObject(), 5000),
                clientExecutor
        ).join();
        assertFalse(unknownUnlock.ok());
        assertEquals(RpcErrorCode.METHOD_NOT_FOUND.name(), unknownUnlock.error().code());

        assertTrue(controller.toggleAbort("hotkey"));
        assertTrue(controller.isAborted());

        assertFalse(controller.toggleAbort("hotkey"));
        assertFalse(controller.isAborted());
        assertEquals(SafetyController.State.IDLE, controller.getState());

        assertTrue(controller.triggerAbort("command"));
        assertTrue(controller.clearAbort());
        assertFalse(controller.clearAbort());
        assertFalse(controller.isAborted());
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
