/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.service.debug;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.spongepowered.asm.mixin.MixinEnvironment;
import org.spongepowered.asm.mixin.Mixins;
import org.spongepowered.asm.mixin.extensibility.IMixinConfig;
import org.spongepowered.asm.mixin.transformer.Config;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * R3 SpongePowered Mixin environment & config audit service.
 */
public final class MixinAuditService {

    public JsonObject audit() {
        JsonObject res = new JsonObject();
        try {
            MixinEnvironment env = MixinEnvironment.getCurrentEnvironment();
            res.addProperty("available", true);
            res.addProperty("mixinVersion", env.getVersion());
            res.addProperty("phase", env.getPhase() != null ? env.getPhase().toString() : "UNKNOWN");
            res.addProperty("side", env.getSide() != null ? env.getSide().name() : "UNKNOWN");
            res.addProperty("obfuscationContext", env.getObfuscationContext());

            Map<String, JsonObject> configsByName = new LinkedHashMap<>();
            Set<String> allTargets = new LinkedHashSet<>();

            // 1. Active configs from MixinTransformer -> MixinProcessor#configs (and pendingConfigs)
            collectProcessorConfigs(env.getActiveTransformer(), configsByName, allTargets);

            // 2. Fallback: Mixins.getConfigs() (contains unvisited/global Config handles)
            try {
                Set<Config> globalConfigs = Mixins.getConfigs();
                if (globalConfigs != null) {
                    for (Config cfg : globalConfigs) {
                        if (cfg == null) {
                            continue;
                        }
                        IMixinConfig im = cfg.getConfig();
                        if (im != null) {
                            addIMixinConfig(im, cfg.isVisited(), configsByName, allTargets);
                        } else if (cfg.getName() != null) {
                            configsByName.computeIfAbsent(cfg.getName(), n -> minimalConfigJson(n, cfg.isVisited()));
                        }
                    }
                }
            } catch (Throwable ignored) {
            }

            // 3. Fallback: MixinEnvironment#getMixinConfigs()
            try {
                List<String> envConfigNames = env.getMixinConfigs();
                if (envConfigNames != null) {
                    for (String name : envConfigNames) {
                        if (name != null && !name.isBlank()) {
                            configsByName.computeIfAbsent(name, n -> minimalConfigJson(n, true));
                        }
                    }
                }
            } catch (Throwable ignored) {
            }

            JsonArray configArray = new JsonArray();
            for (JsonObject cfgObj : configsByName.values()) {
                configArray.add(cfgObj);
            }

            res.addProperty("configCount", configArray.size());
            res.addProperty("totalUniqueTargets", allTargets.size());
            res.add("configs", configArray);
        } catch (Throwable t) {
            res.addProperty("available", false);
            res.addProperty("reason", t.getClass().getSimpleName() + ": " + t.getMessage());
            res.addProperty("configCount", 0);
            res.addProperty("totalUniqueTargets", 0);
            res.add("configs", new JsonArray());
        }
        return res;
    }

    private static void collectProcessorConfigs(
            Object transformer,
            Map<String, JsonObject> configsByName,
            Set<String> allTargets
    ) {
        if (transformer == null) {
            return;
        }
        try {
            Field processorField = findField(transformer.getClass(), "processor");
            if (processorField == null) {
                return;
            }
            processorField.setAccessible(true);
            Object processor = processorField.get(transformer);
            if (processor == null) {
                return;
            }

            for (String listFieldName : new String[]{"configs", "pendingConfigs"}) {
                Field listField = findField(processor.getClass(), listFieldName);
                if (listField == null) {
                    continue;
                }
                listField.setAccessible(true);
                Object raw = listField.get(processor);
                if (raw instanceof Collection<?> col) {
                    for (Object item : col) {
                        if (item instanceof IMixinConfig im) {
                            Boolean visited = readVisited(item);
                            addIMixinConfig(im, visited != null ? visited : "configs".equals(listFieldName),
                                    configsByName, allTargets);
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static void addIMixinConfig(
            IMixinConfig im,
            boolean visited,
            Map<String, JsonObject> configsByName,
            Set<String> allTargets
    ) {
        String name = im.getName();
        if (name == null || name.isBlank()) {
            return;
        }
        JsonObject cfgObj = new JsonObject();
        cfgObj.addProperty("name", name);
        cfgObj.addProperty("visited", visited);
        cfgObj.addProperty("mixinPackage", im.getMixinPackage());
        cfgObj.addProperty("priority", im.getPriority());
        cfgObj.addProperty("required", im.isRequired());

        Integer mixinCount = readMixinCount(im);
        if (mixinCount != null) {
            cfgObj.addProperty("mixinCount", mixinCount);
        }

        Set<String> targets = im.getTargets();
        int targetCount = targets != null ? targets.size() : 0;
        cfgObj.addProperty("targetCount", targetCount);
        JsonArray targetArr = new JsonArray();
        if (targets != null) {
            List<String> sortedTargets = new ArrayList<>(targets);
            Collections.sort(sortedTargets);
            for (String target : sortedTargets) {
                targetArr.add(target);
                allTargets.add(target);
            }
        }
        cfgObj.add("targets", targetArr);

        // Prefer richer entry over any minimal placeholder
        configsByName.put(name, cfgObj);
    }

    private static JsonObject minimalConfigJson(String name, boolean visited) {
        JsonObject obj = new JsonObject();
        obj.addProperty("name", name);
        obj.addProperty("visited", visited);
        obj.addProperty("targetCount", 0);
        obj.add("targets", new JsonArray());
        return obj;
    }

    private static Boolean readVisited(Object mixinConfig) {
        try {
            Method m = mixinConfig.getClass().getDeclaredMethod("isVisited");
            m.setAccessible(true);
            Object v = m.invoke(mixinConfig);
            return v instanceof Boolean b ? b : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Integer readMixinCount(Object mixinConfig) {
        try {
            Field f = findField(mixinConfig.getClass(), "mixins");
            if (f != null) {
                f.setAccessible(true);
                Object v = f.get(mixinConfig);
                if (v instanceof Collection<?> c) {
                    return c.size();
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static Field findField(Class<?> cls, String name) {
        Class<?> cur = cls;
        while (cur != null && cur != Object.class) {
            try {
                return cur.getDeclaredField(name);
            } catch (NoSuchFieldException ignored) {
                cur = cur.getSuperclass();
            }
        }
        return null;
    }
}
