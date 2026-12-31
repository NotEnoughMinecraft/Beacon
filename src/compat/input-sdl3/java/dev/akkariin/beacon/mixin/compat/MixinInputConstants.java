/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.mixin.compat;

import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.blaze3d.platform.Window;
import dev.akkariin.beacon.control.BeaconRuntime;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Prevents SDL3 host cursor grabbing/warping and isolates {@code isKeyDown} to Beacon's
 * virtual key state on Minecraft 26.3–26.4 while AI control is active.
 */
@Mixin(InputConstants.class)
public class MixinInputConstants {

    @Inject(method = "grabMouse", at = @At("HEAD"), cancellable = true)
    private static void beacon$suppressGrabMouse(Window window, double x, double y, CallbackInfo ci) {
        if (BeaconRuntime.shouldSuppressHostMouseGrab()) {
            ci.cancel();
        }
    }

    @Inject(method = "releaseMouse", at = @At("HEAD"), cancellable = true)
    private static void beacon$suppressReleaseMouse(Window window, double x, double y, CallbackInfo ci) {
        if (BeaconRuntime.shouldSuppressHostMouseGrab()) {
            ci.cancel();
        }
    }

    @Inject(method = "isKeyDown", at = @At("HEAD"), cancellable = true)
    private static void beacon$virtualIsKeyDown(int scancode, CallbackInfoReturnable<Boolean> cir) {
        if (BeaconRuntime.isVirtualInputIsolating()) {
            cir.setReturnValue(BeaconRuntime.isVirtualKeyDown(scancode));
        }
    }
}
