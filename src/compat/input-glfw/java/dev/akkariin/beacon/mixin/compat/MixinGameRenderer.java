package dev.akkariin.beacon.mixin.compat;

import dev.akkariin.beacon.service.ui.ScreenshotService;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GameRenderer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Drains queued {@link ScreenshotService} capture requests at the end of
 * {@code GameRenderer#render(DeltaTracker, boolean)} on Minecraft 26.1-26.2.
 */
@Mixin(GameRenderer.class)
public class MixinGameRenderer {

    @Shadow
    @Final
    private Minecraft minecraft;

    @Inject(method = "render", at = @At("TAIL"))
    private void beacon$onRenderTail(DeltaTracker deltaTracker, boolean renderLevel, CallbackInfo ci) {
        ScreenshotService.onFrameRendered(this.minecraft);
    }
}
