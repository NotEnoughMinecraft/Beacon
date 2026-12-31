/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.control;

import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import dev.akkariin.beacon.ipc.RpcErrorCode;
import dev.akkariin.beacon.ipc.RpcException;

/**
 * Holds Beacon's browser-like virtual viewport override state.
 *
 * <p>When active, Minecraft renders its {@code mainRenderTarget}, HUD, and {@code Screen}s at
 * {@code (virtualWidth, virtualHeight)} independently from the physical OS window dimensions,
 * allowing resizing even while minimized or larger than a virtual Xvfb display.</p>
 */
public final class ViewportController {

    public static final int MIN_WIDTH = 320;
    public static final int MAX_WIDTH = 3840;
    public static final int MIN_HEIGHT = 240;
    public static final int MAX_HEIGHT = 2160;
    public static final int MIN_GUI_SCALE = 0;
    public static final int MAX_GUI_SCALE = 8;

    public record Dimensions(int width, int height) {
    }

    public record Snapshot(
            boolean virtualActive,
            String mode,
            int width,
            int height,
            int framebufferWidth,
            int framebufferHeight,
            int guiScaledWidth,
            int guiScaledHeight,
            int guiScale,
            Integer guiScaleOverride,
            int realWindowWidth,
            int realWindowHeight,
            int realFramebufferWidth,
            int realFramebufferHeight,
            boolean minimized,
            boolean focused
    ) {
        public JsonObject toJson() {
            JsonObject obj = new JsonObject();
            obj.addProperty("virtualActive", virtualActive);
            obj.addProperty("mode", mode);
            obj.addProperty("width", width);
            obj.addProperty("height", height);
            obj.addProperty("framebufferWidth", framebufferWidth);
            obj.addProperty("framebufferHeight", framebufferHeight);
            obj.addProperty("guiScaledWidth", guiScaledWidth);
            obj.addProperty("guiScaledHeight", guiScaledHeight);
            obj.addProperty("guiScale", guiScale);
            if (guiScaleOverride != null) {
                obj.addProperty("guiScaleOverride", guiScaleOverride);
            } else {
                obj.add("guiScaleOverride", JsonNull.INSTANCE);
            }
            obj.addProperty("realWindowWidth", realWindowWidth);
            obj.addProperty("realWindowHeight", realWindowHeight);
            obj.addProperty("realFramebufferWidth", realFramebufferWidth);
            obj.addProperty("realFramebufferHeight", realFramebufferHeight);
            obj.addProperty("minimized", minimized);
            obj.addProperty("focused", focused);
            return obj;
        }
    }

    private final Object lock = new Object();
    private boolean active = false;
    private int virtualWidth = 0;
    private int virtualHeight = 0;
    private Integer guiScaleOverride = null;

    private int realWindowWidth = 0;
    private int realWindowHeight = 0;
    private int realFramebufferWidth = 0;
    private int realFramebufferHeight = 0;
    private boolean realSizeCaptured = false;
    private boolean realFramebufferCaptured = false;
    private boolean realMinimized = false;

    public static Dimensions validateDimensions(int width, int height) {
        if (width < MIN_WIDTH || width > MAX_WIDTH) {
            throw new RpcException(
                    RpcErrorCode.INVALID_PARAMS,
                    "Viewport width must be between " + MIN_WIDTH + " and " + MAX_WIDTH + " (got " + width + ")"
            );
        }
        if (height < MIN_HEIGHT || height > MAX_HEIGHT) {
            throw new RpcException(
                    RpcErrorCode.INVALID_PARAMS,
                    "Viewport height must be between " + MIN_HEIGHT + " and " + MAX_HEIGHT + " (got " + height + ")"
            );
        }
        return new Dimensions(width, height);
    }

    public static int validateGuiScale(int guiScale) {
        if (guiScale < MIN_GUI_SCALE || guiScale > MAX_GUI_SCALE) {
            throw new RpcException(
                    RpcErrorCode.INVALID_PARAMS,
                    "guiScale must be between " + MIN_GUI_SCALE + " (auto) and " + MAX_GUI_SCALE + " (got " + guiScale + ")"
            );
        }
        return guiScale;
    }

    public void setVirtualViewport(int width, int height, Integer guiScale) {
        validateDimensions(width, height);
        if (guiScale != null) {
            validateGuiScale(guiScale);
        }
        synchronized (lock) {
            this.active = true;
            this.virtualWidth = width;
            this.virtualHeight = height;
            if (guiScale != null) {
                this.guiScaleOverride = guiScale;
            }
        }
    }

    public void setGuiScaleOverride(Integer guiScale) {
        if (guiScale != null) {
            validateGuiScale(guiScale);
        }
        synchronized (lock) {
            this.guiScaleOverride = guiScale;
        }
    }

    public void reset() {
        synchronized (lock) {
            this.active = false;
            this.virtualWidth = 0;
            this.virtualHeight = 0;
            this.guiScaleOverride = null;
        }
    }

    public void captureRealWindowSizeIfUnset(int width, int height) {
        if (width <= 0 || height <= 0) {
            return;
        }
        synchronized (lock) {
            if (!realSizeCaptured) {
                this.realWindowWidth = width;
                this.realWindowHeight = height;
                this.realSizeCaptured = true;
            }
        }
    }

    public void captureRealFramebufferSizeIfUnset(int fbWidth, int fbHeight) {
        if (fbWidth <= 0 || fbHeight <= 0) {
            return;
        }
        synchronized (lock) {
            if (!realFramebufferCaptured) {
                this.realFramebufferWidth = fbWidth;
                this.realFramebufferHeight = fbHeight;
                this.realFramebufferCaptured = true;
            }
        }
    }

    public void updateRealWindowSize(int width, int height) {
        if (width <= 0 || height <= 0) {
            return;
        }
        synchronized (lock) {
            this.realWindowWidth = width;
            this.realWindowHeight = height;
            this.realSizeCaptured = true;
        }
    }

    public void updateRealFramebufferSize(int fbWidth, int fbHeight) {
        if (fbWidth <= 0 || fbHeight <= 0) {
            return;
        }
        synchronized (lock) {
            this.realFramebufferWidth = fbWidth;
            this.realFramebufferHeight = fbHeight;
            this.realFramebufferCaptured = true;
            this.realMinimized = false;
        }
    }

    public void setRealMinimized(boolean minimized) {
        synchronized (lock) {
            this.realMinimized = minimized;
        }
    }

    public boolean isActive() {
        synchronized (lock) {
            return active;
        }
    }

    public int getVirtualWidth() {
        synchronized (lock) {
            return virtualWidth;
        }
    }

    public int getVirtualHeight() {
        synchronized (lock) {
            return virtualHeight;
        }
    }

    public Integer getGuiScaleOverride() {
        synchronized (lock) {
            return guiScaleOverride;
        }
    }

    public boolean hasRealWindowSize() {
        synchronized (lock) {
            return realSizeCaptured && realWindowWidth > 0 && realWindowHeight > 0;
        }
    }

    public boolean hasRealFramebufferSize() {
        synchronized (lock) {
            return realFramebufferCaptured && realFramebufferWidth > 0 && realFramebufferHeight > 0;
        }
    }

    public int getRealWindowWidth(int fallback) {
        synchronized (lock) {
            return realSizeCaptured && realWindowWidth > 0 ? realWindowWidth : fallback;
        }
    }

    public int getRealWindowHeight(int fallback) {
        synchronized (lock) {
            return realSizeCaptured && realWindowHeight > 0 ? realWindowHeight : fallback;
        }
    }

    public int getRealFramebufferWidth(int fallback) {
        synchronized (lock) {
            return realFramebufferCaptured && realFramebufferWidth > 0 ? realFramebufferWidth : fallback;
        }
    }

    public int getRealFramebufferHeight(int fallback) {
        synchronized (lock) {
            return realFramebufferCaptured && realFramebufferHeight > 0 ? realFramebufferHeight : fallback;
        }
    }

    public boolean isRealMinimized() {
        synchronized (lock) {
            return realMinimized;
        }
    }
}
