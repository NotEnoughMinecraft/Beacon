/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.mixin.control;

import dev.akkariin.beacon.control.BeaconRuntime;
import net.minecraft.client.KeyMapping;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Prevents {@link KeyMapping#setAll()} from polling the physical host OS keyboard and leaking
 * human keystrokes or wiping AI-held virtual keys while virtual input isolation is active.
 */
@Mixin(KeyMapping.class)
public class MixinKeyMapping {

    @Inject(method = "setAll", at = @At("HEAD"), cancellable = true)
    private static void beacon$skipHostKeyPoll(CallbackInfo ci) {
        if (BeaconRuntime.isVirtualInputIsolating()) {
            ci.cancel();
        }
    }
}
