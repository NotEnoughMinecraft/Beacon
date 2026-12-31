/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.mixin.compat;

import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.blaze3d.platform.Window;
import dev.akkariin.beacon.client.BeaconClient;
import dev.akkariin.beacon.compat.BeaconCompat;
import dev.akkariin.beacon.control.BeaconRuntime;
import dev.akkariin.beacon.safety.SafetyController;
import dev.akkariin.beacon.safety.SyntheticInputContext;
import dev.akkariin.beacon.service.ui.BeaconKeyMappings;
import net.minecraft.client.Minecraft;
import net.minecraft.client.MouseHandler;
import net.minecraft.client.input.MouseButtonInfo;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Intercepts local SDL3 mouse events on Minecraft 26.3-26.4 (5-arg {@code onMove}).
 */
@Mixin(value = MouseHandler.class, priority = 50)
public class MixinMouse {

    @Shadow
    @Final
    private Minecraft minecraft;

    @Shadow
    private boolean mouseGrabbed;

    @Shadow
    private double xpos;

    @Shadow
    private double ypos;

    @Shadow
    private boolean ignoreFirstMove;

    @Unique
    private static SafetyController beacon$safety() {
        if (!BeaconClient.isInitialized()) {
            return null;
        }
        return BeaconClient.getInstance().getSafetyController();
    }

    @Inject(method = "onButton", at = @At("HEAD"), cancellable = true)
    private void beacon$onButton(long handle, MouseButtonInfo info, int action, CallbackInfo ci) {
        if (SyntheticInputContext.isSynthetic()) {
            return;
        }
        SafetyController safety = beacon$safety();
        if (safety == null) {
            return;
        }
        if (BeaconKeyMappings.matchesAbortMouse(info)) {
            if (action == InputConstants.PRESS) {
                safety.triggerAbort("hotkey");
            }
            ci.cancel();
            return;
        }
        if (safety.isInputBlocked()) {
            ci.cancel();
            return;
        }
        if (action == InputConstants.PRESS
                && BeaconCompat.get().getScreen(this.minecraft) == null
                && !BeaconRuntime.shouldSuppressHostMouseGrab()) {
            boolean consumed = BeaconRuntime.virtualInput().consumeHostMouseGrabReleasedForAi();
            Window window = this.minecraft.getWindow();
            boolean desynced = this.mouseGrabbed
                    && window != null
                    && window.handle() != 0L
                    && !BeaconCompat.get().isHostMouseGrabbed(window);
            if (consumed || desynced) {
                this.mouseGrabbed = false;
                BeaconRuntime.virtualInput().setVirtualMouseGrabbed(false);
            }
        }
    }

    @Inject(method = "onScroll", at = @At("HEAD"), cancellable = true)
    private void beacon$onScroll(long handle, double horizontal, double vertical, CallbackInfo ci) {
        if (SyntheticInputContext.isSynthetic()) {
            return;
        }
        SafetyController safety = beacon$safety();
        if (safety != null && safety.isInputBlocked()) {
            ci.cancel();
        }
    }

    @Inject(method = "onMove", at = @At("HEAD"), cancellable = true)
    private void beacon$onMove(long handle, double xpos, double ypos, double dx, double dy, CallbackInfo ci) {
        if (SyntheticInputContext.isSynthetic()) {
            return;
        }
        SafetyController safety = beacon$safety();
        if (safety != null && safety.isInputBlocked()) {
            ci.cancel();
        }
    }

    @Redirect(
            method = "onMove",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/client/Minecraft;isWindowActive()Z")
    )
    private boolean beacon$onMoveIsWindowActive(Minecraft mc) {
        return mc.isWindowActive() || SyntheticInputContext.isSynthetic();
    }

    @Redirect(
            method = "handleAccumulatedMovement",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/client/Minecraft;isWindowActive()Z")
    )
    private boolean beacon$handleMoveIsWindowActive(Minecraft mc) {
        return mc.isWindowActive()
                || SyntheticInputContext.isSynthetic()
                || BeaconRuntime.shouldSuppressHostMouseGrab();
    }

    @Inject(method = "grabMouse", at = @At("HEAD"), cancellable = true)
    private void beacon$virtualGrabMouse(CallbackInfo ci) {
        if (!BeaconRuntime.shouldSuppressHostMouseGrab() && !SyntheticInputContext.isSynthetic()) {
            return;
        }
        if (!this.mouseGrabbed) {
            Window window = this.minecraft.getWindow();
            this.mouseGrabbed = true;
            this.xpos = window != null ? window.getScreenWidth() / 2.0 : 0.0;
            this.ypos = window != null ? window.getScreenHeight() / 2.0 : 0.0;
            this.ignoreFirstMove = false;
            BeaconRuntime.virtualInput().setVirtualMouseGrabbed(true);
            BeaconRuntime.virtualInput().markHostMouseGrabReleasedForAi();
            BeaconCompat.get().setScreen(this.minecraft, null);
        }
        ci.cancel();
    }

    @Inject(method = "releaseMouse", at = @At("HEAD"), cancellable = true)
    private void beacon$virtualReleaseMouse(CallbackInfo ci) {
        if (!BeaconRuntime.shouldSuppressHostMouseGrab() && !SyntheticInputContext.isSynthetic()) {
            return;
        }
        if (this.mouseGrabbed) {
            Window window = this.minecraft.getWindow();
            this.mouseGrabbed = false;
            this.xpos = window != null ? window.getScreenWidth() / 2.0 : 0.0;
            this.ypos = window != null ? window.getScreenHeight() / 2.0 : 0.0;
            BeaconRuntime.virtualInput().setVirtualMouseGrabbed(false);
        }
        ci.cancel();
    }
}
