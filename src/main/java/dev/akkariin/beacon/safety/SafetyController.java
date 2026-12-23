package dev.akkariin.beacon.safety;

import com.google.gson.JsonObject;
import dev.akkariin.beacon.config.BeaconConfig;
import dev.akkariin.beacon.ipc.ControlMode;
import dev.akkariin.beacon.ipc.RpcDispatcher;
import dev.akkariin.beacon.ipc.RpcErrorCode;
import dev.akkariin.beacon.ipc.RpcException;

import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * R5 Anti-interference & player abort state machine: {@code IDLE <-> ACTIVE_CONTROL <-> ABORTED}.
 *
 * <p>There is intentionally NO RPC method or MCP tool to clear {@code aborted == true}.
 * Only the human player via abort hotkey or {@code /beacon unlock} can unlock AI control.</p>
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
    private final Runnable onReleaseKeysCallback;

    private final Object lock = new Object();
    private State state = State.IDLE;
    private boolean aborted = false;
    private String abortedBy = null;
    private long abortedAtMs = 0L;
    private int activeControlCount = 0;
    private String activeControlAction = null;
    private String activeSessionId = null;
    private String activeSessionLabel = null;
    private long sessionExpiresAtMs = 0L;
    private long sessionGeneration = 0L;
    private ScheduledFuture<?> sessionExpiryFuture = null;

    private volatile SafetyStateSnapshot snapshot;

    public SafetyController(BeaconConfig config) {
        this(config, null, createDefaultScheduler(), true);
    }

    public SafetyController(BeaconConfig config, Runnable onReleaseKeysCallback) {
        this(config, onReleaseKeysCallback, createDefaultScheduler(), true);
    }

    public SafetyController(
            BeaconConfig config,
            Runnable onReleaseKeysCallback,
            ScheduledExecutorService scheduler
    ) {
        this(config, onReleaseKeysCallback, scheduler, false);
    }

    private SafetyController(
            BeaconConfig config,
            Runnable onReleaseKeysCallback,
            ScheduledExecutorService scheduler,
            boolean ownsScheduler
    ) {
        this.config = Objects.requireNonNull(config, "config");
        this.onReleaseKeysCallback = onReleaseKeysCallback;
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
     * Enters active control for a single {@code MUTATING} RPC call.
     *
     * @throws AiControlAbortedException immediately if AI control is currently aborted.
     */
    public ControlGuard beginControl(String method, String summary) {
        String actionText = formatAction(method, summary);
        boolean enteredActiveControl = false;

        synchronized (lock) {
            if (aborted) {
                throw new AiControlAbortedException(abortedBy, abortedAtMs, config.getAbortKey());
            }
            boolean wasIdle = (state == State.IDLE);
            activeControlCount++;
            activeControlAction = actionText;
            recomputeStateLocked();
            enteredActiveControl = wasIdle && state == State.ACTIVE_CONTROL;
        }

        if (enteredActiveControl) {
            invokeReleaseKeys();
        }
        return new ControlGuard(this, actionText);
    }

    void releaseControl(ControlGuard guard) {
        synchronized (lock) {
            if (activeControlCount > 0) {
                activeControlCount--;
            }
            if (activeControlCount == 0) {
                activeControlAction = null;
            }
            recomputeStateLocked();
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

            activeSessionId = UUID.randomUUID().toString();
            activeSessionLabel = (label != null && !label.isBlank()) ? label.trim() : "AI Control Session";
            sessionExpiresAtMs = System.currentTimeMillis() + ttlMs;
            sessionGeneration++;
            scheduleSessionExpiryLocked(sessionGeneration, ttlMs);

            recomputeStateLocked();
            enteredActiveControl = wasIdle && state == State.ACTIVE_CONTROL;
            current = snapshot;
        }

        if (enteredActiveControl) {
            invokeReleaseKeys();
        }
        return current;
    }

    /**
     * Extends an active control session's TTL lease.
     */
    public SafetyStateSnapshot heartbeatSession(String sessionId, long requestedTtlMs) {
        long ttlMs = clampTtl(requestedTtlMs);
        synchronized (lock) {
            if (aborted) {
                throw new AiControlAbortedException(abortedBy, abortedAtMs, config.getAbortKey());
            }
            if (activeSessionId == null) {
                throw new RpcException(RpcErrorCode.INVALID_PARAMS, "No active control session to heartbeat");
            }
            if (sessionId != null && !sessionId.isBlank() && !sessionId.equals(activeSessionId)) {
                throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Session ID mismatch: " + sessionId);
            }
            cancelSessionExpiryLocked();
            sessionExpiresAtMs = System.currentTimeMillis() + ttlMs;
            sessionGeneration++;
            scheduleSessionExpiryLocked(sessionGeneration, ttlMs);
            recomputeStateLocked();
            return snapshot;
        }
    }

    /**
     * Ends an active control session cleanly.
     */
    public SafetyStateSnapshot endSession(String sessionId) {
        synchronized (lock) {
            if (activeSessionId != null && sessionId != null && !sessionId.isBlank() && !sessionId.equals(activeSessionId)) {
                throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Session ID mismatch: " + sessionId);
            }
            clearSessionLocked();
            recomputeStateLocked();
            return snapshot;
        }
    }

    /**
     * Triggers player abort (from hotkey or {@code /beacon abort}). Immediately releases input lock
     * and cancels any active session.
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
            recomputeStateLocked();
        }
        invokeReleaseKeys();
        return transitioned;
    }

    /**
     * Unlocks AI control (only callable from player hotkey or {@code /beacon unlock}, NEVER via MCP).
     *
     * @return {@code true} if AI control was previously aborted and is now unlocked.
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
     * Toggles abort state on player hotkey press.
     *
     * @return {@code true} if now aborted, {@code false} if now unlocked.
     */
    public boolean toggleAbort(String source) {
        boolean shouldReleaseKeys = false;
        boolean nowAborted;
        synchronized (lock) {
            if (aborted) {
                aborted = false;
                abortedBy = null;
                abortedAtMs = 0L;
                recomputeStateLocked();
                nowAborted = false;
            } else {
                aborted = true;
                abortedBy = (source != null && !source.isBlank()) ? source : "hotkey";
                abortedAtMs = System.currentTimeMillis();
                clearSessionLocked();
                recomputeStateLocked();
                shouldReleaseKeys = true;
                nowAborted = true;
            }
        }
        if (shouldReleaseKeys) {
            invokeReleaseKeys();
        }
        return nowAborted;
    }

    /**
     * Registers {@code beacon/safety/status} and {@code beacon/safety/session} on {@code dispatcher}.
     * Intentionally never registers any abort-unlock RPC method.
     */
    public void registerRpcMethods(RpcDispatcher dispatcher) {
        Objects.requireNonNull(dispatcher, "dispatcher");

        dispatcher.registerSync("beacon/safety/status", ControlMode.READ_ONLY, ctx -> getSnapshot().toJson());

        dispatcher.register("beacon/safety/session", ControlMode.MUTATING, ctx -> {
            String action = ctx.reqString("action").trim().toLowerCase();
            SafetyStateSnapshot result = switch (action) {
                case "begin" -> beginSession(
                        ctx.optString("label", "AI Control Session"),
                        ctx.optLong("ttlMs", config.getDefaultSessionTtlMs())
                );
                case "heartbeat" -> heartbeatSession(
                        ctx.optString("sessionId", null),
                        ctx.optLong("ttlMs", config.getDefaultSessionTtlMs())
                );
                case "end" -> endSession(ctx.optString("sessionId", null));
                default -> throw new RpcException(
                        RpcErrorCode.INVALID_PARAMS,
                        "Unknown safety session action '" + action + "'; expected begin, heartbeat, or end"
                );
            };
            JsonObject payload = result.toJson();
            payload.addProperty("sessionActive", result.activeSessionId() != null);
            return CompletableFuture.completedFuture(payload);
        });
    }

    public void shutdown() {
        synchronized (lock) {
            clearSessionLocked();
            recomputeStateLocked();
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

    private void scheduleSessionExpiryLocked(long generation, long ttlMs) {
        sessionExpiryFuture = scheduler.schedule(() -> onSessionExpired(generation), ttlMs, TimeUnit.MILLISECONDS);
    }

    private void onSessionExpired(long generation) {
        synchronized (lock) {
            if (sessionGeneration != generation || activeSessionId == null) {
                return;
            }
            activeSessionId = null;
            activeSessionLabel = null;
            sessionExpiresAtMs = 0L;
            sessionExpiryFuture = null;
            recomputeStateLocked();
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
        } else if (activeControlCount > 0 || activeSessionId != null) {
            state = State.ACTIVE_CONTROL;
        } else {
            state = State.IDLE;
        }
        snapshot = buildSnapshotLocked();
    }

    private SafetyStateSnapshot buildSnapshotLocked() {
        boolean inputBlocked = !aborted && (activeControlCount > 0 || activeSessionId != null);
        String displayedAction = activeControlAction != null ? activeControlAction : activeSessionLabel;
        return new SafetyStateSnapshot(
                state,
                aborted,
                abortedBy,
                abortedAtMs,
                inputBlocked,
                displayedAction,
                activeSessionId,
                sessionExpiresAtMs,
                config.getAbortKey()
        );
    }

    private void invokeReleaseKeys() {
        if (onReleaseKeysCallback != null) {
            try {
                onReleaseKeysCallback.run();
            } catch (Throwable ignored) {
            }
        }
    }

    private static String formatAction(String method, String summary) {
        if (summary == null || summary.isBlank()) {
            return method;
        }
        return method + " (" + summary + ")";
    }
}
