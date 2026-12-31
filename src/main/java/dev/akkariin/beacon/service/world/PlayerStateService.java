/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.service.world;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import dev.akkariin.beacon.compat.BeaconCompat;
import dev.akkariin.beacon.ipc.RpcErrorCode;
import dev.akkariin.beacon.ipc.RpcException;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.level.GameType;
import net.minecraft.world.phys.Vec3;

/**
 * R1 service for querying local player state ({@code beacon/player/get}).
 */
public final class PlayerStateService {

    public JsonObject getPlayerState(Minecraft client) {
        LocalPlayer player = client.player;
        if (player == null) {
            throw new RpcException(RpcErrorCode.NOT_IN_WORLD, "Player is not currently in a world");
        }

        JsonObject result = new JsonObject();
        result.addProperty("name", player.getName().getString());
        result.addProperty("uuid", player.getUUID().toString());
        result.addProperty("entityId", player.getId());

        result.add("pos", vec3Json(player.position()));
        result.add("vel", vec3Json(player.getDeltaMovement()));
        result.addProperty("yaw", player.getYRot());
        result.addProperty("pitch", player.getXRot());

        result.addProperty("health", player.getHealth());
        result.addProperty("maxHealth", player.getMaxHealth());
        result.addProperty("absorption", player.getAbsorptionAmount());
        result.addProperty("food", player.getFoodData().getFoodLevel());
        result.addProperty("saturation", player.getFoodData().getSaturationLevel());
        result.addProperty("airSupply", player.getAirSupply());
        result.addProperty("maxAirSupply", player.getMaxAirSupply());
        result.addProperty("hurtTime", player.hurtTime);
        result.addProperty("fallDistance", player.fallDistance);
        result.addProperty("attackStrengthScale", player.getAttackStrengthScale(0.5F));
        result.addProperty("xpLevel", player.experienceLevel);

        GameType mode = client.gameMode != null ? client.gameMode.getPlayerMode() : null;
        result.addProperty("gameMode", mode != null ? mode.getName() : "unknown");

        if (client.level != null) {
            result.addProperty("dimension", client.level.dimension().identifier().toString());
        } else {
            result.add("dimension", JsonNull.INSTANCE);
        }

        JsonObject flags = new JsonObject();
        flags.addProperty("onGround", player.onGround());
        flags.addProperty("sneaking", player.isShiftKeyDown());
        flags.addProperty("sprinting", player.isSprinting());
        flags.addProperty("swimming", player.isSwimming());
        flags.addProperty("flying", player.getAbilities().flying);
        flags.addProperty("inWater", player.isInWater());
        flags.addProperty("inLava", player.isInLava());
        flags.addProperty("onFire", player.isOnFire());
        flags.addProperty("usingItem", player.isUsingItem());
        flags.addProperty("useItemRemainingTicks", player.getUseItemRemainingTicks());
        flags.addProperty("sleeping", player.isSleeping());
        flags.addProperty("deadOrDying", player.isDeadOrDying());
        flags.addProperty("riding", player.isPassenger());
        result.add("flags", flags);

        Entity vehicle = player.getVehicle();
        if (vehicle != null) {
            Identifier vehId = BuiltInRegistries.ENTITY_TYPE.getKey(vehicle.getType());
            result.addProperty("vehicleType", vehId != null ? vehId.toString() : "unknown");
        } else {
            result.add("vehicleType", JsonNull.INSTANCE);
        }

        Screen activeScreen = BeaconCompat.get().getScreen(client);
        result.addProperty("hasActiveScreen", activeScreen != null);
        if (activeScreen != null) {
            result.addProperty("activeScreenClass", activeScreen.getClass().getName());
        } else {
            result.add("activeScreenClass", JsonNull.INSTANCE);
        }
        result.add("cursorItem", player.containerMenu != null
                ? InventoryService.describeItemStack(player.containerMenu.getCarried())
                : JsonNull.INSTANCE);

        Inventory inventory = player.getInventory();
        result.addProperty("selectedSlot", inventory.getSelectedSlot());
        result.add("mainHand", InventoryService.describeItemStack(player.getMainHandItem()));
        result.add("offHand", InventoryService.describeItemStack(player.getOffhandItem()));

        JsonArray effects = new JsonArray();
        for (MobEffectInstance effect : player.getActiveEffects()) {
            JsonObject effObj = new JsonObject();
            Identifier effectId = BuiltInRegistries.MOB_EFFECT.getKey(effect.getEffect().value());
            effObj.addProperty("id", effectId != null ? effectId.toString() : effect.getEffect().getRegisteredName());
            effObj.addProperty("amplifier", effect.getAmplifier());
            effObj.addProperty("duration", effect.getDuration());
            effObj.addProperty("infinite", effect.isInfiniteDuration());
            effObj.addProperty("ambient", effect.isAmbient());
            effObj.addProperty("visible", effect.isVisible());
            effects.add(effObj);
        }
        result.add("activeEffects", effects);
        return result;
    }

    static JsonObject vec3Json(Vec3 vec) {
        JsonObject obj = new JsonObject();
        obj.addProperty("x", vec.x);
        obj.addProperty("y", vec.y);
        obj.addProperty("z", vec.z);
        return obj;
    }
}
