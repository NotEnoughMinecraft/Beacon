/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.service.world;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import dev.akkariin.beacon.ipc.RpcErrorCode;
import dev.akkariin.beacon.ipc.RpcException;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.component.DataComponentMap;
import net.minecraft.core.component.TypedDataComponent;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;

/**
 * R1 service for inspecting player inventory and open container menu slots ({@code beacon/inventory/get}).
 */
public final class InventoryService {

    private static final EquipmentSlot[] ARMOR_SLOTS = {
            EquipmentSlot.FEET,
            EquipmentSlot.LEGS,
            EquipmentSlot.CHEST,
            EquipmentSlot.HEAD
    };

    public JsonObject getInventory(Minecraft client) {
        LocalPlayer player = client.player;
        if (player == null) {
            throw new RpcException(RpcErrorCode.NOT_IN_WORLD, "Player is not currently in a world");
        }

        Inventory inv = player.getInventory();
        JsonObject result = new JsonObject();
        result.addProperty("selectedSlot", inv.getSelectedSlot());

        JsonArray slots = new JsonArray();
        // 0..35: hotbar + main inventory
        for (int i = 0; i < Inventory.INVENTORY_SIZE; i++) {
            slots.add(describeSlot(i, inv.getItem(i)));
        }
        // 36..39: armor (feet, legs, chest, head)
        for (int i = 0; i < ARMOR_SLOTS.length; i++) {
            slots.add(describeSlot(36 + i, player.getItemBySlot(ARMOR_SLOTS[i])));
        }
        // 40: offhand
        slots.add(describeSlot(Inventory.SLOT_OFFHAND, player.getOffhandItem()));
        result.add("slots", slots);

        JsonArray armor = new JsonArray();
        for (EquipmentSlot armorSlot : ARMOR_SLOTS) {
            JsonObject a = describeItemStack(player.getItemBySlot(armorSlot));
            a.addProperty("equipmentSlot", armorSlot.getName());
            armor.add(a);
        }
        result.add("armor", armor);
        result.add("offhand", describeItemStack(player.getOffhandItem()));

        AbstractContainerMenu openMenu = player.containerMenu;
        if (openMenu != null && openMenu != player.inventoryMenu) {
            JsonObject container = new JsonObject();
            container.addProperty("containerId", openMenu.containerId);
            container.addProperty("menuClass", openMenu.getClass().getName());
            container.add("carried", describeItemStack(openMenu.getCarried()));

            JsonArray menuSlots = new JsonArray();
            for (Slot slot : openMenu.slots) {
                JsonObject sObj = describeSlot(slot.index, slot.getItem());
                sObj.addProperty("containerSlot", slot.getContainerSlot());
                sObj.addProperty("x", slot.x);
                sObj.addProperty("y", slot.y);
                sObj.addProperty("active", slot.isActive());
                menuSlots.add(sObj);
            }
            container.add("slots", menuSlots);
            result.add("openContainer", container);
        } else {
            result.add("openContainer", JsonNull.INSTANCE);
        }

        return result;
    }

    public static JsonObject describeSlot(int slotId, ItemStack stack) {
        JsonObject obj = describeItemStack(stack);
        obj.addProperty("slotId", slotId);
        return obj;
    }

    public static JsonObject describeItemStack(ItemStack stack) {
        JsonObject obj = new JsonObject();
        if (stack == null || stack.isEmpty()) {
            obj.addProperty("empty", true);
            obj.addProperty("itemId", "minecraft:air");
            obj.addProperty("count", 0);
            obj.addProperty("damage", 0);
            obj.addProperty("maxDamage", 0);
            obj.addProperty("displayName", "");
            obj.add("componentsSummary", new JsonArray());
            return obj;
        }
        Identifier id = BuiltInRegistries.ITEM.getKey(stack.getItem());
        obj.addProperty("empty", false);
        obj.addProperty("itemId", id != null ? id.toString() : "unknown");
        obj.addProperty("count", stack.getCount());
        obj.addProperty("damage", stack.getDamageValue());
        obj.addProperty("maxDamage", stack.getMaxDamage());
        obj.addProperty("displayName", stack.getHoverName().getString());

        JsonArray components = new JsonArray();
        DataComponentMap map = stack.getComponents();
        for (TypedDataComponent<?> entry : map) {
            Identifier compId = BuiltInRegistries.DATA_COMPONENT_TYPE.getKey(entry.type());
            String key = compId != null ? compId.toString() : entry.type().toString();
            components.add(key);
        }
        obj.add("componentsSummary", components);
        return obj;
    }
}
