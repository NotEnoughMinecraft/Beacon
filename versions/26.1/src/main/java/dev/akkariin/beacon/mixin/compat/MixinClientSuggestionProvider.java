/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.mixin.compat;

import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.suggestion.Suggestions;
import dev.akkariin.beacon.service.debug.CommandCompletionService;
import net.minecraft.client.multiplayer.ClientSuggestionProvider;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.concurrent.CompletableFuture;

/**
 * Intercepts {@link ClientSuggestionProvider#customSuggestion} while Beacon evaluates command
 * completions so AI queries never clobber the player's open chat box suggestions.
 */
@Mixin(ClientSuggestionProvider.class)
public abstract class MixinClientSuggestionProvider {

    @Inject(method = "customSuggestion", at = @At("HEAD"), cancellable = true, order = 500)
    private void beacon$onCustomSuggestion(
            CommandContext<?> context,
            CallbackInfoReturnable<CompletableFuture<Suggestions>> cir
    ) {
        CompletableFuture<Suggestions> intercepted = CommandCompletionService.interceptCustomSuggestionStatic(context);
        if (intercepted != null) {
            cir.setReturnValue(intercepted);
        }
    }
}
