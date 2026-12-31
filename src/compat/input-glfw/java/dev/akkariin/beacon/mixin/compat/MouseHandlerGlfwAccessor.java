/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.mixin.compat;

import net.minecraft.client.MouseHandler;
import net.minecraft.client.input.MouseButtonInfo;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/**
 * Exposes {@code private} mouse dispatch methods on Minecraft 26.1-26.2 (GLFW backend).
 */
@Mixin(MouseHandler.class)
public interface MouseHandlerGlfwAccessor {

    @Invoker("onButton")
    void beacon$invokeOnButton(long handle, MouseButtonInfo info, int action);

    @Invoker("onScroll")
    void beacon$invokeOnScroll(long handle, double horizontal, double vertical);

    @Invoker("onMove")
    void beacon$invokeOnMove(long handle, double xpos, double ypos);
}
