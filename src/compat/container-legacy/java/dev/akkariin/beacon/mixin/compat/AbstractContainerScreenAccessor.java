/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.mixin.compat;

import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.Slot;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

/**
 * Container screen accessor for Minecraft 26.1-26.3 ({@link Slot}-based {@code slotClicked}).
 */
@Mixin(AbstractContainerScreen.class)
public interface AbstractContainerScreenAccessor {

    @Accessor("menu")
    AbstractContainerMenu beacon$getMenu();

    @Accessor("leftPos")
    int beacon$getLeftPos();

    @Accessor("topPos")
    int beacon$getTopPos();

    @Accessor("imageWidth")
    int beacon$getImageWidth();

    @Accessor("imageHeight")
    int beacon$getImageHeight();

    @Invoker("slotClicked")
    void beacon$invokeSlotClicked(Slot slot, int slotId, int button, ContainerInput inputType);
}
