/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.mixin.compat;

import com.llamalad7.mixinextras.sugar.Local;
import dev.akkariin.beacon.service.ui.SafetyOverlayRenderer;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.gui.Gui;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Renders the R5 safety anti-interference overlay on top of HUD, screens, overlays, and toasts
 * on Minecraft 26.2-26.4 ({@code Gui#extractRenderState(DeltaTracker, boolean, boolean)}).
 */
@Mixin(Gui.class)
public class MixinGui {

    @Inject(method = "extractRenderState", at = @At("HEAD"))
    private void beacon$onExtractHead(DeltaTracker deltaTracker, boolean showHud, boolean showGui, CallbackInfo ci) {
        SafetyOverlayRenderer.onBeforeGuiExtract();
    }

    @Inject(method = "extractRenderState", at = @At("TAIL"))
    private void beacon$onExtractTail(
            DeltaTracker deltaTracker,
            boolean showHud,
            boolean showGui,
            CallbackInfo ci,
            @Local GuiGraphicsExtractor graphics
    ) {
        SafetyOverlayRenderer.renderFromGui(graphics);
    }
}
