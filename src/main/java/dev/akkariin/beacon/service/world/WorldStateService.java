/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.service.world;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import dev.akkariin.beacon.ipc.RpcContext;
import dev.akkariin.beacon.ipc.RpcErrorCode;
import dev.akkariin.beacon.ipc.RpcException;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.HitResult;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * R1 service for querying world state, crosshair hit result, and nearby entities ({@code beacon/world/get}).
 */
public final class WorldStateService {

    public static final double DEFAULT_ENTITY_RADIUS = 32.0;
    public static final double MAX_ENTITY_RADIUS = 128.0;
    public static final int DEFAULT_ENTITY_LIMIT = 50;
    public static final int MAX_ENTITY_LIMIT = 500;
    public static final int MAX_BLOCK_RADIUS = 8;
    public static final int MAX_BLOCK_VOLUME = 4096;
    public static final int MAX_BLOCK_RESULTS = 512;

    public JsonObject getWorldState(
            Minecraft client,
            double requestedRadius,
            int requestedLimit,
            String entityTypeFilter
    ) {
        ClientLevel level = client.level;
        LocalPlayer player = client.player;
        if (level == null || player == null) {
            throw new RpcException(RpcErrorCode.NOT_IN_WORLD, "Client is not currently in a world");
        }

        double radius = clampRadius(requestedRadius);
        int limit = clampLimit(requestedLimit);
        String normalizedFilter = entityTypeFilter != null && !entityTypeFilter.isBlank()
                ? entityTypeFilter.trim().toLowerCase(Locale.ROOT)
                : null;

        JsonObject result = new JsonObject();
        result.addProperty("dimension", level.dimension().identifier().toString());
        result.addProperty("gameTime", level.getLevelData().getGameTime());
        result.addProperty("dayTime", level.getDefaultClockTime());

        JsonObject weather = new JsonObject();
        weather.addProperty("isRaining", level.isRaining());
        weather.addProperty("isThundering", level.isThundering());
        weather.addProperty("rainLevel", level.getRainLevel(1.0F));
        weather.addProperty("thunderLevel", level.getThunderLevel(1.0F));
        result.add("weather", weather);

        result.addProperty("loadedChunkCount", level.getChunkSource().getLoadedChunksCount());
        result.add("hitResult", serializeHitResult(client.hitResult, level));

        double radiusSq = radius * radius;
        List<EntityDistance> candidates = new ArrayList<>();
        for (Entity entity : level.entitiesForRendering()) {
            if (entity == player) {
                continue;
            }
            double distSq = entity.distanceToSqr(player);
            if (distSq > radiusSq) {
                continue;
            }
            Identifier typeId = BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType());
            String typeName = typeId != null ? typeId.toString() : "unknown";
            if (normalizedFilter != null && !typeName.toLowerCase(Locale.ROOT).contains(normalizedFilter)) {
                continue;
            }
            candidates.add(new EntityDistance(entity, typeName, Math.sqrt(distSq)));
        }

        candidates.sort(Comparator.comparingDouble(EntityDistance::distance));

        JsonArray nearby = new JsonArray();
        int count = Math.min(limit, candidates.size());
        for (int i = 0; i < count; i++) {
            EntityDistance entry = candidates.get(i);
            Entity entity = entry.entity();
            JsonObject eObj = new JsonObject();
            eObj.addProperty("id", entity.getId());
            eObj.addProperty("uuid", entity.getUUID().toString());
            eObj.addProperty("type", entry.type());
            eObj.addProperty("name", entity.getName().getString());
            eObj.add("pos", PlayerStateService.vec3Json(entity.position()));
            eObj.addProperty("distance", entry.distance());
            if (entity instanceof LivingEntity living) {
                eObj.addProperty("health", living.getHealth());
                eObj.addProperty("maxHealth", living.getMaxHealth());
            } else {
                eObj.add("health", JsonNull.INSTANCE);
            }
            nearby.add(eObj);
        }
        result.add("nearbyEntities", nearby);
        result.addProperty("totalMatchedEntities", candidates.size());
        return result;
    }

    private static JsonObject serializeHitResult(HitResult hitResult, ClientLevel level) {
        if (hitResult == null) {
            return null;
        }
        JsonObject obj = new JsonObject();
        obj.addProperty("type", hitResult.getType().name());
        obj.add("location", PlayerStateService.vec3Json(hitResult.getLocation()));
        if (hitResult instanceof BlockHitResult blockHit) {
            BlockPos pos = blockHit.getBlockPos();
            JsonObject posObj = new JsonObject();
            posObj.addProperty("x", pos.getX());
            posObj.addProperty("y", pos.getY());
            posObj.addProperty("z", pos.getZ());
            obj.add("blockPos", posObj);
            obj.addProperty("direction", blockHit.getDirection().getName());
            BlockState state = level.getBlockState(pos);
            Identifier blockId = BuiltInRegistries.BLOCK.getKey(state.getBlock());
            obj.addProperty("blockId", blockId != null ? blockId.toString() : "unknown");
            obj.addProperty("blockState", state.toString());
        } else if (hitResult instanceof EntityHitResult entityHit) {
            Entity target = entityHit.getEntity();
            Identifier typeId = BuiltInRegistries.ENTITY_TYPE.getKey(target.getType());
            obj.addProperty("entityId", target.getId());
            obj.addProperty("entityUuid", target.getUUID().toString());
            obj.addProperty("entityType", typeId != null ? typeId.toString() : "unknown");
            obj.addProperty("entityName", target.getName().getString());
        }
        return obj;
    }

    public JsonObject getBlocks(Minecraft client, RpcContext ctx) {
        ClientLevel level = client.level;
        LocalPlayer player = client.player;
        if (level == null || player == null) {
            throw new RpcException(RpcErrorCode.NOT_IN_WORLD, "Client is not currently in a world");
        }

        boolean excludeAir = ctx.optBoolean("excludeAir", false);
        String filterRaw = ctx.optString("filter", null);
        String filter = filterRaw != null && !filterRaw.isBlank() ? filterRaw.trim().toLowerCase(Locale.ROOT) : null;
        int limit = Math.clamp(ctx.optInt("limit", 256), 1, MAX_BLOCK_RESULTS);

        int minX, minY, minZ, maxX, maxY, maxZ;
        if (ctx.hasParam("x") && ctx.hasParam("y") && ctx.hasParam("z")) {
            minX = maxX = ctx.reqInt("x");
            minY = maxY = ctx.reqInt("y");
            minZ = maxZ = ctx.reqInt("z");
        } else if (ctx.hasParam("from") && ctx.hasParam("to")) {
            JsonObject from = requireObj(ctx, "from");
            JsonObject to = requireObj(ctx, "to");
            int fx = from.get("x").getAsInt();
            int fy = from.get("y").getAsInt();
            int fz = from.get("z").getAsInt();
            int tx = to.get("x").getAsInt();
            int ty = to.get("y").getAsInt();
            int tz = to.get("z").getAsInt();
            minX = Math.min(fx, tx);
            maxX = Math.max(fx, tx);
            minY = Math.min(fy, ty);
            maxY = Math.max(fy, ty);
            minZ = Math.min(fz, tz);
            maxZ = Math.max(fz, tz);
        } else {
            int radius = Math.clamp(ctx.optInt("radius", 3), 0, MAX_BLOCK_RADIUS);
            BlockPos center = player.blockPosition();
            if (ctx.hasParam("center")) {
                JsonObject c = requireObj(ctx, "center");
                center = new BlockPos(c.get("x").getAsInt(), c.get("y").getAsInt(), c.get("z").getAsInt());
            }
            minX = center.getX() - radius;
            maxX = center.getX() + radius;
            minY = center.getY() - radius;
            maxY = center.getY() + radius;
            minZ = center.getZ() - radius;
            maxZ = center.getZ() + radius;
        }

        long volume = (long) (maxX - minX + 1) * (maxY - minY + 1) * (maxZ - minZ + 1);
        if (volume <= 0 || volume > MAX_BLOCK_VOLUME) {
            throw new RpcException(
                    RpcErrorCode.INVALID_PARAMS,
                    "Block query volume must be between 1 and " + MAX_BLOCK_VOLUME + " (got " + volume + ")"
            );
        }

        JsonArray blocks = new JsonArray();
        boolean truncated = false;
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        outer:
        for (int y = minY; y <= maxY; y++) {
            for (int z = minZ; z <= maxZ; z++) {
                for (int x = minX; x <= maxX; x++) {
                    cursor.set(x, y, z);
                    if (!level.hasChunk(x >> 4, z >> 4)) {
                        if (volume == 1) {
                            JsonObject b = new JsonObject();
                            b.addProperty("x", x);
                            b.addProperty("y", y);
                            b.addProperty("z", z);
                            b.addProperty("unloaded", true);
                            blocks.add(b);
                        }
                        continue;
                    }
                    BlockState state = level.getBlockState(cursor);
                    if (excludeAir && state.isAir()) {
                        continue;
                    }
                    Identifier id = BuiltInRegistries.BLOCK.getKey(state.getBlock());
                    String blockId = id != null ? id.toString() : "unknown";
                    if (filter != null && !blockId.toLowerCase(Locale.ROOT).contains(filter)) {
                        continue;
                    }
                    if (blocks.size() >= limit) {
                        truncated = true;
                        break outer;
                    }
                    JsonObject b = new JsonObject();
                    b.addProperty("x", x);
                    b.addProperty("y", y);
                    b.addProperty("z", z);
                    b.addProperty("blockId", blockId);
                    b.addProperty("air", state.isAir());
                    b.addProperty("collidable", !state.getCollisionShape(level, cursor).isEmpty());
                    b.addProperty("fluid", !state.getFluidState().isEmpty());
                    b.addProperty("state", state.toString());
                    blocks.add(b);
                }
            }
        }

        JsonObject res = new JsonObject();
        res.addProperty("volume", volume);
        res.addProperty("count", blocks.size());
        res.addProperty("truncated", truncated);
        res.add("blocks", blocks);
        return res;
    }

    private static JsonObject requireObj(RpcContext ctx, String key) {
        var el = ctx.params().get(key);
        if (el == null || !el.isJsonObject()) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Parameter '" + key + "' must be an object with x, y, z");
        }
        JsonObject obj = el.getAsJsonObject();
        for (String coord : new String[]{"x", "y", "z"}) {
            var cEl = obj.get(coord);
            if (cEl == null || !cEl.isJsonPrimitive() || !cEl.getAsJsonPrimitive().isNumber()) {
                throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Parameter '" + key + "." + coord + "' must be an integer");
            }
        }
        return obj;
    }

    public static double clampRadius(double requestedRadius) {
        if (Double.isNaN(requestedRadius) || requestedRadius <= 0) {
            return DEFAULT_ENTITY_RADIUS;
        }
        return Math.min(requestedRadius, MAX_ENTITY_RADIUS);
    }

    public static int clampLimit(int requestedLimit) {
        if (requestedLimit <= 0) {
            return DEFAULT_ENTITY_LIMIT;
        }
        return Math.min(requestedLimit, MAX_ENTITY_LIMIT);
    }

    private record EntityDistance(Entity entity, String type, double distance) {
    }
}
