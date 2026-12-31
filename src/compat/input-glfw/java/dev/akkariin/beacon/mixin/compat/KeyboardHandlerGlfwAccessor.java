/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.mixin.compat;

import net.minecraft.client.KeyboardHandler;
import net.minecraft.client.input.CharacterEvent;
import net.minecraft.client.input.KeyEvent;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/**
 * Exposes {@code private} keyboard dispatch methods on Minecraft 26.1-26.2 (GLFW backend).
 */
@Mixin(KeyboardHandler.class)
public interface KeyboardHandlerGlfwAccessor {

    @Invoker("keyPress")
    void beacon$invokeKeyPress(long handle, int action, KeyEvent event);

    @Invoker("charTyped")
    void beacon$invokeCharTyped(long handle, CharacterEvent event);
}
