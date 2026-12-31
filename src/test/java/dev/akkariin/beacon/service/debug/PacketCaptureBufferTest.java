/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.service.debug;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.akkariin.beacon.config.BeaconConfig;
import dev.akkariin.beacon.ipc.ClientThreadExecutor;
import dev.akkariin.beacon.ipc.RpcDispatcher;
import dev.akkariin.beacon.ipc.RpcErrorCode;
import dev.akkariin.beacon.ipc.RpcRequest;
import dev.akkariin.beacon.ipc.RpcResponse;
import dev.akkariin.beacon.safety.SafetyController;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class PacketCaptureBufferTest {

    private SafetyController safetyController;
    private ClientThreadExecutor clientExecutor;

    @AfterEach
    void tearDown() {
        if (safetyController != null) {
            safetyController.shutdown();
        }
        if (clientExecutor != null) {
            clientExecutor.shutdown();
        }
    }

    private RpcDispatcher dispatcherWith(PacketCaptureService service) {
        safetyController = new SafetyController(BeaconConfig.createDefault());
        clientExecutor = ClientThreadExecutor.directForTest();
        RpcDispatcher dispatcher = new RpcDispatcher(safetyController);
        new DebugRpcRegistrar(
                new LogService(),
                service,
                new BytecodeService(),
                new ChatService(),
                new FabricEventService(),
                new MixinAuditService(),
                new JvmInspectService(),
                new OptionsDebugService()
        ).registerAll(dispatcher);
        return dispatcher;
    }

    @Test
    void ringBufferEvictionDirectionClassFilterAndSinceSeq() {
        PacketCaptureService service = new PacketCaptureService(5);
        RpcDispatcher dispatcher = dispatcherWith(service);

        assertFalse(service.isCapturing());
        JsonObject startParams = new JsonObject();
        startParams.addProperty("action", "start");
        RpcResponse startResp = dispatcher.dispatch(
                new RpcRequest("1", "beacon/packets/capture", startParams, 5000),
                clientExecutor
        ).join();
        assertTrue(startResp.ok());
        assertTrue(startResp.result().getAsJsonObject().get("capturing").getAsBoolean());

        for (int i = 1; i <= 8; i++) {
            PacketCaptureService.Direction dir = (i % 2 == 0)
                    ? PacketCaptureService.Direction.OUTBOUND
                    : PacketCaptureService.Direction.INBOUND;
            String cls = (i % 3 == 0)
                    ? "net.minecraft.network.protocol.game.ClientboundSystemChatPacket"
                    : "net.minecraft.network.protocol.game.ServerboundMovePlayerPacket";
            service.record(dir, cls, "packet#" + i);
        }

        // Capacity is 5, so buffer should hold seq 4..8
        assertEquals(5, service.getBufferSize());
        assertEquals(8, service.getTotalCaptured());

        JsonObject inspectInbound = new JsonObject();
        inspectInbound.addProperty("action", "inspect");
        inspectInbound.addProperty("direction", "INBOUND");
        inspectInbound.addProperty("limit", 10);
        RpcResponse inResp = dispatcher.dispatch(
                new RpcRequest("2", "beacon/packets/capture", inspectInbound, 5000),
                clientExecutor
        ).join();
        assertTrue(inResp.ok());
        JsonArray inPackets = inResp.result().getAsJsonObject().getAsJsonArray("packets");
        assertEquals(2, inPackets.size()); // seq 5 and 7
        assertEquals(5L, inPackets.get(0).getAsJsonObject().get("seq").getAsLong());
        assertEquals(7L, inPackets.get(1).getAsJsonObject().get("seq").getAsLong());

        JsonObject inspectChat = new JsonObject();
        inspectChat.addProperty("action", "inspect");
        inspectChat.addProperty("filter", "SystemChat");
        inspectChat.addProperty("sinceSeq", 4L);
        RpcResponse chatResp = dispatcher.dispatch(
                new RpcRequest("3", "beacon/packets/capture", inspectChat, 5000),
                clientExecutor
        ).join();
        assertTrue(chatResp.ok());
        JsonArray chatPackets = chatResp.result().getAsJsonObject().getAsJsonArray("packets");
        assertEquals(1, chatPackets.size());
        assertEquals(6L, chatPackets.get(0).getAsJsonObject().get("seq").getAsLong());

        JsonObject clearParams = new JsonObject();
        clearParams.addProperty("action", "clear");
        RpcResponse clearResp = dispatcher.dispatch(
                new RpcRequest("4", "beacon/packets/capture", clearParams, 5000),
                clientExecutor
        ).join();
        assertTrue(clearResp.ok());
        assertEquals(5, clearResp.result().getAsJsonObject().get("cleared").getAsInt());
        assertEquals(0, service.getBufferSize());

        JsonObject stopParams = new JsonObject();
        stopParams.addProperty("action", "stop");
        dispatcher.dispatch(new RpcRequest("5", "beacon/packets/capture", stopParams, 5000), clientExecutor).join();
        assertFalse(service.isCapturing());

        JsonObject badDir = new JsonObject();
        badDir.addProperty("action", "inspect");
        badDir.addProperty("direction", "SIDEWAYS");
        RpcResponse errResp = dispatcher.dispatch(
                new RpcRequest("6", "beacon/packets/capture", badDir, 5000),
                clientExecutor
        ).join();
        assertFalse(errResp.ok());
        assertEquals(RpcErrorCode.INVALID_PARAMS.name(), errResp.error().code());
    }

    @Test
    void concurrentRecordingIsThreadSafe() throws Exception {
        PacketCaptureService service = new PacketCaptureService(200);
        int threads = 6;
        int perThread = 250;
        CountDownLatch latch = new CountDownLatch(threads);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            for (int t = 0; t < threads; t++) {
                final int tid = t;
                pool.submit(() -> {
                    try {
                        for (int i = 0; i < perThread; i++) {
                            service.record(
                                    (i & 1) == 0 ? PacketCaptureService.Direction.INBOUND : PacketCaptureService.Direction.OUTBOUND,
                                    "test.Packet" + tid,
                                    "idx=" + i
                            );
                        }
                    } finally {
                        latch.countDown();
                    }
                });
            }
            assertTrue(latch.await(5, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }

        assertEquals(threads * perThread, service.getTotalCaptured());
        assertEquals(200, service.getBufferSize());
        List<PacketCaptureService.CapturedPacket> recent = service.inspect("ALL", null, 200, 0);
        assertEquals(200, recent.size());
        long prevSeq = 0;
        for (PacketCaptureService.CapturedPacket p : recent) {
            assertTrue(p.seq() > prevSeq);
            prevSeq = p.seq();
        }
    }
}
