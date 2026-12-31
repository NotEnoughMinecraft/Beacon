/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.mixin.fabric;

import dev.akkariin.beacon.service.debug.FabricEventService;
import net.fabricmc.fabric.api.event.Event;
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;
import java.util.Map;

/**
 * Hooks {@code ArrayBackedEvent#update} to track all Fabric API array-backed events and
 * wrap {@code invoker} with a trace-gated dynamic proxy without altering {@code handlers[]} or {@code phases}.
 */
@Mixin(targets = "net.fabricmc.fabric.impl.base.event.ArrayBackedEvent", remap = false)
public abstract class MixinArrayBackedEvent {

    @Shadow
    private Object[] handlers;

    @Shadow
    @Final
    private Map<Identifier, ?> phases;

    @Shadow
    @Final
    private List<?> sortedPhases;

    @Inject(method = "update()V", at = @At("TAIL"))
    private void beacon$onUpdate(CallbackInfo ci) {
        Class<?> componentType = this.handlers != null ? this.handlers.getClass().getComponentType() : null;
        FabricEventService.onArrayBackedEventUpdated(
                (Event<?>) (Object) this,
                componentType,
                this.handlers,
                this.sortedPhases,
                this.phases
        );
    }

    @Inject(
            method = "lambda$scheduleUpgrade$0([Ljava/lang/Object;Lnet/fabricmc/fabric/impl/base/event/CombinedInvokerFactory;)V",
            at = @At("TAIL"),
            require = 0
    )
    private void beacon$onScheduleUpgrade(Object[] upgradeHandlers, @Coerce Object factory, CallbackInfo ci) {
        Class<?> componentType = this.handlers != null ? this.handlers.getClass().getComponentType() : null;
        FabricEventService.onArrayBackedEventUpdated(
                (Event<?>) (Object) this,
                componentType,
                this.handlers,
                this.sortedPhases,
                this.phases
        );
    }
}
