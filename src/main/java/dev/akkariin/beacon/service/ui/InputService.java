/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.service.ui;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.blaze3d.platform.Window;
import dev.akkariin.beacon.compat.BeaconCompat;
import dev.akkariin.beacon.control.BeaconRuntime;
import dev.akkariin.beacon.control.VirtualInputState;
import dev.akkariin.beacon.ipc.ClientThreadExecutor;
import dev.akkariin.beacon.ipc.RpcContext;
import dev.akkariin.beacon.ipc.RpcErrorCode;
import dev.akkariin.beacon.ipc.RpcException;
import dev.akkariin.beacon.mixin.render.MouseHandlerAccessor;
import dev.akkariin.beacon.safety.SyntheticInputContext;
import net.minecraft.client.Minecraft;
import net.minecraft.client.MouseHandler;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.CharacterEvent;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonInfo;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * R2 computer-use mouse and keyboard input service ({@code beacon/input/mouse} and {@code beacon/input/keyboard}).
 *
 * <p>Adapts cleanly between GLFW key/mouse codes (MC 26.1-26.2) and SDL3 scancodes/buttons
 * (MC 26.3-26.4), wraps dispatches in {@link SyntheticInputContext}, and schedules multi-step drags
 * and timed key/mouse holds asynchronously on {@link ClientThreadExecutor#scheduler()} without ever
 * sleeping on the Minecraft client thread.</p>
 */
public final class InputService {

    public static final int DEFAULT_HOLD_MS = 40;
    public static final int MAX_HOLD_MS = 15000;
    public static final int DEFAULT_DRAG_STEPS = 10;
    public static final int MAX_DRAG_STEPS = 100;

    public record WindowCoords(double x, double y) {
    }

    public record ResolvedKey(int scancode, int keycode, String canonicalName) {
    }

    public CompletableFuture<JsonElement> handleMouse(Minecraft client, RpcContext ctx) {
        String action = ctx.reqString("action").trim().toLowerCase(Locale.ROOT);
        ClientThreadExecutor executor = ctx.clientExecutor();
        long timeoutMs = ctx.timeoutMs();

        if ("release_all".equals(action)) {
            return executor.supplyAsync(() -> {
                releaseAllVirtualMouseButtons(client);
                MouseHandlerAccessor acc = (MouseHandlerAccessor) client.mouseHandler;
                return mouseResponse(client, action, "window", acc.beacon$getXpos(), acc.beacon$getYpos(), 0, 0);
            }, timeoutMs);
        }

        String coordMode = ctx.optString("coordMode", "gui").trim().toLowerCase(Locale.ROOT);
        if (!"gui".equals(coordMode) && !"window".equals(coordMode)) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "coordMode must be 'gui' or 'window'");
        }
        int button = ctx.optInt("button", 0);
        if (button < 0 || button > 2) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "button must be between 0 and 2");
        }
        int modifiers = resolveInputModifiers(ctx);
        int holdMs = clampHoldMs(ctx.optInt("holdMs", DEFAULT_HOLD_MS));
        double scrollX = requireFinite(ctx.optDouble("scrollX", 0.0), "scrollX");
        double scrollY = requireFinite(ctx.optDouble("scrollY", 0.0), "scrollY");
        int steps = clampSteps(ctx.optInt("steps", DEFAULT_DRAG_STEPS));

        if ("move_relative".equals(action)) {
            if (!ctx.hasParam("dx") && !ctx.hasParam("dy")) {
                throw new RpcException(RpcErrorCode.INVALID_PARAMS, "move_relative requires 'dx' and/or 'dy'");
            }
            double dx = requireFinite(ctx.optDouble("dx", 0.0), "dx");
            double dy = requireFinite(ctx.optDouble("dy", 0.0), "dy");
            return executor.supplyAsync(() -> {
                BeaconRuntime.markAiActivityAndReleaseHostGrab(client);
                WindowCoords coords = moveMouseRelative(client, dx, dy);
                JsonObject res = mouseResponse(client, action, "relative", coords.x(), coords.y(), button, 0);
                res.addProperty("dx", dx);
                res.addProperty("dy", dy);
                return (JsonElement) res;
            }, timeoutMs);
        }

        boolean hasX = ctx.hasParam("x");
        boolean hasY = ctx.hasParam("y");
        if (hasX != hasY) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Parameters 'x' and 'y' must be provided together");
        }
        boolean hasXY = hasX && hasY;
        double rawX = hasXY ? requireFinite(ctx.reqDouble("x"), "x") : 0.0;
        double rawY = hasXY ? requireFinite(ctx.reqDouble("y"), "y") : 0.0;

        if ("move".equals(action) && !hasXY) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "mouse move requires 'x' and 'y'");
        }
        if ("drag".equals(action) && (!hasXY || !ctx.hasParam("toX") || !ctx.hasParam("toY"))) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "mouse drag requires 'x', 'y', 'toX', and 'toY'");
        }
        double rawToX = "drag".equals(action) ? requireFinite(ctx.reqDouble("toX"), "toX") : rawX;
        double rawToY = "drag".equals(action) ? requireFinite(ctx.reqDouble("toY"), "toY") : rawY;

        return switch (action) {
            case "move" -> executor.supplyAsync(() -> {
                BeaconRuntime.markAiActivityAndReleaseHostGrab(client);
                WindowCoords coords = toWindowCoords(client, coordMode, rawX, rawY);
                moveMouse(client, coords.x(), coords.y());
                return mouseResponse(client, action, coordMode, coords.x(), coords.y(), button, 0);
            }, timeoutMs);
            case "down" -> executor.supplyAsync(() -> {
                BeaconRuntime.markAiActivityAndReleaseHostGrab(client);
                WindowCoords coords = resolveOrCurrentCoords(client, coordMode, hasXY, rawX, rawY);
                if (hasXY) {
                    moveMouse(client, coords.x(), coords.y());
                }
                dispatchMouseButton(client, button, modifiers, InputConstants.PRESS);
                return mouseResponse(client, action, coordMode, coords.x(), coords.y(), button, 0);
            }, timeoutMs);
            case "up" -> executor.supplyAsync(() -> {
                BeaconRuntime.markAiActivityAndReleaseHostGrab(client);
                WindowCoords coords = resolveOrCurrentCoords(client, coordMode, hasXY, rawX, rawY);
                if (hasXY) {
                    moveMouse(client, coords.x(), coords.y());
                }
                dispatchMouseButton(client, button, modifiers, InputConstants.RELEASE);
                return mouseResponse(client, action, coordMode, coords.x(), coords.y(), button, 0);
            }, timeoutMs);
            case "scroll" -> executor.supplyAsync(() -> {
                BeaconRuntime.markAiActivityAndReleaseHostGrab(client);
                WindowCoords coords = resolveOrCurrentCoords(client, coordMode, hasXY, rawX, rawY);
                if (hasXY) {
                    moveMouse(client, coords.x(), coords.y());
                }
                try (var ignored = SyntheticInputContext.enter()) {
                    BeaconCompat.get().dispatchMouseScroll(client.mouseHandler, client.getWindow().handle(), scrollX, scrollY);
                }
                client.getFramerateLimitTracker().onInputReceived();
                JsonObject res = mouseResponse(client, action, coordMode, coords.x(), coords.y(), button, 0);
                res.addProperty("scrollX", scrollX);
                res.addProperty("scrollY", scrollY);
                return res;
            }, timeoutMs);
            case "click" -> executor.supplyAsync(() -> {
                BeaconRuntime.markAiActivityAndReleaseHostGrab(client);
                WindowCoords coords = resolveOrCurrentCoords(client, coordMode, hasXY, rawX, rawY);
                if (hasXY) {
                    moveMouse(client, coords.x(), coords.y());
                }
                dispatchMouseButton(client, button, modifiers, InputConstants.PRESS);
                if (holdMs <= 0) {
                    dispatchMouseButton(client, button, modifiers, InputConstants.RELEASE);
                }
                return coords;
            }, timeoutMs).thenCompose(coords -> {
                if (holdMs <= 0) {
                    return CompletableFuture.completedFuture(
                            mouseResponse(client, action, coordMode, coords.x(), coords.y(), button, 0)
                    );
                }
                return executor.scheduleOnClientThread(
                        () -> dispatchMouseButton(client, button, modifiers, InputConstants.RELEASE),
                        holdMs,
                        timeoutMs
                ).thenApply(v -> mouseResponse(client, action, coordMode, coords.x(), coords.y(), button, holdMs));
            });
            case "drag" -> performDrag(
                    client, executor, timeoutMs, coordMode,
                    rawX, rawY, rawToX, rawToY, button, modifiers, holdMs, steps
            );
            default -> throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Unknown mouse action '" + action + "'");
        };
    }

    private CompletableFuture<JsonElement> performDrag(
            Minecraft client,
            ClientThreadExecutor executor,
            long timeoutMs,
            String coordMode,
            double rawX,
            double rawY,
            double rawToX,
            double rawToY,
            int button,
            int modifiers,
            int holdMs,
            int steps
    ) {
        long stepDelayMs = holdMs > 0 ? Math.max(1L, holdMs / steps) : 0L;
        CompletableFuture<WindowCoords[]> startFuture = executor.supplyAsync(() -> {
            BeaconRuntime.markAiActivityAndReleaseHostGrab(client);
            WindowCoords start = toWindowCoords(client, coordMode, rawX, rawY);
            WindowCoords end = toWindowCoords(client, coordMode, rawToX, rawToY);
            moveMouse(client, start.x(), start.y());
            dispatchMouseButton(client, button, modifiers, InputConstants.PRESS);
            return new WindowCoords[]{start, end};
        }, timeoutMs);

        return startFuture.thenCompose(pair -> {
            WindowCoords start = pair[0];
            WindowCoords end = pair[1];
            CompletableFuture<Void> chain = CompletableFuture.completedFuture(null);
            for (int step = 1; step <= steps; step++) {
                double t = step / (double) steps;
                double ix = start.x() + (end.x() - start.x()) * t;
                double iy = start.y() + (end.y() - start.y()) * t;
                chain = chain.thenCompose(v -> executor.scheduleOnClientThread(
                        () -> moveMouse(client, ix, iy),
                        stepDelayMs,
                        timeoutMs
                ));
            }
            return chain.thenCompose(v -> executor.runAsync(
                    () -> dispatchMouseButton(client, button, modifiers, InputConstants.RELEASE),
                    timeoutMs
            )).thenApply(v -> {
                JsonObject res = mouseResponse(client, "drag", coordMode, end.x(), end.y(), button, holdMs);
                res.addProperty("startWindowX", start.x());
                res.addProperty("startWindowY", start.y());
                res.addProperty("steps", steps);
                return res;
            });
        });
    }

    public CompletableFuture<JsonElement> handleKeyboard(Minecraft client, RpcContext ctx) {
        String action = ctx.reqString("action").trim().toLowerCase(Locale.ROOT);
        int modifiers = resolveInputModifiers(ctx);
        int holdMs = clampHoldMs(ctx.optInt("holdMs", DEFAULT_HOLD_MS));
        ClientThreadExecutor executor = ctx.clientExecutor();
        long timeoutMs = ctx.timeoutMs();

        if ("release_all".equals(action)) {
            return executor.supplyAsync(() -> {
                releaseAllVirtualKeys(client);
                JsonObject res = new JsonObject();
                res.addProperty("action", "release_all");
                res.add("heldKeys", jsonStringArray(BeaconRuntime.virtualInput().getHeldKeyNames()));
                res.addProperty("windowActive", client.isWindowActive());
                return (JsonElement) res;
            }, timeoutMs);
        }

        if ("type_text".equals(action)) {
            String text = ctx.hasParam("text") ? ctx.optString("text", "") : "";
            boolean submit = ctx.optBoolean("submit", false);
            return executor.supplyAsync(() -> {
                BeaconRuntime.markAiActivityAndReleaseHostGrab(client);
                long handle = client.getWindow().handle();
                try (var ignored = SyntheticInputContext.enter()) {
                    BeaconCompat.get().dispatchTextInput(client.keyboardHandler, handle, text);
                    if (submit) {
                        ResolvedKey enter = resolveKey("ENTER", "name");
                        dispatchKey(client, enter, 0, InputConstants.PRESS, false);
                        dispatchKey(client, enter, 0, InputConstants.RELEASE, false);
                    }
                }
                client.getFramerateLimitTracker().onInputReceived();
                JsonObject res = new JsonObject();
                res.addProperty("action", "type_text");
                res.addProperty("codePoints", text.codePointCount(0, text.length()));
                res.addProperty("submitted", submit);
                res.addProperty("windowActive", client.isWindowActive());
                return (JsonElement) res;
            }, timeoutMs);
        }

        String keyEncoding = ctx.optString("keyEncoding", "name").trim().toLowerCase(Locale.ROOT);
        String keyRaw = readKeyParam(ctx);
        ResolvedKey resolved = resolveKey(keyRaw, keyEncoding);

        return switch (action) {
            case "press" -> executor.supplyAsync(() -> {
                BeaconRuntime.markAiActivityAndReleaseHostGrab(client);
                BeaconRuntime.virtualInput().onKeyPress(resolved.scancode(), resolved.canonicalName());
                dispatchKey(client, resolved, modifiers, InputConstants.PRESS, false);
                return keyboardResponse(client, action, resolved, keyEncoding, 0);
            }, timeoutMs);
            case "release" -> executor.supplyAsync(() -> {
                BeaconRuntime.markAiActivityAndReleaseHostGrab(client);
                BeaconRuntime.virtualInput().onKeyRelease(resolved.scancode());
                dispatchKey(client, resolved, modifiers, InputConstants.RELEASE, false);
                return keyboardResponse(client, action, resolved, keyEncoding, 0);
            }, timeoutMs);
            case "tap" -> executor.supplyAsync(() -> {
                BeaconRuntime.markAiActivityAndReleaseHostGrab(client);
                BeaconRuntime.virtualInput().onKeyPress(resolved.scancode(), resolved.canonicalName());
                dispatchKey(client, resolved, modifiers, InputConstants.PRESS, false);
                if (holdMs <= 0) {
                    BeaconRuntime.virtualInput().onKeyRelease(resolved.scancode());
                    dispatchKey(client, resolved, modifiers, InputConstants.RELEASE, false);
                }
                return null;
            }, timeoutMs).thenCompose(ignored -> {
                if (holdMs <= 0) {
                    return CompletableFuture.completedFuture(keyboardResponse(client, action, resolved, keyEncoding, 0));
                }
                return executor.scheduleOnClientThread(
                        () -> {
                            BeaconRuntime.virtualInput().onKeyRelease(resolved.scancode());
                            dispatchKey(client, resolved, modifiers, InputConstants.RELEASE, false);
                        },
                        holdMs,
                        timeoutMs
                ).thenApply(v -> keyboardResponse(client, action, resolved, keyEncoding, holdMs));
            });
            default -> throw new RpcException(
                    RpcErrorCode.INVALID_PARAMS,
                    "Unknown keyboard action '" + action + "'"
            );
        };
    }

    public static void releaseAllVirtualInputs(Minecraft client) {
        releaseAllVirtualKeys(client);
        releaseAllVirtualMouseButtons(client);
    }

    public static void releaseAllVirtualKeys(Minecraft client) {
        if (client == null || client.getWindow() == null) {
            BeaconRuntime.virtualInput().clearAllInputs();
            return;
        }
        VirtualInputState vi = BeaconRuntime.virtualInput();
        var heldCodes = vi.getHeldKeyCodes();
        var backend = BeaconCompat.get().inputBackend();
        try (var ignored = SyntheticInputContext.enter()) {
            for (int code : heldCodes) {
                vi.onKeyRelease(code);
                String encoding = backend == BeaconCompat.InputBackend.GLFW ? "glfw" : "sdl_scancode";
                try {
                    ResolvedKey rk = resolveKey(String.valueOf(code), encoding, backend);
                    dispatchKey(client, rk, 0, InputConstants.RELEASE, false);
                } catch (Throwable ignoredKey) {
                    KeyEvent ev = BeaconCompat.get().createKeyEvent(code, code, 0, false);
                    BeaconCompat.get().dispatchKeyPress(client.keyboardHandler, client.getWindow().handle(), InputConstants.RELEASE, ev);
                }
            }
        }
    }

    public static void releaseAllVirtualMouseButtons(Minecraft client) {
        if (client == null || client.getWindow() == null) {
            BeaconRuntime.virtualInput().clearAllInputs();
            return;
        }
        VirtualInputState vi = BeaconRuntime.virtualInput();
        var heldButtons = vi.getHeldMouseButtons();
        try (var ignored = SyntheticInputContext.enter()) {
            for (int btn : heldButtons) {
                vi.onMouseButtonUp(btn);
                MouseButtonInfo info = new MouseButtonInfo(toNativeMouseButton(btn), 0);
                BeaconCompat.get().dispatchMouseButton(client.mouseHandler, client.getWindow().handle(), info, InputConstants.RELEASE);
            }
        }
    }

    private static int resolveInputModifiers(RpcContext ctx) {
        int explicit = ctx.optInt("modifiers", 0);
        boolean shift = ctx.optBoolean("shift", false);
        boolean ctrl = ctx.optBoolean("ctrl", false);
        boolean alt = ctx.optBoolean("alt", false);
        boolean superKey = ctx.optBoolean("super", false);
        return BeaconRuntime.virtualInput().resolveModifierMask(
                BeaconCompat.get().inputBackend(),
                explicit,
                shift,
                ctrl,
                alt,
                superKey
        );
    }

    private static void moveMouse(Minecraft client, double windowX, double windowY) {
        Window window = client.getWindow();
        long handle = window.handle();
        MouseHandler mh = client.mouseHandler;
        MouseHandlerAccessor acc = (MouseHandlerAccessor) mh;

        double prevX = acc.beacon$getXpos();
        double prevY = acc.beacon$getYpos();
        double dx = windowX - prevX;
        double dy = windowY - prevY;
        acc.beacon$setIgnoreFirstMove(false);

        try (var ignored = SyntheticInputContext.enter()) {
            BeaconCompat.get().dispatchMouseMove(mh, handle, windowX, windowY, dx, dy);
            mh.handleAccumulatedMovement();
        }
        BeaconRuntime.virtualInput().setVirtualCursor(windowX, windowY);
        client.getFramerateLimitTracker().onInputReceived();
    }

    private static WindowCoords moveMouseRelative(Minecraft client, double dx, double dy) {
        Window window = client.getWindow();
        long handle = window.handle();
        MouseHandler mh = client.mouseHandler;
        MouseHandlerAccessor acc = (MouseHandlerAccessor) mh;
        Screen screen = BeaconCompat.get().getScreen(client);

        if (screen == null && !acc.beacon$isMouseGrabbed()) {
            double midX = window.getScreenWidth() / 2.0;
            double midY = window.getScreenHeight() / 2.0;
            acc.beacon$setMouseGrabbed(true);
            acc.beacon$setXpos(midX);
            acc.beacon$setYpos(midY);
            BeaconRuntime.virtualInput().setVirtualMouseGrabbed(true);
            BeaconRuntime.virtualInput().setVirtualCursor(midX, midY);
        }

        double prevX = acc.beacon$getXpos();
        double prevY = acc.beacon$getYpos();
        double targetX = prevX + dx;
        double targetY = prevY + dy;
        acc.beacon$setIgnoreFirstMove(false);

        try (var ignored = SyntheticInputContext.enter()) {
            BeaconCompat.get().dispatchMouseMove(mh, handle, targetX, targetY, dx, dy);
            mh.handleAccumulatedMovement();
        }

        if (screen == null && acc.beacon$isMouseGrabbed()) {
            // Keep virtual cursor centered in-world so unbounded relative turning never drifts off range.
            double midX = window.getScreenWidth() / 2.0;
            double midY = window.getScreenHeight() / 2.0;
            acc.beacon$setXpos(midX);
            acc.beacon$setYpos(midY);
            targetX = midX;
            targetY = midY;
        }
        BeaconRuntime.virtualInput().setVirtualCursor(targetX, targetY);
        client.getFramerateLimitTracker().onInputReceived();
        return new WindowCoords(targetX, targetY);
    }

    private static void dispatchMouseButton(Minecraft client, int button, int modifiers, int action) {
        long handle = client.getWindow().handle();
        MouseHandler mh = client.mouseHandler;
        MouseHandlerAccessor acc = (MouseHandlerAccessor) mh;
        Screen screen = BeaconCompat.get().getScreen(client);

        if (action == InputConstants.PRESS) {
            BeaconRuntime.virtualInput().onMouseButtonDown(button);
            if (screen == null && !acc.beacon$isMouseGrabbed()) {
                // Logically enter gameplay mouse-capture without grabbing/warping the host OS cursor
                // or imposing vanilla's 10000-tick focus-click missTime penalty.
                double midX = client.getWindow().getScreenWidth() / 2.0;
                double midY = client.getWindow().getScreenHeight() / 2.0;
                acc.beacon$setMouseGrabbed(true);
                acc.beacon$setXpos(midX);
                acc.beacon$setYpos(midY);
                acc.beacon$setIgnoreFirstMove(false);
                BeaconRuntime.virtualInput().setVirtualMouseGrabbed(true);
                BeaconRuntime.virtualInput().setVirtualCursor(midX, midY);
            }
        } else if (action == InputConstants.RELEASE) {
            BeaconRuntime.virtualInput().onMouseButtonUp(button);
        }

        MouseButtonInfo info = new MouseButtonInfo(toNativeMouseButton(button), modifiers);
        try (var ignored = SyntheticInputContext.enter()) {
            BeaconCompat.get().dispatchMouseButton(mh, handle, info, action);
        }
        client.getFramerateLimitTracker().onInputReceived();
    }

    /**
     * Maps Beacon's logical mouse button index (0=left, 1=right, 2=middle) to the running MC version's
     * native button ID (GLFW: 0/1/2 on 26.1-26.2; SDL3: 1/3/2 on 26.3-26.4).
     */
    public static int toNativeMouseButton(int button) {
        return BeaconCompat.get().toNativeMouseButton(button);
    }

    /**
     * Maps Beacon's logical mouse button index (0=left, 1=right, 2=middle) to GLFW mouse button IDs.
     */
    public static int toGlfwMouseButton(int button) {
        if (button < 0 || button > 2) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "button must be between 0 and 2");
        }
        return button;
    }

    /**
     * Maps Beacon's logical mouse button index (0=left, 1=right, 2=middle) to SDL3 mouse button IDs
     * (1=left, 2=middle, 3=right).
     */
    public static int toSdlMouseButton(int button) {
        return switch (button) {
            case 0 -> 1;
            case 1 -> 3;
            case 2 -> 2;
            default -> throw new RpcException(RpcErrorCode.INVALID_PARAMS, "button must be between 0 and 2");
        };
    }

    private static void dispatchKey(
            Minecraft client,
            ResolvedKey resolved,
            int modifiers,
            int action,
            boolean repeat
    ) {
        long handle = client.getWindow().handle();
        KeyEvent event = BeaconCompat.get().createKeyEvent(resolved.scancode(), resolved.keycode(), modifiers, repeat);
        try (var ignored = SyntheticInputContext.enter()) {
            BeaconCompat.get().dispatchKeyPress(client.keyboardHandler, handle, action, event);
        }
    }

    private static WindowCoords resolveOrCurrentCoords(
            Minecraft client,
            String coordMode,
            boolean hasXY,
            double rawX,
            double rawY
    ) {
        if (hasXY) {
            return toWindowCoords(client, coordMode, rawX, rawY);
        }
        MouseHandlerAccessor acc = (MouseHandlerAccessor) client.mouseHandler;
        return new WindowCoords(acc.beacon$getXpos(), acc.beacon$getYpos());
    }

    private static WindowCoords toWindowCoords(Minecraft client, String coordMode, double x, double y) {
        if ("window".equals(coordMode)) {
            return new WindowCoords(x, y);
        }
        Window window = client.getWindow();
        return scaleGuiToWindow(
                x,
                y,
                window.getScreenWidth(),
                window.getScreenHeight(),
                window.getGuiScaledWidth(),
                window.getGuiScaledHeight()
        );
    }

    public static WindowCoords scaleGuiToWindow(
            double guiX,
            double guiY,
            int screenWidth,
            int screenHeight,
            int guiScaledWidth,
            int guiScaledHeight
    ) {
        requireFinite(guiX, "x");
        requireFinite(guiY, "y");
        double scaleX = screenWidth / (double) Math.max(1, guiScaledWidth);
        double scaleY = screenHeight / (double) Math.max(1, guiScaledHeight);
        return new WindowCoords(guiX * scaleX, guiY * scaleY);
    }

    public static double requireFinite(double value, String paramName) {
        if (!Double.isFinite(value)) {
            throw new RpcException(
                    RpcErrorCode.INVALID_PARAMS,
                    "Parameter '" + paramName + "' must be a finite number"
            );
        }
        return value;
    }

    private static String readKeyParam(RpcContext ctx) {
        if (!ctx.hasParam("key")) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Missing required parameter 'key'");
        }
        JsonElement el = ctx.params().get("key");
        if (!el.isJsonPrimitive()) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Parameter 'key' must be a string or integer");
        }
        return el.getAsString();
    }

    public static ResolvedKey resolveKey(String rawKey, String keyEncoding) {
        return resolveKey(rawKey, keyEncoding, BeaconCompat.get().inputBackend());
    }

    public static ResolvedKey resolveKey(String rawKey, String keyEncoding, BeaconCompat.InputBackend backend) {
        if (rawKey == null || rawKey.isBlank()) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Parameter 'key' must not be blank");
        }
        String encoding = keyEncoding != null && !keyEncoding.isBlank()
                ? keyEncoding.trim().toLowerCase(Locale.ROOT)
                : "name";
        String trimmed = rawKey.trim();

        return switch (encoding) {
            case "sdl_scancode" -> {
                int scancode = parseIntStrict(trimmed, "sdl_scancode");
                if (scancode < 0) {
                    throw new RpcException(
                            RpcErrorCode.INVALID_PARAMS,
                            "SDL scancode must be non-negative: " + scancode
                    );
                }
                if (backend == BeaconCompat.InputBackend.GLFW) {
                    Integer glfwCode = SDL_TO_GLFW.get(scancode);
                    if (glfwCode == null) {
                        throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Unsupported SDL scancode for GLFW backend: " + scancode);
                    }
                    yield new ResolvedKey(glfwCode, 0, "sdl:" + scancode);
                }
                yield new ResolvedKey(scancode, sdlScancodeToKeycode(scancode), "sdl:" + scancode);
            }
            case "glfw" -> {
                int glfwCode = parseIntStrict(trimmed, "glfw");
                if (glfwCode < 0) {
                    throw new RpcException(RpcErrorCode.INVALID_PARAMS, "GLFW key code must be non-negative: " + glfwCode);
                }
                if (backend == BeaconCompat.InputBackend.GLFW) {
                    if (!GLFW_TO_SDL.containsKey(glfwCode)) {
                        throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Unsupported GLFW key code: " + glfwCode);
                    }
                    yield new ResolvedKey(glfwCode, 0, "glfw:" + glfwCode);
                }
                Integer scancode = GLFW_TO_SDL.get(glfwCode);
                if (scancode == null) {
                    throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Unsupported GLFW key code: " + glfwCode);
                }
                yield new ResolvedKey(scancode, sdlScancodeToKeycode(scancode), "glfw:" + glfwCode);
            }
            case "name" -> resolveKeyByName(trimmed, backend);
            default -> throw new RpcException(
                    RpcErrorCode.INVALID_PARAMS,
                    "Unsupported keyEncoding '" + keyEncoding + "'; expected name, sdl_scancode, or glfw"
            );
        };
    }

    private static ResolvedKey resolveKeyByName(String trimmed, BeaconCompat.InputBackend backend) {
        String upper = trimmed.toUpperCase(Locale.ROOT);
        if (upper.startsWith("KEY_")) {
            upper = upper.substring(4);
        } else if (upper.startsWith("KEY.KEYBOARD.")) {
            upper = upper.substring("KEY.KEYBOARD.".length());
        }
        String normalizedAlias = upper.replace('.', '_').replace('-', '_');
        Integer scancode = NAME_TO_SDL.get(normalizedAlias);
        if (scancode != null) {
            String canonical = "key.keyboard." + normalizedAlias.toLowerCase(Locale.ROOT);
            if (backend == BeaconCompat.InputBackend.GLFW) {
                Integer glfwCode = SDL_TO_GLFW.get(scancode);
                if (glfwCode != null) {
                    return new ResolvedKey(glfwCode, 0, canonical);
                }
            } else {
                return new ResolvedKey(scancode, sdlScancodeToKeycode(scancode), canonical);
            }
        }

        // Fall back to InputConstants.getKey for full MC translation keys like "key.keyboard.semicolon"
        try {
            InputConstants.Key mcKey = InputConstants.getKey(trimmed.toLowerCase(Locale.ROOT));
            if (mcKey != null && mcKey != InputConstants.UNKNOWN) {
                int code = mcKey.getValue();
                if (backend == BeaconCompat.InputBackend.GLFW) {
                    return new ResolvedKey(code, 0, mcKey.getName());
                }
                return new ResolvedKey(code, sdlScancodeToKeycode(code), mcKey.getName());
            }
        } catch (IllegalArgumentException ignored) {
        }

        throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Unknown key name '" + trimmed + "'");
    }

    private static int parseIntStrict(String raw, String label) {
        try {
            return Integer.parseInt(raw);
        } catch (NumberFormatException ex) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Invalid integer for " + label + ": '" + raw + "'", ex);
        }
    }

    public static int clampHoldMs(int holdMs) {
        if (holdMs < 0) {
            return 0;
        }
        return Math.min(holdMs, MAX_HOLD_MS);
    }

    public static int clampSteps(int steps) {
        if (steps <= 0) {
            return DEFAULT_DRAG_STEPS;
        }
        return Math.min(steps, MAX_DRAG_STEPS);
    }

    private static JsonObject mouseResponse(
            Minecraft client,
            String action,
            String coordMode,
            double windowX,
            double windowY,
            int button,
            int holdMs
    ) {
        BeaconCompat.InputBackend backend = BeaconCompat.get().inputBackend();
        JsonObject res = new JsonObject();
        res.addProperty("action", action);
        res.addProperty("coordMode", coordMode);
        res.addProperty("windowX", windowX);
        res.addProperty("windowY", windowY);
        res.addProperty("button", button);
        res.addProperty("inputBackend", backend.name().toLowerCase(Locale.ROOT));
        res.addProperty("nativeButton", toNativeMouseButton(button));
        if (backend == BeaconCompat.InputBackend.SDL3) {
            res.addProperty("sdlButton", toSdlMouseButton(button));
        }
        res.addProperty("holdMs", holdMs);
        if (client != null) {
            res.addProperty("windowActive", client.isWindowActive());
            boolean grabbed = client.mouseHandler instanceof MouseHandlerAccessor acc && acc.beacon$isMouseGrabbed();
            res.addProperty("mouseGrabbed", grabbed);
            res.addProperty("virtualMouseGrabbed", BeaconRuntime.virtualInput().isVirtualMouseGrabbed());
            res.addProperty("noHostMouseGrabActive", BeaconRuntime.shouldSuppressHostMouseGrab());
            JsonArray buttons = new JsonArray();
            BeaconRuntime.virtualInput().getHeldMouseButtons().forEach(buttons::add);
            res.add("heldMouseButtons", buttons);
            if (client.player != null && BeaconCompat.get().getScreen(client) == null) {
                res.addProperty("yaw", client.player.getYRot());
                res.addProperty("pitch", client.player.getXRot());
            }
        }
        return res;
    }

    private static JsonElement keyboardResponse(
            Minecraft client,
            String action,
            ResolvedKey resolved,
            String keyEncoding,
            int holdMs
    ) {
        JsonObject res = new JsonObject();
        res.addProperty("action", action);
        res.addProperty("key", resolved.canonicalName());
        res.addProperty("scancode", resolved.scancode());
        res.addProperty("keycode", resolved.keycode());
        res.addProperty("keyEncoding", keyEncoding);
        res.addProperty("holdMs", holdMs);
        if (client != null) {
            res.addProperty("windowActive", client.isWindowActive());
            res.addProperty("noHostMouseGrabActive", BeaconRuntime.shouldSuppressHostMouseGrab());
            res.add("heldKeys", jsonStringArray(BeaconRuntime.virtualInput().getHeldKeyNames()));
        }
        return res;
    }

    private static JsonArray jsonStringArray(java.util.List<String> values) {
        JsonArray arr = new JsonArray();
        for (String v : values) {
            arr.add(v);
        }
        return arr;
    }

    // Pure SDL3 <-> GLFW key tables (kept standalone from GL/SDL runtime initialization)
    private static final Map<String, Integer> NAME_TO_SDL = new HashMap<>();
    private static final Map<Integer, Integer> SDL_SCANCODE_TO_KEYCODE = new HashMap<>();
    private static final Map<Integer, Integer> GLFW_TO_SDL = new HashMap<>();
    private static final Map<Integer, Integer> SDL_TO_GLFW = new HashMap<>();

    static {
        // Letters A..Z -> SDL scancodes 4..29, keycodes 'a'..'z' (97..122)
        for (int i = 0; i < 26; i++) {
            char upper = (char) ('A' + i);
            int sc = 4 + i;
            int kc = 'a' + i;
            regKey(String.valueOf(upper), sc, kc);
            regGlfw(65 + i, sc);
        }
        // Digits 1..9 -> 30..38, 0 -> 39
        regKey("0", 39, '0');
        regGlfw(48, 39);
        for (int i = 1; i <= 9; i++) {
            int sc = 29 + i;
            regKey(String.valueOf(i), sc, '0' + i);
            regGlfw(48 + i, sc);
        }
        // Function keys F1..F12 -> 58..69
        for (int i = 1; i <= 12; i++) {
            int sc = 57 + i;
            regKey("F" + i, sc, 1073741881 + i);
            regGlfw(289 + i, sc);
        }
        // Function keys F13..F24 -> 104..115
        for (int i = 13; i <= 24; i++) {
            int sc = 104 + (i - 13);
            regKey("F" + i, sc, 1073741928 + (i - 13));
            regGlfw(302 + (i - 13), sc);
        }

        // Common control / navigation keys
        regKey("RETURN", 40, 13);
        NAME_TO_SDL.put("ENTER", 40);
        regGlfw(257, 40);

        regKey("ESCAPE", 41, 27);
        NAME_TO_SDL.put("ESC", 41);
        regGlfw(256, 41);

        regKey("BACKSPACE", 42, 8);
        regGlfw(259, 42);

        regKey("TAB", 43, 9);
        regGlfw(258, 43);

        regKey("SPACE", 44, 32);
        regGlfw(32, 44);

        regKey("MINUS", 45, '-');
        regGlfw(45, 45);
        regKey("EQUALS", 46, '=');
        regGlfw(61, 46);
        regKey("LBRACKET", 47, '[');
        NAME_TO_SDL.put("LEFT_BRACKET", 47);
        regGlfw(91, 47);
        regKey("RBRACKET", 48, ']');
        NAME_TO_SDL.put("RIGHT_BRACKET", 48);
        regGlfw(93, 48);
        regKey("BACKSLASH", 49, '\\');
        regGlfw(92, 49);
        regKey("SEMICOLON", 51, ';');
        regGlfw(59, 51);
        regKey("APOSTROPHE", 52, '\'');
        regGlfw(39, 52);
        regKey("GRAVE", 53, '`');
        NAME_TO_SDL.put("GRAVE_ACCENT", 53);
        regGlfw(96, 53);
        regKey("COMMA", 54, ',');
        regGlfw(44, 54);
        regKey("PERIOD", 55, '.');
        regGlfw(46, 55);
        regKey("SLASH", 56, '/');
        regGlfw(47, 56);
        regKey("CAPSLOCK", 57, 1073741881);
        NAME_TO_SDL.put("CAPS_LOCK", 57);
        regGlfw(280, 57);

        regKey("PRINTSCREEN", 70, 1073741894);
        NAME_TO_SDL.put("PRINT_SCREEN", 70);
        regGlfw(283, 70);
        regKey("SCROLLLOCK", 71, 1073741895);
        NAME_TO_SDL.put("SCROLL_LOCK", 71);
        regGlfw(281, 71);
        regKey("PAUSE", 72, 1073741896);
        regGlfw(284, 72);
        regKey("INSERT", 73, 1073741897);
        regGlfw(260, 73);
        regKey("HOME", 74, 1073741898);
        regGlfw(268, 74);
        regKey("PAGEUP", 75, 1073741899);
        NAME_TO_SDL.put("PAGE_UP", 75);
        regGlfw(266, 75);
        regKey("DELETE", 76, 127);
        NAME_TO_SDL.put("DEL", 76);
        regGlfw(261, 76);
        regKey("END", 77, 1073741901);
        regGlfw(269, 77);
        regKey("PAGEDOWN", 78, 1073741902);
        NAME_TO_SDL.put("PAGE_DOWN", 78);
        regGlfw(267, 78);
        regKey("RIGHT", 79, 1073741903);
        regGlfw(262, 79);
        regKey("LEFT", 80, 1073741904);
        regGlfw(263, 80);
        regKey("DOWN", 81, 1073741905);
        regGlfw(264, 81);
        regKey("UP", 82, 1073741906);
        regGlfw(265, 82);

        regKey("NUMLOCK", 83, 1073741907);
        NAME_TO_SDL.put("NUM_LOCK", 83);
        regGlfw(282, 83);
        regKey("MULTIPLY", 85, 1073741909);
        regGlfw(332, 85);
        regKey("ADD", 87, 1073741911);
        regGlfw(334, 87);
        regKey("NUMPADENTER", 88, 1073741912);
        NAME_TO_SDL.put("KP_ENTER", 88);
        regGlfw(335, 88);
        regKey("NUMPAD0", 98, 1073741922);
        regGlfw(320, 98);
        for (int i = 1; i <= 9; i++) {
            regKey("NUMPAD" + i, 88 + i, 1073741912 + i);
            regGlfw(320 + i, 88 + i);
        }
        regKey("NUMPADEQUALS", 103, 1073741927);
        regGlfw(336, 103);
        regKey("NUMPADCOMMA", 220, ',');

        regKey("LCONTROL", 224, 1073742048);
        NAME_TO_SDL.put("LEFT_CONTROL", 224);
        NAME_TO_SDL.put("CTRL", 224);
        NAME_TO_SDL.put("CONTROL", 224);
        NAME_TO_SDL.put("LCTRL", 224);
        regGlfw(341, 224);

        regKey("LSHIFT", 225, 1073742049);
        NAME_TO_SDL.put("LEFT_SHIFT", 225);
        NAME_TO_SDL.put("SHIFT", 225);
        regGlfw(340, 225);

        regKey("LALT", 226, 1073742050);
        NAME_TO_SDL.put("LEFT_ALT", 226);
        NAME_TO_SDL.put("ALT", 226);
        regGlfw(342, 226);

        regKey("LGUI", 227, 1073742051);
        NAME_TO_SDL.put("LEFT_SUPER", 227);
        regGlfw(343, 227);

        regKey("RCONTROL", 228, 1073742052);
        NAME_TO_SDL.put("RIGHT_CONTROL", 228);
        NAME_TO_SDL.put("RCTRL", 228);
        regGlfw(345, 228);

        regKey("RSHIFT", 229, 1073742053);
        NAME_TO_SDL.put("RIGHT_SHIFT", 229);
        regGlfw(344, 229);

        regKey("RALT", 230, 1073742054);
        NAME_TO_SDL.put("RIGHT_ALT", 230);
        regGlfw(346, 230);

        regKey("RGUI", 231, 1073742055);
        NAME_TO_SDL.put("RIGHT_SUPER", 231);
        regGlfw(347, 231);
    }

    private static void regKey(String name, int scancode, int keycode) {
        NAME_TO_SDL.put(name, scancode);
        SDL_SCANCODE_TO_KEYCODE.put(scancode, keycode);
    }

    private static void regGlfw(int glfwCode, int sdlScancode) {
        GLFW_TO_SDL.put(glfwCode, sdlScancode);
        SDL_TO_GLFW.putIfAbsent(sdlScancode, glfwCode);
    }

    private static int sdlScancodeToKeycode(int scancode) {
        return SDL_SCANCODE_TO_KEYCODE.getOrDefault(scancode, scancode);
    }
}
