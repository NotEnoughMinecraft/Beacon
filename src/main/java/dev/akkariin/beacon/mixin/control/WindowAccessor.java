/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.mixin.control;

import com.mojang.blaze3d.platform.Window;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Exposes internal {@link Window} dimensions so {@code ViewportService} can apply and restore
 * browser-like virtual viewports across Minecraft 26.1–26.4 without resizing the OS window.
 */
@Mixin(Window.class)
public interface WindowAccessor {

    @Accessor("width")
    int beacon$getWindowWidth();

    @Accessor("width")
    void beacon$setWindowWidth(int width);

    @Accessor("height")
    int beacon$getWindowHeight();

    @Accessor("height")
    void beacon$setWindowHeight(int height);

    @Accessor("framebufferWidth")
    int beacon$getFramebufferWidth();

    @Accessor("framebufferWidth")
    void beacon$setFramebufferWidth(int framebufferWidth);

    @Accessor("framebufferHeight")
    int beacon$getFramebufferHeight();

    @Accessor("framebufferHeight")
    void beacon$setFramebufferHeight(int framebufferHeight);

    @Accessor("guiScale")
    int beacon$getGuiScale();

    @Accessor("guiScale")
    void beacon$setGuiScale(int guiScale);
}
