/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.service.ui;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.akkariin.beacon.compat.BeaconCompat;
import dev.akkariin.beacon.control.BeaconRuntime;
import dev.akkariin.beacon.ipc.RpcContext;
import dev.akkariin.beacon.ipc.RpcErrorCode;
import dev.akkariin.beacon.ipc.RpcException;
import dev.akkariin.beacon.mixin.compat.AbstractContainerScreenAccessor;
import dev.akkariin.beacon.mixin.render.EditBoxAccessor;
import dev.akkariin.beacon.mixin.render.ScreenAccessor;
import dev.akkariin.beacon.safety.SyntheticInputContext;
import dev.akkariin.beacon.service.world.InventoryService;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Checkbox;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.events.ContainerEventHandler;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.input.MouseButtonInfo;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.Slot;

import java.util.List;
import java.util.Locale;

/**
 * R2 service for inspecting and interacting with open {@link Screen} objects
 * ({@code beacon/screen/inspect} and {@code beacon/screen/action}).
 */
public final class ScreenService {

    public JsonObject inspect(Minecraft client) {
        Screen screen = BeaconCompat.get().getScreen(client);
        if (screen == null) {
            JsonObject result = new JsonObject();
            result.addProperty("active", false);
            return result;
        }

        JsonObject result = new JsonObject();
        result.addProperty("active", true);
        result.addProperty("className", screen.getClass().getName());
        result.addProperty("title", screen.getTitle() != null ? screen.getTitle().getString() : "");
        result.addProperty("width", screen.width);
        result.addProperty("height", screen.height);
        result.addProperty("isPauseScreen", screen.isPauseScreen());

        List<GuiEventListener> children = ((ScreenAccessor) screen).beacon$getChildren();
        GuiEventListener focused = screen.getFocused();
        int focusedIndex = -1;

        JsonArray widgets = new JsonArray();
        int[] nestedBudget = {150};
        for (int i = 0; i < children.size(); i++) {
            GuiEventListener child = children.get(i);
            if (child == focused) {
                focusedIndex = i;
            }
            widgets.add(describeWidget(i, child, 0, nestedBudget));
        }
        result.addProperty("focusedWidgetIndex", focusedIndex);
        result.add("widgets", widgets);

        if (screen instanceof AbstractContainerScreen<?> containerScreen) {
            AbstractContainerScreenAccessor acs = (AbstractContainerScreenAccessor) containerScreen;
            AbstractContainerMenu menu = acs.beacon$getMenu();
            result.addProperty("isContainerScreen", true);
            result.addProperty("menuClass", menu.getClass().getName());
            result.addProperty("leftPos", acs.beacon$getLeftPos());
            result.addProperty("topPos", acs.beacon$getTopPos());
            result.addProperty("imageWidth", acs.beacon$getImageWidth());
            result.addProperty("imageHeight", acs.beacon$getImageHeight());

            JsonArray slots = new JsonArray();
            for (Slot slot : menu.slots) {
                JsonObject sObj = InventoryService.describeItemStack(slot.getItem());
                sObj.addProperty("index", slot.index);
                sObj.addProperty("x", slot.x);
                sObj.addProperty("y", slot.y);
                sObj.addProperty("active", slot.isActive());
                slots.add(sObj);
            }
            result.add("slots", slots);
        } else {
            result.addProperty("isContainerScreen", false);
        }

        return result;
    }

    public JsonObject action(Minecraft client, RpcContext ctx) {
        Screen screen = BeaconCompat.get().getScreen(client);
        if (screen == null) {
            throw new RpcException(RpcErrorCode.NO_ACTIVE_SCREEN, "No active screen is currently open");
        }
        BeaconRuntime.markAiActivityAndReleaseHostGrab(client);

        String action = ctx.reqString("action").trim().toLowerCase(Locale.ROOT);
        return switch (action) {
            case "close" -> {
                try (var ignored = SyntheticInputContext.enter()) {
                    screen.onClose();
                }
                JsonObject res = new JsonObject();
                res.addProperty("action", "close");
                res.addProperty("closed", true);
                yield res;
            }
            case "focus_widget" -> focusWidget(screen, ctx);
            case "click_widget" -> clickWidget(screen, ctx);
            case "set_text" -> setText(screen, ctx);
            case "click_slot" -> clickSlot(screen, ctx);
            default -> throw new RpcException(
                    RpcErrorCode.INVALID_PARAMS,
                    "Unknown screen action '" + action + "'"
            );
        };
    }

    private static JsonObject describeWidget(int index, GuiEventListener child, int depth, int[] nestedBudget) {
        JsonObject w = new JsonObject();
        w.addProperty("index", index);
        w.addProperty("className", child.getClass().getName());
        w.addProperty("focused", child.isFocused());

        if (child instanceof AbstractWidget aw) {
            w.addProperty("x", aw.getX());
            w.addProperty("y", aw.getY());
            w.addProperty("width", aw.getWidth());
            w.addProperty("height", aw.getHeight());
            w.addProperty("visible", BeaconCompat.get().isWidgetVisible(aw));
            w.addProperty("active", aw.isActive());
            w.addProperty("hovered", aw.isHovered());
            w.addProperty("message", aw.getMessage() != null ? aw.getMessage().getString() : "");
        }

        JsonObject typeSpecific = buildTypeSpecific(child);
        if (typeSpecific != null) {
            w.add("typeSpecific", typeSpecific);
        }

        if (depth < 3 && nestedBudget[0] > 0 && child instanceof ContainerEventHandler container) {
            List<? extends GuiEventListener> nested = container.children();
            if (nested != null && !nested.isEmpty()) {
                JsonArray childrenArr = new JsonArray();
                for (int i = 0; i < nested.size() && nestedBudget[0] > 0; i++) {
                    GuiEventListener sub = nested.get(i);
                    if (sub == null || sub == child) {
                        continue;
                    }
                    nestedBudget[0]--;
                    childrenArr.add(describeWidget(i, sub, depth + 1, nestedBudget));
                }
                if (!childrenArr.isEmpty()) {
                    w.add("children", childrenArr);
                }
            }
        }
        return w;
    }

    private static JsonObject buildTypeSpecific(GuiEventListener widget) {
        if (widget instanceof EditBox eb) {
            EditBoxAccessor ebAcc = (EditBoxAccessor) eb;
            JsonObject ts = new JsonObject();
            ts.addProperty("kind", "EditBox");
            ts.addProperty("value", eb.getValue());
            ts.addProperty("maxLength", ebAcc.beacon$getMaxLength());
            ts.addProperty("editable", ebAcc.beacon$isEditable());
            ts.addProperty("cursorPosition", eb.getCursorPosition());
            return ts;
        }
        String cycleValue = BeaconCompat.get().tryGetCycleButtonValue(widget);
        if (cycleValue != null) {
            JsonObject ts = new JsonObject();
            ts.addProperty("kind", "CycleButton");
            ts.addProperty("value", cycleValue);
            return ts;
        }
        if (widget instanceof Checkbox checkbox) {
            JsonObject ts = new JsonObject();
            ts.addProperty("kind", "Checkbox");
            ts.addProperty("selected", checkbox.selected());
            return ts;
        }
        if (widget instanceof AbstractSliderButton slider) {
            JsonObject ts = new JsonObject();
            ts.addProperty("kind", "Slider");
            ts.addProperty("message", slider.getMessage().getString());
            return ts;
        }
        return null;
    }

    private static JsonObject focusWidget(Screen screen, RpcContext ctx) {
        int index = ctx.reqInt("index");
        List<GuiEventListener> children = ((ScreenAccessor) screen).beacon$getChildren();
        if (index < 0 || index >= children.size()) {
            throw new RpcException(RpcErrorCode.WIDGET_NOT_FOUND, "Widget index out of range: " + index);
        }
        GuiEventListener target = children.get(index);
        screen.setFocused(target);

        JsonObject res = new JsonObject();
        res.addProperty("action", "focus_widget");
        res.addProperty("index", index);
        res.addProperty("className", target.getClass().getName());
        return res;
    }

    private static JsonObject clickWidget(Screen screen, RpcContext ctx) {
        List<GuiEventListener> children = ((ScreenAccessor) screen).beacon$getChildren();
        int targetIndex = -1;
        GuiEventListener target = null;

        if (ctx.hasParam("index")) {
            int idx = ctx.reqInt("index");
            if (idx < 0 || idx >= children.size()) {
                throw new RpcException(RpcErrorCode.WIDGET_NOT_FOUND, "Widget index out of range: " + idx);
            }
            targetIndex = idx;
            target = children.get(idx);
        } else if (ctx.hasParam("textMatch")) {
            String query = ctx.reqString("textMatch").trim().toLowerCase(Locale.ROOT);
            for (int i = 0; i < children.size(); i++) {
                GuiEventListener child = children.get(i);
                if (child instanceof AbstractWidget aw) {
                    String msg = aw.getMessage() != null ? aw.getMessage().getString() : "";
                    if (msg.toLowerCase(Locale.ROOT).contains(query)) {
                        targetIndex = i;
                        target = aw;
                        break;
                    }
                }
            }
            if (target == null) {
                throw new RpcException(RpcErrorCode.WIDGET_NOT_FOUND, "No widget matching text '" + query + "'");
            }
        } else {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "click_widget requires 'index' or 'textMatch'");
        }

        double clickX = 0.0;
        double clickY = 0.0;
        if (target instanceof AbstractWidget aw) {
            clickX = aw.getX() + aw.getWidth() / 2.0;
            clickY = aw.getY() + aw.getHeight() / 2.0;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc != null && mc.getWindow() != null) {
            var win = mc.getWindow();
            InputService.WindowCoords winCoords = InputService.scaleGuiToWindow(
                    clickX, clickY,
                    win.getScreenWidth(), win.getScreenHeight(),
                    win.getGuiScaledWidth(), win.getGuiScaledHeight()
            );
            BeaconRuntime.virtualInput().recordMouseClick(winCoords.x(), winCoords.y(), 0);
        }
        MouseButtonEvent event = new MouseButtonEvent(clickX, clickY, new MouseButtonInfo(InputService.toNativeMouseButton(0), 0));
        boolean clicked;
        try (var ignored = SyntheticInputContext.enter()) {
            clicked = target.mouseClicked(event, false);
            if (clicked && target.shouldTakeFocusAfterInteraction()) {
                screen.setFocused(target);
            }
            target.mouseReleased(event);
        }

        JsonObject res = new JsonObject();
        res.addProperty("action", "click_widget");
        res.addProperty("index", targetIndex);
        res.addProperty("className", target.getClass().getName());
        res.addProperty("clicked", clicked);
        return res;
    }

    private static JsonObject setText(Screen screen, RpcContext ctx) {
        String text = ctx.hasParam("text") ? ctx.optString("text", "") : "";
        List<GuiEventListener> children = ((ScreenAccessor) screen).beacon$getChildren();

        EditBox target = null;
        int targetIndex = -1;

        if (ctx.hasParam("index")) {
            int idx = ctx.reqInt("index");
            if (idx < 0 || idx >= children.size()) {
                throw new RpcException(RpcErrorCode.WIDGET_NOT_FOUND, "Widget index out of range: " + idx);
            }
            if (!(children.get(idx) instanceof EditBox eb)) {
                throw new RpcException(RpcErrorCode.WIDGET_NOT_FOUND, "Widget at index " + idx + " is not an EditBox");
            }
            target = eb;
            targetIndex = idx;
        } else if (ctx.optBoolean("focused", true)) {
            if (screen.getFocused() instanceof EditBox eb) {
                target = eb;
                targetIndex = children.indexOf(eb);
            } else {
                for (int i = 0; i < children.size(); i++) {
                    if (children.get(i) instanceof EditBox eb && ((EditBoxAccessor) eb).beacon$isEditable()) {
                        target = eb;
                        targetIndex = i;
                        break;
                    }
                }
            }
        }

        if (target == null) {
            throw new RpcException(RpcErrorCode.WIDGET_NOT_FOUND, "No matching EditBox widget found on active screen");
        }

        try (var ignored = SyntheticInputContext.enter()) {
            screen.setFocused(target);
            target.setValue(text);
        }

        JsonObject res = new JsonObject();
        res.addProperty("action", "set_text");
        res.addProperty("index", targetIndex);
        res.addProperty("value", target.getValue());
        return res;
    }

    private static JsonObject clickSlot(Screen screen, RpcContext ctx) {
        if (!(screen instanceof AbstractContainerScreen<?> containerScreen)) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Active screen is not an AbstractContainerScreen");
        }
        AbstractContainerScreenAccessor acs = (AbstractContainerScreenAccessor) containerScreen;
        AbstractContainerMenu menu = acs.beacon$getMenu();

        int slotIndex = ctx.reqInt("slotIndex");
        if (slotIndex < 0 || slotIndex >= menu.slots.size()) {
            throw new RpcException(RpcErrorCode.WIDGET_NOT_FOUND, "Slot index out of range: " + slotIndex);
        }
        int button = ctx.optInt("button", 0);
        if (button < 0 || button > 2) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "button must be between 0 and 2");
        }
        String inputTypeStr = ctx.optString("inputType", "PICKUP").trim().toUpperCase(Locale.ROOT);
        ContainerInput containerInput = switch (inputTypeStr) {
            case "PICKUP" -> ContainerInput.PICKUP;
            case "QUICK_MOVE" -> ContainerInput.QUICK_MOVE;
            case "THROW" -> ContainerInput.THROW;
            case "SWAP" -> ContainerInput.SWAP;
            default -> throw new RpcException(
                    RpcErrorCode.INVALID_PARAMS,
                    "Unsupported inputType '" + inputTypeStr + "'; expected PICKUP, QUICK_MOVE, THROW, or SWAP"
            );
        };

        try (var ignored = SyntheticInputContext.enter()) {
            BeaconCompat.get().clickContainerSlot(containerScreen, slotIndex, button, containerInput);
        }

        JsonObject res = new JsonObject();
        res.addProperty("action", "click_slot");
        res.addProperty("slotIndex", slotIndex);
        res.addProperty("button", button);
        res.addProperty("inputType", containerInput.name());
        return res;
    }
}
