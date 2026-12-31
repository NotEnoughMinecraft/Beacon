/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.mixin.compat;

import com.mojang.blaze3d.platform.Window;
import com.mojang.blaze3d.platform.cursor.CursorType;
import dev.akkariin.beacon.control.BeaconRuntime;
import dev.akkariin.beacon.control.ViewportController;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Protects Beacon's virtual viewport dimensions from OS resize/minimize events and prevents
 * host cursor shape changes on Minecraft 26.1–26.2 (GLFW backend).
 */
@Mixin(Window.class)
public class MixinWindow {

    @Shadow
    private boolean minimized;

    @Inject(method = "onResize", at = @At("HEAD"), cancellable = true)
    private void beacon$onResize(long handle, int width, int height, CallbackInfo ci) {
        ViewportController vp = BeaconRuntime.viewport();
        vp.updateRealWindowSize(width, height);
        if (vp.isActive()) {
            ci.cancel();
        }
    }

    @Inject(method = "onFramebufferResize", at = @At("HEAD"), cancellable = true)
    private void beacon$onFramebufferResize(long handle, int fbWidth, int fbHeight, CallbackInfo ci) {
        ViewportController vp = BeaconRuntime.viewport();
        if (fbWidth <= 0 || fbHeight <= 0) {
            vp.setRealMinimized(true);
            return;
        }
        vp.updateRealFramebufferSize(fbWidth, fbHeight);
        if (vp.isActive()) {
            this.minimized = false;
            ci.cancel();
        }
    }

    @Inject(method = "refreshFramebufferSize", at = @At("HEAD"), cancellable = true)
    private void beacon$refreshFramebufferSize(CallbackInfo ci) {
        ViewportController vp = BeaconRuntime.viewport();
        if (vp.isActive()) {
            ci.cancel();
        }
    }

    @Inject(method = "selectCursor", at = @At("HEAD"), cancellable = true)
    private void beacon$selectCursor(CursorType cursorType, CallbackInfo ci) {
        if (BeaconRuntime.shouldSuppressHostMouseGrab()) {
            ci.cancel();
        }
    }
}
