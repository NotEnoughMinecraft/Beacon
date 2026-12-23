package dev.akkariin.beacon.mixin.input;

import com.mojang.blaze3d.platform.InputConstants;
import dev.akkariin.beacon.client.BeaconClient;
import dev.akkariin.beacon.safety.SafetyController;
import dev.akkariin.beacon.safety.SyntheticInputContext;
import dev.akkariin.beacon.service.ui.BeaconKeyMappings;
import net.minecraft.client.MouseHandler;
import net.minecraft.client.input.MouseButtonInfo;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Intercepts local mouse events:
 * 1) Allows the abort keybinding if the user rebound it to a mouse button.
 * 2) Cancels local mouse button, scroll, and move events while {@link SafetyController#isInputBlocked()} is true,
 *    while allowing AI-originated events inside {@link SyntheticInputContext}.
 */
@Mixin(value = MouseHandler.class, priority = 50)
public class MixinMouse {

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
                safety.toggleAbort("hotkey");
            }
            ci.cancel();
            return;
        }
        if (safety.isInputBlocked()) {
            ci.cancel();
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
}
