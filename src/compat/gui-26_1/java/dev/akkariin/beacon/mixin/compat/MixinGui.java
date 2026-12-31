/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.mixin.compat;

import com.llamalad7.mixinextras.sugar.Local;
import dev.akkariin.beacon.service.ui.SafetyOverlayRenderer;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.renderer.GameRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Renders the R5 safety anti-interference overlay and AI virtual cursor on top of HUD,
 * screens (including TitleScreen and PauseScreen), overlays, and toasts on Minecraft 26.1
 * via {@code GameRenderer#extractGui(DeltaTracker, boolean, boolean)}.
 */
@Mixin(GameRenderer.class)
public class MixinGui {

    @Inject(method = "extractGui", at = @At("HEAD"))
    private void beacon$onExtractGuiHead(
            DeltaTracker deltaTracker,
            boolean shouldRenderLevel,
            boolean resourcesLoaded,
            CallbackInfo ci
    ) {
        SafetyOverlayRenderer.onBeforeGuiExtract();
    }

    @Inject(method = "extractGui", at = @At("TAIL"))
    private void beacon$onExtractGuiTail(
            DeltaTracker deltaTracker,
            boolean shouldRenderLevel,
            boolean resourcesLoaded,
            CallbackInfo ci,
            @Local GuiGraphicsExtractor graphics
    ) {
        SafetyOverlayRenderer.renderFromGui(graphics);
    }
}
