/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.control;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.akkariin.beacon.compat.BeaconCompat;
import dev.akkariin.beacon.config.BeaconConfig;
import dev.akkariin.beacon.safety.SafetyController;
import dev.akkariin.beacon.safety.SyntheticInputContext;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Tracks synthetic AI input state independently from host OS keyboard/mouse state.
 *
 * <p>Enables true background/minimized Minecraft control without locking, warping, or polling
 * the host user's physical mouse cursor or keyboard.</p>
 */
public final class VirtualInputState {

    public static final long DEFAULT_AI_LEASE_MS = 30_000L;

    public record Snapshot(
            boolean virtualMouseGrabbed,
            double virtualCursorX,
            double virtualCursorY,
            boolean cursorInitialized,
            List<Integer> heldKeyCodes,
            List<String> heldKeyNames,
            List<Integer> heldMouseButtons,
            long lastAiActivityAtMs,
            Boolean explicitNoHostMouseGrab,
            Boolean explicitRunInBackground,
            Integer backgroundFpsOverride,
            boolean noHostMouseGrabActive,
            boolean runInBackgroundActive,
            boolean virtualInputIsolating
    ) {
        public JsonObject toJson() {
            JsonObject obj = new JsonObject();
            obj.addProperty("virtualMouseGrabbed", virtualMouseGrabbed);
            obj.addProperty("virtualCursorX", virtualCursorX);
            obj.addProperty("virtualCursorY", virtualCursorY);
            obj.addProperty("cursorInitialized", cursorInitialized);
            JsonArray keyCodes = new JsonArray();
            heldKeyCodes.forEach(keyCodes::add);
            obj.add("heldKeyCodes", keyCodes);
            JsonArray keyNames = new JsonArray();
            heldKeyNames.forEach(keyNames::add);
            obj.add("heldKeys", keyNames);
            JsonArray buttons = new JsonArray();
            heldMouseButtons.forEach(buttons::add);
            obj.add("heldMouseButtons", buttons);
            obj.addProperty("lastAiActivityAtMs", lastAiActivityAtMs);
            if (explicitNoHostMouseGrab != null) {
                obj.addProperty("noHostMouseGrabOverride", explicitNoHostMouseGrab);
            }
            if (explicitRunInBackground != null) {
                obj.addProperty("runInBackgroundOverride", explicitRunInBackground);
            }
            if (backgroundFpsOverride != null) {
                obj.addProperty("backgroundFpsOverride", backgroundFpsOverride);
            }
            obj.addProperty("noHostMouseGrabActive", noHostMouseGrabActive);
            obj.addProperty("runInBackgroundActive", runInBackgroundActive);
            obj.addProperty("virtualInputIsolating", virtualInputIsolating);
            return obj;
        }
    }

    private final Object lock = new Object();
    private final Map<Integer, String> heldKeys = new LinkedHashMap<>();
    private final Set<Integer> heldMouseButtons = new LinkedHashSet<>();

    private boolean virtualMouseGrabbed = false;
    private boolean hostMouseGrabReleasedForAi = false;
    private double virtualCursorX = 0.0;
    private double virtualCursorY = 0.0;
    private boolean cursorInitialized = false;
    private long lastAiActivityAtMs = 0L;
    private long lastMouseClickAtMs = 0L;
    private double lastMouseClickX = 0.0;
    private double lastMouseClickY = 0.0;
    private int lastMouseClickButton = 0;

    private Boolean explicitNoHostMouseGrab = null;
    private Boolean explicitRunInBackground = null;
    private Integer backgroundFpsOverride = null;

    public void recordAiActivity() {
        recordAiActivity(System.currentTimeMillis());
    }

    public void recordAiActivity(long nowMs) {
        synchronized (lock) {
            this.lastAiActivityAtMs = nowMs;
        }
    }

    public void clearAiLease() {
        synchronized (lock) {
            this.lastAiActivityAtMs = 0L;
        }
    }

    public void onKeyPress(int nativeKeyCode, String canonicalName) {
        synchronized (lock) {
            String label = (canonicalName != null && !canonicalName.isBlank())
                    ? canonicalName
                    : String.valueOf(nativeKeyCode);
            heldKeys.put(nativeKeyCode, label);
            lastAiActivityAtMs = System.currentTimeMillis();
        }
    }

    public void onKeyRelease(int nativeKeyCode) {
        synchronized (lock) {
            heldKeys.remove(nativeKeyCode);
            lastAiActivityAtMs = System.currentTimeMillis();
        }
    }

    public boolean isKeyDown(int nativeKeyCode) {
        synchronized (lock) {
            return heldKeys.containsKey(nativeKeyCode);
        }
    }

    public Set<Integer> getHeldKeyCodes() {
        synchronized (lock) {
            return Collections.unmodifiableSet(new LinkedHashSet<>(heldKeys.keySet()));
        }
    }

    public List<String> getHeldKeyNames() {
        synchronized (lock) {
            return List.copyOf(heldKeys.values());
        }
    }

    public void onMouseButtonDown(int logicalButton) {
        synchronized (lock) {
            long now = System.currentTimeMillis();
            heldMouseButtons.add(logicalButton);
            lastAiActivityAtMs = now;
            lastMouseClickAtMs = now;
            lastMouseClickX = virtualCursorX;
            lastMouseClickY = virtualCursorY;
            lastMouseClickButton = logicalButton;
        }
    }

    public void recordMouseClick(double windowX, double windowY, int logicalButton) {
        synchronized (lock) {
            long now = System.currentTimeMillis();
            this.virtualCursorX = windowX;
            this.virtualCursorY = windowY;
            this.cursorInitialized = true;
            this.lastMouseClickAtMs = now;
            this.lastMouseClickX = windowX;
            this.lastMouseClickY = windowY;
            this.lastMouseClickButton = logicalButton;
            this.lastAiActivityAtMs = now;
        }
    }

    public long getLastMouseClickAtMs() {
        synchronized (lock) {
            return lastMouseClickAtMs;
        }
    }

    public double getLastMouseClickX() {
        synchronized (lock) {
            return lastMouseClickX;
        }
    }

    public double getLastMouseClickY() {
        synchronized (lock) {
            return lastMouseClickY;
        }
    }

    public int getLastMouseClickButton() {
        synchronized (lock) {
            return lastMouseClickButton;
        }
    }

    public void onMouseButtonUp(int logicalButton) {
        synchronized (lock) {
            heldMouseButtons.remove(logicalButton);
            lastAiActivityAtMs = System.currentTimeMillis();
        }
    }

    public boolean isMouseButtonDown(int logicalButton) {
        synchronized (lock) {
            return heldMouseButtons.contains(logicalButton);
        }
    }

    public List<Integer> getHeldMouseButtons() {
        synchronized (lock) {
            return List.copyOf(heldMouseButtons);
        }
    }

    public Set<Integer> getHeldNativeMouseButtons(BeaconCompat.InputBackend backend) {
        synchronized (lock) {
            Set<Integer> result = new LinkedHashSet<>();
            for (Integer logical : heldMouseButtons) {
                result.add(toNativeButton(logical, backend));
            }
            return result;
        }
    }

    public boolean isVirtualMouseGrabbed() {
        synchronized (lock) {
            return virtualMouseGrabbed;
        }
    }

    public void setVirtualMouseGrabbed(boolean grabbed) {
        synchronized (lock) {
            this.virtualMouseGrabbed = grabbed;
            if (grabbed) {
                this.hostMouseGrabReleasedForAi = true;
            }
        }
    }

    public void markHostMouseGrabReleasedForAi() {
        synchronized (lock) {
            this.hostMouseGrabReleasedForAi = true;
        }
    }

    public boolean isHostMouseGrabReleasedForAi() {
        synchronized (lock) {
            return hostMouseGrabReleasedForAi;
        }
    }

    public boolean consumeHostMouseGrabReleasedForAi() {
        synchronized (lock) {
            boolean was = this.hostMouseGrabReleasedForAi || this.virtualMouseGrabbed;
            this.hostMouseGrabReleasedForAi = false;
            return was;
        }
    }

    public void setVirtualCursor(double x, double y) {
        synchronized (lock) {
            this.virtualCursorX = x;
            this.virtualCursorY = y;
            this.cursorInitialized = true;
        }
    }

    public double getVirtualCursorX() {
        synchronized (lock) {
            return virtualCursorX;
        }
    }

    public double getVirtualCursorY() {
        synchronized (lock) {
            return virtualCursorY;
        }
    }

    public boolean isCursorInitialized() {
        synchronized (lock) {
            return cursorInitialized;
        }
    }

    public void setExplicitNoHostMouseGrab(Boolean override) {
        synchronized (lock) {
            this.explicitNoHostMouseGrab = override;
        }
    }

    public void setExplicitRunInBackground(Boolean override) {
        synchronized (lock) {
            this.explicitRunInBackground = override;
        }
    }

    public void setBackgroundFpsOverride(Integer fps) {
        synchronized (lock) {
            if (fps == null || fps <= 0) {
                this.backgroundFpsOverride = null;
            } else {
                this.backgroundFpsOverride = Math.clamp(fps, 10, 260);
            }
        }
    }

    public Integer getEffectiveBackgroundFps(BeaconConfig config) {
        synchronized (lock) {
            if (backgroundFpsOverride != null) {
                return backgroundFpsOverride;
            }
        }
        if (config != null && config.getBackgroundFps() > 0) {
            return config.getBackgroundFps();
        }
        return null;
    }

    public boolean hasHeldInputs() {
        synchronized (lock) {
            return !heldKeys.isEmpty() || !heldMouseButtons.isEmpty();
        }
    }

    public void clearAllInputs() {
        synchronized (lock) {
            heldKeys.clear();
            heldMouseButtons.clear();
        }
    }

    public void clearAll() {
        synchronized (lock) {
            heldKeys.clear();
            heldMouseButtons.clear();
            virtualMouseGrabbed = false;
            hostMouseGrabReleasedForAi = false;
            lastAiActivityAtMs = 0L;
        }
    }

    public boolean isAiLeaseActive(long nowMs, long leaseMs, boolean sessionActive) {
        synchronized (lock) {
            if (sessionActive || !heldKeys.isEmpty() || !heldMouseButtons.isEmpty()) {
                return true;
            }
            return lastAiActivityAtMs > 0L && (nowMs - lastAiActivityAtMs) < leaseMs;
        }
    }

    public boolean shouldSuppressHostMouseGrab(BeaconConfig config, SafetyController safety) {
        return shouldSuppressHostMouseGrab(config, safety, System.currentTimeMillis());
    }

    public boolean shouldSuppressHostMouseGrab(BeaconConfig config, SafetyController safety, long nowMs) {
        if (safety != null && safety.isAborted()) {
            return false;
        }
        if (SyntheticInputContext.isSynthetic()) {
            Boolean explicit;
            synchronized (lock) {
                explicit = explicitNoHostMouseGrab;
            }
            return explicit != null ? explicit : (config == null || config.isNoHostMouseGrab());
        }
        Boolean explicit;
        boolean sessionOrActive = safety != null && (safety.getState() == SafetyController.State.ACTIVE_CONTROL);
        synchronized (lock) {
            explicit = explicitNoHostMouseGrab;
        }
        if (explicit != null) {
            return explicit;
        }
        boolean enabled = config == null || config.isNoHostMouseGrab();
        return enabled && isAiLeaseActive(nowMs, DEFAULT_AI_LEASE_MS, sessionOrActive);
    }

    public boolean shouldRunInBackground(BeaconConfig config, SafetyController safety) {
        return shouldRunInBackground(config, safety, System.currentTimeMillis());
    }

    public boolean shouldRunInBackground(BeaconConfig config, SafetyController safety, long nowMs) {
        Boolean explicit;
        synchronized (lock) {
            explicit = explicitRunInBackground;
        }
        if (explicit != null) {
            return explicit;
        }
        if (safety != null && safety.isAborted()) {
            return false;
        }
        boolean sessionOrActive = safety != null && (safety.getState() == SafetyController.State.ACTIVE_CONTROL);
        boolean enabled = config == null || config.isRunInBackground();
        return enabled && isAiLeaseActive(nowMs, DEFAULT_AI_LEASE_MS, sessionOrActive);
    }

    public boolean isVirtualInputIsolating(BeaconConfig config, SafetyController safety) {
        return shouldSuppressHostMouseGrab(config, safety);
    }

    public boolean hasShiftDown(BeaconCompat.InputBackend backend) {
        if (backend == BeaconCompat.InputBackend.GLFW) {
            return isKeyDown(340) || isKeyDown(344);
        }
        return isKeyDown(225) || isKeyDown(229);
    }

    public boolean hasControlDown(BeaconCompat.InputBackend backend) {
        if (backend == BeaconCompat.InputBackend.GLFW) {
            return isKeyDown(341) || isKeyDown(345);
        }
        return isKeyDown(224) || isKeyDown(228);
    }

    public boolean hasAltDown(BeaconCompat.InputBackend backend) {
        if (backend == BeaconCompat.InputBackend.GLFW) {
            return isKeyDown(342) || isKeyDown(346);
        }
        return isKeyDown(226) || isKeyDown(230);
    }

    public boolean hasSuperDown(BeaconCompat.InputBackend backend) {
        if (backend == BeaconCompat.InputBackend.GLFW) {
            return isKeyDown(343) || isKeyDown(347);
        }
        return isKeyDown(227) || isKeyDown(231);
    }

    /**
     * Computes native GLFW/SDL3 modifier mask combining explicit integer bits, boolean flags,
     * and currently held virtual modifier keys.
     */
    public int resolveModifierMask(
            BeaconCompat.InputBackend backend,
            int explicitModifiers,
            boolean shift,
            boolean ctrl,
            boolean alt,
            boolean superKey
    ) {
        boolean effShift = shift || hasShiftDown(backend);
        boolean effCtrl = ctrl || hasControlDown(backend);
        boolean effAlt = alt || hasAltDown(backend);
        boolean effSuper = superKey || hasSuperDown(backend);
        int extra = computeNativeModifierMask(backend, effShift, effCtrl, effAlt, effSuper);
        return explicitModifiers | extra;
    }

    public static int computeNativeModifierMask(
            BeaconCompat.InputBackend backend,
            boolean shift,
            boolean ctrl,
            boolean alt,
            boolean superKey
    ) {
        int mask = 0;
        if (backend == BeaconCompat.InputBackend.GLFW) {
            if (shift) mask |= 1;
            if (ctrl) mask |= 2;
            if (alt) mask |= 4;
            if (superKey) mask |= 8;
        } else {
            // SDL3 KMOD_* constants: LSHIFT=0x0001, LCTRL=0x0040, LALT=0x0100, LGUI=0x0400
            if (shift) mask |= 0x0001;
            if (ctrl) mask |= 0x0040;
            if (alt) mask |= 0x0100;
            if (superKey) mask |= 0x0400;
        }
        return mask;
    }

    public static boolean isShiftKeyCode(BeaconCompat.InputBackend backend, int code) {
        return backend == BeaconCompat.InputBackend.GLFW
                ? (code == 340 || code == 344)
                : (code == 225 || code == 229);
    }

    public static boolean isControlKeyCode(BeaconCompat.InputBackend backend, int code) {
        return backend == BeaconCompat.InputBackend.GLFW
                ? (code == 341 || code == 345)
                : (code == 224 || code == 228);
    }

    public static boolean isAltKeyCode(BeaconCompat.InputBackend backend, int code) {
        return backend == BeaconCompat.InputBackend.GLFW
                ? (code == 342 || code == 346)
                : (code == 226 || code == 230);
    }

    private static int toNativeButton(int logical, BeaconCompat.InputBackend backend) {
        if (backend == BeaconCompat.InputBackend.GLFW) {
            return logical;
        }
        return switch (logical) {
            case 0 -> 1;
            case 1 -> 3;
            case 2 -> 2;
            default -> logical;
        };
    }

    public Snapshot snapshot(BeaconConfig config, SafetyController safety) {
        long now = System.currentTimeMillis();
        boolean suppress = shouldSuppressHostMouseGrab(config, safety, now);
        boolean bg = shouldRunInBackground(config, safety, now);
        synchronized (lock) {
            return new Snapshot(
                    virtualMouseGrabbed,
                    virtualCursorX,
                    virtualCursorY,
                    cursorInitialized,
                    new ArrayList<>(heldKeys.keySet()),
                    new ArrayList<>(heldKeys.values()),
                    new ArrayList<>(heldMouseButtons),
                    lastAiActivityAtMs,
                    explicitNoHostMouseGrab,
                    explicitRunInBackground,
                    backgroundFpsOverride,
                    suppress,
                    bg,
                    suppress
            );
        }
    }
}
