/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.ui;

import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;

/**
 * Restrained Ore-UI-inspired frosted-glass design tokens and drawing helpers.
 *
 * <p>Uses a single-pass Minecraft background blur behind one centered obsidian-glass shell
 * so panels never stack nested blurs or heavy borders.</p>
 */
public final class BeaconUiTheme {

    // Atmospheric backdrop scrim over MC's native blurred world/panorama
    public static final int BACKDROP_SCRIM_TOP = 0x5E0B0F14;
    public static final int BACKDROP_SCRIM_BOTTOM = 0x7A090C10;

    // Frosted shell (single surface, sharp 0px MC geometry)
    public static final int SHELL_BG = 0xC815191F;
    public static final int SHELL_HEADER_SHEEN_TOP = 0x16FFFFFF;
    public static final int SHELL_HEADER_SHEEN_BOTTOM = 0x00FFFFFF;
    public static final int SHELL_BORDER = 0x26FFFFFF;
    public static final int SHELL_TOP_SPECULAR = 0x42FFFFFF;
    public static final int HAIRLINE = 0x18FFFFFF;
    public static final int ROW_HOVER = 0x12FFFFFF;

    // Controls (flat architectural Ore UI surfaces)
    public static final int WELL_BG = 0x9E0D1116;
    public static final int WELL_BORDER = 0x2EFFFFFF;
    public static final int WELL_BORDER_HOVER = 0x4DFFFFFF;
    public static final int WELL_BORDER_FOCUS = 0xFF3FB6AE;
    public static final int WELL_BORDER_ERROR = 0xFFD95E59;

    public static final int BTN_SECONDARY_BG = 0x70252C36;
    public static final int BTN_SECONDARY_HOVER = 0x9A303946;
    public static final int BTN_SECONDARY_PRESSED = 0x9A1E242C;
    public static final int BTN_SECONDARY_BORDER = 0x36FFFFFF;
    public static final int BTN_SECONDARY_LIP = 0x80090C10;

    public static final int BTN_GHOST_HOVER = 0x1CFFFFFF;

    // Signature Beacon sea-glass teal accent (single restrained hue)
    public static final int ACCENT = 0xFF2E938C;
    public static final int ACCENT_HOVER = 0xFF3BA8A0;
    public static final int ACCENT_PRESSED = 0xFF24756F;
    public static final int ACCENT_TOP_RIM = 0xFF63CFC7;
    public static final int ACCENT_BOTTOM_LIP = 0xFF1A5753;
    public static final int ACCENT_TEXT = 0xFF69C6BF;
    public static final int ACCENT_DISABLED_BG = 0x5A252C36;

    // Toggle track
    public static final int TOGGLE_OFF_TRACK = 0xB811151A;
    public static final int TOGGLE_OFF_BORDER = 0x42FFFFFF;
    public static final int TOGGLE_OFF_THUMB = 0xFF96A1B0;
    public static final int TOGGLE_OFF_THUMB_HOVER = 0xFFB8C2CE;
    public static final int TOGGLE_ON_THUMB = 0xFFF4F7FA;

    // Status indicators
    public static final int STATUS_OK = 0xFF4ADE80;
    public static final int STATUS_WARN = 0xFFE5B567;
    public static final int STATUS_ERROR = 0xFFE56B66;
    public static final int PILL_BG = 0x780D1116;

    // Typography
    public static final int TEXT_PRIMARY = 0xFFF2F5F8;
    public static final int TEXT_SECONDARY = 0xFF9BA7B7;
    public static final int TEXT_MUTED = 0xFF818D9E;
    public static final int TEXT_ON_ACCENT = 0xFFF8FCFC;

    // Scrollbar
    public static final int SCROLL_TRACK = 0x14FFFFFF;
    public static final int SCROLL_THUMB = 0x48FFFFFF;
    public static final int SCROLL_THUMB_HOVER = 0x74FFFFFF;

    // Spacing tokens
    public static final int HEADER_HEIGHT = 34;
    public static final int FOOTER_HEIGHT = 32;
    public static final int PAD_X = 16;

    private BeaconUiTheme() {
    }

    public static void drawBackdropScrim(GuiGraphicsExtractor graphics, int width, int height) {
        graphics.fillGradient(0, 0, width, height, BACKDROP_SCRIM_TOP, BACKDROP_SCRIM_BOTTOM);
    }

    public static void drawGlassShell(GuiGraphicsExtractor graphics, int x, int y, int width, int height) {
        // Soft architectural shadow rings (pixel-aligned, zero blur overhead)
        graphics.outline(x - 1, y - 1, width + 2, height + 2, 0x3A000000);
        graphics.outline(x - 2, y - 2, width + 4, height + 4, 0x20000000);
        graphics.outline(x - 3, y - 3, width + 6, height + 6, 0x0E000000);

        // Main frosted slate body
        graphics.fill(x, y, x + width, y + height, SHELL_BG);

        // Subtle overhead glass catchlight across header band
        int sheenH = Math.min(HEADER_HEIGHT, height);
        graphics.fillGradient(x + 1, y + 1, x + width - 1, y + sheenH, SHELL_HEADER_SHEEN_TOP, SHELL_HEADER_SHEEN_BOTTOM);

        // Crisp hairline border + bright top specular edge
        graphics.outline(x, y, width, height, SHELL_BORDER);
        graphics.fill(x + 1, y, x + width - 1, y + 1, SHELL_TOP_SPECULAR);
    }

    public static void drawHairline(GuiGraphicsExtractor graphics, int x, int y, int width, int color) {
        graphics.fill(x, y, x + width, y + 1, color);
    }

    /**
     * Draws a crisp 14x14 pixel-art Beacon block emblem using pure rectangles.
     */
    public static void drawBeaconLogo(GuiGraphicsExtractor graphics, int x, int y) {
        // Outer obsidian glass rim
        graphics.fill(x, y, x + 14, y + 14, 0xFF1A1624);
        // Sea-glass cyan frame
        graphics.fill(x + 1, y + 1, x + 13, y + 13, 0xFF56CEC6);
        // Inner deep prismarine body
        graphics.fill(x + 2, y + 2, x + 12, y + 12, 0xFF237B77);
        // Obsidian pedestal slab
        graphics.fill(x + 3, y + 10, x + 11, y + 12, 0xFF2B223B);
        graphics.fill(x + 4, y + 9, x + 10, y + 10, 0xFF413558);
        // Nether-star glow core
        graphics.fill(x + 4, y + 3, x + 10, y + 8, 0xFF7DE2DB);
        graphics.fill(x + 5, y + 4, x + 9, y + 7, 0xFFCFFBF8);
        graphics.fill(x + 6, y + 5, x + 8, y + 6, 0xFFFFFFFF);
    }

    public static void drawInputWell(
            GuiGraphicsExtractor graphics,
            int x,
            int y,
            int width,
            int height,
            boolean focused,
            boolean hovered,
            boolean invalid
    ) {
        graphics.fill(x, y, x + width, y + height, WELL_BG);
        int border;
        if (invalid) {
            border = WELL_BORDER_ERROR;
        } else if (focused) {
            border = WELL_BORDER_FOCUS;
        } else if (hovered) {
            border = WELL_BORDER_HOVER;
        } else {
            border = WELL_BORDER;
        }
        graphics.outline(x, y, width, height, border);
    }

    public static String clip(Font font, String text, int maxWidth) {
        if (text == null || maxWidth <= 6) {
            return "";
        }
        if (font.width(text) <= maxWidth) {
            return text;
        }
        String suffix = "...";
        int target = Math.max(0, maxWidth - font.width(suffix));
        return font.plainSubstrByWidth(text, target) + suffix;
    }

    public static int lerpArgb(int from, int to, float t) {
        float clamped = Math.clamp(t, 0.0f, 1.0f);
        int a1 = (from >>> 24) & 0xFF;
        int r1 = (from >>> 16) & 0xFF;
        int g1 = (from >>> 8) & 0xFF;
        int b1 = from & 0xFF;
        int a2 = (to >>> 24) & 0xFF;
        int r2 = (to >>> 16) & 0xFF;
        int g2 = (to >>> 8) & 0xFF;
        int b2 = to & 0xFF;
        int a = Math.round(a1 + (a2 - a1) * clamped);
        int r = Math.round(r1 + (r2 - r1) * clamped);
        int g = Math.round(g1 + (g2 - g1) * clamped);
        int b = Math.round(b1 + (b2 - b1) * clamped);
        return (a << 24) | (r << 16) | (g << 8) | b;
    }
}
