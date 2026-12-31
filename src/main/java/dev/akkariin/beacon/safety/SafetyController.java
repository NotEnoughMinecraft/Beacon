/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.safety;

import com.google.gson.JsonObject;
import dev.akkariin.beacon.config.BeaconConfig;
import dev.akkariin.beacon.ipc.ControlMode;
import dev.akkariin.beacon.ipc.RpcDispatcher;
import dev.akkariin.beacon.ipc.RpcErrorCode;
import dev.akkariin.beacon.ipc.RpcException;

import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * R5 Anti-interference &amp; player pause/abort state machine: {@code IDLE <-> ACTIVE_CONTROL -> ABORTED}.
 *
 * <p>Calling any {@code MUTATING} tool enters {@code ACTIVE_CONTROL} and arms a rolling control lease
 * ({@link BeaconConfig#getDefaultSessionTtlMs()}) so control state persists smoothly across tool calls
 * until either the lease times out, AI explicitly releases control via {@code beacon/safety/session}
 * ({@code action="end"} or {@code "release"}), or the human player pauses/aborts AI control.</p>
 *
 * <p>Once paused/aborted (via the abort hotkey or {@code /beacon abort}), there is intentionally NO RPC
 * method, MCP tool, or hotkey toggle to clear {@code aborted == true}. Only the human player manually
 * running {@code /beacon unlock} can unlock AI control, while {@code READ_ONLY} tools remain available.</p>
 */
public final class SafetyController {

    public enum State {
        IDLE,
        ACTIVE_CONTROL,
        ABORTED
    }

    private final BeaconConfig config;
    private final ScheduledExecutorService scheduler;
    private final boolean ownsScheduler;
    private final Runnable onEnterControlCallback;
    private final Consumer<Boolean> onExitControlCallback;

    private final Object lock = new Object();
    private State state = State.IDLE;
    private boolean aborted = false;
    private String abortedBy = null;
    private long abortedAtMs = 0L;
    private int activeControlCount = 0;
    private String activeControlAction = null;

    // Explicit multi-step session lease
    private String activeSessionId = null;
    private String activeSessionLabel = null;
    private long sessionExpiresAtMs = 0L;
    private long sessionGeneration = 0L;
    private ScheduledFuture<?> sessionExpiryFuture = null;

    // Automatic rolling control lease armed by any MUTATING tool call
    private boolean autoLeaseActive = false;
    private String autoLeaseAction = null;
    private long autoLeaseExpiresAtMs = 0L;
    private long autoLeaseGeneration = 0L;
    private ScheduledFuture<?> autoLeaseExpiryFuture = null;

    private long lastActivityAtMs = 0L;
    private volatile SafetyStateSnapshot snapshot;

    public SafetyController(BeaconConfig config) {
        this(config, null, null, createDefaultScheduler(), true);
    }

    public SafetyController(BeaconConfig config, Runnable onStateActionCallback) {
        this(
                config,
                onStateActionCallback,
                onStateActionCallback != null ? abortedFlag -> onStateActionCallback.run() : null,
                createDefaultScheduler(),
                true
        );
    }

    public SafetyController(
            BeaconConfig config,
            Runnable onEnterControlCallback,
            Consumer<Boolean> onExitControlCallback
    ) {
        this(config, onEnterControlCallback, onExitControlCallback, createDefaultScheduler(), true);
    }

    public SafetyController(
            BeaconConfig config,
            Runnable onStateActionCallback,
            ScheduledExecutorService scheduler
    ) {
        this(
                config,
                onStateActionCallback,
                onStateActionCallback != null ? abortedFlag -> onStateActionCallback.run() : null,
                scheduler,
                false
        );
    }

    private SafetyController(
            BeaconConfig config,
            Runnable onEnterControlCallback,
            Consumer<Boolean> onExitControlCallback,
            ScheduledExecutorService scheduler,
            boolean ownsScheduler
    ) {
        this.config = Objects.requireNonNull(config, "config");
        this.onEnterControlCallback = onEnterControlCallback;
        this.onExitControlCallback = onExitControlCallback;
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
        this.ownsScheduler = ownsScheduler;
        this.snapshot = buildSnapshotLocked();
    }

    private static ScheduledExecutorService createDefaultScheduler() {
        return Executors.newScheduledThreadPool(1, r -> {
            Thread t = new Thread(r, "beacon-safety-ttl");
            t.setDaemon(true);
            return t;
        });
    }

    public boolean isAborted() {
        return snapshot.aborted();
    }

    public boolean isInputBlocked() {
        return snapshot.inputBlocked();
    }

    public State getState() {
        return snapshot.state();
    }

    public SafetyStateSnapshot getSnapshot() {
        return snapshot;
    }

    /**
     * Refreshes the displayed abort key string (for example if the player rebinds the key in options).
     */
    public void updateAbortKeyLabel(String abortKeyLabel) {
        if (abortKeyLabel != null && !abortKeyLabel.isBlank()) {
            config.setAbortKey(abortKeyLabel);
            synchronized (lock) {
                this.snapshot = buildSnapshotLocked();
            }
        }
    }

    /**
     * Enters active control for a {@code MUTATING} RPC call and arms/refreshes the sticky control lease
     * (unless this call is explicitly releasing control via {@code beacon/safety/session} end/release).
     *
     * @throws AiControlAbortedException immediately if AI control is currently paused/aborted.
     */
    public ControlGuard beginControl(String method, String summary) {
        String actionText = formatAction(method, summary);
        boolean releaseCall = isExplicitReleaseCall(method, summary);
        boolean enteredActiveControl;

        synchronized (lock) {
            if (aborted) {
                throw new AiControlAbortedException(abortedBy, abortedAtMs, config.getAbortKey());
            }
            if (releaseCall) {
                return new ControlGuard(this, actionText, false);
            }
            boolean wasIdle = (state == State.IDLE);
            activeControlCount++;
            activeControlAction = actionText;
            lastActivityAtMs = System.currentTimeMillis();
            armAutoLeaseLocked(actionText, config.getDefaultSessionTtlMs());
            recomputeStateLocked();
            enteredActiveControl = wasIdle && state == State.ACTIVE_CONTROL;
        }

        if (enteredActiveControl) {
            invokeEnterControl();
        }
        return new ControlGuard(this, actionText, true);
    }

    void releaseControl(ControlGuard guard) {
        boolean exitedActiveControl;
        synchronized (lock) {
            boolean wasActive = (state == State.ACTIVE_CONTROL);
            if (activeControlCount > 0) {
                activeControlCount--;
            }
            if (activeControlCount == 0) {
                activeControlAction = null;
            }
            recomputeStateLocked();
            exitedActiveControl = wasActive && state == State.IDLE;
        }
        if (exitedActiveControl) {
            invokeExitControl(false);
        }
    }

    /**
     * Begins an explicit multi-step control session so the overlay and input lock stay continuous.
     */
    public SafetyStateSnapshot beginSession(String label, long requestedTtlMs) {
        long ttlMs = clampTtl(requestedTtlMs);
        boolean enteredActiveControl;
        SafetyStateSnapshot current;

        synchronized (lock) {
            if (aborted) {
                throw new AiControlAbortedException(abortedBy, abortedAtMs, config.getAbortKey());
            }
            boolean wasIdle = (state == State.IDLE);
            cancelSessionExpiryLocked();

            long now = System.currentTimeMillis();
            activeSessionId = UUID.randomUUID().toString();
            activeSessionLabel = (label != null && !label.isBlank()) ? label.trim() : "AI Control Session";
            sessionExpiresAtMs = now + ttlMs;
            lastActivityAtMs = now;
            sessionGeneration++;
            scheduleSessionExpiryLocked(sessionGeneration, ttlMs);

            recomputeStateLocked();
            enteredActiveControl = wasIdle && state == State.ACTIVE_CONTROL;
            current = snapshot;
        }

        if (enteredActiveControl) {
            invokeEnterControl();
        }
        return current;
    }

    /**
     * Extends an active control session's TTL lease (or extends the sticky auto-control lease if no
     * explicit session ID is active).
     */
    public SafetyStateSnapshot heartbeatSession(String sessionId, long requestedTtlMs) {
        long ttlMs = clampTtl(requestedTtlMs);
        synchronized (lock) {
            if (aborted) {
                throw new AiControlAbortedException(abortedBy, abortedAtMs, config.getAbortKey());
            }
            long now = System.currentTimeMillis();
            if (activeSessionId != null) {
                if (sessionId != null && !sessionId.isBlank() && !sessionId.equals(activeSessionId)) {
                    throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Session ID mismatch: " + sessionId);
                }
                cancelSessionExpiryLocked();
                sessionExpiresAtMs = now + ttlMs;
                lastActivityAtMs = now;
                sessionGeneration++;
                scheduleSessionExpiryLocked(sessionGeneration, ttlMs);
                recomputeStateLocked();
                return snapshot;
            }
            if (autoLeaseActive && (sessionId == null || sessionId.isBlank())) {
                lastActivityAtMs = now;
                armAutoLeaseLocked(autoLeaseAction != null ? autoLeaseAction : "AI Control", ttlMs);
                recomputeStateLocked();
                return snapshot;
            }
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "No active control session to heartbeat");
        }
    }

    /**
     * Explicitly declares that AI is no longer controlling the client: immediately ends both any
     * explicit session and any sticky auto-control lease.
     */
    public SafetyStateSnapshot endSession(String sessionId) {
        boolean exitedActiveControl;
        SafetyStateSnapshot current;
        synchronized (lock) {
            if (activeSessionId != null && sessionId != null && !sessionId.isBlank() && !sessionId.equals(activeSessionId)) {
                throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Session ID mismatch: " + sessionId);
            }
            boolean wasActive = (state == State.ACTIVE_CONTROL);
            clearSessionLocked();
            clearAutoLeaseLocked();
            activeControlAction = null;
            recomputeStateLocked();
            exitedActiveControl = wasActive && state == State.IDLE;
            current = snapshot;
        }
        if (exitedActiveControl) {
            invokeExitControl(false);
        }
        return current;
    }

    /**
     * Triggers player pause/abort (from hotkey or {@code /beacon abort}). Immediately releases input lock,
     * cancels any active session or auto-control lease, and blocks all future {@code MUTATING} calls until
     * the player manually runs {@code /beacon unlock}.
     *
     * @return {@code true} if state transitioned into {@code ABORTED}; {@code false} if already aborted.
     */
    public boolean triggerAbort(String source) {
        boolean transitioned;
        synchronized (lock) {
            transitioned = !aborted;
            aborted = true;
            abortedBy = (source != null && !source.isBlank()) ? source : "player";
            abortedAtMs = System.currentTimeMillis();
            clearSessionLocked();
            clearAutoLeaseLocked();
            activeControlAction = null;
            recomputeStateLocked();
        }
        invokeExitControl(true);
        return transitioned;
    }

    /**
     * Unlocks AI control (ONLY callable from player {@code /beacon unlock}, NEVER via MCP or hotkey toggle).
     *
     * @return {@code true} if AI control was previously paused/aborted and is now unlocked.
     */
    public boolean clearAbort() {
        synchronized (lock) {
            boolean wasAborted = aborted;
            aborted = false;
            abortedBy = null;
            abortedAtMs = 0L;
            recomputeStateLocked();
            return wasAborted;
        }
    }

    /**
     * Registers {@code beacon/safety/status} and {@code beacon/safety/session} on {@code dispatcher}.
     * Intentionally never registers any abort-unlock RPC method.
     */
    public void registerRpcMethods(RpcDispatcher dispatcher) {
        Objects.requireNonNull(dispatcher, "dispatcher");

        dispatcher.registerSync("beacon/safety/status", ControlMode.READ_ONLY, ctx -> getSnapshot().toJson());

        dispatcher.register("beacon/safety/session", ControlMode.MUTATING, ctx -> {
            String action = ctx.reqString("action").trim().toLowerCase(Locale.ROOT);
            SafetyStateSnapshot result = switch (action) {
                case "begin" -> beginSession(
                        ctx.optString("label", "AI Control Session"),
                        ctx.optLong("ttlMs", config.getDefaultSessionTtlMs())
                );
                case "heartbeat" -> heartbeatSession(
                        ctx.optString("sessionId", null),
                        ctx.optLong("ttlMs", config.getDefaultSessionTtlMs())
                );
                case "end", "release" -> endSession(ctx.optString("sessionId", null));
                default -> throw new RpcException(
                        RpcErrorCode.INVALID_PARAMS,
                        "Unknown safety session action '" + action + "'; expected begin, heartbeat, end, or release"
                );
            };
            JsonObject payload = result.toJson();
            payload.addProperty("sessionActive", result.activeSessionId() != null);
            payload.addProperty("controlActive", result.state() == State.ACTIVE_CONTROL);
            return CompletableFuture.completedFuture(payload);
        });
    }

    public void shutdown() {
        boolean exitedActiveControl;
        synchronized (lock) {
            boolean wasActive = (state == State.ACTIVE_CONTROL);
            clearSessionLocked();
            clearAutoLeaseLocked();
            recomputeStateLocked();
            exitedActiveControl = wasActive && state != State.ACTIVE_CONTROL;
        }
        if (exitedActiveControl) {
            invokeExitControl(aborted);
        }
        if (ownsScheduler) {
            scheduler.shutdownNow();
        }
    }

    private long clampTtl(long requestedTtlMs) {
        if (requestedTtlMs <= 0) {
            return config.getDefaultSessionTtlMs();
        }
        return Math.min(requestedTtlMs, BeaconConfig.MAX_SESSION_TTL_MS);
    }

    private void armAutoLeaseLocked(String actionText, long requestedTtlMs) {
        long ttlMs = clampTtl(requestedTtlMs);
        cancelAutoLeaseExpiryLocked();
        autoLeaseActive = true;
        autoLeaseAction = actionText;
        autoLeaseExpiresAtMs = System.currentTimeMillis() + ttlMs;
        autoLeaseGeneration++;
        long gen = autoLeaseGeneration;
        autoLeaseExpiryFuture = scheduler.schedule(() -> onAutoLeaseExpired(gen), ttlMs, TimeUnit.MILLISECONDS);
    }

    private void onAutoLeaseExpired(long generation) {
        boolean exitedActiveControl;
        synchronized (lock) {
            if (autoLeaseGeneration != generation || !autoLeaseActive) {
                return;
            }
            boolean wasActive = (state == State.ACTIVE_CONTROL);
            autoLeaseActive = false;
            autoLeaseAction = null;
            autoLeaseExpiresAtMs = 0L;
            autoLeaseExpiryFuture = null;
            recomputeStateLocked();
            exitedActiveControl = wasActive && state == State.IDLE;
        }
        if (exitedActiveControl) {
            invokeExitControl(false);
        }
    }

    private void cancelAutoLeaseExpiryLocked() {
        if (autoLeaseExpiryFuture != null) {
            autoLeaseExpiryFuture.cancel(false);
            autoLeaseExpiryFuture = null;
        }
    }

    private void clearAutoLeaseLocked() {
        autoLeaseGeneration++;
        cancelAutoLeaseExpiryLocked();
        autoLeaseActive = false;
        autoLeaseAction = null;
        autoLeaseExpiresAtMs = 0L;
    }

    private void scheduleSessionExpiryLocked(long generation, long ttlMs) {
        sessionExpiryFuture = scheduler.schedule(() -> onSessionExpired(generation), ttlMs, TimeUnit.MILLISECONDS);
    }

    private void onSessionExpired(long generation) {
        boolean exitedActiveControl;
        synchronized (lock) {
            if (sessionGeneration != generation || activeSessionId == null) {
                return;
            }
            boolean wasActive = (state == State.ACTIVE_CONTROL);
            activeSessionId = null;
            activeSessionLabel = null;
            sessionExpiresAtMs = 0L;
            sessionExpiryFuture = null;
            recomputeStateLocked();
            exitedActiveControl = wasActive && state == State.IDLE;
        }
        if (exitedActiveControl) {
            invokeExitControl(false);
        }
    }

    private void cancelSessionExpiryLocked() {
        if (sessionExpiryFuture != null) {
            sessionExpiryFuture.cancel(false);
            sessionExpiryFuture = null;
        }
    }

    private void clearSessionLocked() {
        sessionGeneration++;
        cancelSessionExpiryLocked();
        activeSessionId = null;
        activeSessionLabel = null;
        sessionExpiresAtMs = 0L;
    }

    private void recomputeStateLocked() {
        if (aborted) {
            state = State.ABORTED;
        } else if (activeControlCount > 0 || activeSessionId != null || autoLeaseActive) {
            state = State.ACTIVE_CONTROL;
        } else {
            state = State.IDLE;
        }
        snapshot = buildSnapshotLocked();
    }

    private SafetyStateSnapshot buildSnapshotLocked() {
        boolean inputBlocked = !aborted && (activeControlCount > 0 || activeSessionId != null || autoLeaseActive);
        String displayedAction = activeControlAction != null
                ? activeControlAction
                : (activeSessionLabel != null ? activeSessionLabel : autoLeaseAction);
        long effectiveExpiresAtMs = Math.max(sessionExpiresAtMs, autoLeaseExpiresAtMs);
        return new SafetyStateSnapshot(
                state,
                aborted,
                abortedBy,
                abortedAtMs,
                inputBlocked,
                displayedAction,
                activeSessionId,
                sessionExpiresAtMs,
                effectiveExpiresAtMs,
                lastActivityAtMs,
                config.getAbortKey()
        );
    }

    private void invokeEnterControl() {
        if (onEnterControlCallback != null) {
            try {
                onEnterControlCallback.run();
            } catch (Throwable ignored) {
            }
        }
    }

    private void invokeExitControl(boolean abortedFlag) {
        if (onExitControlCallback != null) {
            try {
                onExitControlCallback.accept(abortedFlag);
            } catch (Throwable ignored) {
            }
        }
    }

    private static boolean isExplicitReleaseCall(String method, String summary) {
        if (!"beacon/safety/session".equals(method) || summary == null) {
            return false;
        }
        String lower = summary.trim().toLowerCase(Locale.ROOT);
        return "action=end".equals(lower) || "action=release".equals(lower);
    }

    private static String formatAction(String method, String summary) {
        if (summary == null || summary.isBlank()) {
            return method;
        }
        return method + " (" + summary + ")";
    }
}
