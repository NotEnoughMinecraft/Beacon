/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.compat;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.blaze3d.platform.Window;
import net.fabricmc.loader.api.FabricLoader;
import com.mojang.brigadier.suggestion.Suggestions;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.KeyboardHandler;
import net.minecraft.client.Minecraft;
import net.minecraft.client.MouseHandler;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.screens.Overlay;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.input.CharacterEvent;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonInfo;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.HolderLookup;
import net.minecraft.network.protocol.game.ClientboundPlayerChatPacket;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.level.levelgen.WorldDimensions;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/**
 * Compile-time version compatibility SPI implemented by each Minecraft 26.x subproject
 * via {@code dev.akkariin.beacon.compat.PlatformCompat}.
 */
public interface BeaconCompat {

    enum InputBackend {
        GLFW,
        SDL3
    }

    static BeaconCompat get() {
        return PlatformCompat.INSTANCE;
    }

    /**
     * Resolves the running Minecraft version from FabricLoader when available,
     * falling back to the subproject's compiled target version (e.g. in standalone JUnit tests).
     */
    static String resolveRuntimeMinecraftVersion() {
        try {
            FabricLoader loader = FabricLoader.getInstance();
            if (loader != null) {
                return loader.getModContainer("minecraft")
                        .map(c -> c.getMetadata().getVersion().getFriendlyString())
                        .orElseGet(() -> get().minecraftVersion());
            }
        } catch (Throwable ignored) {
            // FabricLoader is unavailable in standalone unit tests.
        }
        return get().minecraftVersion();
    }

    /**
     * Compiled target Minecraft version string used as fallback outside Fabric runtime.
     */
    String minecraftVersion();

    /**
     * Native window/input backend used by this Minecraft version.
     */
    InputBackend inputBackend();

    /**
     * Keyboard {@link InputConstants.Type} ({@code KEYSYM} on 26.1-26.2, {@code KEYBOARD} on 26.3-26.4).
     */
    InputConstants.Type keyboardInputType();

    /**
     * Maps logical mouse button index (0=left, 1=right, 2=middle) to the native backend ID.
     */
    int toNativeMouseButton(int logicalButton);

    /**
     * Constructs a {@link KeyEvent} matching this version's record constructor.
     *
     * <p>On GLFW versions (26.1-26.2), {@code nativeKey} is a GLFW key code and {@code secondaryCode} is OS scancode.
     * On SDL3 versions (26.3-26.4), {@code nativeKey} is an SDL3 scancode and {@code secondaryCode} is SDL3 keycode.</p>
     */
    KeyEvent createKeyEvent(int nativeKey, int secondaryCode, int modifiers, boolean repeat);

    void dispatchMouseMove(MouseHandler handler, long windowHandle, double x, double y, double dx, double dy);

    void dispatchMouseButton(MouseHandler handler, long windowHandle, MouseButtonInfo info, int action);

    void dispatchMouseScroll(MouseHandler handler, long windowHandle, double scrollX, double scrollY);

    void dispatchKeyPress(KeyboardHandler handler, long windowHandle, int action, KeyEvent event);

    void dispatchCharTyped(KeyboardHandler handler, long windowHandle, CharacterEvent event);

    void dispatchTextInput(KeyboardHandler handler, long windowHandle, String text);

    /**
     * Releases any native OS mouse lock/relative mode on the window without warping the host cursor.
     */
    void releaseHostMouseGrab(Window window);

    /**
     * Returns whether the native OS window currently has mouse grab / relative mouse mode enabled.
     */
    boolean isHostMouseGrabbed(Window window);

    void resizeGameRenderer(Minecraft client, int width, int height);

    int[] queryRealFramebufferSize(Window window);

    int[] queryRealWindowSize(Window window);

    boolean isWindowMinimized(Window window);

    Screen getScreen(Minecraft client);

    void setScreen(Minecraft client, Screen screen);

    Overlay getOverlay(Minecraft client);

    RenderTarget getMainRenderTarget(Minecraft client);

    boolean isHudHidden(Minecraft client);

    void setHudHidden(Minecraft client, boolean hidden);

    boolean isWidgetVisible(AbstractWidget widget);

    void setWidgetVisible(AbstractWidget widget, boolean visible);

    void extractWidget(AbstractWidget widget, GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick);

    /**
     * Returns the stringified value if {@code widget} is a cycle button, otherwise {@code null}.
     */
    String tryGetCycleButtonValue(GuiEventListener widget);

    void clickContainerSlot(AbstractContainerScreen<?> screen, int slotIndex, int button, ContainerInput inputType);

    boolean swingHand(LocalPlayer player, InteractionHand hand);

    void registerAbortKeyMapping(KeyMapping mapping);

    void registerScreenAfterExtract(Screen screen, Consumer<GuiGraphicsExtractor> renderer);

    WorldDimensions createAutoTestWorldDimensions(HolderLookup.Provider registries);

    String extractPlayerChatText(ClientboundPlayerChatPacket packet);

    record CommandCompletionResult(
            CompletableFuture<Suggestions> suggestionsFuture,
            List<String> usage,
            String parseError
    ) {
    }

    CommandCompletionResult computeLocalCommandSuggestions(
            ClientPacketListener connection,
            String queryInput,
            int cursor,
            boolean includeUsage
    );
}
