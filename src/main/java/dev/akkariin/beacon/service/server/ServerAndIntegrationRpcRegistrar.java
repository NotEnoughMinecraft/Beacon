/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.service.server;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import dev.akkariin.beacon.integration.ModToolRegistry;
import dev.akkariin.beacon.ipc.ControlMode;
import dev.akkariin.beacon.ipc.RpcContext;
import dev.akkariin.beacon.ipc.RpcDispatcher;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.ModContainer;
import net.fabricmc.loader.api.metadata.ModMetadata;
import net.fabricmc.loader.api.metadata.Person;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/**
 * Registers R1/R4 mods list, server connection, and dynamic mod tool registry RPC methods.
 */
public final class ServerAndIntegrationRpcRegistrar {

    private final ModToolRegistry modToolRegistry;
    private final ServerConnectionService serverConnectionService;

    public ServerAndIntegrationRpcRegistrar() {
        this(ModToolRegistry.getInstance(), new ServerConnectionService());
    }

    public ServerAndIntegrationRpcRegistrar(ModToolRegistry modToolRegistry) {
        this(modToolRegistry, new ServerConnectionService());
    }

    public ServerAndIntegrationRpcRegistrar(
            ModToolRegistry modToolRegistry,
            ServerConnectionService serverConnectionService
    ) {
        this.modToolRegistry = Objects.requireNonNull(modToolRegistry, "modToolRegistry");
        this.serverConnectionService = Objects.requireNonNull(serverConnectionService, "serverConnectionService");
    }

    public static void register(RpcDispatcher dispatcher) {
        new ServerAndIntegrationRpcRegistrar().registerAll(dispatcher);
    }

    public void registerAll(RpcDispatcher dispatcher) {
        Objects.requireNonNull(dispatcher, "dispatcher");

        dispatcher.registerSync("beacon/mods/list", ControlMode.READ_ONLY, this::listMods);
        dispatcher.register("beacon/servers/list", ControlMode.READ_ONLY,
                ctx -> serverConnectionService.listServers(ctx).thenApply(o -> (JsonElement) o));
        dispatcher.register("beacon/servers/connect", ControlMode.MUTATING,
                ctx -> serverConnectionService.connect(ctx).thenApply(o -> (JsonElement) o));
        modToolRegistry.registerRpcMethods(dispatcher);
    }

    public JsonObject listMods(RpcContext ctx) {
        JsonArray modsArr = new JsonArray();
        try {
            FabricLoader loader = FabricLoader.getInstance();
            if (loader != null) {
                List<ModContainer> containers = new ArrayList<>(loader.getAllMods());
                containers.sort(Comparator.comparing(c -> c.getMetadata().getId()));
                for (ModContainer container : containers) {
                    ModMetadata meta = container.getMetadata();
                    JsonObject mObj = new JsonObject();
                    mObj.addProperty("id", meta.getId());
                    mObj.addProperty("name", meta.getName());
                    mObj.addProperty("version", meta.getVersion().getFriendlyString());
                    JsonArray authorsArr = new JsonArray();
                    for (Person author : meta.getAuthors()) {
                        authorsArr.add(author.getName());
                    }
                    mObj.add("authors", authorsArr);
                    mObj.addProperty("environment", meta.getEnvironment() != null ? meta.getEnvironment().name() : "UNIVERSAL");
                    modsArr.add(mObj);
                }
            }
        } catch (Throwable ignored) {
            // FabricLoader may be uninitialized in standalone JUnit tests
        }

        JsonObject res = new JsonObject();
        res.addProperty("count", modsArr.size());
        res.add("mods", modsArr);
        res.add("dynamicTools", modToolRegistry.getSummaryJson());
        return res;
    }
}
