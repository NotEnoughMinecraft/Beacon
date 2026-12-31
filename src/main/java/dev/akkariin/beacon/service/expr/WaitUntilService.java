/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.service.expr;

import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import dev.akkariin.beacon.ipc.RpcContext;
import dev.akkariin.beacon.ipc.RpcErrorCode;
import dev.akkariin.beacon.ipc.RpcException;
import dev.akkariin.beacon.safety.SafetyController;
import dev.akkariin.beacon.service.world.WorldStateService;
import net.minecraft.client.Minecraft;

import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

/**
 * Tick-driven read-only condition waiter ({@code beacon/wait_until}).
 *
 * <p>Evaluates a parsed {@link ReadOnlyExpr} on Minecraft's client tick thread, only snapshotting
 * the sections actually referenced by the expression. Resolves immediately on {@code MATCHED},
 * {@code ABORTED} (when {@code stopOnAbort} is {@code true}), or {@code TIMEOUT}.</p>
 */
public final class WaitUntilService {

    public static final long DEFAULT_TIMEOUT_MS = 10_000L;
    public static final long MAX_TIMEOUT_MS = 60_000L;
    public static final int DEFAULT_POLL_TICKS = 1;
    public static final int MAX_POLL_TICKS = 200;

    @FunctionalInterface
    public interface SnapshotProvider {
        JsonObject capture(Set<String> sections, ObserveService.ObserveOptions options);
    }

    private final SafetyController safetyController;
    private final SnapshotProvider snapshotProvider;
    private final CopyOnWriteArrayList<Waiter> waiters = new CopyOnWriteArrayList<>();

    public WaitUntilService(ObserveService observeService, Minecraft client, SafetyController safetyController) {
        this(
                safetyController,
                (sections, options) -> observeService.captureSnapshot(client, sections, options)
        );
    }

    public WaitUntilService(SafetyController safetyController, SnapshotProvider snapshotProvider) {
        this.safetyController = safetyController;
        this.snapshotProvider = snapshotProvider;
    }

    public int activeWaiterCount() {
        return waiters.size();
    }

    public CompletableFuture<JsonElement> waitUntil(RpcContext ctx) {
        String exprText = ctx.reqString("expr");
        final ReadOnlyExpr expr;
        try {
            expr = ReadOnlyExpr.parse(exprText);
        } catch (ReadOnlyExpr.ExprException e) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Invalid expression: " + e.getMessage(), e);
        }

        long requestedTimeout = ctx.optLong("timeoutMs", DEFAULT_TIMEOUT_MS);
        if (requestedTimeout <= 0) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Parameter 'timeoutMs' must be > 0");
        }
        long timeoutMs = Math.min(requestedTimeout, MAX_TIMEOUT_MS);
        int pollEveryTicks = Math.clamp(ctx.optInt("pollEveryTicks", DEFAULT_POLL_TICKS), 1, MAX_POLL_TICKS);
        boolean stopOnAbort = ctx.optBoolean("stopOnAbort", true);
        boolean includeSnapshot = ctx.optBoolean("includeSnapshot", true);

        double entityRadius = ctx.optDouble("entityRadius", WorldStateService.DEFAULT_ENTITY_RADIUS);
        int entityLimit = ctx.optInt("entityLimit", WorldStateService.DEFAULT_ENTITY_LIMIT);
        int blockRadius = Math.clamp(ctx.optInt("blockRadius", 3), 0, WorldStateService.MAX_BLOCK_RADIUS);
        String blockFilter = ctx.optString("blockFilter", null);
        boolean excludeAir = ctx.optBoolean("excludeAir", true);
        String packetDirection = ctx.optString("packetDirection", "ALL");
        String packetFilter = ctx.optString("packetFilter", null);

        Set<String> sections = expr.referencedSections();
        long startedAtMs = System.currentTimeMillis();
        long deadlineMs = startedAtMs + timeoutMs;

        if (stopOnAbort && safetyController != null && safetyController.isAborted()) {
            return CompletableFuture.completedFuture(buildResult(
                    false, "ABORTED", expr.source(), 0L, 0L, JsonNull.INSTANCE, null, includeSnapshot
            ));
        }

        return ctx.clientExecutor().supplyAsync(() -> {
            ObserveService.ObserveOptions baseOpts = new ObserveService.ObserveOptions(
                    entityRadius,
                    entityLimit,
                    null,
                    blockRadius,
                    null,
                    null,
                    null,
                    excludeAir,
                    blockFilter,
                    WorldStateService.MAX_BLOCK_RESULTS,
                    0L,
                    100,
                    0L,
                    200,
                    packetDirection,
                    packetFilter
            );
            JsonObject baseline = safeCapture(sections, baseOpts);
            long startChatSeq = getLong(baseline, "latestChatSeq", 0L);
            long startPacketSeq = getLong(baseline, "latestPacketSeq", 0L);
            Long startGameTime = baseline.has("gameTime") && baseline.get("gameTime").isJsonPrimitive()
                    ? baseline.get("gameTime").getAsLong()
                    : null;

            ObserveService.ObserveOptions pollOpts = new ObserveService.ObserveOptions(
                    entityRadius,
                    entityLimit,
                    null,
                    blockRadius,
                    null,
                    null,
                    null,
                    excludeAir,
                    blockFilter,
                    WorldStateService.MAX_BLOCK_RESULTS,
                    sections.contains("chat") ? startChatSeq : 0L,
                    100,
                    sections.contains("packets") ? startPacketSeq : 0L,
                    200,
                    packetDirection,
                    packetFilter
            );

            Waiter waiter = new Waiter(
                    expr,
                    sections,
                    baseline,
                    pollOpts,
                    startedAtMs,
                    deadlineMs,
                    pollEveryTicks,
                    stopOnAbort,
                    includeSnapshot,
                    startChatSeq,
                    startPacketSeq,
                    startGameTime
            );
            // Evaluate immediately at tick 0 before registering for future ticks
            if (evaluateWaiter(waiter, 0L, baseline)) {
                return waiter.future;
            }
            if (System.currentTimeMillis() >= deadlineMs) {
                waiter.finish(false, "TIMEOUT", 0L, waiter.lastValue, baseline);
                return waiter.future;
            }
            waiters.add(waiter);
            ScheduledExecutorService scheduler = ctx.clientExecutor().scheduler();
            waiter.timeoutTask = scheduler.schedule(() -> onTimeout(waiter), timeoutMs, TimeUnit.MILLISECONDS);
            return waiter.future;
        }, Math.min(timeoutMs, 10_000L)).thenCompose(Function.identity());
    }

    /**
     * Called once per Minecraft client tick (e.g. from {@code ClientTickEvents.END_CLIENT_TICK}).
     */
    public void onClientTick() {
        if (waiters.isEmpty()) {
            return;
        }
        boolean aborted = safetyController != null && safetyController.isAborted();
        long now = System.currentTimeMillis();

        for (Waiter waiter : waiters) {
            if (waiter.isDone()) {
                waiters.remove(waiter);
                continue;
            }
            if (waiter.stopOnAbort && aborted) {
                removeAndFinish(waiter, false, "ABORTED", waiter.ticks, waiter.lastValue, waiter.lastSnapshot);
                continue;
            }
            long nextTick = ++waiter.ticks;
            boolean shouldPoll = (nextTick % waiter.pollEveryTicks == 0);
            if (shouldPoll) {
                try {
                    JsonObject snap = safeCapture(waiter.sections, waiter.pollOptions);
                    waiter.lastSnapshot = snap;
                    if (evaluateWaiter(waiter, nextTick, snap)) {
                        waiters.remove(waiter);
                        continue;
                    }
                } catch (Throwable t) {
                    waiters.remove(waiter);
                    waiter.cancelTimeout();
                    waiter.future.completeExceptionally(t instanceof RpcException
                            ? t
                            : new RpcException(RpcErrorCode.INVALID_PARAMS, "Expression evaluation failed: " + t.getMessage(), t));
                    continue;
                }
            }
            if (now >= waiter.deadlineMs) {
                removeAndFinish(waiter, false, "TIMEOUT", nextTick, waiter.lastValue, waiter.lastSnapshot);
            }
        }
    }

    public void shutdown() {
        for (Waiter waiter : List.copyOf(waiters)) {
            waiters.remove(waiter);
            waiter.cancelTimeout();
            waiter.future.completeExceptionally(new RpcException(
                    RpcErrorCode.EXECUTION_ERROR,
                    "Wait cancelled because Beacon is shutting down"
            ));
        }
    }

    private void onTimeout(Waiter waiter) {
        if (waiter.isDone()) {
            return;
        }
        waiters.remove(waiter);
        boolean aborted = waiter.stopOnAbort && safetyController != null && safetyController.isAborted();
        waiter.finish(
                false,
                aborted ? "ABORTED" : "TIMEOUT",
                waiter.ticks,
                waiter.lastValue,
                waiter.lastSnapshot
        );
    }

    private void removeAndFinish(
            Waiter waiter,
            boolean matched,
            String reason,
            long ticks,
            JsonElement lastValue,
            JsonObject snapshot
    ) {
        waiters.remove(waiter);
        waiter.finish(matched, reason, ticks, lastValue, snapshot);
    }

    private boolean evaluateWaiter(Waiter waiter, long tick, JsonObject snapshot) {
        long elapsedMs = Math.max(0L, System.currentTimeMillis() - waiter.startedAtMs);
        ReadOnlyExpr.EvalContext evalCtx = new ReadOnlyExpr.EvalContext(
                snapshot,
                waiter.baseline,
                tick,
                elapsedMs,
                waiter.startChatSeq,
                waiter.startPacketSeq,
                waiter.startGameTime
        );
        Object value;
        try {
            value = waiter.expr.evaluate(evalCtx);
        } catch (ReadOnlyExpr.ExprException e) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Expression evaluation failed: " + e.getMessage(), e);
        }
        JsonElement jsonValue = ReadOnlyExpr.toJson(value);
        waiter.lastValue = jsonValue;
        waiter.lastSnapshot = snapshot;
        if (ReadOnlyExpr.isTruthy(value)) {
            waiter.finish(true, "MATCHED", tick, jsonValue, snapshot);
            return true;
        }
        return false;
    }

    private JsonObject safeCapture(Set<String> sections, ObserveService.ObserveOptions options) {
        JsonObject snap = snapshotProvider.capture(sections, options);
        return snap != null ? snap : new JsonObject();
    }

    private static JsonObject buildResult(
            boolean matched,
            String reason,
            String expr,
            long ticks,
            long elapsedMs,
            JsonElement lastValue,
            JsonObject snapshot,
            boolean includeSnapshot
    ) {
        JsonObject res = new JsonObject();
        res.addProperty("matched", matched);
        res.addProperty("reason", reason);
        res.addProperty("expr", expr);
        res.addProperty("ticks", ticks);
        res.addProperty("elapsedMs", elapsedMs);
        res.add("lastValue", lastValue != null ? lastValue : JsonNull.INSTANCE);
        if (includeSnapshot && snapshot != null) {
            res.add("snapshot", snapshot);
        }
        return res;
    }

    private static long getLong(JsonObject obj, String key, long def) {
        if (obj == null || !obj.has(key) || !obj.get(key).isJsonPrimitive()) {
            return def;
        }
        try {
            return obj.get(key).getAsLong();
        } catch (Exception e) {
            return def;
        }
    }

    private static final class Waiter {
        final ReadOnlyExpr expr;
        final Set<String> sections;
        final JsonObject baseline;
        final ObserveService.ObserveOptions pollOptions;
        final long startedAtMs;
        final long deadlineMs;
        final int pollEveryTicks;
        final boolean stopOnAbort;
        final boolean includeSnapshot;
        final long startChatSeq;
        final long startPacketSeq;
        final Long startGameTime;

        final CompletableFuture<JsonElement> future = new CompletableFuture<>();
        final AtomicBoolean done = new AtomicBoolean(false);
        volatile long ticks = 0L;
        volatile JsonElement lastValue = JsonNull.INSTANCE;
        volatile JsonObject lastSnapshot;
        volatile ScheduledFuture<?> timeoutTask;

        Waiter(
                ReadOnlyExpr expr,
                Set<String> sections,
                JsonObject baseline,
                ObserveService.ObserveOptions pollOptions,
                long startedAtMs,
                long deadlineMs,
                int pollEveryTicks,
                boolean stopOnAbort,
                boolean includeSnapshot,
                long startChatSeq,
                long startPacketSeq,
                Long startGameTime
        ) {
            this.expr = expr;
            this.sections = sections;
            this.baseline = baseline;
            this.pollOptions = pollOptions;
            this.startedAtMs = startedAtMs;
            this.deadlineMs = deadlineMs;
            this.pollEveryTicks = pollEveryTicks;
            this.stopOnAbort = stopOnAbort;
            this.includeSnapshot = includeSnapshot;
            this.startChatSeq = startChatSeq;
            this.startPacketSeq = startPacketSeq;
            this.startGameTime = startGameTime;
            this.lastSnapshot = baseline;
        }

        boolean isDone() {
            return done.get();
        }

        void cancelTimeout() {
            ScheduledFuture<?> task = this.timeoutTask;
            if (task != null) {
                task.cancel(false);
                this.timeoutTask = null;
            }
        }

        void finish(boolean matched, String reason, long finalTicks, JsonElement finalValue, JsonObject snapshot) {
            if (!done.compareAndSet(false, true)) {
                return;
            }
            cancelTimeout();
            long elapsedMs = Math.max(0L, System.currentTimeMillis() - startedAtMs);
            future.complete(buildResult(
                    matched,
                    reason,
                    expr.source(),
                    finalTicks,
                    elapsedMs,
                    finalValue,
                    snapshot,
                    includeSnapshot
            ));
        }
    }
}
