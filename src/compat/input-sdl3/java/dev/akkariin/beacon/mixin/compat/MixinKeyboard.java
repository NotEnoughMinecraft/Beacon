/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.mixin.compat;

import com.mojang.blaze3d.platform.InputConstants;
import dev.akkariin.beacon.client.BeaconClient;
import dev.akkariin.beacon.safety.SafetyController;
import dev.akkariin.beacon.safety.SyntheticInputContext;
import dev.akkariin.beacon.service.ui.BeaconKeyMappings;
import net.minecraft.client.KeyboardHandler;
import net.minecraft.client.input.CharacterEvent;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.PreeditEvent;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Intercepts local SDL3 keyboard and IME text events on Minecraft 26.3-26.4.
 */
@Mixin(value = KeyboardHandler.class, priority = 50)
public class MixinKeyboard {

    @Unique
    private static SafetyController beacon$safety() {
        if (!BeaconClient.isInitialized()) {
            return null;
        }
        return BeaconClient.getInstance().getSafetyController();
    }

    @Inject(method = "keyPress", at = @At("HEAD"), cancellable = true)
    private void beacon$onKeyPress(long handle, int action, KeyEvent event, CallbackInfo ci) {
        if (SyntheticInputContext.isSynthetic()) {
            return;
        }
        SafetyController safety = beacon$safety();
        if (safety == null) {
            return;
        }
        if (BeaconKeyMappings.matchesAbortKey(event)) {
            if (action == InputConstants.PRESS) {
                safety.triggerAbort("hotkey");
            }
            ci.cancel();
            return;
        }
        if (safety.isInputBlocked()) {
            ci.cancel();
        }
    }

    @Inject(method = "charTyped", at = @At("HEAD"), cancellable = true)
    private void beacon$onCharTyped(long handle, CharacterEvent event, CallbackInfo ci) {
        if (SyntheticInputContext.isSynthetic()) {
            return;
        }
        SafetyController safety = beacon$safety();
        if (safety != null && safety.isInputBlocked()) {
            ci.cancel();
        }
    }

    @Inject(method = "textInput", at = @At("HEAD"), cancellable = true)
    private void beacon$onTextInput(long handle, String text, CallbackInfo ci) {
        if (SyntheticInputContext.isSynthetic()) {
            return;
        }
        SafetyController safety = beacon$safety();
        if (safety != null && safety.isInputBlocked()) {
            ci.cancel();
        }
    }

    @Inject(method = "textEditing", at = @At("HEAD"), cancellable = true)
    private void beacon$onTextEditing(long handle, PreeditEvent event, CallbackInfo ci) {
        if (SyntheticInputContext.isSynthetic()) {
            return;
        }
        SafetyController safety = beacon$safety();
        if (safety != null && safety.isInputBlocked()) {
            ci.cancel();
        }
    }
}
