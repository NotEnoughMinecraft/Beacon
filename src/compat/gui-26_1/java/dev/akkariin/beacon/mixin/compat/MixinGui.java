package dev.akkariin.beacon.mixin.compat;

import dev.akkariin.beacon.service.ui.SafetyOverlayRenderer;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.gui.Gui;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Renders the R5 safety anti-interference overlay on Minecraft 26.1
 * ({@code Gui#extractRenderState(GuiGraphicsExtractor, DeltaTracker)}).
 */
@Mixin(Gui.class)
public class MixinGui {

    @Inject(method = "extractRenderState", at = @At("HEAD"))
    private void beacon$onExtractHead(GuiGraphicsExtractor graphics, DeltaTracker deltaTracker, CallbackInfo ci) {
        SafetyOverlayRenderer.onBeforeGuiExtract();
    }

    @Inject(method = "extractRenderState", at = @At("TAIL"))
    private void beacon$onExtractTail(GuiGraphicsExtractor graphics, DeltaTracker deltaTracker, CallbackInfo ci) {
        SafetyOverlayRenderer.renderFromGui(graphics);
    }
}
