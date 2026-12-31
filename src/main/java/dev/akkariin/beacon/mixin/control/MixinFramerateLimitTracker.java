/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.mixin.control;

import com.mojang.blaze3d.platform.FramerateLimitTracker;
import com.mojang.blaze3d.platform.Window;
import dev.akkariin.beacon.control.BeaconRuntime;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Prevents Minecraft from throttling to 10 FPS when minimized or idle during background AI control,
 * and applies optional {@code backgroundFps} capping when unfocused/iconified.
 */
@Mixin(FramerateLimitTracker.class)
public class MixinFramerateLimitTracker {

    @Shadow
    @Final
    private Minecraft minecraft;

    @Inject(method = "getThrottleReason", at = @At("RETURN"), cancellable = true)
    private void beacon$preventBackgroundThrottle(
            CallbackInfoReturnable<FramerateLimitTracker.FramerateThrottleReason> cir
    ) {
        if (!BeaconRuntime.shouldRunInBackground()) {
            return;
        }
        FramerateLimitTracker.FramerateThrottleReason reason = cir.getReturnValue();
        if (reason == FramerateLimitTracker.FramerateThrottleReason.WINDOW_ICONIFIED
                || reason == FramerateLimitTracker.FramerateThrottleReason.SHORT_AFK
                || reason == FramerateLimitTracker.FramerateThrottleReason.LONG_AFK) {
            cir.setReturnValue(FramerateLimitTracker.FramerateThrottleReason.NONE);
        }
    }

    @Inject(method = "getFramerateLimit", at = @At("HEAD"), cancellable = true)
    private void beacon$applyBackgroundFpsOverride(CallbackInfoReturnable<Integer> cir) {
        if (!BeaconRuntime.shouldRunInBackground()) {
            return;
        }
        Integer bgFps = BeaconRuntime.getBackgroundFpsOverride();
        if (bgFps == null || bgFps <= 0 || this.minecraft == null) {
            return;
        }
        Window window = this.minecraft.getWindow();
        if (window != null && (!window.isFocused() || window.isIconified())) {
            cir.setReturnValue(bgFps);
        }
    }
}
