package dev.akkariin.beacon.service.ui;

import dev.akkariin.beacon.client.BeaconClient;
import dev.akkariin.beacon.compat.BeaconCompat;
import dev.akkariin.beacon.safety.SafetyController;
import dev.akkariin.beacon.safety.SafetyStateSnapshot;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;

/**
 * R5 anti-interference & abort status overlay renderer.
 *
 * <p>Renders via {@code MixinGui#extractRenderState} (even when {@code options.hideGui == true}) and
 * {@link ScreenEvents#afterExtract}, respecting {@link ScreenshotService}'s per-frame
 * {@code includeOverlay=false} suppression.</p>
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
            String detail,
            String hint
    ) {
    }

    private static volatile SafetyController safetyController;
    private static volatile boolean registeredScreenHooks = false;
    private static boolean suppressOverlayThisFrame = false;
    private static boolean renderedThisFrame = false;

    private SafetyOverlayRenderer() {
    }

    public static synchronized void register(SafetyController controller) {
        safetyController = controller;
        if (registeredScreenHooks) {
            return;
        }
        ScreenEvents.AFTER_INIT.register((client, screen, scaledWidth, scaledHeight) ->
                BeaconCompat.get().registerScreenAfterExtract(screen, SafetyOverlayRenderer::renderFromScreen));
        registeredScreenHooks = true;
    }

    public static void onBeforeGuiExtract() {
        renderedThisFrame = false;
        suppressOverlayThisFrame = ScreenshotService.consumeSuppressOverlayForFrame();
    }

    public static void renderFromScreen(GuiGraphicsExtractor graphics) {
        if (suppressOverlayThisFrame || renderedThisFrame || graphics == null) {
            return;
        }
        if (renderOverlayInternal(graphics)) {
            renderedThisFrame = true;
        }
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

    private static boolean renderOverlayInternal(GuiGraphicsExtractor graphics) {
        SafetyController controller = resolveSafetyController();
        if (controller == null) {
            return false;
        }
        BeaconKeyMappings.syncAbortKeyLabel(controller);
        OverlayModel model = buildOverlayModel(controller.getSnapshot());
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
            renderActiveControlOverlay(graphics, font, width, height, model);
        } else if (model.mode() == OverlayMode.ABORTED) {
            renderAbortedPill(graphics, font, width, model);
        }
        return true;
    }

    private static void renderActiveControlOverlay(
            GuiGraphicsExtractor graphics,
            Font font,
            int width,
            int height,
            OverlayModel model
    ) {
        final int borderColor = 0xFFE53935;
        final int borderThickness = 2;

        // Clear perimeter lock border
        graphics.fill(0, 0, width, borderThickness, borderColor);
        graphics.fill(0, height - borderThickness, width, height, borderColor);
        graphics.fill(0, borderThickness, borderThickness, height - borderThickness, borderColor);
        graphics.fill(width - borderThickness, borderThickness, width, height - borderThickness, borderColor);

        int bannerWidth = Math.min(width - 16, 420);
        int bannerHeight = model.detail() != null ? 44 : 32;
        int x = Math.max(8, (width - bannerWidth) / 2);
        int y = 6;

        graphics.fill(x, y, x + bannerWidth, y + bannerHeight, 0xD81A0B0B);
        graphics.outline(x, y, bannerWidth, bannerHeight, borderColor);
        graphics.fill(x, y, x + 4, y + bannerHeight, borderColor);

        int centerX = x + bannerWidth / 2;
        graphics.centeredText(font, model.title(), centerX, y + 5, 0xFFFF6B6B);
        if (model.detail() != null) {
            String clippedDetail = clipText(font, model.detail(), bannerWidth - 18);
            graphics.centeredText(font, clippedDetail, centerX, y + 17, 0xFFFFFFFF);
            graphics.centeredText(font, clipText(font, model.hint(), bannerWidth - 18), centerX, y + 29, 0xFFFFD166);
        } else {
            graphics.centeredText(font, clipText(font, model.hint(), bannerWidth - 18), centerX, y + 18, 0xFFFFD166);
        }
    }

    private static void renderAbortedPill(
            GuiGraphicsExtractor graphics,
            Font font,
            int width,
            OverlayModel model
    ) {
        String text = model.title();
        int textWidth = font.width(text);
        int pillWidth = Math.min(width - 12, textWidth + 16);
        int pillHeight = 18;
        int x = Math.max(6, (width - pillWidth) / 2);
        int y = 6;

        graphics.fill(x, y, x + pillWidth, y + pillHeight, 0xD0291D06);
        graphics.outline(x, y, pillWidth, pillHeight, 0xFFF59E0B);
        graphics.centeredText(font, clipText(font, text, pillWidth - 8), x + pillWidth / 2, y + 5, 0xFFFCD34D);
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
     * Pure state-to-overlay-model mapper (tested without GL).
     */
    public static OverlayModel buildOverlayModel(SafetyStateSnapshot snapshot) {
        if (snapshot == null) {
            return new OverlayModel(OverlayMode.NONE, "", null, "");
        }
        String abortKey = snapshot.abortKey() != null && !snapshot.abortKey().isBlank()
                ? snapshot.abortKey()
                : "F8";
        if (snapshot.inputBlocked()) {
            String action = snapshot.activeAction();
            String detail = (action != null && !action.isBlank()) ? "Action: " + action : null;
            String hint = "Press [" + abortKey + "] or run /beacon abort to stop AI control";
            return new OverlayModel(
                    OverlayMode.ACTIVE_CONTROL,
                    "AI CONTROL ACTIVE - INPUT LOCKED",
                    detail,
                    hint
            );
        }
        if (snapshot.aborted()) {
            String trigger = snapshot.abortedBy() != null && !snapshot.abortedBy().isBlank()
                    ? snapshot.abortedBy()
                    : "player";
            String pill = "AI CONTROL ABORTED (" + trigger + ") - Press [" + abortKey + "] or /beacon unlock";
            return new OverlayModel(
                    OverlayMode.ABORTED,
                    pill,
                    null,
                    ""
            );
        }
        return new OverlayModel(OverlayMode.NONE, "", null, "");
    }
}
