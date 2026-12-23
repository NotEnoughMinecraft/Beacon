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
import net.minecraft.resources.Identifier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class FabricEventTrackerTest {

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
    void tracksPhasesHandlersAndTraceGatedInvocations() {
        FabricEventService service = new FabricEventService(4);
        Identifier earlyPhase = Identifier.fromNamespaceAndPath("beacon", "early");
        Identifier latePhase = Identifier.fromNamespaceAndPath("beacon", "late");

        Event<SampleCallback> event = EventFactory.createWithPhases(
                SampleCallback.class,
                callbacks -> step -> {
                    for (SampleCallback cb : callbacks) {
                        cb.onTick(step);
                    }
                },
                earlyPhase,
                Event.DEFAULT_PHASE,
                latePhase
        );

        List<String> callOrder = new ArrayList<>();
        SampleCallback earlyHandler = step -> callOrder.add("early:" + step);
        SampleCallback lateHandler = step -> callOrder.add("late:" + step);
        event.register(earlyPhase, earlyHandler);
        event.register(latePhase, lateHandler);

        service.registerKnownEvent("SampleEvent.TICK", event);

        RpcDispatcher dispatcher = createDispatcher(service);

        // Before trace_enable: handlers execute normally, zero traces recorded
        event.invoker().onTick(1);
        assertEquals(List.of("early:1", "late:1"), callOrder);
        assertEquals(0, service.getTraceBufferSize());

        // List events -> preserves handlers[], phases, and EventFactory.getHandlerName
        JsonObject listParams = new JsonObject();
        listParams.addProperty("action", "list");
        listParams.addProperty("filter", "SampleEvent.TICK");
        RpcResponse listResp = dispatcher.dispatch(
                new RpcRequest("1", "beacon/events/fabric", listParams, 5000),
                clientExecutor
        ).join();
        assertTrue(listResp.ok());
        JsonArray eventsArr = listResp.result().getAsJsonObject().getAsJsonArray("events");
        assertEquals(1, eventsArr.size());
        JsonObject evObj = eventsArr.get(0).getAsJsonObject();
        assertEquals("SampleEvent.TICK", evObj.get("name").getAsString());
        assertEquals(2, evObj.get("handlerCount").getAsInt());
        assertEquals(2, evObj.getAsJsonArray("handlers").size());
        assertEquals(EventFactory.getHandlerName(earlyHandler), evObj.getAsJsonArray("handlers").get(0).getAsString());

        JsonArray phases = evObj.getAsJsonArray("phases");
        assertEquals(3, phases.size());
        assertEquals("beacon:early", phases.get(0).getAsString());
        assertEquals(Event.DEFAULT_PHASE.toString(), phases.get(1).getAsString());
        assertEquals("beacon:late", phases.get(2).getAsString());

        // Enable tracing and invoke multiple times (capacity=4 tests eviction too)
        JsonObject enableParams = new JsonObject();
        enableParams.addProperty("action", "trace_enable");
        RpcResponse enableResp = dispatcher.dispatch(
                new RpcRequest("2", "beacon/events/fabric", enableParams, 5000),
                clientExecutor
        ).join();
        assertTrue(enableResp.ok());
        assertTrue(enableResp.result().getAsJsonObject().get("traceEnabled").getAsBoolean());

        for (int i = 2; i <= 7; i++) {
            event.invoker().onTick(i);
        }
        assertEquals(4, service.getTraceBufferSize());

        JsonObject inspectParams = new JsonObject();
        inspectParams.addProperty("action", "inspect");
        inspectParams.addProperty("filter", "SampleEvent");
        inspectParams.addProperty("limit", 10);
        RpcResponse inspectResp = dispatcher.dispatch(
                new RpcRequest("3", "beacon/events/fabric", inspectParams, 5000),
                clientExecutor
        ).join();
        assertTrue(inspectResp.ok());
        JsonObject inspectJson = inspectResp.result().getAsJsonObject();
        assertEquals(6L, inspectJson.get("totalInvocations").getAsLong());
        JsonArray traces = inspectJson.getAsJsonArray("traces");
        assertEquals(4, traces.size());
        assertEquals("SampleEvent.TICK", traces.get(0).getAsJsonObject().get("eventName").getAsString());
        assertEquals(2, traces.get(0).getAsJsonObject().get("handlerCount").getAsInt());

        // Disable & clear
        JsonObject disableParams = new JsonObject();
        disableParams.addProperty("action", "trace_disable");
        dispatcher.dispatch(new RpcRequest("4", "beacon/events/fabric", disableParams, 5000), clientExecutor).join();
        assertFalse(service.isTraceEnabled());

        AtomicInteger extraCount = new AtomicInteger();
        event.register(step -> extraCount.incrementAndGet());
        event.invoker().onTick(99);
        assertEquals(1, extraCount.get());
        assertEquals(4, service.getTraceBufferSize());

        JsonObject clearParams = new JsonObject();
        clearParams.addProperty("action", "clear_trace");
        RpcResponse clearResp = dispatcher.dispatch(
                new RpcRequest("5", "beacon/events/fabric", clearParams, 5000),
                clientExecutor
        ).join();
        assertTrue(clearResp.ok());
        assertEquals(0, service.getTraceBufferSize());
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
