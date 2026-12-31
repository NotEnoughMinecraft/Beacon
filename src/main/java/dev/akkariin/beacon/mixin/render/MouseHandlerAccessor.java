/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.mixin.render;

import net.minecraft.client.MouseHandler;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(MouseHandler.class)
public interface MouseHandlerAccessor {

    @Accessor("xpos")
    double beacon$getXpos();

    @Accessor("xpos")
    void beacon$setXpos(double xpos);

    @Accessor("ypos")
    double beacon$getYpos();

    @Accessor("ypos")
    void beacon$setYpos(double ypos);

    @Accessor("ignoreFirstMove")
    boolean beacon$isIgnoreFirstMove();

    @Accessor("ignoreFirstMove")
    void beacon$setIgnoreFirstMove(boolean ignoreFirstMove);

    @Accessor("mouseGrabbed")
    boolean beacon$isMouseGrabbed();

    @Accessor("mouseGrabbed")
    void beacon$setMouseGrabbed(boolean mouseGrabbed);

    @Accessor("accumulatedDX")
    double beacon$getAccumulatedDX();

    @Accessor("accumulatedDX")
    void beacon$setAccumulatedDX(double accumulatedDX);

    @Accessor("accumulatedDY")
    double beacon$getAccumulatedDY();

    @Accessor("accumulatedDY")
    void beacon$setAccumulatedDY(double accumulatedDY);

    @Invoker("turnPlayer")
    void beacon$invokeTurnPlayer(double movementTimeDelta);
}
