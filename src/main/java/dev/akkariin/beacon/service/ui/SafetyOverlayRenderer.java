/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.service.ui;

import com.mojang.blaze3d.platform.Window;
import com.mojang.blaze3d.resource.CrossFrameResourcePool;
import dev.akkariin.beacon.client.BeaconClient;
import dev.akkariin.beacon.compat.BeaconCompat;
import dev.akkariin.beacon.compat.SafetyPostEffectHelper;
import dev.akkariin.beacon.control.BeaconRuntime;
import dev.akkariin.beacon.control.VirtualInputState;
import dev.akkariin.beacon.mixin.render.MouseHandlerAccessor;
import dev.akkariin.beacon.safety.SafetyController;
import dev.akkariin.beacon.safety.SafetyStateSnapshot;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.util.Locale;

/**
 * R5 anti-interference &amp; pause status overlay renderer with GPU post-processing shader aura,
 * cohesive native-resolution GPU SDF holographic AI cursor, and full i18n support.
 *
 * <p>Renders on top of HUD, screens (TitleScreen, PauseScreen, Inventory, Options, etc.), overlays,
 * and toasts via {@code GameRenderer#extractGui} (MC 26.1) and {@code Gui#extractRenderState}
 * (MC 26.2–26.4), plus a full-frame {@code PostChain} shader pass via {@code MixinGameRenderer},
 * while cleanly respecting {@link ScreenshotService}'s per-frame {@code includeOverlay=false}
 * suppression.</p>
 */
public final class SafetyOverlayRenderer {

    public enum OverlayMode {
        NONE,
        ACTIVE_CONTROL,
        ABORTED
    }

    public record OverlayModel(
            OverlayMode mode,
            String title,
            String subtitle,
            String detail,
            String hint,
            String remainingBadge
    ) {
    }

    private static final long CLICK_RIPPLE_MS = 450L;
    private static final long ACTIVITY_PULSE_MS = 650L;

    private static volatile SafetyController safetyController;
    private static boolean suppressOverlayThisFrame = false;
    private static boolean renderedThisFrame = false;
    private static boolean postEffectFailed = false;

    // Smooth animation state (render thread only)
    private static final long START_NANOS = System.nanoTime();
    private static long lastPostFrameNanos = START_NANOS;
    private static float shaderIntensity = 0.0f;
    private static float shaderMode = 0.0f;
    private static float smoothCursorUvX = 0.5f;
    private static float smoothCursorUvY = 0.5f;
    private static float trailCursorUvX = 0.5f;
    private static float trailCursorUvY = 0.5f;
    private static boolean cursorUvInitialized = false;
    private static float smoothMouseHeld = 0.0f;

    private SafetyOverlayRenderer() {
    }

    public static synchronized void register(SafetyController controller) {
        safetyController = controller;
    }

    public static void onBeforeGuiExtract() {
        renderedThisFrame = false;
        suppressOverlayThisFrame = ScreenshotService.consumeSuppressOverlayForFrame();
    }

    public static boolean isOverlaySuppressedThisFrame() {
        return suppressOverlayThisFrame;
    }

    public static void renderFromGui(GuiGraphicsExtractor graphics) {
        if (suppressOverlayThisFrame || renderedThisFrame || graphics == null) {
            return;
        }
        graphics.nextStratum();
        if (renderOverlayInternal(graphics)) {
            renderedThisFrame = true;
        }
    }

    public static void renderOverlay(GuiGraphicsExtractor graphics) {
        if (suppressOverlayThisFrame || graphics == null) {
            return;
        }
        renderOverlayInternal(graphics);
    }

    /**
     * Executes the Beacon GPU post-processing shader pass right after GUI rendering and before
     * {@code CrossFrameResourcePool#endFrame()} / {@link ScreenshotService#onFrameRendered(Minecraft)}.
     * Renders both the flowing perimeter aura and the cohesive native-resolution SDF holographic cursor.
     */
    public static void renderPostEffect(Minecraft client, CrossFrameResourcePool resourcePool) {
        if (suppressOverlayThisFrame || client == null || resourcePool == null || !client.isGameLoadFinished()) {
            return;
        }
        SafetyController controller = resolveSafetyController();
        if (controller == null) {
            shaderIntensity = 0.0f;
            cursorUvInitialized = false;
            return;
        }

        long nowNanos = System.nanoTime();
        float dt = Math.clamp((nowNanos - lastPostFrameNanos) / 1_000_000_000.0f, 0.0f, 0.1f);
        lastPostFrameNanos = nowNanos;
        float timeSec = (float) (((nowNanos - START_NANOS) / 1_000_000_000.0) % 628.3185307);

        SafetyStateSnapshot snap = controller.getSnapshot();
        float targetIntensity;
        if (snap.inputBlocked()) {
            targetIntensity = 1.0f;
            shaderMode = 0.0f;
        } else if (snap.aborted()) {
            targetIntensity = 1.0f;
            shaderMode = 1.0f;
        } else {
            targetIntensity = 0.0f;
        }

        float blend = (float) (1.0 - Math.exp(-12.0 * Math.max(dt, 0.008f)));
        shaderIntensity += (targetIntensity - shaderIntensity) * blend;
        if (Math.abs(targetIntensity - shaderIntensity) < 0.003f) {
            shaderIntensity = targetIntensity;
        }

        if (shaderIntensity <= 0.002f) {
            cursorUvInitialized = false;
            return;
        }

        long nowMs = System.currentTimeMillis();
        VirtualInputState vi = BeaconRuntime.virtualInput();
        long lastEventMs = Math.max(snap.lastActivityAtMs(), vi.getLastMouseClickAtMs());
        float activityPulse = 0.0f;
        if (lastEventMs > 0L) {
            long age = nowMs - lastEventMs;
            if (age >= 0L && age < ACTIVITY_PULSE_MS) {
                float p = 1.0f - (age / (float) ACTIVITY_PULSE_MS);
                activityPulse = p * p;
            }
        }

        Window window = client.getWindow();
        double winW = window != null ? Math.max(1.0, window.getScreenWidth()) : 1280.0;
        double winH = window != null ? Math.max(1.0, window.getScreenHeight()) : 720.0;
        double rawX;
        double rawY;
        if (vi.isCursorInitialized()) {
            rawX = vi.getVirtualCursorX();
            rawY = vi.getVirtualCursorY();
        } else if (client.mouseHandler instanceof MouseHandlerAccessor acc) {
            rawX = acc.beacon$getXpos();
            rawY = acc.beacon$getYpos();
        } else {
            rawX = winW * 0.5;
            rawY = winH * 0.5;
        }

        float targetUvX = (float) Math.clamp(rawX / winW, 0.0, 1.0);
        float targetUvY = (float) Math.clamp(1.0 - (rawY / winH), 0.0, 1.0);

        if (!cursorUvInitialized) {
            smoothCursorUvX = targetUvX;
            smoothCursorUvY = targetUvY;
            trailCursorUvX = targetUvX;
            trailCursorUvY = targetUvY;
            cursorUvInitialized = true;
        } else {
            // Snappy cursor position tracking with a softer trailing comet tail
            float headAlpha = (float) (1.0 - Math.exp(-38.0 * Math.max(dt, 0.008f)));
            float tailAlpha = (float) (1.0 - Math.exp(-11.0 * Math.max(dt, 0.008f)));
            smoothCursorUvX += (targetUvX - smoothCursorUvX) * headAlpha;
            smoothCursorUvY += (targetUvY - smoothCursorUvY) * headAlpha;
            trailCursorUvX += (smoothCursorUvX - trailCursorUvX) * tailAlpha;
            trailCursorUvY += (smoothCursorUvY - trailCursorUvY) * tailAlpha;
        }

        Screen currentScreen = BeaconCompat.get().getScreen(client);
        boolean mouseGrabbed = client.mouseHandler instanceof MouseHandlerAccessor acc && acc.beacon$isMouseGrabbed();
        float cursorStyle = 0.0f;
        if (snap.inputBlocked()) {
            cursorStyle = (currentScreen == null && mouseGrabbed) ? 2.0f : 1.0f;
        }

        long clickAge = nowMs - vi.getLastMouseClickAtMs();
        float clickRipple = (vi.getLastMouseClickAtMs() > 0L && clickAge >= 0L && clickAge < CLICK_RIPPLE_MS)
                ? (clickAge / (float) CLICK_RIPPLE_MS)
                : 0.0f;

        float targetHeld = !vi.getHeldMouseButtons().isEmpty() ? 1.0f : 0.0f;
        float heldAlpha = (float) (1.0 - Math.exp(-22.0 * Math.max(dt, 0.008f)));
        smoothMouseHeld += (targetHeld - smoothMouseHeld) * heldAlpha;

        int fbW = window != null ? Math.max(1, window.getWidth()) : (int) winW;
        int fbH = window != null ? Math.max(1, window.getHeight()) : (int) winH;
        float cursorScale = Math.clamp(Math.min(fbW, fbH) / 720.0f, 0.75f, 2.2f);

        postEffectFailed = !SafetyPostEffectHelper.apply(
                client,
                resourcePool,
                timeSec,
                shaderIntensity,
                shaderMode,
                activityPulse,
                smoothCursorUvX,
                smoothCursorUvY,
                cursorStyle,
                clickRipple,
                trailCursorUvX,
                trailCursorUvY,
                smoothMouseHeld,
                cursorScale
        );
    }

    private static boolean renderOverlayInternal(GuiGraphicsExtractor graphics) {
        SafetyController controller = resolveSafetyController();
        if (controller == null) {
            return false;
        }
        BeaconKeyMappings.syncAbortKeyLabel(controller);
        SafetyStateSnapshot snapshot = controller.getSnapshot();
        long nowMs = System.currentTimeMillis();
        OverlayModel model = buildOverlayModel(snapshot, nowMs);
        if (model.mode() == OverlayMode.NONE) {
            return false;
        }

        Minecraft client = Minecraft.getInstance();
        Font font = client != null ? client.font : null;
        if (font == null) {
            return false;
        }

        int width = graphics.guiWidth();
        int height = graphics.guiHeight();
        if (width <= 0 || height <= 0) {
            return false;
        }

        if (model.mode() == OverlayMode.ACTIVE_CONTROL) {
            renderActiveControlOverlay(graphics, font, width, height, model, nowMs);
            if (postEffectFailed) {
                renderFallbackCursor(graphics, client, width, height);
            }
        } else if (model.mode() == OverlayMode.ABORTED) {
            renderAbortedOverlay(graphics, font, width, height, model, nowMs);
        }
        return true;
    }

    private static void renderActiveControlOverlay(
            GuiGraphicsExtractor graphics,
            Font font,
            int width,
            int height,
            OverlayModel model,
            long nowMs
    ) {
        double phase = (nowMs % 4000L) / 4000.0 * Math.PI * 2.0;
        int accentCyan = lerpColor(0xFF22D3EE, 0xFF818CF8, 0.5 + 0.5 * Math.sin(phase));
        int accentViolet = lerpColor(0xFF6366F1, 0xFFF43F5E, 0.5 + 0.5 * Math.cos(phase));

        // Subtle 2D perimeter fallback only if the GPU post-processing shader failed to run
        if (postEffectFailed) {
            int fallbackBorder = (0xCC << 24) | (accentCyan & 0x00FFFFFF);
            graphics.fill(0, 0, width, 2, fallbackBorder);
            graphics.fill(0, height - 2, width, height, fallbackBorder);
            graphics.fill(0, 2, 2, height - 2, fallbackBorder);
            graphics.fill(width - 2, 2, width, height - 2, fallbackBorder);
        }

        String headerTitle = model.title();
        String headerSub = model.subtitle();
        String badge = model.remainingBadge();
        String detail = model.detail();
        String hint = model.hint();

        int maxCardW = Math.max(160, Math.min(width - 16, 372));
        int titleRowW = 14 + font.width(headerTitle)
                + (headerSub != null && !headerSub.isEmpty() ? 10 + font.width(headerSub) : 0)
                + (badge != null && !badge.isEmpty() ? 14 + font.width(badge) : 0);
        int detailW = detail != null ? font.width(detail) : 0;
        int hintW = font.width(hint);
        int contentW = Math.max(titleRowW, Math.max(detailW, hintW));
        int cardW = Math.clamp(contentW + 22, Math.min(196, maxCardW), maxCardW);
        int cardH = detail != null ? 41 : 29;
        int x = Math.max(8, (width - cardW) / 2);
        int y = 8;

        // Soft translucent dark glass shell that harmonizes with the breathing shader aura
        graphics.fill(x + 2, y + 2, x + cardW + 2, y + cardH + 2, 0x44000000);
        graphics.fill(x, y, x + cardW, y + cardH, 0xCE090F1B);

        // Top luminous gradient accent bar (segmented 2px)
        int barSegments = 18;
        for (int i = 0; i < barSegments; i++) {
            int sx0 = x + (cardW * i) / barSegments;
            int sx1 = x + (cardW * (i + 1)) / barSegments;
            float t = i / (float) Math.max(1, barSegments - 1);
            int c = lerpColor(accentCyan, accentViolet, t);
            graphics.fill(sx0, y, sx1, y + 2, c);
        }

        // Restrained hairline outline + faint top glass highlight
        int borderCol = (0x82 << 24) | (accentCyan & 0x00FFFFFF);
        graphics.outline(x, y, cardW, cardH, borderCol);
        graphics.fill(x + 1, y + 2, x + cardW - 1, y + 3, 0x22FFFFFF);

        // Row 1: pulsing live status dot + localized title + subtitle + remaining countdown pill
        int row1Y = y + 6;
        int dotAlpha = (int) (175 + 80 * Math.sin(phase * 2.0));
        int dotCol = (Math.clamp(dotAlpha, 0, 255) << 24) | (accentCyan & 0x00FFFFFF);
        int dotGlow = (Math.clamp(dotAlpha / 3, 0, 255) << 24) | (accentCyan & 0x00FFFFFF);
        graphics.fill(x + 8, row1Y + 1, x + 14, row1Y + 7, dotGlow);
        graphics.fill(x + 9, row1Y + 2, x + 13, row1Y + 6, dotCol);

        int textStartX = x + 18;
        int rightLimitX = x + cardW - 8;

        if (badge != null && !badge.isEmpty()) {
            int badgeTextW = font.width(badge);
            int badgeW = badgeTextW + 8;
            int badgeX = rightLimitX - badgeW;
            graphics.fill(badgeX, row1Y - 1, badgeX + badgeW, row1Y + 9, 0xB816243A);
            graphics.outline(badgeX, row1Y - 1, badgeW, 10, 0x7038BDF8);
            graphics.text(font, badge, badgeX + 4, row1Y, 0xFF7DD3FC, false);
            rightLimitX = badgeX - 6;
        }

        String headerCombined = (headerSub != null && !headerSub.isEmpty())
                ? headerTitle + " · " + headerSub
                : headerTitle;
        String clippedHeader = clipText(font, headerCombined, Math.max(24, rightLimitX - textStartX));
        graphics.text(font, clippedHeader, textStartX, row1Y, 0xFFE0F2FE, true);

        // Row 2 / 3: action detail + pause hint
        int centerX = x + cardW / 2;
        if (detail != null) {
            String clippedDetail = clipText(font, detail, cardW - 16);
            graphics.centeredText(font, clippedDetail, centerX, y + 17, 0xFFF1F5F9);
            String clippedHint = clipText(font, hint, cardW - 16);
            graphics.centeredText(font, clippedHint, centerX, y + 28, 0xFFFDE68A);
        } else {
            String clippedHint = clipText(font, hint, cardW - 16);
            graphics.centeredText(font, clippedHint, centerX, y + 17, 0xFFFDE68A);
        }
    }

    private static void renderAbortedOverlay(
            GuiGraphicsExtractor graphics,
            Font font,
            int width,
            int height,
            OverlayModel model,
            long nowMs
    ) {
        if (postEffectFailed) {
            int amberBorder = 0xCCF59E0B;
            graphics.fill(0, 0, width, 2, amberBorder);
            graphics.fill(0, height - 2, width, height, amberBorder);
            graphics.fill(0, 2, 2, height - 2, amberBorder);
            graphics.fill(width - 2, 2, width, height - 2, amberBorder);
        }

        String pillText = model.title();
        String subHint = model.hint();
        int maxW = Math.max(160, Math.min(width - 16, 400));
        int contentW = Math.max(14 + font.width(pillText), subHint != null ? font.width(subHint) : 0);
        int pillW = Math.clamp(contentW + 22, Math.min(180, maxW), maxW);
        int pillH = (subHint != null && !subHint.isEmpty()) ? 30 : 20;
        int x = Math.max(8, (width - pillW) / 2);
        int y = 8;

        double breathe = 0.5 + 0.5 * Math.sin((nowMs % 2800L) / 2800.0 * Math.PI * 2.0);
        int dotCol = lerpColor(0xFFF59E0B, 0xFFFDE68A, breathe);

        graphics.fill(x + 2, y + 2, x + pillW + 2, y + pillH + 2, 0x44000000);
        graphics.fill(x, y, x + pillW, y + pillH, 0xD81A1308);
        graphics.fill(x, y, x + pillW, y + 2, 0xFFF59E0B);
        graphics.outline(x, y, pillW, pillH, 0xB8F59E0B);

        int dotY = y + 6;
        graphics.fill(x + 8, dotY + 2, x + 12, dotY + 6, dotCol);
        String clippedTitle = clipText(font, pillText, pillW - 24);
        graphics.text(font, clippedTitle, x + 16, dotY, 0xFFFDE68A, true);

        if (subHint != null && !subHint.isEmpty()) {
            String clippedHint = clipText(font, subHint, pillW - 16);
            graphics.centeredText(font, clippedHint, x + pillW / 2, y + 18, 0xFFFDBA74);
        }
    }

    /**
     * Minimal 2D fallback cursor used ONLY if the GPU post-processing shader failed to run.
     */
    private static void renderFallbackCursor(
            GuiGraphicsExtractor graphics,
            Minecraft client,
            int guiWidth,
            int guiHeight
    ) {
        if (client == null) {
            return;
        }
        Screen currentScreen = BeaconCompat.get().getScreen(client);
        boolean mouseGrabbed = client.mouseHandler instanceof MouseHandlerAccessor acc && acc.beacon$isMouseGrabbed();
        if (currentScreen == null && mouseGrabbed) {
            return;
        }
        VirtualInputState vi = BeaconRuntime.virtualInput();
        Window window = client.getWindow();
        double screenW = window != null ? Math.max(1.0, window.getScreenWidth()) : guiWidth;
        double screenH = window != null ? Math.max(1.0, window.getScreenHeight()) : guiHeight;
        double winX = vi.isCursorInitialized() ? vi.getVirtualCursorX() : screenW * 0.5;
        double winY = vi.isCursorInitialized() ? vi.getVirtualCursorY() : screenH * 0.5;
        int cx = (int) Math.round(Math.clamp(winX * guiWidth / screenW, 0.0, guiWidth - 1.0));
        int cy = (int) Math.round(Math.clamp(winY * guiHeight / screenH, 0.0, guiHeight - 1.0));
        graphics.fill(cx - 2, cy - 2, cx + 3, cy + 3, 0xCC0B1220);
        graphics.fill(cx - 1, cy - 1, cx + 2, cy + 2, 0xFF38BDF8);
    }

    private static int lerpColor(int argbA, int argbB, double t) {
        double k = Math.clamp(t, 0.0, 1.0);
        int aA = (argbA >>> 24) & 0xFF;
        int rA = (argbA >>> 16) & 0xFF;
        int gA = (argbA >>> 8) & 0xFF;
        int bA = argbA & 0xFF;

        int aB = (argbB >>> 24) & 0xFF;
        int rB = (argbB >>> 16) & 0xFF;
        int gB = (argbB >>> 8) & 0xFF;
        int bB = argbB & 0xFF;

        int a = (int) Math.round(aA + (aB - aA) * k);
        int r = (int) Math.round(rA + (rB - rA) * k);
        int g = (int) Math.round(gA + (gB - gA) * k);
        int b = (int) Math.round(bA + (bB - bA) * k);
        return (a << 24) | (r << 16) | (g << 8) | b;
    }

    private static String clipText(Font font, String text, int maxWidth) {
        if (text == null || maxWidth <= 8) {
            return "";
        }
        if (font.width(text) <= maxWidth) {
            return text;
        }
        String suffix = "...";
        int target = Math.max(0, maxWidth - font.width(suffix));
        return font.plainSubstrByWidth(text, target) + suffix;
    }

    private static SafetyController resolveSafetyController() {
        if (safetyController != null) {
            return safetyController;
        }
        if (BeaconClient.isInitialized()) {
            return BeaconClient.getInstance().getSafetyController();
        }
        return null;
    }

    /**
     * Pure state-to-overlay-model mapper with i18n resolution (safe in headless unit tests).
     */
    public static OverlayModel buildOverlayModel(SafetyStateSnapshot snapshot) {
        return buildOverlayModel(snapshot, System.currentTimeMillis());
    }

    public static OverlayModel buildOverlayModel(SafetyStateSnapshot snapshot, long nowMs) {
        if (snapshot == null) {
            return new OverlayModel(OverlayMode.NONE, "", "", null, "", null);
        }
        String abortKey = snapshot.abortKey() != null && !snapshot.abortKey().isBlank()
                ? snapshot.abortKey()
                : "F8";
        if (snapshot.inputBlocked()) {
            String title = tr("beacon.overlay.active.title", "AI Control Active");
            String subtitle = tr("beacon.overlay.active.subtitle", "Input Locked");
            String action = snapshot.activeAction();
            String detail = (action != null && !action.isBlank())
                    ? tr("beacon.overlay.active.action", "Action: %s", action)
                    : null;
            String hint = tr(
                    "beacon.overlay.active.hint",
                    "Press [%s] or run /beacon abort to pause AI control",
                    abortKey
            );
            String remainingBadge = null;
            long expiresAt = snapshot.controlExpiresAtMs();
            if (expiresAt > nowMs) {
                long secs = Math.max(1L, (expiresAt - nowMs + 999L) / 1000L);
                remainingBadge = tr("beacon.overlay.active.remaining", "%ss", secs);
            }
            return new OverlayModel(
                    OverlayMode.ACTIVE_CONTROL,
                    title,
                    subtitle,
                    detail,
                    hint,
                    remainingBadge
            );
        }
        if (snapshot.aborted()) {
            String trigger = localizeTrigger(snapshot.abortedBy());
            String pill = tr(
                    "beacon.overlay.aborted.pill",
                    "AI Control Paused (%s) — Run /beacon unlock to resume",
                    trigger
            );
            String hint = tr(
                    "beacon.overlay.aborted.hint",
                    "Read-only tools remain available · Run /beacon unlock"
            );
            return new OverlayModel(
                    OverlayMode.ABORTED,
                    pill,
                    "",
                    null,
                    hint,
                    null
            );
        }
        return new OverlayModel(OverlayMode.NONE, "", "", null, "", null);
    }

    private static String localizeTrigger(String rawTrigger) {
        if (rawTrigger == null || rawTrigger.isBlank()) {
            return tr("beacon.overlay.trigger.player", "Player");
        }
        String lower = rawTrigger.trim().toLowerCase(Locale.ROOT);
        return switch (lower) {
            case "hotkey" -> tr("beacon.overlay.trigger.hotkey", "Hotkey");
            case "command" -> tr("beacon.overlay.trigger.command", "Command");
            case "player" -> tr("beacon.overlay.trigger.player", "Player");
            default -> rawTrigger.trim();
        };
    }

    private static String tr(String key, String fallbackFormat, Object... args) {
        try {
            String resolved = Component.translatableWithFallback(key, fallbackFormat, args).getString();
            if (resolved != null && !resolved.isBlank()) {
                return resolved;
            }
        } catch (Throwable ignored) {
        }
        if (args == null || args.length == 0) {
            return fallbackFormat;
        }
        try {
            return String.format(Locale.ROOT, fallbackFormat, args);
        } catch (Throwable ignored) {
            return fallbackFormat;
        }
    }
}
