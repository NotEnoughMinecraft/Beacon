/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.mixin.compat;

import com.mojang.blaze3d.platform.Window;
import com.mojang.blaze3d.platform.cursor.CursorType;
import dev.akkariin.beacon.control.BeaconRuntime;
import dev.akkariin.beacon.control.ViewportController;
import org.lwjgl.sdl.SDLVideo;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Protects Beacon's virtual viewport dimensions from OS resize/minimize events and prevents
 * host cursor grab/shape changes on Minecraft 26.3–26.4 (SDL3 backend).
 */
@Mixin(Window.class)
public class MixinWindow {

    @Shadow
    @Final
    private long handle;

    @Inject(method = "onResize", at = @At("HEAD"), cancellable = true)
    private void beacon$onResize(int width, int height, CallbackInfo ci) {
        ViewportController vp = BeaconRuntime.viewport();
        vp.updateRealWindowSize(width, height);
        if (vp.isActive()) {
            ci.cancel();
        }
    }

    @Inject(method = "onFramebufferResize", at = @At("HEAD"), cancellable = true)
    private void beacon$onFramebufferResize(int fbWidth, int fbHeight, CallbackInfo ci) {
        ViewportController vp = BeaconRuntime.viewport();
        if (fbWidth > 0 && fbHeight > 0) {
            vp.updateRealFramebufferSize(fbWidth, fbHeight);
        }
        if (vp.isActive()) {
            ci.cancel();
        }
    }

    @Inject(method = "refreshFramebufferSize", at = @At("HEAD"), cancellable = true)
    private void beacon$refreshFramebufferSize(CallbackInfo ci) {
        ViewportController vp = BeaconRuntime.viewport();
        if (vp.isActive()) {
            Window self = (Window) (Object) this;
            Window.FramebufferSize real = self.queryFramebufferSize();
            vp.updateRealFramebufferSize(real.width(), real.height());
            ci.cancel();
        }
    }

    @Inject(method = "updateWindowMouseGrab", at = @At("HEAD"), cancellable = true)
    private void beacon$updateWindowMouseGrab(CallbackInfo ci) {
        if (BeaconRuntime.shouldSuppressHostMouseGrab()) {
            if (this.handle != 0L) {
                SDLVideo.SDL_SetWindowMouseGrab(this.handle, false);
            }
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
