/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.ui;

import dev.akkariin.beacon.compat.BeaconBaseWidget;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;

import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Custom Ore-UI-inspired flat tactile controls (sharp corners, crisp 1px rims, restrained animation).
 */
public final class OreWidgets {

    private OreWidgets() {
    }

    public enum ButtonVariant {
        PRIMARY,
        SECONDARY,
        GHOST
    }

    public static final class OreButton extends BeaconBaseWidget {

        private final ButtonVariant variant;
        private final Runnable onPress;
        private boolean pressed;

        public OreButton(
                int x,
                int y,
                int width,
                int height,
                Component message,
                ButtonVariant variant,
                Runnable onPress
        ) {
            super(x, y, width, height, message);
            this.variant = variant;
            this.onPress = onPress;
        }

        @Override
        public void onClick(MouseButtonEvent event, boolean doubleClick) {
            if (this.active && this.isWidgetVisible()) {
                this.pressed = true;
            }
        }

        @Override
        public void onRelease(MouseButtonEvent event) {
            boolean fire = this.pressed && this.active && this.isWidgetVisible()
                    && this.isMouseOver(event.x(), event.y());
            this.pressed = false;
            if (fire && onPress != null) {
                playDownSound(Minecraft.getInstance().getSoundManager());
                onPress.run();
            }
        }

        @Override
        protected void renderWidgetContent(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
            Font font = Minecraft.getInstance().font;
            int x = this.getX();
            int y = this.getY();
            int w = this.getWidth();
            int h = this.getHeight();
            boolean hover = this.isHovered() && this.active;
            boolean down = this.pressed && this.active && hover;
            int textOffsetY = down ? 1 : 0;

            switch (variant) {
                case PRIMARY -> {
                    int bg;
                    int rim;
                    int lip;
                    int textCol;
                    if (!this.active) {
                        bg = BeaconUiTheme.ACCENT_DISABLED_BG;
                        rim = BeaconUiTheme.SHELL_BORDER;
                        lip = 0x3A000000;
                        textCol = BeaconUiTheme.TEXT_MUTED;
                    } else if (down) {
                        bg = BeaconUiTheme.ACCENT_PRESSED;
                        rim = BeaconUiTheme.ACCENT_BOTTOM_LIP;
                        lip = BeaconUiTheme.ACCENT_BOTTOM_LIP;
                        textCol = BeaconUiTheme.TEXT_ON_ACCENT;
                    } else {
                        bg = hover ? BeaconUiTheme.ACCENT_HOVER : BeaconUiTheme.ACCENT;
                        rim = BeaconUiTheme.ACCENT_TOP_RIM;
                        lip = BeaconUiTheme.ACCENT_BOTTOM_LIP;
                        textCol = BeaconUiTheme.TEXT_ON_ACCENT;
                    }
                    graphics.fill(x, y, x + w, y + h, bg);
                    if (!down) {
                        graphics.fill(x, y, x + w, y + 1, rim);
                    }
                    graphics.fill(x, y + h - 1, x + w, y + h, lip);
                    if (this.isFocused() && this.active) {
                        graphics.outline(x - 1, y - 1, w + 2, h + 2, BeaconUiTheme.WELL_BORDER_FOCUS);
                    }
                    String clippedLabel = BeaconUiTheme.clip(font, this.getMessage().getString(), w - 8);
                    int textX = x + (w - font.width(clippedLabel)) / 2;
                    int textY = y + (h - 8) / 2 + textOffsetY;
                    graphics.text(font, clippedLabel, textX, textY, textCol, this.active);
                }
                case SECONDARY -> {
                    int bg = !this.active ? 0x42181D24
                            : down ? BeaconUiTheme.BTN_SECONDARY_PRESSED
                            : hover ? BeaconUiTheme.BTN_SECONDARY_HOVER
                            : BeaconUiTheme.BTN_SECONDARY_BG;
                    int textCol = this.active ? BeaconUiTheme.TEXT_PRIMARY : BeaconUiTheme.TEXT_MUTED;
                    graphics.fill(x, y, x + w, y + h, bg);
                    graphics.outline(x, y, w, h, this.isFocused() && this.active
                            ? BeaconUiTheme.WELL_BORDER_FOCUS
                            : BeaconUiTheme.BTN_SECONDARY_BORDER);
                    if (this.active && !down) {
                        graphics.fill(x + 1, y + h - 1, x + w - 1, y + h, BeaconUiTheme.BTN_SECONDARY_LIP);
                    }
                    String clippedLabel = BeaconUiTheme.clip(font, this.getMessage().getString(), w - 8);
                    int textX = x + (w - font.width(clippedLabel)) / 2;
                    int textY = y + (h - 8) / 2 + textOffsetY;
                    graphics.text(font, clippedLabel, textX, textY, textCol, this.active);
                }
                case GHOST -> {
                    if (hover || down) {
                        graphics.fill(x, y, x + w, y + h, down ? 0x26FFFFFF : BeaconUiTheme.BTN_GHOST_HOVER);
                    }
                    if (this.isFocused() && this.active) {
                        graphics.outline(x, y, w, h, BeaconUiTheme.WELL_BORDER_FOCUS);
                    }
                    int textCol = !this.active ? BeaconUiTheme.TEXT_MUTED
                            : hover ? BeaconUiTheme.TEXT_PRIMARY
                            : BeaconUiTheme.TEXT_SECONDARY;
                    String clippedLabel = BeaconUiTheme.clip(font, this.getMessage().getString(), w - 6);
                    int textX = x + (w - font.width(clippedLabel)) / 2;
                    int textY = y + (h - 8) / 2;
                    graphics.text(font, clippedLabel, textX, textY, textCol, false);
                }
            }
        }
    }

    public static final class OreToggle extends BeaconBaseWidget {

        public static final int TRACK_WIDTH = 34;
        public static final int TRACK_HEIGHT = 16;

        private boolean value;
        private float animProgress;
        private long lastFrameNanos;
        private final Consumer<Boolean> onChange;
        private final BooleanSupplier interactionAllowed;

        public OreToggle(
                int x,
                int y,
                Component message,
                boolean initialValue,
                Consumer<Boolean> onChange,
                BooleanSupplier interactionAllowed
        ) {
            super(x, y, TRACK_WIDTH, TRACK_HEIGHT, message);
            this.value = initialValue;
            this.animProgress = initialValue ? 1.0f : 0.0f;
            this.lastFrameNanos = System.nanoTime();
            this.onChange = onChange;
            this.interactionAllowed = interactionAllowed != null ? interactionAllowed : () -> true;
        }

        public boolean getValue() {
            return value;
        }

        public void setValue(boolean newValue, boolean animate) {
            this.value = newValue;
            if (!animate) {
                this.animProgress = newValue ? 1.0f : 0.0f;
            }
        }

        @Override
        public void onClick(MouseButtonEvent event, boolean doubleClick) {
            if (!this.active || !this.isWidgetVisible() || !interactionAllowed.getAsBoolean()) {
                return;
            }
            this.value = !this.value;
            playDownSound(Minecraft.getInstance().getSoundManager());
            if (onChange != null) {
                onChange.accept(this.value);
            }
        }

        @Override
        protected void renderWidgetContent(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
            long now = System.nanoTime();
            float dt = Math.clamp((now - lastFrameNanos) / 1_000_000_000.0f, 0.0f, 0.05f);
            lastFrameNanos = now;

            float target = this.value ? 1.0f : 0.0f;
            float speed = 13.0f;
            animProgress += (target - animProgress) * (1.0f - (float) Math.exp(-speed * dt));
            if (Math.abs(target - animProgress) < 0.004f) {
                animProgress = target;
            }

            int x = this.getX();
            int y = this.getY();
            int w = this.getWidth();
            int h = this.getHeight();
            boolean hover = this.isHovered() && this.active && interactionAllowed.getAsBoolean();

            int trackBg = BeaconUiTheme.lerpArgb(
                    BeaconUiTheme.TOGGLE_OFF_TRACK,
                    hover ? BeaconUiTheme.ACCENT_HOVER : BeaconUiTheme.ACCENT,
                    animProgress
            );
            int border = BeaconUiTheme.lerpArgb(
                    hover ? BeaconUiTheme.WELL_BORDER_HOVER : BeaconUiTheme.TOGGLE_OFF_BORDER,
                    BeaconUiTheme.ACCENT_TOP_RIM,
                    animProgress * 0.85f
            );

            graphics.fill(x, y, x + w, y + h, trackBg);
            graphics.outline(x, y, w, h, border);
            if (this.isFocused()) {
                graphics.outline(x - 1, y - 1, w + 2, h + 2, 0x993FB6AE);
            }

            // Minimal crisp square thumb (Ore UI geometry)
            int thumbSize = h - 4;
            int minThumbX = x + 2;
            int maxThumbX = x + w - thumbSize - 2;
            int thumbX = Math.round(minThumbX + (maxThumbX - minThumbX) * animProgress);
            int thumbY = y + 2;
            int thumbCol = BeaconUiTheme.lerpArgb(
                    hover ? BeaconUiTheme.TOGGLE_OFF_THUMB_HOVER : BeaconUiTheme.TOGGLE_OFF_THUMB,
                    BeaconUiTheme.TOGGLE_ON_THUMB,
                    animProgress
            );
            graphics.fill(thumbX, thumbY, thumbX + thumbSize, thumbY + thumbSize, thumbCol);
            // Subtle bottom shadow pixel under thumb
            graphics.fill(thumbX, thumbY + thumbSize - 1, thumbX + thumbSize, thumbY + thumbSize,
                    this.value ? 0x2A000000 : 0x45000000);
        }
    }

    public static final class OreKeyBadge extends BeaconBaseWidget {

        private final Runnable onPress;
        private final BooleanSupplier interactionAllowed;

        public OreKeyBadge(
                int x,
                int y,
                int width,
                int height,
                Component keyLabel,
                Runnable onPress,
                BooleanSupplier interactionAllowed
        ) {
            super(x, y, width, height, keyLabel);
            this.onPress = onPress;
            this.interactionAllowed = interactionAllowed != null ? interactionAllowed : () -> true;
        }

        @Override
        public void onClick(MouseButtonEvent event, boolean doubleClick) {
            if (!this.active || !this.isWidgetVisible() || !interactionAllowed.getAsBoolean()) {
                return;
            }
            if (onPress != null) {
                playDownSound(Minecraft.getInstance().getSoundManager());
                onPress.run();
            }
        }

        @Override
        protected void renderWidgetContent(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
            Font font = Minecraft.getInstance().font;
            int x = this.getX();
            int y = this.getY();
            int w = this.getWidth();
            int h = this.getHeight();
            boolean hover = this.isHovered() && interactionAllowed.getAsBoolean();

            graphics.fill(x, y, x + w, y + h, hover ? BeaconUiTheme.BTN_SECONDARY_HOVER : BeaconUiTheme.WELL_BG);
            graphics.outline(x, y, w, h, this.isFocused()
                    ? BeaconUiTheme.WELL_BORDER_FOCUS
                    : hover ? BeaconUiTheme.WELL_BORDER_HOVER : BeaconUiTheme.WELL_BORDER);
            if (!hover) {
                graphics.fill(x + 1, y + h - 1, x + w - 1, y + h, 0x4A000000);
            }
            graphics.centeredText(font, BeaconUiTheme.clip(font, this.getMessage().getString(), w - 8),
                    x + w / 2, y + (h - 8) / 2, BeaconUiTheme.TEXT_PRIMARY);
        }
    }
}
