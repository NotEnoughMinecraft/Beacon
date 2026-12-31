/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.service.world;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.akkariin.beacon.config.BeaconConfig;
import dev.akkariin.beacon.ipc.ClientThreadExecutor;
import dev.akkariin.beacon.ipc.RpcContext;
import dev.akkariin.beacon.ipc.RpcErrorCode;
import dev.akkariin.beacon.ipc.RpcException;
import dev.akkariin.beacon.ipc.RpcRequest;
import dev.akkariin.beacon.safety.SafetyController;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class WorldServicesTest {

    @Test
    void paginatesAndFiltersRegistryIdentifiersDeterministically() {
        List<String> ids = List.of(
                "minecraft:stone",
                "minecraft:dirt",
                "minecraft:cobblestone",
                "minecraft:oak_planks",
                "minecraft:stone_bricks"
        );

        JsonObject filtered = RegistryService.paginateIdentifiers("block", ids, "stone", 1, 2);
        assertEquals("block", filtered.get("registry").getAsString());
        assertEquals(3, filtered.get("total").getAsInt());
        assertEquals(1, filtered.get("offset").getAsInt());
        assertEquals(2, filtered.get("returned").getAsInt());

        JsonArray entries = filtered.getAsJsonArray("entries");
        assertEquals("minecraft:stone", entries.get(0).getAsString());
        assertEquals("minecraft:stone_bricks", entries.get(1).getAsString());
    }

    @Test
    void clampsWorldRadiusAndLimits() {
        assertEquals(WorldStateService.DEFAULT_ENTITY_RADIUS, WorldStateService.clampRadius(0));
        assertEquals(WorldStateService.MAX_ENTITY_RADIUS, WorldStateService.clampRadius(500));
        assertEquals(WorldStateService.DEFAULT_ENTITY_LIMIT, WorldStateService.clampLimit(-5));
        assertEquals(WorldStateService.MAX_ENTITY_LIMIT, WorldStateService.clampLimit(5000));
        assertEquals(RegistryService.MAX_LIMIT, RegistryService.clampLimit(9999));
    }

    @Test
    void computesLookAnglesAndClampsPitch() {
        float[] south = PlayerControlService.computeLookAngles(0.0, 0.0, 10.0);
        assertEquals(0.0f, south[0], 1e-4f);
        assertEquals(0.0f, south[1], 1e-4f);

        float[] up = PlayerControlService.computeLookAngles(0.0, 10.0, 0.0);
        assertEquals(-90.0f, up[1], 1e-4f);

        assertEquals(90.0f, PlayerControlService.clampPitch(120.0f));
        assertEquals(-90.0f, PlayerControlService.clampPitch(-120.0f));
    }

    @Test
    void rejectsNonFiniteLookAtCoordinatesAndAngles() {
        ClientThreadExecutor exec = ClientThreadExecutor.directForTest();
        SafetyController safety = new SafetyController(BeaconConfig.createDefault());
        try {
            JsonObject nanCoords = new JsonObject();
            nanCoords.addProperty("x", Double.NaN);
            nanCoords.addProperty("y", 64.0);
            nanCoords.addProperty("z", 0.0);
            RpcContext coordsCtx = new RpcContext(
                    new RpcRequest("1", "beacon/player/control", nanCoords, 1000L), exec, safety
            );
            RpcException coordsEx = assertThrows(
                    RpcException.class,
                    () -> PlayerControlService.parseLookTarget(coordsCtx, 0.0f, 0.0f)
            );
            assertEquals(RpcErrorCode.INVALID_PARAMS, coordsEx.getCode());

            JsonObject infYaw = new JsonObject();
            infYaw.addProperty("yaw", Double.POSITIVE_INFINITY);
            infYaw.addProperty("pitch", 0.0);
            RpcContext yawCtx = new RpcContext(
                    new RpcRequest("2", "beacon/player/control", infYaw, 1000L), exec, safety
            );
            RpcException yawEx = assertThrows(
                    RpcException.class,
                    () -> PlayerControlService.parseLookTarget(yawCtx, 0.0f, 0.0f)
            );
            assertEquals(RpcErrorCode.INVALID_PARAMS, yawEx.getCode());

            JsonObject overflowPitch = new JsonObject();
            overflowPitch.addProperty("yaw", 0.0);
            overflowPitch.addProperty("pitch", 1e300);
            RpcContext overflowCtx = new RpcContext(
                    new RpcRequest("3", "beacon/player/control", overflowPitch, 1000L), exec, safety
            );
            RpcException overflowEx = assertThrows(
                    RpcException.class,
                    () -> PlayerControlService.parseLookTarget(overflowCtx, 0.0f, 0.0f)
            );
            assertEquals(RpcErrorCode.INVALID_PARAMS, overflowEx.getCode());
        } finally {
            safety.shutdown();
            exec.shutdown();
        }
    }
}
