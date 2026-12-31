/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.service.debug;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.ParseResults;
import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import com.mojang.brigadier.context.StringRange;
import com.mojang.brigadier.suggestion.Suggestion;
import com.mojang.brigadier.suggestion.Suggestions;
import dev.akkariin.beacon.compat.BeaconCompat;
import dev.akkariin.beacon.config.BeaconConfig;
import dev.akkariin.beacon.ipc.ClientThreadExecutor;
import dev.akkariin.beacon.ipc.RpcContext;
import dev.akkariin.beacon.ipc.RpcErrorCode;
import dev.akkariin.beacon.ipc.RpcException;
import dev.akkariin.beacon.ipc.RpcRequest;
import dev.akkariin.beacon.safety.SafetyController;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ServerboundCommandSuggestionPacket;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class CommandCompletionServiceTest {

    private static final SafetyController TEST_SAFETY =
            new SafetyController(BeaconConfig.createForTest("127.0.0.1", 0, "tok", false));

    private static RpcContext makeCtx(JsonObject params) {
        return new RpcContext(
                new RpcRequest("test-id", "beacon/commands/complete", params, 5000L),
                ClientThreadExecutor.directForTest(),
                TEST_SAFETY
        );
    }

    private static CommandDispatcher<Object> buildSampleDispatcher(CommandCompletionService service) {
        CommandDispatcher<Object> dispatcher = new CommandDispatcher<>();
        dispatcher.register(LiteralArgumentBuilder.literal("beacon")
                .then(LiteralArgumentBuilder.literal("status"))
                .then(LiteralArgumentBuilder.literal("unlock")));
        dispatcher.register(LiteralArgumentBuilder.literal("gamemode")
                .then(RequiredArgumentBuilder.argument("mode", StringArgumentType.word())
                        .suggests((ctx, builder) -> {
                            builder.suggest("creative", Component.literal("Creative mode"));
                            builder.suggest("survival");
                            builder.suggest("adventure");
                            builder.suggest("spectator");
                            return builder.buildFuture();
                        })
                        .then(RequiredArgumentBuilder.argument("amount", IntegerArgumentType.integer(1, 10)))));
        dispatcher.register(LiteralArgumentBuilder.literal("warp")
                .then(RequiredArgumentBuilder.argument("destination", StringArgumentType.greedyString())
                        .suggests((ctx, builder) -> {
                            CompletableFuture<Suggestions> intercepted = service.interceptCustomSuggestion(ctx);
                            return intercepted != null ? intercepted : builder.buildFuture();
                        })));
        dispatcher.register(LiteralArgumentBuilder.literal("give")
                .then(RequiredArgumentBuilder.argument("item", StringArgumentType.word())
                        .suggests((ctx, builder) -> {
                            builder.suggest("alpha:stone");
                            builder.suggest("minecraft:stone");
                            builder.suggest("minecraft:stone_bricks");
                            builder.suggest("other:cobblestone");
                            return builder.buildFuture();
                        })));
        return dispatcher;
    }

    @Test
    void validatesParamsAndAllowsEmptyInput() {
        JsonObject empty = new JsonObject();
        empty.addProperty("input", "");
        CommandCompletionService.CompletionRequest req = CommandCompletionService.validateAndNormalizeRequest(makeCtx(empty));
        assertEquals("", req.input());
        assertEquals(0, req.cursor());
        assertEquals("", req.queryInput());
        assertFalse(req.hasSlash());
        assertEquals(CommandCompletionService.SourceMode.AUTO, req.source());
        assertEquals(CommandCompletionService.DEFAULT_LIMIT, req.limit());
        assertEquals(CommandCompletionService.DEFAULT_TIMEOUT_MS, req.timeoutMs());

        RpcException missingInput = assertThrows(RpcException.class,
                () -> CommandCompletionService.validateAndNormalizeRequest(makeCtx(new JsonObject())));
        assertEquals(RpcErrorCode.INVALID_PARAMS, missingInput.getCode());

        JsonObject badCursor = new JsonObject();
        badCursor.addProperty("input", "/be");
        badCursor.addProperty("cursor", 4);
        assertEquals(RpcErrorCode.INVALID_PARAMS, assertThrows(RpcException.class,
                () -> CommandCompletionService.validateAndNormalizeRequest(makeCtx(badCursor))).getCode());

        JsonObject badSource = new JsonObject();
        badSource.addProperty("input", "/");
        badSource.addProperty("source", "bogus");
        assertEquals(RpcErrorCode.INVALID_PARAMS, assertThrows(RpcException.class,
                () -> CommandCompletionService.validateAndNormalizeRequest(makeCtx(badSource))).getCode());

        JsonObject badLimit = new JsonObject();
        badLimit.addProperty("input", "/");
        badLimit.addProperty("limit", 501);
        assertEquals(RpcErrorCode.INVALID_PARAMS, assertThrows(RpcException.class,
                () -> CommandCompletionService.validateAndNormalizeRequest(makeCtx(badLimit))).getCode());

        JsonObject badTimeout = new JsonObject();
        badTimeout.addProperty("input", "/");
        badTimeout.addProperty("timeoutMs", 50);
        assertEquals(RpcErrorCode.INVALID_PARAMS, assertThrows(RpcException.class,
                () -> CommandCompletionService.validateAndNormalizeRequest(makeCtx(badTimeout))).getCode());
    }

    @Test
    void returnsEmptyWhenCursorIsBeforeLeadingSlash() throws Exception {
        CommandCompletionService service = new CommandCompletionService();
        JsonObject params = new JsonObject();
        params.addProperty("input", "/beacon");
        params.addProperty("cursor", 0);
        params.addProperty("source", "auto");

        JsonObject res = service.complete(makeCtx(params)).get(2, TimeUnit.SECONDS);
        assertEquals("client", res.get("effectiveSource").getAsString());
        assertEquals(0, res.get("returned").getAsInt());
        assertEquals(0, res.getAsJsonObject("range").get("start").getAsInt());
        assertEquals(0, res.getAsJsonObject("range").get("end").getAsInt());
        assertFalse(res.get("serverQueried").getAsBoolean());
    }

    @Test
    void completesLocalBrigadierTreeWithUsageTooltipsSortingAndMidStringCursor() throws Exception {
        CommandCompletionService service = new CommandCompletionService();
        CommandDispatcher<Object> dispatcher = buildSampleDispatcher(service);
        Object source = new Object();

        // 1. Mid-string cursor on "/be extra" at cursor=3
        JsonObject p1 = new JsonObject();
        p1.addProperty("input", "/be extra");
        p1.addProperty("cursor", 3);
        CommandCompletionService.CompletionRequest r1 = CommandCompletionService.validateAndNormalizeRequest(makeCtx(p1));
        JsonObject res1 = service.completeLocalWithProvider(r1, pkt -> {}, req -> launch(dispatcher, source, req))
                .get(2, TimeUnit.SECONDS);

        assertEquals("client", res1.get("effectiveSource").getAsString());
        assertEquals(1, res1.get("total").getAsInt());
        JsonObject first = res1.getAsJsonArray("suggestions").get(0).getAsJsonObject();
        assertEquals("beacon", first.get("text").getAsString());
        assertEquals("/beacon extra", first.get("apply").getAsString());
        assertEquals(1, res1.getAsJsonObject("range").get("start").getAsInt());
        assertEquals(3, res1.getAsJsonObject("range").get("end").getAsInt());

        // 2. Argument completions with tooltip, limit truncation, and usage hint
        JsonObject p2 = new JsonObject();
        p2.addProperty("input", "/gamemode ");
        p2.addProperty("limit", 2);
        CommandCompletionService.CompletionRequest r2 = CommandCompletionService.validateAndNormalizeRequest(makeCtx(p2));
        JsonObject res2 = service.completeLocalWithProvider(r2, pkt -> {}, req -> launch(dispatcher, source, req))
                .get(2, TimeUnit.SECONDS);

        assertEquals(4, res2.get("total").getAsInt());
        assertEquals(2, res2.get("returned").getAsInt());
        assertTrue(res2.get("truncated").getAsBoolean());
        JsonArray usages = res2.getAsJsonArray("usage");
        assertTrue(usages.size() > 0, "Expected smart usage hint for /gamemode ");
        assertTrue(usages.get(0).getAsString().contains("<mode>"));

        // Verify tooltip present on "creative"
        JsonObject p2All = new JsonObject();
        p2All.addProperty("input", "/gamemode c");
        CommandCompletionService.CompletionRequest r2All = CommandCompletionService.validateAndNormalizeRequest(makeCtx(p2All));
        JsonObject res2All = service.completeLocalWithProvider(r2All, pkt -> {}, req -> launch(dispatcher, source, req))
                .get(2, TimeUnit.SECONDS);
        assertEquals("Creative mode", res2All.getAsJsonArray("suggestions").get(0).getAsJsonObject().get("tooltip").getAsString());

        // 3. Sorting prioritizes minecraft:<prefix> before other matches containing prefix
        JsonObject p3 = new JsonObject();
        p3.addProperty("input", "/give stone");
        CommandCompletionService.CompletionRequest r3 = CommandCompletionService.validateAndNormalizeRequest(makeCtx(p3));
        JsonObject res3 = service.completeLocalWithProvider(r3, pkt -> {}, req -> launch(dispatcher, source, req))
                .get(2, TimeUnit.SECONDS);
        assertEquals("minecraft:stone", res3.getAsJsonArray("suggestions").get(0).getAsJsonObject().get("text").getAsString());
        assertEquals("minecraft:stone_bricks", res3.getAsJsonArray("suggestions").get(1).getAsJsonObject().get("text").getAsString());

        // 4. Parse error emitted when command syntax fails and no suggestions exist
        JsonObject p4 = new JsonObject();
        p4.addProperty("input", "/gamemode creative 999");
        CommandCompletionService.CompletionRequest r4 = CommandCompletionService.validateAndNormalizeRequest(makeCtx(p4));
        JsonObject res4 = service.completeLocalWithProvider(r4, pkt -> {}, req -> launch(dispatcher, source, req))
                .get(2, TimeUnit.SECONDS);
        assertEquals(0, res4.get("total").getAsInt());
        assertTrue(res4.has("parseError"), "Expected parseError on out-of-range integer argument");
    }

    @Test
    void isolatesAskServerInAutoModeAndSuppressesInClientMode() throws Exception {
        CommandCompletionService service = new CommandCompletionService();
        CommandDispatcher<Object> dispatcher = buildSampleDispatcher(service);
        Object source = new Object();

        // 1. source=client suppresses ASK_SERVER packet completely
        List<Packet<?>> clientPackets = new ArrayList<>();
        JsonObject clientParams = new JsonObject();
        clientParams.addProperty("input", "/warp ");
        clientParams.addProperty("source", "client");
        CommandCompletionService.CompletionRequest clientReq = CommandCompletionService.validateAndNormalizeRequest(makeCtx(clientParams));
        JsonObject clientRes = service.completeLocalWithProvider(clientReq, clientPackets::add, req -> launch(dispatcher, source, req))
                .get(2, TimeUnit.SECONDS);

        assertTrue(clientPackets.isEmpty(), "source=client must not send packets");
        assertFalse(clientRes.get("serverQueried").getAsBoolean());
        assertTrue(clientRes.get("serverQuerySkipped").getAsBoolean());
        assertEquals("client", clientRes.get("effectiveSource").getAsString());
        assertEquals(0, service.pendingRequestCount());

        // 2. source=auto sends isolated positive high-range ID and merges server reply
        List<Packet<?>> autoPackets = new ArrayList<>();
        JsonObject autoParams = new JsonObject();
        autoParams.addProperty("input", "/warp sp");
        autoParams.addProperty("source", "auto");
        CommandCompletionService.CompletionRequest autoReq = CommandCompletionService.validateAndNormalizeRequest(makeCtx(autoParams));
        CompletableFuture<JsonObject> autoFut = service.completeLocalWithProvider(
                autoReq,
                autoPackets::add,
                req -> launch(dispatcher, source, req)
        );

        assertEquals(1, autoPackets.size());
        ServerboundCommandSuggestionPacket sent = assertInstanceOf(ServerboundCommandSuggestionPacket.class, autoPackets.get(0));
        int sentId = readPacketId(sent);
        String sentCommand = readPacketCommand(sent);
        assertTrue(sentId >= 0x4000_0000, "Beacon suggestion ID must stay in isolated positive high range");
        assertEquals("/warp sp", sentCommand);
        assertEquals(1, service.pendingRequestCount());
        assertFalse(service.completePending(1, new Suggestions(StringRange.at(0), List.of())), "Vanilla low ID must not be consumed");

        Suggestions reply = new Suggestions(
                StringRange.between(6, 8),
                List.of(new Suggestion(StringRange.between(6, 8), "spawn", Component.literal("Main spawn")))
        );
        assertTrue(service.completePending(sentId, reply));

        JsonObject autoRes = autoFut.get(2, TimeUnit.SECONDS);
        assertEquals("client+server", autoRes.get("effectiveSource").getAsString());
        assertTrue(autoRes.get("serverQueried").getAsBoolean());
        assertFalse(autoRes.get("timedOut").getAsBoolean());
        assertEquals(0, service.pendingRequestCount());
        JsonObject s0 = autoRes.getAsJsonArray("suggestions").get(0).getAsJsonObject();
        assertEquals("spawn", s0.get("text").getAsString());
        assertEquals("/warp spawn", s0.get("apply").getAsString());
        assertEquals("Main spawn", s0.get("tooltip").getAsString());
    }

    @Test
    void handlesDirectServerQueryTimeoutAndOutOfBoundsApply() throws Exception {
        CommandCompletionService service = new CommandCompletionService();

        // Timeout cleans up pending request map and returns timedOut=true
        List<Packet<?>> packets = new ArrayList<>();
        JsonObject timeoutParams = new JsonObject();
        timeoutParams.addProperty("input", "/plugin ");
        timeoutParams.addProperty("source", "server");
        timeoutParams.addProperty("timeoutMs", 120);
        CommandCompletionService.CompletionRequest timeoutReq = CommandCompletionService.validateAndNormalizeRequest(makeCtx(timeoutParams));

        JsonObject timedOutRes = service.completeDirectServerWithSender(timeoutReq, packets::add)
                .get(2, TimeUnit.SECONDS);
        assertEquals(1, packets.size());
        assertEquals("server", timedOutRes.get("effectiveSource").getAsString());
        assertTrue(timedOutRes.get("serverQueried").getAsBoolean());
        assertTrue(timedOutRes.get("timedOut").getAsBoolean());
        assertEquals(0, timedOutRes.get("returned").getAsInt());
        assertEquals(0, service.pendingRequestCount());

        // Safe apply falls back to raw text when server range exceeds input length
        Suggestion badRange = new Suggestion(StringRange.between(10, 20), "hello");
        assertEquals("hello", CommandCompletionService.safeApplySuggestion("/hi", badRange));
    }

    private static BeaconCompat.CommandCompletionResult launch(
            CommandDispatcher<Object> dispatcher,
            Object source,
            CommandCompletionService.CompletionRequest req
    ) {
        StringReader reader = new StringReader(req.queryInput());
        if (reader.canRead() && reader.peek() == '/') {
            reader.skip();
        }
        ParseResults<Object> parseResults = dispatcher.parse(reader, source);
        CompletableFuture<Suggestions> future = dispatcher.getCompletionSuggestions(parseResults, req.cursor());
        List<String> usage = req.includeUsage()
                ? CommandCompletionService.extractUsage(parseResults, req.cursor(), node -> dispatcher.getSmartUsage(node, source))
                : List.of();
        String parseError = req.includeUsage() ? CommandCompletionService.extractParseError(parseResults) : null;
        return new BeaconCompat.CommandCompletionResult(future, usage, parseError);
    }

    private static int readPacketId(ServerboundCommandSuggestionPacket packet) {
        try {
            return (int) packet.getClass().getMethod("id").invoke(packet);
        } catch (NoSuchMethodException e) {
            try {
                return (int) packet.getClass().getMethod("getId").invoke(packet);
            } catch (ReflectiveOperationException inner) {
                throw new AssertionError("Failed to read packet id", inner);
            }
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("Failed to read packet id", e);
        }
    }

    private static String readPacketCommand(ServerboundCommandSuggestionPacket packet) {
        try {
            return (String) packet.getClass().getMethod("command").invoke(packet);
        } catch (NoSuchMethodException e) {
            try {
                return (String) packet.getClass().getMethod("getCommand").invoke(packet);
            } catch (ReflectiveOperationException inner) {
                throw new AssertionError("Failed to read packet command", inner);
            }
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("Failed to read packet command", e);
        }
    }
}
