package dev.akkariin.beacon.service.world;

import com.google.gson.JsonObject;
import dev.akkariin.beacon.ipc.RpcContext;
import dev.akkariin.beacon.ipc.RpcErrorCode;
import dev.akkariin.beacon.ipc.RpcException;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.MultiPlayerGameMode;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.commands.arguments.EntityAnchorArgument;
import net.minecraft.network.chat.Component;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.SwingAnimation;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.Vec3;

import java.util.Locale;
import java.util.UUID;

/**
 * R1 service for direct player control actions ({@code beacon/player/control}).
 */
public final class PlayerControlService {

    public JsonObject control(Minecraft client, RpcContext ctx) {
        String action = ctx.reqString("action").trim().toLowerCase(Locale.ROOT);
        if ("disconnect".equals(action)) {
            return disconnect(client, ctx.optString("reason", "Disconnected by Beacon MCP"));
        }

        LocalPlayer player = client.player;
        ClientLevel level = client.level;
        if (player == null || level == null) {
            throw new RpcException(RpcErrorCode.NOT_IN_WORLD, "Player is not currently in a world");
        }

        return switch (action) {
            case "set_hotbar_slot" -> setHotbarSlot(player, ctx.reqInt("slot"));
            case "look_at" -> lookAt(player, ctx);
            case "attack_entity" -> attackEntity(client, player, level, ctx);
            case "interact_entity" -> interactEntity(client, player, level, ctx);
            case "swing_hand" -> swingHand(player, ctx.optString("hand", "main"));
            default -> throw new RpcException(
                    RpcErrorCode.INVALID_PARAMS,
                    "Unknown player control action '" + action + "'"
            );
        };
    }

    private static JsonObject setHotbarSlot(LocalPlayer player, int slot) {
        if (slot < 0 || slot > 8) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Hotbar slot must be between 0 and 8");
        }
        player.getInventory().setSelectedSlot(slot);
        JsonObject res = new JsonObject();
        res.addProperty("action", "set_hotbar_slot");
        res.addProperty("selectedSlot", player.getInventory().getSelectedSlot());
        return res;
    }

    public record LookTarget(boolean useCoords, double x, double y, double z, float yaw, float pitch) {
    }

    private static JsonObject lookAt(LocalPlayer player, RpcContext ctx) {
        LookTarget target = parseLookTarget(ctx, player.getYRot(), player.getXRot());
        if (target.useCoords()) {
            player.lookAt(EntityAnchorArgument.Anchor.EYES, new Vec3(target.x(), target.y(), target.z()));
        } else {
            player.setYRot(target.yaw());
            player.setXRot(target.pitch());
        }

        JsonObject res = new JsonObject();
        res.addProperty("action", "look_at");
        res.addProperty("yaw", player.getYRot());
        res.addProperty("pitch", player.getXRot());
        return res;
    }

    public static LookTarget parseLookTarget(RpcContext ctx, float defaultYaw, float defaultPitch) {
        boolean hasCoords = ctx.hasParam("x") || ctx.hasParam("y") || ctx.hasParam("z");
        boolean hasAngles = ctx.hasParam("yaw") || ctx.hasParam("pitch");

        if (hasCoords) {
            double x = requireFinite(ctx.reqDouble("x"), "x");
            double y = requireFinite(ctx.reqDouble("y"), "y");
            double z = requireFinite(ctx.reqDouble("z"), "z");
            return new LookTarget(true, x, y, z, defaultYaw, defaultPitch);
        }
        if (hasAngles) {
            float yaw = requireFiniteFloat(ctx.optDouble("yaw", defaultYaw), "yaw");
            float pitch = clampPitch(requireFiniteFloat(ctx.optDouble("pitch", defaultPitch), "pitch"));
            return new LookTarget(false, 0.0, 0.0, 0.0, yaw, pitch);
        }
        throw new RpcException(
                RpcErrorCode.INVALID_PARAMS,
                "look_at requires either (x, y, z) or (yaw, pitch)"
        );
    }

    public static double requireFinite(double value, String paramName) {
        if (!Double.isFinite(value)) {
            throw new RpcException(
                    RpcErrorCode.INVALID_PARAMS,
                    "Parameter '" + paramName + "' must be a finite number"
            );
        }
        return value;
    }

    public static float requireFiniteFloat(double value, String paramName) {
        requireFinite(value, paramName);
        float f = (float) value;
        if (!Float.isFinite(f)) {
            throw new RpcException(
                    RpcErrorCode.INVALID_PARAMS,
                    "Parameter '" + paramName + "' overflows float range"
            );
        }
        return f;
    }

    private static JsonObject attackEntity(Minecraft client, LocalPlayer player, ClientLevel level, RpcContext ctx) {
        MultiPlayerGameMode gameMode = client.gameMode;
        if (gameMode == null) {
            throw new RpcException(RpcErrorCode.NOT_IN_WORLD, "GameMode is not initialized");
        }
        Entity target = resolveEntity(level, ctx);
        gameMode.attack(player, target);
        ItemStack mainHand = player.getMainHandItem();
        SwingAnimation anim = mainHand.isEmpty() ? SwingAnimation.DEFAULT : mainHand.getAttackAnimation();
        player.swing(InteractionHand.MAIN_HAND, anim, false);

        JsonObject res = new JsonObject();
        res.addProperty("action", "attack_entity");
        res.addProperty("entityId", target.getId());
        res.addProperty("uuid", target.getUUID().toString());
        return res;
    }

    private static JsonObject interactEntity(Minecraft client, LocalPlayer player, ClientLevel level, RpcContext ctx) {
        MultiPlayerGameMode gameMode = client.gameMode;
        if (gameMode == null) {
            throw new RpcException(RpcErrorCode.NOT_IN_WORLD, "GameMode is not initialized");
        }
        Entity target = resolveEntity(level, ctx);
        InteractionHand hand = parseHand(ctx.optString("hand", "main"));
        EntityHitResult hit = new EntityHitResult(target, target.position());
        InteractionResult result = gameMode.interact(player, target, hit, hand);

        JsonObject res = new JsonObject();
        res.addProperty("action", "interact_entity");
        res.addProperty("entityId", target.getId());
        res.addProperty("uuid", target.getUUID().toString());
        res.addProperty("hand", hand == InteractionHand.OFF_HAND ? "off" : "main");
        res.addProperty("consumed", result.consumesAction());
        res.addProperty("result", result.toString());
        return res;
    }

    private static JsonObject swingHand(LocalPlayer player, String handStr) {
        InteractionHand hand = parseHand(handStr);
        ItemStack stack = player.getItemInHand(hand);
        SwingAnimation anim = stack.isEmpty() ? SwingAnimation.DEFAULT : stack.getAttackAnimation();
        boolean started = player.swing(hand, anim, false);

        JsonObject res = new JsonObject();
        res.addProperty("action", "swing_hand");
        res.addProperty("hand", hand == InteractionHand.OFF_HAND ? "off" : "main");
        res.addProperty("started", started);
        return res;
    }

    private static JsonObject disconnect(Minecraft client, String reason) {
        if (client.level == null && client.getConnection() == null) {
            throw new RpcException(RpcErrorCode.NOT_IN_WORLD, "Client is not connected to a world or server");
        }
        client.disconnectFromWorld(Component.literal(reason != null && !reason.isBlank()
                ? reason
                : "Disconnected by Beacon MCP"));
        JsonObject res = new JsonObject();
        res.addProperty("action", "disconnect");
        res.addProperty("disconnected", true);
        return res;
    }

    private static Entity resolveEntity(ClientLevel level, RpcContext ctx) {
        if (ctx.hasParam("entityId")) {
            int id = ctx.reqInt("entityId");
            Entity e = level.getEntity(id);
            if (e == null) {
                throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Entity not found for entityId=" + id);
            }
            return e;
        }
        if (ctx.hasParam("uuid")) {
            UUID uuid;
            try {
                uuid = UUID.fromString(ctx.reqString("uuid").trim());
            } catch (IllegalArgumentException ex) {
                throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Invalid entity UUID", ex);
            }
            for (Entity e : level.entitiesForRendering()) {
                if (uuid.equals(e.getUUID())) {
                    return e;
                }
            }
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Entity not found for uuid=" + uuid);
        }
        throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Either 'entityId' or 'uuid' is required");
    }

    private static InteractionHand parseHand(String handStr) {
        if (handStr == null) {
            return InteractionHand.MAIN_HAND;
        }
        return switch (handStr.trim().toLowerCase(Locale.ROOT)) {
            case "main", "main_hand" -> InteractionHand.MAIN_HAND;
            case "off", "off_hand" -> InteractionHand.OFF_HAND;
            default -> throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Invalid hand '" + handStr + "'; expected main or off");
        };
    }

    public static float clampPitch(float pitch) {
        return Math.max(-90.0F, Math.min(90.0F, pitch));
    }

    public static float[] computeLookAngles(double dx, double dy, double dz) {
        double horiz = Math.sqrt(dx * dx + dz * dz);
        float yaw = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0);
        float pitch = clampPitch((float) (-Math.toDegrees(Math.atan2(dy, horiz))));
        return new float[]{yaw, pitch};
    }
}
