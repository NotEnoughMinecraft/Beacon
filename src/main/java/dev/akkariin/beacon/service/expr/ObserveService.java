/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.service.expr;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import dev.akkariin.beacon.ipc.ClientThreadExecutor;
import dev.akkariin.beacon.ipc.RpcContext;
import dev.akkariin.beacon.ipc.RpcErrorCode;
import dev.akkariin.beacon.ipc.RpcException;
import dev.akkariin.beacon.ipc.RpcRequest;
import dev.akkariin.beacon.safety.SafetyController;
import dev.akkariin.beacon.service.debug.ChatService;
import dev.akkariin.beacon.service.debug.PacketCaptureService;
import dev.akkariin.beacon.service.ui.ScreenService;
import dev.akkariin.beacon.service.world.InventoryService;
import dev.akkariin.beacon.service.world.PerformanceService;
import dev.akkariin.beacon.service.world.PlayerStateService;
import dev.akkariin.beacon.service.world.WorldStateService;
import net.minecraft.client.Minecraft;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * Single-tick consistent observation snapshot service ({@code beacon/observe}).
 *
 * <p>Combines multiple read-only sections in a single client-thread call so PTC loops and
 * {@link WaitUntilService} avoid multi-RTT skew and overhead.</p>
 */
public final class ObserveService {

    public static final List<String> DEFAULT_SECTIONS = List.of("player", "world", "screen", "safety");
    private static final int DEFAULT_CHAT_LIMIT = 20;
    private static final int DEFAULT_PACKET_LIMIT = 50;

    private final PlayerStateService playerStateService;
    private final WorldStateService worldStateService;
    private final InventoryService inventoryService;
    private final PerformanceService performanceService;
    private final ScreenService screenService;
    private final ChatService chatService;
    private final PacketCaptureService packetCaptureService;
    private final SafetyController safetyController;
    private final ClientThreadExecutor clientExecutor;

    public ObserveService(SafetyController safetyController, ClientThreadExecutor clientExecutor) {
        this(
                new PlayerStateService(),
                new WorldStateService(),
                new InventoryService(),
                new PerformanceService(),
                new ScreenService(),
                ChatService.getInstance(),
                PacketCaptureService.getInstance(),
                safetyController,
                clientExecutor
        );
    }

    public ObserveService(
            PlayerStateService playerStateService,
            WorldStateService worldStateService,
            InventoryService inventoryService,
            PerformanceService performanceService,
            ScreenService screenService,
            ChatService chatService,
            PacketCaptureService packetCaptureService,
            SafetyController safetyController,
            ClientThreadExecutor clientExecutor
    ) {
        this.playerStateService = Objects.requireNonNull(playerStateService, "playerStateService");
        this.worldStateService = Objects.requireNonNull(worldStateService, "worldStateService");
        this.inventoryService = Objects.requireNonNull(inventoryService, "inventoryService");
        this.performanceService = Objects.requireNonNull(performanceService, "performanceService");
        this.screenService = Objects.requireNonNull(screenService, "screenService");
        this.chatService = Objects.requireNonNull(chatService, "chatService");
        this.packetCaptureService = Objects.requireNonNull(packetCaptureService, "packetCaptureService");
        this.safetyController = Objects.requireNonNull(safetyController, "safetyController");
        this.clientExecutor = Objects.requireNonNull(clientExecutor, "clientExecutor");
    }

    public JsonObject observe(Minecraft client, RpcContext ctx) {
        Set<String> sections = parseRequestedSections(ctx);
        ObserveOptions options = ObserveOptions.fromContext(ctx);
        return captureSnapshot(client, sections, options);
    }

    public JsonObject captureSnapshot(Minecraft client, Set<String> sections, ObserveOptions options) {
        Objects.requireNonNull(client, "client");
        Set<String> requested = (sections != null) ? sections : Set.copyOf(DEFAULT_SECTIONS);
        ObserveOptions opts = options != null ? options : ObserveOptions.defaults();

        boolean inWorld = client.player != null && client.level != null;
        JsonObject out = new JsonObject();
        out.addProperty("timestampMs", System.currentTimeMillis());
        out.addProperty("inWorld", inWorld);
        if (inWorld) {
            out.addProperty("gameTime", client.level.getLevelData().getGameTime());
        } else {
            out.add("gameTime", JsonNull.INSTANCE);
        }
        out.addProperty("latestChatSeq", chatService.getLatestSeq());
        out.addProperty("latestPacketSeq", packetCaptureService.getLatestSeq());

        if (requested.contains("player")) {
            out.add("player", inWorld ? playerStateService.getPlayerState(client) : JsonNull.INSTANCE);
        }
        if (requested.contains("world")) {
            out.add("world", inWorld
                    ? worldStateService.getWorldState(client, opts.entityRadius(), opts.entityLimit(), opts.entityType())
                    : JsonNull.INSTANCE);
        }
        if (requested.contains("blocks")) {
            if (inWorld) {
                JsonObject blockParams = new JsonObject();
                if (opts.blockFrom() != null && opts.blockTo() != null) {
                    blockParams.add("from", opts.blockFrom());
                    blockParams.add("to", opts.blockTo());
                } else {
                    if (opts.blockCenter() != null) {
                        blockParams.add("center", opts.blockCenter());
                    }
                    blockParams.addProperty("radius", opts.blockRadius());
                }
                blockParams.addProperty("excludeAir", opts.excludeAir());
                if (opts.blockFilter() != null && !opts.blockFilter().isBlank()) {
                    blockParams.addProperty("filter", opts.blockFilter());
                }
                blockParams.addProperty("limit", opts.blockLimit());
                RpcContext blockCtx = new RpcContext(
                        new RpcRequest(null, "beacon/world/blocks", blockParams, RpcRequest.DEFAULT_TIMEOUT_MS),
                        clientExecutor,
                        safetyController
                );
                out.add("blocks", worldStateService.getBlocks(client, blockCtx));
            } else {
                out.add("blocks", JsonNull.INSTANCE);
            }
        }
        if (requested.contains("inventory")) {
            out.add("inventory", inWorld ? inventoryService.getInventory(client) : JsonNull.INSTANCE);
        }
        if (requested.contains("screen")) {
            out.add("screen", screenService.inspect(client));
        }
        if (requested.contains("performance")) {
            out.add("performance", performanceService.getPerformance(client));
        }
        if (requested.contains("chat")) {
            List<ChatService.ChatMessageEntry> msgs = chatService.getMessagesSince(opts.chatSinceSeq(), opts.chatLimit());
            JsonObject chatObj = new JsonObject();
            chatObj.addProperty("latestSeq", chatService.getLatestSeq());
            chatObj.addProperty("returned", msgs.size());
            JsonArray arr = new JsonArray();
            for (ChatService.ChatMessageEntry m : msgs) {
                arr.add(m.toJson());
            }
            chatObj.add("messages", arr);
            out.add("chat", chatObj);
        }
        if (requested.contains("packets")) {
            List<PacketCaptureService.CapturedPacket> pkts = packetCaptureService.inspect(
                    opts.packetDirection(),
                    opts.packetFilter(),
                    opts.packetLimit(),
                    opts.packetSinceSeq()
            );
            JsonObject pktObj = packetCaptureService.buildStatus();
            pktObj.addProperty("count", pkts.size());
            JsonArray arr = new JsonArray();
            for (PacketCaptureService.CapturedPacket p : pkts) {
                arr.add(p.toJson());
            }
            pktObj.add("packets", arr);
            out.add("packets", pktObj);
        }
        if (requested.contains("safety")) {
            out.add("safety", safetyController.getSnapshot().toJson());
        }
        return out;
    }

    private static Set<String> parseRequestedSections(RpcContext ctx) {
        if (!ctx.hasParam("include")) {
            return new LinkedHashSet<>(DEFAULT_SECTIONS);
        }
        JsonElement el = ctx.params().get("include");
        if (!el.isJsonArray()) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Parameter 'include' must be an array of section names");
        }
        Set<String> result = new LinkedHashSet<>();
        for (JsonElement item : el.getAsJsonArray()) {
            if (!item.isJsonPrimitive() || !item.getAsJsonPrimitive().isString()) {
                throw new RpcException(RpcErrorCode.INVALID_PARAMS, "All entries in 'include' must be strings");
            }
            String name = item.getAsString().trim().toLowerCase(Locale.ROOT);
            if (!ReadOnlyExpr.SNAPSHOT_SECTIONS.contains(name)) {
                throw new RpcException(
                        RpcErrorCode.INVALID_PARAMS,
                        "Unknown observe section '" + name + "'; allowed: " + ReadOnlyExpr.SNAPSHOT_SECTIONS
                );
            }
            result.add(name);
        }
        return result;
    }

    public record ObserveOptions(
            double entityRadius,
            int entityLimit,
            String entityType,
            int blockRadius,
            JsonObject blockCenter,
            JsonObject blockFrom,
            JsonObject blockTo,
            boolean excludeAir,
            String blockFilter,
            int blockLimit,
            long chatSinceSeq,
            int chatLimit,
            long packetSinceSeq,
            int packetLimit,
            String packetDirection,
            String packetFilter
    ) {
        public static ObserveOptions defaults() {
            return new ObserveOptions(
                    WorldStateService.DEFAULT_ENTITY_RADIUS,
                    WorldStateService.DEFAULT_ENTITY_LIMIT,
                    null,
                    3,
                    null,
                    null,
                    null,
                    false,
                    null,
                    256,
                    0L,
                    DEFAULT_CHAT_LIMIT,
                    0L,
                    DEFAULT_PACKET_LIMIT,
                    "ALL",
                    null
            );
        }

        public static ObserveOptions fromContext(RpcContext ctx) {
            return new ObserveOptions(
                    ctx.optDouble("entityRadius", WorldStateService.DEFAULT_ENTITY_RADIUS),
                    ctx.optInt("entityLimit", WorldStateService.DEFAULT_ENTITY_LIMIT),
                    ctx.optString("entityType", null),
                    Math.clamp(ctx.optInt("blockRadius", 3), 0, WorldStateService.MAX_BLOCK_RADIUS),
                    optObj(ctx, "blockCenter"),
                    optObj(ctx, "blockFrom"),
                    optObj(ctx, "blockTo"),
                    ctx.optBoolean("excludeAir", false),
                    ctx.optString("blockFilter", null),
                    Math.clamp(ctx.optInt("blockLimit", 256), 1, WorldStateService.MAX_BLOCK_RESULTS),
                    Math.max(0L, ctx.optLong("chatSinceSeq", 0L)),
                    Math.clamp(ctx.optInt("chatLimit", DEFAULT_CHAT_LIMIT), 1, ChatService.DEFAULT_CAPACITY),
                    Math.max(0L, ctx.optLong("packetSinceSeq", 0L)),
                    Math.clamp(ctx.optInt("packetLimit", DEFAULT_PACKET_LIMIT), 1, PacketCaptureService.MAX_LIMIT),
                    ctx.optString("packetDirection", "ALL"),
                    ctx.optString("packetFilter", null)
            );
        }

        private static JsonObject optObj(RpcContext ctx, String key) {
            if (!ctx.hasParam(key)) {
                return null;
            }
            JsonElement el = ctx.params().get(key);
            if (!el.isJsonObject()) {
                throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Parameter '" + key + "' must be an object");
            }
            return el.getAsJsonObject();
        }
    }
}
