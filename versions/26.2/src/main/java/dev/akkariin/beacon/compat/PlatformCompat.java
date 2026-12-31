/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.compat;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.ParseResults;
import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.blaze3d.platform.Window;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.system.MemoryStack;

import java.nio.IntBuffer;
import dev.akkariin.beacon.ipc.RpcErrorCode;
import dev.akkariin.beacon.ipc.RpcException;
import dev.akkariin.beacon.mixin.compat.AbstractContainerScreenAccessor;
import dev.akkariin.beacon.mixin.compat.KeyboardHandlerGlfwAccessor;
import dev.akkariin.beacon.mixin.compat.MouseHandlerGlfwAccessor;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import dev.akkariin.beacon.service.debug.CommandCompletionService;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.KeyboardHandler;
import net.minecraft.client.Minecraft;
import net.minecraft.client.MouseHandler;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.CycleButton;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.screens.Overlay;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.input.CharacterEvent;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonInfo;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.multiplayer.ClientSuggestionProvider;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.HolderLookup;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundPlayerChatPacket;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.level.levelgen.WorldDimensions;
import net.minecraft.world.level.levelgen.presets.WorldPresets;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/**
 * {@link BeaconCompat} implementation for Minecraft 26.2 (GLFW input, new Gui API).
 */
public final class PlatformCompat implements BeaconCompat {

    public static final BeaconCompat INSTANCE = new PlatformCompat();

    private PlatformCompat() {
    }

    @Override
    public String minecraftVersion() {
        return "26.2";
    }

    @Override
    public InputBackend inputBackend() {
        return InputBackend.GLFW;
    }

    @Override
    public InputConstants.Type keyboardInputType() {
        return InputConstants.Type.KEYSYM;
    }

    @Override
    public int toNativeMouseButton(int logicalButton) {
        if (logicalButton < 0 || logicalButton > 2) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "button must be between 0 and 2");
        }
        return logicalButton;
    }

    @Override
    public KeyEvent createKeyEvent(int nativeKey, int secondaryCode, int modifiers, boolean repeat) {
        return new KeyEvent(nativeKey, secondaryCode, modifiers);
    }

    @Override
    public void dispatchMouseMove(MouseHandler handler, long windowHandle, double x, double y, double dx, double dy) {
        ((MouseHandlerGlfwAccessor) handler).beacon$invokeOnMove(windowHandle, x, y);
    }

    @Override
    public void dispatchMouseButton(MouseHandler handler, long windowHandle, MouseButtonInfo info, int action) {
        ((MouseHandlerGlfwAccessor) handler).beacon$invokeOnButton(windowHandle, info, action);
    }

    @Override
    public void dispatchMouseScroll(MouseHandler handler, long windowHandle, double scrollX, double scrollY) {
        ((MouseHandlerGlfwAccessor) handler).beacon$invokeOnScroll(windowHandle, scrollX, scrollY);
    }

    @Override
    public void dispatchKeyPress(KeyboardHandler handler, long windowHandle, int action, KeyEvent event) {
        ((KeyboardHandlerGlfwAccessor) handler).beacon$invokeKeyPress(windowHandle, action, event);
    }

    @Override
    public void dispatchCharTyped(KeyboardHandler handler, long windowHandle, CharacterEvent event) {
        ((KeyboardHandlerGlfwAccessor) handler).beacon$invokeCharTyped(windowHandle, event);
    }

    @Override
    public void dispatchTextInput(KeyboardHandler handler, long windowHandle, String text) {
        if (text == null || text.isEmpty()) {
            return;
        }
        text.codePoints().forEach(cp -> dispatchCharTyped(handler, windowHandle, new CharacterEvent(cp)));
    }

    @Override
    public void releaseHostMouseGrab(Window window) {
        if (window == null) {
            return;
        }
        long handle = window.handle();
        if (handle != 0L) {
            GLFW.glfwSetInputMode(handle, GLFW.GLFW_CURSOR, GLFW.GLFW_CURSOR_NORMAL);
        }
    }

    @Override
    public boolean isHostMouseGrabbed(Window window) {
        if (window == null) {
            return false;
        }
        long handle = window.handle();
        return handle != 0L && GLFW.glfwGetInputMode(handle, GLFW.GLFW_CURSOR) == GLFW.GLFW_CURSOR_DISABLED;
    }

    @Override
    public void resizeGameRenderer(Minecraft client, int width, int height) {
        if (client != null && client.gameRenderer != null && width > 0 && height > 0) {
            client.gameRenderer.resize(width, height);
        }
    }

    @Override
    public int[] queryRealFramebufferSize(Window window) {
        if (window == null || window.handle() == 0L) {
            return new int[]{0, 0};
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            IntBuffer w = stack.mallocInt(1);
            IntBuffer h = stack.mallocInt(1);
            GLFW.glfwGetFramebufferSize(window.handle(), w, h);
            return new int[]{Math.max(0, w.get(0)), Math.max(0, h.get(0))};
        }
    }

    @Override
    public int[] queryRealWindowSize(Window window) {
        if (window == null || window.handle() == 0L) {
            return new int[]{0, 0};
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            IntBuffer w = stack.mallocInt(1);
            IntBuffer h = stack.mallocInt(1);
            GLFW.glfwGetWindowSize(window.handle(), w, h);
            return new int[]{Math.max(0, w.get(0)), Math.max(0, h.get(0))};
        }
    }

    @Override
    public boolean isWindowMinimized(Window window) {
        return window != null && (window.isMinimized() || window.isIconified());
    }

    @Override
    public Screen getScreen(Minecraft client) {
        return client.gui != null ? client.gui.screen() : null;
    }

    @Override
    public void setScreen(Minecraft client, Screen screen) {
        if (client.gui != null) {
            client.gui.setScreen(screen);
        }
    }

    @Override
    public Overlay getOverlay(Minecraft client) {
        return client.gui != null ? client.gui.overlay() : null;
    }

    @Override
    public RenderTarget getMainRenderTarget(Minecraft client) {
        return client.gameRenderer != null ? client.gameRenderer.mainRenderTarget() : null;
    }

    @Override
    public boolean isHudHidden(Minecraft client) {
        return client.gui != null && client.gui.hud != null && client.gui.hud.isHidden();
    }

    @Override
    public void setHudHidden(Minecraft client, boolean hidden) {
        if (client.gui != null && client.gui.hud != null && client.gui.hud.isHidden() != hidden) {
            client.gui.hud.toggle();
        }
    }

    @Override
    public boolean isWidgetVisible(AbstractWidget widget) {
        return widget.visible;
    }

    @Override
    public void setWidgetVisible(AbstractWidget widget, boolean visible) {
        widget.visible = visible;
    }

    @Override
    public void extractWidget(AbstractWidget widget, GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
        widget.extractRenderState(graphics, mouseX, mouseY, partialTick);
    }

    @Override
    public String tryGetCycleButtonValue(GuiEventListener widget) {
        if (widget instanceof CycleButton<?> cb) {
            return String.valueOf(cb.getValue());
        }
        return null;
    }

    @Override
    public void clickContainerSlot(AbstractContainerScreen<?> screen, int slotIndex, int button, ContainerInput inputType) {
        AbstractContainerScreenAccessor acs = (AbstractContainerScreenAccessor) screen;
        AbstractContainerMenu menu = acs.beacon$getMenu();
        Slot slot = menu.slots.get(slotIndex);
        acs.beacon$invokeSlotClicked(slot, slotIndex, button, inputType);
    }

    @Override
    public boolean swingHand(LocalPlayer player, InteractionHand hand) {
        player.swing(hand);
        return true;
    }

    @Override
    public void registerAbortKeyMapping(KeyMapping mapping) {
        KeyMappingHelper.registerKeyMapping(mapping);
    }

    @Override
    public void registerScreenAfterExtract(Screen screen, Consumer<GuiGraphicsExtractor> renderer) {
        ScreenEvents.afterExtract(screen).register((s, graphics, mouseX, mouseY, tickDelta) -> renderer.accept(graphics));
    }

    @Override
    public WorldDimensions createAutoTestWorldDimensions(HolderLookup.Provider registries) {
        return WorldPresets.createTestWorldDimensions(registries);
    }

    @Override
    public String extractPlayerChatText(ClientboundPlayerChatPacket packet) {
        Component unsigned = packet.unsignedContent();
        if (unsigned != null) {
            return unsigned.getString();
        }
        return packet.body() != null ? packet.body().content() : "";
    }

    @Override
    public CommandCompletionResult computeLocalCommandSuggestions(
            ClientPacketListener connection,
            String queryInput,
            int cursor,
            boolean includeUsage
    ) {
        CommandDispatcher<ClientSuggestionProvider> dispatcher = connection.getCommands();
        ClientSuggestionProvider provider = connection.getSuggestionsProvider();
        StringReader reader = new StringReader(queryInput);
        if (reader.canRead() && reader.peek() == '/') {
            reader.skip();
        }
        ParseResults<ClientSuggestionProvider> parseResults = dispatcher.parse(reader, provider);
        CompletableFuture<Suggestions> future = dispatcher.getCompletionSuggestions(parseResults, cursor);
        List<String> usage = includeUsage
                ? CommandCompletionService.extractUsage(parseResults, cursor, node -> dispatcher.getSmartUsage(node, provider))
                : List.of();
        String parseError = includeUsage ? CommandCompletionService.extractParseError(parseResults) : null;
        return new CommandCompletionResult(future, usage, parseError);
    }
}
