/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.service.world;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.akkariin.beacon.ipc.RpcErrorCode;
import dev.akkariin.beacon.ipc.RpcException;
import net.minecraft.client.Minecraft;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * R1 service for querying Minecraft built-in and dynamic registries ({@code beacon/registries/query}).
 */
public final class RegistryService {

    public static final int DEFAULT_LIMIT = 100;
    public static final int MAX_LIMIT = 500;

    public static final Set<String> SUPPORTED_REGISTRIES = Set.of(
            "block",
            "item",
            "entity_type",
            "biome",
            "mob_effect",
            "enchantment",
            "data_component_type"
    );

    public JsonObject queryRegistry(
            Minecraft client,
            String registryName,
            String filter,
            int offset,
            int limit
    ) {
        if (registryName == null || registryName.isBlank()) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Parameter 'registry' is required");
        }
        String key = registryName.trim().toLowerCase(Locale.ROOT);
        if (!SUPPORTED_REGISTRIES.contains(key)) {
            throw new RpcException(
                    RpcErrorCode.INVALID_PARAMS,
                    "Unsupported registry '" + registryName + "'; expected one of " + SUPPORTED_REGISTRIES
            );
        }
        if (offset < 0) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Parameter 'offset' must be >= 0");
        }
        int effectiveLimit = clampLimit(limit);

        Registry<?> registry = resolveRegistry(client, key);
        List<String> ids = new ArrayList<>(registry.keySet().size());
        for (Identifier id : registry.keySet()) {
            ids.add(id.toString());
        }
        return paginateIdentifiers(key, ids, filter, offset, effectiveLimit);
    }

    private static Registry<?> resolveRegistry(Minecraft client, String key) {
        return switch (key) {
            case "block" -> BuiltInRegistries.BLOCK;
            case "item" -> BuiltInRegistries.ITEM;
            case "entity_type" -> BuiltInRegistries.ENTITY_TYPE;
            case "mob_effect" -> BuiltInRegistries.MOB_EFFECT;
            case "data_component_type" -> BuiltInRegistries.DATA_COMPONENT_TYPE;
            case "biome" -> lookupDynamicRegistry(client, Registries.BIOME, "biome");
            case "enchantment" -> lookupDynamicRegistry(client, Registries.ENCHANTMENT, "enchantment");
            default -> throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Unsupported registry: " + key);
        };
    }

    private static Registry<?> lookupDynamicRegistry(
            Minecraft client,
            net.minecraft.resources.ResourceKey<? extends Registry<?>> resourceKey,
            String name
    ) {
        RegistryAccess access = null;
        if (client.level != null) {
            access = client.level.registryAccess();
        } else if (client.getConnection() != null) {
            access = client.getConnection().registryAccess();
        }
        if (access == null) {
            throw new RpcException(
                    RpcErrorCode.NOT_IN_WORLD,
                    "Dynamic registry '" + name + "' requires an active world or server connection"
            );
        }
        Optional<? extends Registry<?>> opt = access.lookup(resourceKey);
        if (opt.isEmpty()) {
            throw new RpcException(RpcErrorCode.EXECUTION_ERROR, "Dynamic registry '" + name + "' not present");
        }
        return opt.get();
    }

    public static JsonObject paginateIdentifiers(
            String registryName,
            Collection<String> rawIds,
            String filter,
            int offset,
            int limit
    ) {
        String normalizedFilter = filter != null && !filter.isBlank()
                ? filter.trim().toLowerCase(Locale.ROOT)
                : null;

        List<String> filtered = new ArrayList<>();
        for (String id : rawIds) {
            if (normalizedFilter == null || id.toLowerCase(Locale.ROOT).contains(normalizedFilter)) {
                filtered.add(id);
            }
        }
        filtered.sort(String::compareTo);

        int total = filtered.size();
        int from = Math.min(offset, total);
        int to = Math.min(from + clampLimit(limit), total);

        JsonArray entries = new JsonArray();
        for (int i = from; i < to; i++) {
            entries.add(filtered.get(i));
        }

        JsonObject result = new JsonObject();
        result.addProperty("registry", registryName);
        result.addProperty("total", total);
        result.addProperty("offset", offset);
        result.addProperty("limit", clampLimit(limit));
        result.addProperty("returned", entries.size());
        result.add("entries", entries);
        return result;
    }

    public static int clampLimit(int limit) {
        if (limit <= 0) {
            return DEFAULT_LIMIT;
        }
        return Math.min(limit, MAX_LIMIT);
    }
}
