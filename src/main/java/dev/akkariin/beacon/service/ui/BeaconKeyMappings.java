/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.service.ui;

import com.mojang.blaze3d.platform.InputConstants;
import dev.akkariin.beacon.compat.BeaconCompat;
import dev.akkariin.beacon.safety.SafetyController;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.input.MouseButtonInfo;
import net.minecraft.resources.Identifier;

/**
 * Registers and manages Beacon's protected R5 player abort/unlock keybinding ({@code key.beacon.abort_ai}).
 */
public final class BeaconKeyMappings {

    public static final String ABORT_KEY_NAME = "key.beacon.abort_ai";
    public static final KeyMapping.Category CATEGORY = KeyMapping.Category.register(
            Identifier.fromNamespaceAndPath("beacon", "beacon")
    );
    public static final KeyMapping ABORT_AI = new KeyMapping(
            ABORT_KEY_NAME,
            BeaconCompat.get().keyboardInputType(),
            InputConstants.KEY_F8,
            CATEGORY
    );

    private static volatile boolean registered = false;

    private BeaconKeyMappings() {
    }

    public static synchronized void register() {
        if (registered) {
            return;
        }
        BeaconCompat.get().registerAbortKeyMapping(ABORT_AI);
        registered = true;
    }

    public static boolean isRegistered() {
        return registered;
    }

    public static boolean matchesAbortKey(KeyEvent event) {
        if (event == null) {
            return false;
        }
        try {
            return !ABORT_AI.isUnbound() && ABORT_AI.matches(event);
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static boolean matchesAbortMouse(MouseButtonInfo info) {
        if (info == null) {
            return false;
        }
        try {
            return !ABORT_AI.isUnbound() && ABORT_AI.matchesMouse(new MouseButtonEvent(0.0, 0.0, info));
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static String getAbortKeyLabel() {
        try {
            // Avoid querying GLFW key names before Window/backend initialization (MC 26.1-26.2 poisons GLFW error state).
            Minecraft client = Minecraft.getInstance();
            if (client == null || client.getWindow() == null) {
                return "F8";
            }
            String label = ABORT_AI.getTranslatedKeyMessage().getString();
            if (label != null && !label.isBlank()) {
                return label;
            }
        } catch (Throwable ignored) {
        }
        return "F8";
    }

    public static void syncAbortKeyLabel(SafetyController safety) {
        if (safety != null) {
            safety.updateAbortKeyLabel(getAbortKeyLabel());
        }
    }

    public static boolean isProtectedMapping(KeyMapping mapping) {
        if (mapping == null) {
            return false;
        }
        return mapping == ABORT_AI || ABORT_KEY_NAME.equals(mapping.getName());
    }
}
