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
import dev.akkariin.beacon.ipc.RpcRequest;
import dev.akkariin.beacon.ipc.RpcResponse;
import dev.akkariin.beacon.safety.SafetyController;
import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.api.event.EventFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies {@code StableInvoker}-backed events introduced in Fabric API 0.169+ (MC 26.4).
 */
class StableFabricEventTrackerTest {

    @FunctionalInterface
    public interface SampleCallback {
        void onTick(int step);
    }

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

    private RpcDispatcher createDispatcher(FabricEventService eventService) {
        safetyController = new SafetyController(BeaconConfig.createDefault());
        clientExecutor = ClientThreadExecutor.directForTest();
        RpcDispatcher dispatcher = new RpcDispatcher(safetyController);
        new DebugRpcRegistrar(
                new LogService(),
                new PacketCaptureService(),
                new BytecodeService(),
                new ChatService(),
                eventService,
                new MixinAuditService(),
                new JvmInspectService(),
                new OptionsDebugService()
        ).registerAll(dispatcher);
        return dispatcher;
    }

    @Test
    void tracksStableArrayBackedEventWithStableInvoker() {
        FabricEventService service = new FabricEventService(16);
        Event<SampleCallback> stableEvent = EventFactory.create(SampleCallback.class);
        service.registerKnownEvent("StableSample.TICK", stableEvent);

        RpcDispatcher dispatcher = createDispatcher(service);

        JsonObject enableParams = new JsonObject();
        enableParams.addProperty("action", "trace_enable");
        RpcResponse enableResp = dispatcher.dispatch(
                new RpcRequest("s1", "beacon/events/fabric", enableParams, 5000),
                clientExecutor
        ).join();
        assertTrue(enableResp.ok());

        // 0-handler invocation via StableInvoker empty target (must not recurse!)
        stableEvent.invoker().onTick(0);
        assertEquals(1, service.getTraceBufferSize());

        // Register 1 handler and refresh via handleEventUpdate (simulating MixinArrayBackedEvent)
        AtomicInteger sum = new AtomicInteger();
        SampleCallback first = sum::addAndGet;
        stableEvent.register(first);
        service.registerKnownEvent("StableSample.TICK", stableEvent);

        stableEvent.invoker().onTick(5);
        assertEquals(5, sum.get());
        assertEquals(2, service.getTraceBufferSize());

        // Register 2nd handler (loop/CombinedInvokerFactory path)
        SampleCallback second = v -> sum.addAndGet(v * 2);
        stableEvent.register(second);
        service.registerKnownEvent("StableSample.TICK", stableEvent);

        stableEvent.invoker().onTick(3);
        assertEquals(5 + 3 + 6, sum.get());
        assertEquals(3, service.getTraceBufferSize());

        JsonObject inspectParams = new JsonObject();
        inspectParams.addProperty("action", "inspect");
        inspectParams.addProperty("filter", "StableSample.TICK");
        RpcResponse inspectResp = dispatcher.dispatch(
                new RpcRequest("s2", "beacon/events/fabric", inspectParams, 5000),
                clientExecutor
        ).join();
        assertTrue(inspectResp.ok());
        JsonArray events = inspectResp.result().getAsJsonObject().getAsJsonArray("events");
        assertEquals(1, events.size());
        assertEquals(2, events.get(0).getAsJsonObject().get("handlerCount").getAsInt());
        assertEquals(3L, events.get(0).getAsJsonObject().get("invocationCount").getAsLong());
    }
}
