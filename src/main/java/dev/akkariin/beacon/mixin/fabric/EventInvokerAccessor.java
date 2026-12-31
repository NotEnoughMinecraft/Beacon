/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.mixin.fabric;

import net.fabricmc.fabric.api.event.Event;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Accessor for {@code Event#invoker} without modifying {@code beacon.accesswidener}.
 */
@Mixin(value = Event.class, remap = false)
public interface EventInvokerAccessor {

    @Accessor("invoker")
    Object beacon$getInvoker();

    @Accessor("invoker")
    void beacon$setInvoker(Object invoker);
}
