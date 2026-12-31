/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.mixin.compat;

import com.mojang.blaze3d.resource.CrossFrameResourcePool;
import dev.akkariin.beacon.service.ui.SafetyOverlayRenderer;
import dev.akkariin.beacon.service.ui.ScreenshotService;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GameRenderer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Applies Beacon's safety post-processing shader after GUI rendering and drains queued
 * {@link ScreenshotService} capture requests at the end of {@code GameRenderer#render()}
 * on Minecraft 26.3-26.4.
 */
@Mixin(GameRenderer.class)
public class MixinGameRenderer {

    @Shadow
    @Final
    private Minecraft minecraft;

    @Shadow
    @Final
    private CrossFrameResourcePool resourcePool;

    @Inject(
            method = "render",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/mojang/blaze3d/resource/CrossFrameResourcePool;endFrame()V"
            )
    )
    private void beacon$beforeResourcePoolEndFrame(CallbackInfo ci) {
        SafetyOverlayRenderer.renderPostEffect(this.minecraft, this.resourcePool);
    }

    @Inject(method = "render", at = @At("TAIL"))
    private void beacon$onRenderTail(CallbackInfo ci) {
        ScreenshotService.onFrameRendered(this.minecraft);
    }
}
