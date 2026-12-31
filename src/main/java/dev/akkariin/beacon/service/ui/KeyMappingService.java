/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.service.ui;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mojang.blaze3d.platform.InputConstants;
import dev.akkariin.beacon.compat.BeaconCompat;
import dev.akkariin.beacon.ipc.RpcContext;
import dev.akkariin.beacon.ipc.RpcErrorCode;
import dev.akkariin.beacon.ipc.RpcException;
import dev.akkariin.beacon.safety.SafetyController;
import dev.akkariin.beacon.safety.SyntheticInputContext;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;

import java.util.Locale;

/**
 * R2 service for listing and controlling Minecraft {@link KeyMapping}s
 * ({@code beacon/keybindings/list} and {@code beacon/keybindings/control}).
 *
 * <p>Self-protection invariant: rejects any {@code beacon/keybindings/control} call targeting
 * {@link BeaconKeyMappings#ABORT_AI} ({@code key.beacon.abort_ai}) with {@code INVALID_PARAMS}.</p>
 */
public final class KeyMappingService {

    public JsonObject list(Minecraft client, String filter, boolean onlyModified) {
        if (client.options == null || client.options.keyMappings == null) {
            throw new RpcException(RpcErrorCode.EXECUTION_ERROR, "Client options/keyMappings are not initialized");
        }
        String normalizedFilter = filter != null && !filter.isBlank()
                ? filter.trim().toLowerCase(Locale.ROOT)
                : null;

        JsonArray items = new JsonArray();
        for (KeyMapping mapping : client.options.keyMappings) {
            if (onlyModified && mapping.isDefault()) {
                continue;
            }
            String name = mapping.getName();
            if (normalizedFilter != null && !name.toLowerCase(Locale.ROOT).contains(normalizedFilter)) {
                continue;
            }
            items.add(describeMapping(mapping));
        }

        JsonObject result = new JsonObject();
        result.addProperty("count", items.size());
        result.add("keyMappings", items);
        return result;
    }

    public JsonObject control(Minecraft client, SafetyController safety, RpcContext ctx) {
        if (client.options == null || client.options.keyMappings == null) {
            throw new RpcException(RpcErrorCode.EXECUTION_ERROR, "Client options/keyMappings are not initialized");
        }

        String name = ctx.reqString("name").trim();
        String action = ctx.reqString("action").trim().toLowerCase(Locale.ROOT);

        if (BeaconKeyMappings.ABORT_KEY_NAME.equalsIgnoreCase(name)) {
            throw new RpcException(
                    RpcErrorCode.INVALID_PARAMS,
                    "Keybinding '" + BeaconKeyMappings.ABORT_KEY_NAME + "' is protected and cannot be modified or triggered by AI"
            );
        }

        KeyMapping target = findMapping(client.options.keyMappings, name);
        if (target == null) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "KeyMapping not found: '" + name + "'");
        }
        if (BeaconKeyMappings.isProtectedMapping(target)) {
            throw new RpcException(
                    RpcErrorCode.INVALID_PARAMS,
                    "Keybinding '" + BeaconKeyMappings.ABORT_KEY_NAME + "' is protected and cannot be modified or triggered by AI"
            );
        }

        return switch (action) {
            case "set_down" -> {
                boolean down = ctx.optBoolean("down", true);
                InputConstants.Key boundKey = KeyMappingHelper.getBoundKeyOf(target);
                try (var ignored = SyntheticInputContext.enter()) {
                    KeyMapping.set(boundKey, down);
                    target.setDown(down);
                }
                JsonObject res = describeMapping(target);
                res.addProperty("action", "set_down");
                yield res;
            }
            case "click" -> {
                int count = ctx.optInt("count", 1);
                if (count < 1 || count > 20) {
                    throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Parameter 'count' must be between 1 and 20");
                }
                InputConstants.Key boundKey = KeyMappingHelper.getBoundKeyOf(target);
                try (var ignored = SyntheticInputContext.enter()) {
                    for (int i = 0; i < count; i++) {
                        KeyMapping.click(boundKey);
                    }
                }
                JsonObject res = describeMapping(target);
                res.addProperty("action", "click");
                res.addProperty("count", count);
                yield res;
            }
            case "rebind" -> {
                String keyName = ctx.reqString("key").trim();
                InputConstants.Key newKey;
                if ("unknown".equalsIgnoreCase(keyName) || "unbound".equalsIgnoreCase(keyName)
                        || "key.keyboard.unknown".equalsIgnoreCase(keyName)) {
                    newKey = InputConstants.UNKNOWN;
                } else {
                    InputService.ResolvedKey resolved = InputService.resolveKey(keyName, "name");
                    newKey = BeaconCompat.get().keyboardInputType().getOrCreate(resolved.scancode());
                }
                target.setKey(newKey);
                KeyMapping.resetMapping();
                client.options.save();
                BeaconKeyMappings.syncAbortKeyLabel(safety);

                JsonObject res = describeMapping(target);
                res.addProperty("action", "rebind");
                yield res;
            }
            default -> throw new RpcException(
                    RpcErrorCode.INVALID_PARAMS,
                    "Unknown keybinding action '" + action + "'; expected set_down, click, or rebind"
            );
        };
    }

    private static KeyMapping findMapping(KeyMapping[] mappings, String query) {
        String lower = query.toLowerCase(Locale.ROOT);
        for (KeyMapping mapping : mappings) {
            if (mapping.getName().equalsIgnoreCase(query)) {
                return mapping;
            }
        }
        for (KeyMapping mapping : mappings) {
            if (mapping.getName().toLowerCase(Locale.ROOT).contains(lower)) {
                return mapping;
            }
        }
        return null;
    }

    private static JsonObject describeMapping(KeyMapping mapping) {
        InputConstants.Key boundKey = KeyMappingHelper.getBoundKeyOf(mapping);
        JsonObject obj = new JsonObject();
        obj.addProperty("name", mapping.getName());
        obj.addProperty("category", mapping.getCategory().id().toString());
        obj.addProperty("boundKey", boundKey != null ? boundKey.getName() : mapping.saveString());
        obj.addProperty("boundKeyDisplay", mapping.getTranslatedKeyMessage().getString());
        obj.addProperty("defaultKey", mapping.getDefaultKey().getName());
        obj.addProperty("isDown", mapping.isDown());
        obj.addProperty("isUnbound", mapping.isUnbound());
        obj.addProperty("isDefault", mapping.isDefault());
        obj.addProperty("protected", BeaconKeyMappings.isProtectedMapping(mapping));
        return obj;
    }
}
