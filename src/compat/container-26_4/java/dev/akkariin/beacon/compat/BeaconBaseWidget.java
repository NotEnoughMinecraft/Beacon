/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.compat;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.narration.NarratableEntry;
import net.minecraft.client.gui.narration.NarrationElementOutput;
import net.minecraft.client.gui.narration.NarrationTrigger;
import net.minecraft.network.chat.Component;

/**
 * Version-adaptive {@link AbstractWidget} base for Minecraft 26.4+.
 */
public abstract class BeaconBaseWidget extends AbstractWidget {

    protected BeaconBaseWidget(int x, int y, int width, int height, Component message) {
        super(x, y, width, height, message);
    }

    @Override
    protected final void extractWidgetRenderState(GuiGraphicsExtractor graphics) {
        renderWidgetContent(graphics, graphics.mouseX(), graphics.mouseY(), graphics.partialTicks());
    }

    @Override
    public NarratableEntry.NarrationPriority narrationPriority(NarrationTrigger trigger) {
        if (this.isFocused()) {
            return NarratableEntry.NarrationPriority.FOCUSED;
        }
        return this.isHovered() ? NarratableEntry.NarrationPriority.HOVERED : NarratableEntry.NarrationPriority.NONE;
    }

    @Override
    protected void updateWidgetNarration(NarrationElementOutput output) {
        this.defaultButtonNarrationText(output);
    }

    public boolean isWidgetVisible() {
        return this.isVisible();
    }

    public void setWidgetVisible(boolean visible) {
        this.setVisible(visible);
    }

    protected abstract void renderWidgetContent(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick);
}
