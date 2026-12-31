/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.compat;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

/**
 * Version-adaptive {@link Screen} base for Minecraft 26.4+.
 */
public abstract class BeaconBaseScreen extends Screen {

    protected BeaconBaseScreen(Component title) {
        super(title);
    }

    @Override
    public final void extractBackground(GuiGraphicsExtractor graphics) {
        // Rendered inside extractRenderState for strict blur-stratum and glass-layer ordering.
    }

    @Override
    public final void extractRenderState(GuiGraphicsExtractor graphics) {
        int mouseX = graphics.mouseX();
        int mouseY = graphics.mouseY();
        float partialTick = graphics.partialTicks();
        renderBackgroundLayer(graphics, mouseX, mouseY, partialTick);
        renderContentLayer(graphics, mouseX, mouseY, partialTick);
    }

    protected final void renderBlurredSceneBackdrop(GuiGraphicsExtractor graphics, float partialTick) {
        if (this.minecraft != null && this.minecraft.level == null) {
            this.extractPanorama(graphics);
        }
        graphics.nextStratum();
        this.extractBlurredBackground(graphics);
    }

    protected abstract void renderBackgroundLayer(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick);

    protected abstract void renderContentLayer(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick);
}
