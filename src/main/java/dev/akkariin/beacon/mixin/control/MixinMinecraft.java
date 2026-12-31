/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.mixin.control;

import com.mojang.blaze3d.platform.Window;
import dev.akkariin.beacon.compat.BeaconCompat;
import dev.akkariin.beacon.control.BeaconRuntime;
import dev.akkariin.beacon.mixin.render.MouseHandlerAccessor;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Keeps Minecraft running when unfocused/minimized during AI control, applies virtual viewport
 * GUI scale overrides without polling the host OS cursor, and isolates modifier-key queries.
 */
@Mixin(Minecraft.class)
public class MixinMinecraft {

    @Inject(method = "pauseIfInactive", at = @At("HEAD"), cancellable = true)
    private void beacon$pauseIfInactive(CallbackInfo ci) {
        if (BeaconRuntime.shouldRunInBackground()) {
            ci.cancel();
        }
    }

    @Inject(method = "resizeGui", at = @At("HEAD"), cancellable = true)
    private void beacon$resizeGui(CallbackInfo ci) {
        Integer guiScaleOverride = BeaconRuntime.getGuiScaleOverride();
        boolean suppressHost = BeaconRuntime.shouldSuppressHostMouseGrab();
        if (guiScaleOverride == null && !suppressHost) {
            return;
        }
        Minecraft self = (Minecraft) (Object) this;
        Window window = self.getWindow();
        if (window == null || self.options == null) {
            return;
        }
        int requestedScale = guiScaleOverride != null ? guiScaleOverride : self.options.guiScale().get();
        int calculated = window.calculateScale(requestedScale, self.isEnforceUnicode());
        window.setGuiScale(calculated);
        Screen screen = BeaconCompat.get().getScreen(self);
        if (screen != null) {
            screen.resize(window.getGuiScaledWidth(), window.getGuiScaledHeight());
        }
        if (self.mouseHandler instanceof MouseHandlerAccessor acc) {
            acc.beacon$setIgnoreFirstMove(false);
        }
        ci.cancel();
    }

    @Inject(method = "hasShiftDown", at = @At("HEAD"), cancellable = true)
    private void beacon$hasShiftDown(CallbackInfoReturnable<Boolean> cir) {
        if (BeaconRuntime.isVirtualInputIsolating()) {
            cir.setReturnValue(BeaconRuntime.hasShiftDown());
        }
    }

    @Inject(method = "hasControlDown", at = @At("HEAD"), cancellable = true)
    private void beacon$hasControlDown(CallbackInfoReturnable<Boolean> cir) {
        if (BeaconRuntime.isVirtualInputIsolating()) {
            cir.setReturnValue(BeaconRuntime.hasControlDown());
        }
    }

    @Inject(method = "hasAltDown", at = @At("HEAD"), cancellable = true)
    private void beacon$hasAltDown(CallbackInfoReturnable<Boolean> cir) {
        if (BeaconRuntime.isVirtualInputIsolating()) {
            cir.setReturnValue(BeaconRuntime.hasAltDown());
        }
    }
}
