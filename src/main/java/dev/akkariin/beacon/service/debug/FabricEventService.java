/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.service.debug;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.akkariin.beacon.BeaconMod;
import dev.akkariin.beacon.ipc.RpcContext;
import dev.akkariin.beacon.ipc.RpcErrorCode;
import dev.akkariin.beacon.ipc.RpcException;
import dev.akkariin.beacon.mixin.fabric.EventInvokerAccessor;
import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.api.event.EventFactory;

import java.lang.invoke.MethodHandle;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * R3 Fabric API {@code ArrayBackedEvent} inspection and live invocation tracing service.
 */
public final class FabricEventService {

    public static final int DEFAULT_TRACE_CAPACITY = 2000;
    public static final int DEFAULT_LIMIT = 100;
    public static final int MAX_LIMIT = 1000;

    private static final List<String> KNOWN_HOLDER_CLASSES = List.of(
            "net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents",
            "net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents",
            "net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents",
            "net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLevelEvents",
            "net.fabricmc.fabric.api.client.screen.v1.ScreenEvents",
            "net.fabricmc.fabric.api.event.player.AttackBlockCallback",
            "net.fabricmc.fabric.api.event.player.UseBlockCallback",
            "net.fabricmc.fabric.api.event.player.AttackEntityCallback",
            "net.fabricmc.fabric.api.event.player.UseEntityCallback",
            "net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry"
    );

    public record EventTraceRecord(
            long seq,
            long timestampMs,
            String eventName,
            int handlerCount
    ) {
        public JsonObject toJson() {
            JsonObject obj = new JsonObject();
            obj.addProperty("seq", seq);
            obj.addProperty("timestampMs", timestampMs);
            obj.addProperty("eventName", eventName);
            obj.addProperty("handlerCount", handlerCount);
            return obj;
        }
    }

    private static final class TrackedEvent {
        final Event<?> event;
        volatile String name;
        volatile Class<?> componentType;
        volatile Object[] handlers;
        volatile List<String> phases;
        final AtomicLong invocationCount = new AtomicLong(0L);

        TrackedEvent(Event<?> event, String name, Class<?> componentType) {
            this.event = event;
            this.name = name;
            this.componentType = componentType;
            this.handlers = new Object[0];
            this.phases = List.of();
        }
    }

    private static final class BeaconInvokerProxyHandler implements InvocationHandler {
        private final FabricEventService owner;
        private final TrackedEvent tracked;
        private final Object delegate;
        private final MethodHandle emptyHandle;

        BeaconInvokerProxyHandler(
                FabricEventService owner,
                TrackedEvent tracked,
                Object delegate,
                MethodHandle emptyHandle
        ) {
            this.owner = owner;
            this.tracked = tracked;
            this.delegate = delegate;
            this.emptyHandle = emptyHandle;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            if (method.getDeclaringClass() == Object.class) {
                String name = method.getName();
                if ("equals".equals(name) && args != null && args.length == 1) {
                    return proxy == args[0];
                }
                if ("hashCode".equals(name) && (args == null || args.length == 0)) {
                    return System.identityHashCode(proxy);
                }
                if ("toString".equals(name) && (args == null || args.length == 0)) {
                    return "BeaconEventProxy(" + tracked.name + ")";
                }
                if (delegate != null) {
                    try {
                        return method.invoke(delegate, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                }
                return null;
            }

            if (owner != null && owner.isTraceEnabled()) {
                owner.recordInvocation(tracked);
            }

            if (delegate != null) {
                try {
                    return method.invoke(delegate, args);
                } catch (InvocationTargetException e) {
                    throw e.getCause();
                }
            }
            if (emptyHandle != null) {
                return (args == null || args.length == 0)
                        ? emptyHandle.invokeWithArguments()
                        : emptyHandle.invokeWithArguments(args);
            }
            return null;
        }
    }

    private static volatile FabricEventService instance = new FabricEventService(DEFAULT_TRACE_CAPACITY);
    private static final AtomicBoolean INITIALIZED = new AtomicBoolean(false);

    private final int traceCapacity;
    private final Map<Event<?>, TrackedEvent> trackedEvents = new IdentityHashMap<>();
    private final Object eventsLock = new Object();
    private final Deque<EventTraceRecord> traceBuffer;
    private final Object traceLock = new Object();
    private final AtomicLong traceSeq = new AtomicLong(0L);
    private final AtomicLong totalInvocations = new AtomicLong(0L);
    private volatile boolean traceEnabled = false;

    public FabricEventService() {
        this(DEFAULT_TRACE_CAPACITY);
    }

    public FabricEventService(int traceCapacity) {
        if (traceCapacity < 1) {
            throw new IllegalArgumentException("traceCapacity must be >= 1");
        }
        this.traceCapacity = traceCapacity;
        this.traceBuffer = new ArrayDeque<>(Math.min(this.traceCapacity, 256));
    }

    public static FabricEventService getInstance() {
        return instance;
    }

    public static void setInstance(FabricEventService service) {
        if (service != null) {
            instance = service;
        }
    }

    public static void init() {
        if (!INITIALIZED.compareAndSet(false, true)) {
            return;
        }
        try {
            instance.discoverEvents();
        } catch (Throwable t) {
            BeaconMod.LOGGER.warn("Failed initial Fabric event discovery", t);
        }
    }

    public static boolean isBeaconProxy(Object invoker) {
        if (invoker == null || !Proxy.isProxyClass(invoker.getClass())) {
            return false;
        }
        return Proxy.getInvocationHandler(invoker) instanceof BeaconInvokerProxyHandler;
    }

    public static void onArrayBackedEventUpdated(
            Event<?> event,
            Class<?> componentType,
            Object[] handlers,
            List<?> sortedPhases,
            Map<?, ?> phasesMap
    ) {
        FabricEventService current = instance;
        if (current != null && event != null) {
            current.handleEventUpdate(event, componentType, handlers, sortedPhases, phasesMap);
        }
    }

    public void handleEventUpdate(
            Event<?> event,
            Class<?> componentType,
            Object[] handlers,
            List<?> sortedPhases,
            Map<?, ?> phasesMap
    ) {
        TrackedEvent tracked = getOrCreateTracked(event, defaultEventName(componentType, event), componentType);
        if (componentType != null) {
            tracked.componentType = componentType;
        }
        if (handlers != null) {
            tracked.handlers = handlers.clone();
        }
        tracked.phases = extractPhases(sortedPhases, phasesMap);
        wrapInvokerIfNeeded(tracked);
    }

    public void registerKnownEvent(String displayName, Event<?> event) {
        if (event == null) {
            return;
        }
        TrackedEvent tracked = getOrCreateTracked(event, displayName, null);
        if (displayName != null && !displayName.isBlank()) {
            tracked.name = displayName;
        }
        refreshFromEventFields(tracked);
        wrapInvokerIfNeeded(tracked);
    }

    public void discoverEvents() {
        // 1. Scan EventFactoryImpl.ARRAY_BACKED_EVENTS
        try {
            Class<?> factoryImpl = Class.forName("net.fabricmc.fabric.impl.base.event.EventFactoryImpl");
            Field f = factoryImpl.getDeclaredField("ARRAY_BACKED_EVENTS");
            f.setAccessible(true);
            Object raw = f.get(null);
            if (raw instanceof Set<?> set) {
                List<Object> copy;
                synchronized (set) {
                    copy = new ArrayList<>(set);
                }
                for (Object item : copy) {
                    if (item instanceof Event<?> ev) {
                        TrackedEvent tracked = getOrCreateTracked(ev, defaultEventName(null, ev), null);
                        refreshFromEventFields(tracked);
                    }
                }
            }
        } catch (Throwable ignored) {
        }

        // 2. Scan known Fabric API event holder classes for readable names
        for (String className : KNOWN_HOLDER_CLASSES) {
            try {
                Class<?> holder = Class.forName(className);
                String simpleHolder = holder.getSimpleName();
                for (Field field : holder.getFields()) {
                    if (!Modifier.isStatic(field.getModifiers())) {
                        continue;
                    }
                    if (!Event.class.isAssignableFrom(field.getType())) {
                        continue;
                    }
                    Object val = field.get(null);
                    if (val instanceof Event<?> ev) {
                        String readableName = simpleHolder + "." + field.getName();
                        TrackedEvent tracked = getOrCreateTracked(ev, readableName, null);
                        tracked.name = readableName;
                        refreshFromEventFields(tracked);
                    }
                }
            } catch (Throwable ignored) {
            }
        }
    }

    public boolean isTraceEnabled() {
        return traceEnabled;
    }

    public void setTraceEnabled(boolean enabled) {
        this.traceEnabled = enabled;
        if (enabled) {
            discoverEvents();
            List<TrackedEvent> snapshot;
            synchronized (eventsLock) {
                snapshot = new ArrayList<>(trackedEvents.values());
            }
            for (TrackedEvent tracked : snapshot) {
                wrapInvokerIfNeeded(tracked);
            }
        }
    }

    public int clearTrace() {
        synchronized (traceLock) {
            int removed = traceBuffer.size();
            traceBuffer.clear();
            return removed;
        }
    }

    public int getTraceBufferSize() {
        synchronized (traceLock) {
            return traceBuffer.size();
        }
    }

    public int getTrackedEventCount() {
        synchronized (eventsLock) {
            return trackedEvents.size();
        }
    }

    public List<EventTraceRecord> getTraces(String filter, int limit) {
        int effectiveLimit = Math.max(1, Math.min(limit, MAX_LIMIT));
        String normFilter = normalizeFilter(filter);

        List<EventTraceRecord> snapshot;
        synchronized (traceLock) {
            snapshot = new ArrayList<>(traceBuffer);
        }

        List<EventTraceRecord> matched = new ArrayList<>(Math.min(effectiveLimit, snapshot.size()));
        for (int i = snapshot.size() - 1; i >= 0 && matched.size() < effectiveLimit; i--) {
            EventTraceRecord rec = snapshot.get(i);
            if (normFilter != null && !rec.eventName().toLowerCase(Locale.ROOT).contains(normFilter)) {
                continue;
            }
            matched.add(rec);
        }
        Collections.reverse(matched);
        return matched;
    }

    public JsonObject handleRpc(RpcContext ctx) {
        String action = ctx.reqString("action").trim().toLowerCase(Locale.ROOT);
        String filter = ctx.optString("filter", null);
        int limit = ctx.optInt("limit", DEFAULT_LIMIT);
        if (limit < 1) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Parameter 'limit' must be >= 1");
        }
        int effectiveLimit = Math.min(limit, MAX_LIMIT);

        switch (action) {
            case "trace_enable" -> {
                setTraceEnabled(true);
                JsonObject res = new JsonObject();
                res.addProperty("traceEnabled", true);
                res.addProperty("trackedEvents", getTrackedEventCount());
                res.addProperty("traceBufferSize", getTraceBufferSize());
                return res;
            }
            case "trace_disable" -> {
                setTraceEnabled(false);
                JsonObject res = new JsonObject();
                res.addProperty("traceEnabled", false);
                res.addProperty("trackedEvents", getTrackedEventCount());
                res.addProperty("traceBufferSize", getTraceBufferSize());
                return res;
            }
            case "clear_trace" -> {
                int cleared = clearTrace();
                JsonObject res = new JsonObject();
                res.addProperty("cleared", cleared);
                res.addProperty("traceEnabled", isTraceEnabled());
                res.addProperty("traceBufferSize", 0);
                return res;
            }
            case "list" -> {
                discoverEvents();
                List<JsonObject> eventObjs = buildEventSnapshots(filter, effectiveLimit);
                JsonObject res = new JsonObject();
                res.addProperty("traceEnabled", isTraceEnabled());
                res.addProperty("trackedEvents", getTrackedEventCount());
                res.addProperty("count", eventObjs.size());
                JsonArray arr = new JsonArray();
                for (JsonObject o : eventObjs) {
                    arr.add(o);
                }
                res.add("events", arr);
                return res;
            }
            case "inspect" -> {
                discoverEvents();
                List<JsonObject> eventObjs = buildEventSnapshots(filter, effectiveLimit);
                List<EventTraceRecord> traces = getTraces(filter, effectiveLimit);

                JsonObject res = new JsonObject();
                res.addProperty("traceEnabled", isTraceEnabled());
                res.addProperty("trackedEvents", getTrackedEventCount());
                res.addProperty("traceBufferSize", getTraceBufferSize());
                res.addProperty("traceCapacity", traceCapacity);
                res.addProperty("totalInvocations", totalInvocations.get());
                res.addProperty("count", traces.size());

                JsonArray traceArr = new JsonArray();
                for (EventTraceRecord rec : traces) {
                    traceArr.add(rec.toJson());
                }
                res.add("traces", traceArr);

                JsonArray eventArr = new JsonArray();
                for (JsonObject o : eventObjs) {
                    eventArr.add(o);
                }
                res.add("events", eventArr);
                return res;
            }
            default -> throw new RpcException(
                    RpcErrorCode.INVALID_PARAMS,
                    "Unknown fabric events action '" + action
                            + "'; expected list, inspect, trace_enable, trace_disable, or clear_trace"
            );
        }
    }

    private void recordInvocation(TrackedEvent tracked) {
        tracked.invocationCount.incrementAndGet();
        totalInvocations.incrementAndGet();
        long now = System.currentTimeMillis();
        Object[] handlers = tracked.handlers;
        int handlerCount = handlers != null ? handlers.length : 0;
        String eventName = tracked.name;
        synchronized (traceLock) {
            long seq = traceSeq.incrementAndGet();
            EventTraceRecord record = new EventTraceRecord(seq, now, eventName, handlerCount);
            if (traceBuffer.size() >= traceCapacity) {
                traceBuffer.removeFirst();
            }
            traceBuffer.addLast(record);
        }
    }

    private List<JsonObject> buildEventSnapshots(String filter, int limit) {
        String normFilter = normalizeFilter(filter);
        List<TrackedEvent> snapshot;
        synchronized (eventsLock) {
            snapshot = new ArrayList<>(trackedEvents.values());
        }
        snapshot.sort(Comparator.comparing(te -> te.name != null ? te.name : ""));

        List<JsonObject> out = new ArrayList<>();
        for (TrackedEvent tracked : snapshot) {
            refreshFromEventFields(tracked);
            String name = tracked.name != null ? tracked.name : "";
            String compName = tracked.componentType != null ? tracked.componentType.getName() : "";
            if (normFilter != null
                    && !name.toLowerCase(Locale.ROOT).contains(normFilter)
                    && !compName.toLowerCase(Locale.ROOT).contains(normFilter)) {
                continue;
            }

            JsonObject obj = new JsonObject();
            obj.addProperty("name", name);
            if (!compName.isEmpty()) {
                obj.addProperty("componentType", compName);
            }
            Object[] handlers = tracked.handlers != null ? tracked.handlers : new Object[0];
            obj.addProperty("handlerCount", handlers.length);

            JsonArray handlerArr = new JsonArray();
            for (Object h : handlers) {
                if (h != null) {
                    handlerArr.add(EventFactory.getHandlerName(h));
                }
            }
            obj.add("handlers", handlerArr);

            JsonArray phaseArr = new JsonArray();
            List<String> phases = tracked.phases;
            if (phases != null) {
                for (String p : phases) {
                    phaseArr.add(p);
                }
            }
            obj.add("phases", phaseArr);
            obj.addProperty("invocationCount", tracked.invocationCount.get());
            out.add(obj);
            if (out.size() >= limit) {
                break;
            }
        }
        return out;
    }

    private TrackedEvent getOrCreateTracked(Event<?> event, String fallbackName, Class<?> componentType) {
        synchronized (eventsLock) {
            TrackedEvent existing = trackedEvents.get(event);
            if (existing != null) {
                if (existing.componentType == null && componentType != null) {
                    existing.componentType = componentType;
                }
                if ((existing.name == null || existing.name.isBlank()) && fallbackName != null) {
                    existing.name = fallbackName;
                }
                return existing;
            }
            TrackedEvent created = new TrackedEvent(event, fallbackName, componentType);
            trackedEvents.put(event, created);
            return created;
        }
    }

    private static Class<?> findArrayBackedEventClass(Class<?> cls) {
        Class<?> cur = cls;
        while (cur != null && cur != Object.class) {
            if ("net.fabricmc.fabric.impl.base.event.ArrayBackedEvent".equals(cur.getName())) {
                return cur;
            }
            cur = cur.getSuperclass();
        }
        return null;
    }

    private void refreshFromEventFields(TrackedEvent tracked) {
        Event<?> event = tracked.event;
        if (event == null) {
            return;
        }
        try {
            Class<?> cls = findArrayBackedEventClass(event.getClass());
            if (cls != null) {
                Field fHandlers = cls.getDeclaredField("handlers");
                fHandlers.setAccessible(true);
                Object h = fHandlers.get(event);
                if (h instanceof Object[] arr) {
                    tracked.handlers = arr.clone();
                    if (tracked.componentType == null) {
                        Class<?> inferred = arr.getClass().getComponentType();
                        if (inferred != null && inferred != Object.class) {
                            tracked.componentType = inferred;
                            if (tracked.name == null || tracked.name.startsWith("Event@")) {
                                tracked.name = defaultEventName(inferred, event);
                            }
                        }
                    }
                }

                if (tracked.componentType == null) {
                    try {
                        Field fComp = cls.getDeclaredField("componentType");
                        fComp.setAccessible(true);
                        Object ct = fComp.get(event);
                        if (ct instanceof Class<?> c) {
                            tracked.componentType = c;
                            if (tracked.name == null || tracked.name.startsWith("Event@")) {
                                tracked.name = defaultEventName(c, event);
                            }
                        }
                    } catch (NoSuchFieldException ignored) {
                        // Fabric API base <2.1 (MC 26.1-26.3) does not store componentType separately.
                    }
                }

                Field fSorted = cls.getDeclaredField("sortedPhases");
                fSorted.setAccessible(true);
                Object sorted = fSorted.get(event);

                Field fPhases = cls.getDeclaredField("phases");
                fPhases.setAccessible(true);
                Object phases = fPhases.get(event);

                tracked.phases = extractPhases(
                        sorted instanceof List<?> l ? l : null,
                        phases instanceof Map<?, ?> m ? m : null
                );
            }
        } catch (Throwable ignored) {
        }
    }

    private void wrapInvokerIfNeeded(TrackedEvent tracked) {
        Event<?> event = tracked.event;
        Class<?> compType = tracked.componentType;
        if (event == null || compType == null || !compType.isInterface()) {
            return;
        }

        // Check if backed by StableInvoker (StableArrayBackedEvent in Fabric API 0.169.4+26.4)
        Class<?> arrayBackedCls = findArrayBackedEventClass(event.getClass());
        if (arrayBackedCls != null) {
            try {
                Field fStable = arrayBackedCls.getDeclaredField("stable");
                fStable.setAccessible(true);
                Object stable = fStable.get(event);
                if (stable != null) {
                    wrapStableInvoker(tracked, compType, stable);
                    return;
                }
            } catch (Throwable ignored) {
            }
        }

        Object currentInvoker = getInvoker(event);
        if (currentInvoker == null || isBeaconProxy(currentInvoker)) {
            return;
        }
        if (!compType.isInstance(currentInvoker)) {
            return;
        }
        Object proxy = Proxy.newProxyInstance(
                compType.getClassLoader(),
                new Class<?>[]{compType},
                new BeaconInvokerProxyHandler(this, tracked, currentInvoker, null)
        );
        setInvoker(event, proxy);
    }

    private void wrapStableInvoker(TrackedEvent tracked, Class<?> compType, Object stable) {
        try {
            Class<?> stableCls = stable.getClass();
            Field fCurrent = stableCls.getDeclaredField("current");
            fCurrent.setAccessible(true);
            Object currentDelegate = fCurrent.get(stable);

            if (isBeaconProxy(currentDelegate)) {
                return;
            }

            Field fObject = stableCls.getDeclaredField("object");
            fObject.setAccessible(true);
            Object stableWrapperObject = fObject.get(stable);
            if (currentDelegate != null && currentDelegate == stableWrapperObject) {
                // Defensive guard: never wrap the outer FabricEvent$Invoker object or it would recurse.
                return;
            }

            MethodHandle emptyHandle = null;
            if (currentDelegate == null) {
                Field fEmpty = stableCls.getDeclaredField("empty");
                fEmpty.setAccessible(true);
                Object rawEmpty = fEmpty.get(stable);
                if (rawEmpty instanceof MethodHandle mh) {
                    emptyHandle = mh;
                } else {
                    return;
                }
            } else if (!compType.isInstance(currentDelegate)) {
                return;
            }

            Object proxy = Proxy.newProxyInstance(
                    compType.getClassLoader(),
                    new Class<?>[]{compType},
                    new BeaconInvokerProxyHandler(this, tracked, currentDelegate, emptyHandle)
            );
            Method installMethod = stableCls.getDeclaredMethod("install", Object.class);
            installMethod.setAccessible(true);
            installMethod.invoke(stable, proxy);
        } catch (Throwable ignored) {
        }
    }

    private static Object getInvoker(Event<?> event) {
        if ((Object) event instanceof EventInvokerAccessor acc) {
            return acc.beacon$getInvoker();
        }
        return event.invoker();
    }

    private static void setInvoker(Event<?> event, Object proxy) {
        if ((Object) event instanceof EventInvokerAccessor acc) {
            acc.beacon$setInvoker(proxy);
            return;
        }
        try {
            Field f = Event.class.getDeclaredField("invoker");
            f.setAccessible(true);
            f.set(event, proxy);
        } catch (Throwable ignored) {
        }
    }

    private static List<String> extractPhases(List<?> sortedPhases, Map<?, ?> phasesMap) {
        Map<String, Boolean> ordered = new LinkedHashMap<>();
        if (sortedPhases != null) {
            for (Object node : sortedPhases) {
                if (node == null) {
                    continue;
                }
                String idStr = readPhaseId(node);
                if (idStr != null && !idStr.isBlank()) {
                    ordered.put(idStr, Boolean.TRUE);
                }
            }
        }
        if (ordered.isEmpty() && phasesMap != null) {
            for (Object key : phasesMap.keySet()) {
                if (key != null) {
                    ordered.put(key.toString(), Boolean.TRUE);
                }
            }
        }
        if (ordered.isEmpty()) {
            ordered.put(Event.DEFAULT_PHASE.toString(), Boolean.TRUE);
        }
        return List.copyOf(ordered.keySet());
    }

    private static String readPhaseId(Object phaseData) {
        try {
            Field idField = phaseData.getClass().getDeclaredField("id");
            idField.setAccessible(true);
            Object val = idField.get(phaseData);
            if (val != null) {
                return val.toString();
            }
        } catch (Throwable ignored) {
        }
        return phaseData.toString();
    }

    private static String defaultEventName(Class<?> componentType, Event<?> event) {
        if (componentType != null) {
            String name = componentType.getName();
            int lastDot = name.lastIndexOf('.');
            return lastDot >= 0 ? name.substring(lastDot + 1) : name;
        }
        return "Event@" + Integer.toHexString(System.identityHashCode(event));
    }

    private static String normalizeFilter(String filter) {
        if (filter == null || filter.isBlank()) {
            return null;
        }
        return filter.trim().toLowerCase(Locale.ROOT);
    }
}
