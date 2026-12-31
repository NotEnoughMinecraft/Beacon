/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.service.ui;

import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.mojang.blaze3d.platform.Window;
import dev.akkariin.beacon.client.BeaconClient;
import dev.akkariin.beacon.compat.BeaconCompat;
import dev.akkariin.beacon.config.BeaconConfig;
import dev.akkariin.beacon.control.BeaconRuntime;
import dev.akkariin.beacon.control.ViewportController;
import dev.akkariin.beacon.control.VirtualInputState;
import dev.akkariin.beacon.ipc.RpcContext;
import dev.akkariin.beacon.ipc.RpcErrorCode;
import dev.akkariin.beacon.ipc.RpcException;
import dev.akkariin.beacon.mixin.control.WindowAccessor;
import dev.akkariin.beacon.mixin.render.MouseHandlerAccessor;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;

import java.util.Locale;

/**
 * Browser-like virtual viewport resizing and autonomous runtime mode control service.
 *
 * <p>Handles {@code beacon/viewport/get}, {@code beacon/viewport/set}, {@code beacon/viewport/reset},
 * {@code beacon/runtime/get}, and {@code beacon/runtime/set}.</p>
 */
public final class ViewportService {

    public JsonObject getViewport(Minecraft client) {
        return buildViewportJson(client);
    }

    public JsonObject setViewport(Minecraft client, RpcContext ctx) {
        String mode = ctx.optString("mode", "virtual").trim().toLowerCase(Locale.ROOT);
        if (!"virtual".equals(mode) && !"window".equals(mode)) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "mode must be 'virtual' or 'window'");
        }
        int width = ctx.reqInt("width");
        int height = ctx.reqInt("height");
        ViewportController.validateDimensions(width, height);
        Integer guiScale = ctx.hasParam("guiScale") && !ctx.params().get("guiScale").isJsonNull()
                ? ViewportController.validateGuiScale(ctx.reqInt("guiScale"))
                : null;

        Window window = requireWindow(client);
        BeaconRuntime.markAiActivityAndReleaseHostGrab(client);
        ViewportController vp = BeaconRuntime.viewport();
        WindowAccessor wAcc = (WindowAccessor) (Object) window;

        if (!vp.isActive()) {
            captureRealSizes(window, wAcc, vp);
        }

        if ("virtual".equals(mode)) {
            vp.setVirtualViewport(width, height, guiScale);
            wAcc.beacon$setWindowWidth(width);
            wAcc.beacon$setWindowHeight(height);
            wAcc.beacon$setFramebufferWidth(width);
            wAcc.beacon$setFramebufferHeight(height);
            client.resizeGui();
            BeaconCompat.get().resizeGameRenderer(client, width, height);
            recenterVirtualCursorIfOutOfBounds(client, width, height);
        } else {
            vp.reset();
            if (guiScale != null) {
                vp.setGuiScaleOverride(guiScale);
            }
            window.setWindowed(width, height);
            int[] realWin = BeaconCompat.get().queryRealWindowSize(window);
            int[] realFb = BeaconCompat.get().queryRealFramebufferSize(window);
            if (realWin[0] > 0 && realWin[1] > 0) {
                vp.updateRealWindowSize(realWin[0], realWin[1]);
                wAcc.beacon$setWindowWidth(realWin[0]);
                wAcc.beacon$setWindowHeight(realWin[1]);
            }
            if (realFb[0] > 0 && realFb[1] > 0) {
                vp.updateRealFramebufferSize(realFb[0], realFb[1]);
                wAcc.beacon$setFramebufferWidth(realFb[0]);
                wAcc.beacon$setFramebufferHeight(realFb[1]);
                client.resizeGui();
                BeaconCompat.get().resizeGameRenderer(client, realFb[0], realFb[1]);
            }
        }

        JsonObject res = buildViewportJson(client);
        res.addProperty("requestedMode", mode);
        res.addProperty("requestedWidth", width);
        res.addProperty("requestedHeight", height);
        return res;
    }

    public JsonObject resetViewport(Minecraft client) {
        Window window = requireWindow(client);
        BeaconRuntime.markAiActivityAndReleaseHostGrab(client);
        ViewportController vp = BeaconRuntime.viewport();
        WindowAccessor wAcc = (WindowAccessor) (Object) window;

        vp.reset();

        int[] liveWin = BeaconCompat.get().queryRealWindowSize(window);
        int[] liveFb = BeaconCompat.get().queryRealFramebufferSize(window);
        int targetW = liveWin[0] > 0 ? liveWin[0] : vp.getRealWindowWidth(wAcc.beacon$getWindowWidth());
        int targetH = liveWin[1] > 0 ? liveWin[1] : vp.getRealWindowHeight(wAcc.beacon$getWindowHeight());
        int targetFbW = liveFb[0] > 0 ? liveFb[0] : vp.getRealFramebufferWidth(wAcc.beacon$getFramebufferWidth());
        int targetFbH = liveFb[1] > 0 ? liveFb[1] : vp.getRealFramebufferHeight(wAcc.beacon$getFramebufferHeight());

        if (targetW > 0 && targetH > 0) {
            vp.updateRealWindowSize(targetW, targetH);
            wAcc.beacon$setWindowWidth(targetW);
            wAcc.beacon$setWindowHeight(targetH);
        }
        if (targetFbW > 0 && targetFbH > 0) {
            vp.updateRealFramebufferSize(targetFbW, targetFbH);
            wAcc.beacon$setFramebufferWidth(targetFbW);
            wAcc.beacon$setFramebufferHeight(targetFbH);
            client.resizeGui();
            BeaconCompat.get().resizeGameRenderer(client, targetFbW, targetFbH);
        }
        return buildViewportJson(client);
    }

    public JsonObject getRuntime(Minecraft client) {
        return buildRuntimeJson(client);
    }

    public JsonObject setRuntime(Minecraft client, RpcContext ctx) {
        VirtualInputState vi = BeaconRuntime.virtualInput();

        if (ctx.hasParam("noHostMouseGrab")) {
            vi.setExplicitNoHostMouseGrab(readOptionalBooleanOrNull(ctx, "noHostMouseGrab"));
        }
        if (ctx.hasParam("runInBackground")) {
            vi.setExplicitRunInBackground(readOptionalBooleanOrNull(ctx, "runInBackground"));
        }
        if (ctx.hasParam("backgroundFps")) {
            JsonElement el = ctx.params().get("backgroundFps");
            if (el == null || el.isJsonNull()) {
                vi.setBackgroundFpsOverride(null);
            } else if (el.isJsonPrimitive() && el.getAsJsonPrimitive().isNumber()) {
                int fps = el.getAsInt();
                if (fps != 0 && (fps < 10 || fps > 260)) {
                    throw new RpcException(RpcErrorCode.INVALID_PARAMS, "backgroundFps must be 0 (follow maxFps) or between 10 and 260");
                }
                vi.setBackgroundFpsOverride(fps == 0 ? null : fps);
            } else {
                throw new RpcException(RpcErrorCode.INVALID_PARAMS, "backgroundFps must be an integer or null");
            }
        }
        if (ctx.optBoolean("releaseAllInputs", false)) {
            InputService.releaseAllVirtualInputs(client);
        }
        if (ctx.optBoolean("releaseHostGrabNow", false) || BeaconRuntime.shouldSuppressHostMouseGrab()) {
            BeaconRuntime.ensureHostMouseReleased(client);
        }
        vi.recordAiActivity();
        return buildRuntimeJson(client);
    }

    public static ViewportController.Snapshot buildViewportSnapshot(Minecraft client) {
        ViewportController vp = BeaconRuntime.viewport();
        Window window = client != null ? client.getWindow() : null;
        if (window == null) {
            return new ViewportController.Snapshot(
                    vp.isActive(),
                    vp.isActive() ? "virtual" : "window",
                    vp.getVirtualWidth(),
                    vp.getVirtualHeight(),
                    vp.getVirtualWidth(),
                    vp.getVirtualHeight(),
                    0,
                    0,
                    1,
                    vp.getGuiScaleOverride(),
                    vp.getRealWindowWidth(0),
                    vp.getRealWindowHeight(0),
                    vp.getRealFramebufferWidth(0),
                    vp.getRealFramebufferHeight(0),
                    false,
                    false
            );
        }

        WindowAccessor wAcc = (WindowAccessor) (Object) window;
        if (!vp.isActive()) {
            vp.captureRealWindowSizeIfUnset(wAcc.beacon$getWindowWidth(), wAcc.beacon$getWindowHeight());
            vp.captureRealFramebufferSizeIfUnset(wAcc.beacon$getFramebufferWidth(), wAcc.beacon$getFramebufferHeight());
        }

        return new ViewportController.Snapshot(
                vp.isActive(),
                vp.isActive() ? "virtual" : "window",
                window.getScreenWidth(),
                window.getScreenHeight(),
                window.getWidth(),
                window.getHeight(),
                window.getGuiScaledWidth(),
                window.getGuiScaledHeight(),
                window.getGuiScale(),
                vp.getGuiScaleOverride(),
                vp.getRealWindowWidth(wAcc.beacon$getWindowWidth()),
                vp.getRealWindowHeight(wAcc.beacon$getWindowHeight()),
                vp.getRealFramebufferWidth(wAcc.beacon$getFramebufferWidth()),
                vp.getRealFramebufferHeight(wAcc.beacon$getFramebufferHeight()),
                BeaconCompat.get().isWindowMinimized(window),
                window.isFocused()
        );
    }

    public static JsonObject buildViewportJson(Minecraft client) {
        JsonObject res = buildViewportSnapshot(client).toJson();
        if (client != null) {
            Screen screen = BeaconCompat.get().getScreen(client);
            if (screen != null) {
                res.addProperty("screenClass", screen.getClass().getName());
            } else {
                res.add("screenClass", JsonNull.INSTANCE);
            }
            boolean mouseGrabbed = client.mouseHandler instanceof MouseHandlerAccessor acc && acc.beacon$isMouseGrabbed();
            res.addProperty("mouseGrabbed", mouseGrabbed);
        }
        res.addProperty("noHostMouseGrabActive", BeaconRuntime.shouldSuppressHostMouseGrab());
        res.addProperty("runInBackgroundActive", BeaconRuntime.shouldRunInBackground());
        return res;
    }

    public static JsonObject buildRuntimeJson(Minecraft client) {
        BeaconConfig cfg = BeaconClient.isInitialized() ? BeaconClient.getInstance().getConfig() : null;
        var safety = BeaconClient.isInitialized() ? BeaconClient.getInstance().getSafetyController() : null;
        JsonObject res = BeaconRuntime.virtualInput().snapshot(cfg, safety).toJson();
        res.add("viewport", buildViewportSnapshot(client).toJson());
        if (cfg != null) {
            JsonObject defaults = new JsonObject();
            defaults.addProperty("noHostMouseGrab", cfg.isNoHostMouseGrab());
            defaults.addProperty("runInBackground", cfg.isRunInBackground());
            defaults.addProperty("backgroundFps", cfg.getBackgroundFps());
            res.add("configDefaults", defaults);
        }
        if (client != null && client.getWindow() != null) {
            res.addProperty("windowFocused", client.getWindow().isFocused());
            res.addProperty("windowMinimized", BeaconCompat.get().isWindowMinimized(client.getWindow()));
            boolean mouseGrabbed = client.mouseHandler instanceof MouseHandlerAccessor acc && acc.beacon$isMouseGrabbed();
            res.addProperty("mouseGrabbed", mouseGrabbed);
        }
        return res;
    }

    private static void captureRealSizes(Window window, WindowAccessor wAcc, ViewportController vp) {
        int[] realWin = BeaconCompat.get().queryRealWindowSize(window);
        int[] realFb = BeaconCompat.get().queryRealFramebufferSize(window);
        if (realWin[0] > 0 && realWin[1] > 0) {
            vp.updateRealWindowSize(realWin[0], realWin[1]);
        } else {
            vp.captureRealWindowSizeIfUnset(wAcc.beacon$getWindowWidth(), wAcc.beacon$getWindowHeight());
        }
        if (realFb[0] > 0 && realFb[1] > 0) {
            vp.updateRealFramebufferSize(realFb[0], realFb[1]);
        } else {
            vp.captureRealFramebufferSizeIfUnset(wAcc.beacon$getFramebufferWidth(), wAcc.beacon$getFramebufferHeight());
        }
    }

    private static void recenterVirtualCursorIfOutOfBounds(Minecraft client, int width, int height) {
        if (client.mouseHandler instanceof MouseHandlerAccessor acc) {
            double cx = acc.beacon$getXpos();
            double cy = acc.beacon$getYpos();
            if (!Double.isFinite(cx) || !Double.isFinite(cy) || cx < 0 || cx >= width || cy < 0 || cy >= height) {
                double midX = width / 2.0;
                double midY = height / 2.0;
                acc.beacon$setXpos(midX);
                acc.beacon$setYpos(midY);
                BeaconRuntime.virtualInput().setVirtualCursor(midX, midY);
            }
        }
    }

    private static Window requireWindow(Minecraft client) {
        if (client == null || client.getWindow() == null) {
            throw new RpcException(RpcErrorCode.EXECUTION_ERROR, "Minecraft Window is not initialized");
        }
        return client.getWindow();
    }

    private static Boolean readOptionalBooleanOrNull(RpcContext ctx, String key) {
        JsonElement el = ctx.params().get(key);
        if (el == null || el.isJsonNull()) {
            return null;
        }
        if (el.isJsonPrimitive() && el.getAsJsonPrimitive().isBoolean()) {
            return el.getAsBoolean();
        }
        throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Parameter '" + key + "' must be a boolean or null");
    }
}
