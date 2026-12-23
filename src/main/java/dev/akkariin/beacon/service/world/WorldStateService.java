package dev.akkariin.beacon.service.world;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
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
