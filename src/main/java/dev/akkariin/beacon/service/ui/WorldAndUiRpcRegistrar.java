/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.service.ui;

import dev.akkariin.beacon.ipc.ClientThreadExecutor;
import dev.akkariin.beacon.ipc.ControlMode;
import dev.akkariin.beacon.ipc.RpcDispatcher;
import dev.akkariin.beacon.ipc.RpcErrorCode;
import dev.akkariin.beacon.ipc.RpcException;
import dev.akkariin.beacon.safety.SafetyController;
import dev.akkariin.beacon.service.expr.ObserveService;
import dev.akkariin.beacon.service.expr.WaitUntilService;
import dev.akkariin.beacon.service.world.InventoryService;
import dev.akkariin.beacon.service.world.PerformanceService;
import dev.akkariin.beacon.service.world.PlayerControlService;
import dev.akkariin.beacon.service.world.PlayerStateService;
import dev.akkariin.beacon.service.world.RegistryService;
import dev.akkariin.beacon.service.world.WorldStateService;
import net.minecraft.client.Minecraft;

import java.util.Objects;

/**
 * Registers all R1 world/player/registry/control and R2 screenshot/screen/input/keybinding RPC methods.
 *
 * <p>Note: {@code beacon/mods/list} is registered by {@code ServerAndIntegrationRpcRegistrar}
 * alongside {@code ModToolRegistry}.</p>
 */
public final class WorldAndUiRpcRegistrar {

    private WorldAndUiRpcRegistrar() {
    }

    public static void register(
            RpcDispatcher dispatcher,
            Minecraft client,
            ClientThreadExecutor clientExecutor,
            SafetyController safetyController
    ) {
        ObserveService observeService = new ObserveService(safetyController, clientExecutor);
        WaitUntilService waitUntilService = new WaitUntilService(observeService, client, safetyController);
        register(dispatcher, client, clientExecutor, safetyController, observeService, waitUntilService);
    }

    public static void register(
            RpcDispatcher dispatcher,
            Minecraft client,
            ClientThreadExecutor clientExecutor,
            SafetyController safetyController,
            ObserveService observeService,
            WaitUntilService waitUntilService
    ) {
        Objects.requireNonNull(dispatcher, "dispatcher");
        Objects.requireNonNull(client, "client");
        Objects.requireNonNull(clientExecutor, "clientExecutor");
        Objects.requireNonNull(safetyController, "safetyController");
        Objects.requireNonNull(observeService, "observeService");
        Objects.requireNonNull(waitUntilService, "waitUntilService");

        PlayerStateService playerStateService = new PlayerStateService();
        WorldStateService worldStateService = new WorldStateService();
        InventoryService inventoryService = new InventoryService();
        PerformanceService performanceService = new PerformanceService();
        RegistryService registryService = new RegistryService();
        PlayerControlService playerControlService = new PlayerControlService();

        ScreenshotService screenshotService = new ScreenshotService();
        ScreenService screenService = new ScreenService();
        InputService inputService = new InputService();
        KeyMappingService keyMappingService = new KeyMappingService();
        ViewportService viewportService = new ViewportService();

        // R1: Player / World / Inventory / Performance / Registries / Player Control
        dispatcher.register("beacon/player/get", ControlMode.READ_ONLY, ctx ->
                clientExecutor.supplyAsync(() -> playerStateService.getPlayerState(client), ctx.timeoutMs())
        );

        dispatcher.register("beacon/world/get", ControlMode.READ_ONLY, ctx -> {
            double radius = ctx.optDouble("entityRadius", WorldStateService.DEFAULT_ENTITY_RADIUS);
            int limit = ctx.optInt("entityLimit", WorldStateService.DEFAULT_ENTITY_LIMIT);
            String entityType = ctx.optString("entityType", null);
            return clientExecutor.supplyAsync(
                    () -> worldStateService.getWorldState(client, radius, limit, entityType),
                    ctx.timeoutMs()
            );
        });

        dispatcher.register("beacon/world/blocks", ControlMode.READ_ONLY, ctx ->
                clientExecutor.supplyAsync(
                        () -> worldStateService.getBlocks(client, ctx),
                        ctx.timeoutMs()
                )
        );

        dispatcher.register("beacon/inventory/get", ControlMode.READ_ONLY, ctx ->
                clientExecutor.supplyAsync(() -> inventoryService.getInventory(client), ctx.timeoutMs())
        );

        dispatcher.register("beacon/performance/get", ControlMode.READ_ONLY, ctx ->
                clientExecutor.supplyAsync(() -> performanceService.getPerformance(client), ctx.timeoutMs())
        );

        dispatcher.register("beacon/registries/query", ControlMode.READ_ONLY, ctx -> {
            String registry = ctx.reqString("registry");
            String filter = ctx.optString("filter", null);
            int offset = ctx.optInt("offset", 0);
            int limit = ctx.optInt("limit", RegistryService.DEFAULT_LIMIT);
            return clientExecutor.supplyAsync(
                    () -> registryService.queryRegistry(client, registry, filter, offset, limit),
                    ctx.timeoutMs()
            );
        });

        dispatcher.register("beacon/player/control", ControlMode.MUTATING, ctx ->
                clientExecutor.supplyAsync(() -> playerControlService.control(client, ctx), ctx.timeoutMs())
        );

        // R2: Screenshot / Screen Inspect & Action / Input Mouse & Keyboard / KeyMappings
        dispatcher.register("beacon/screenshot", ControlMode.READ_ONLY, ctx -> {
            ScreenshotOptions options = ScreenshotOptions.fromContext(ctx);
            return screenshotService.capture(clientExecutor, options, ctx.timeoutMs())
                    .thenApply(json -> json);
        });

        dispatcher.register("beacon/screen/inspect", ControlMode.READ_ONLY, ctx -> {
            boolean includeScreenshot = ctx.optBoolean("includeScreenshot", false);
            if (!includeScreenshot) {
                if (ScreenshotOptions.hasAnyImageParam(ctx)) {
                    throw new RpcException(
                            RpcErrorCode.INVALID_PARAMS,
                            "Parameters 'includeOverlay', 'scale', 'maxWidth', 'maxHeight', and 'crop' require 'includeScreenshot=true'"
                    );
                }
                return clientExecutor.supplyAsync(() -> screenService.inspect(client), ctx.timeoutMs());
            }
            ScreenshotOptions options = ScreenshotOptions.fromContext(ctx);
            return screenshotService.captureWithScreen(clientExecutor, screenService, options, ctx.timeoutMs())
                    .thenApply(json -> json);
        });

        dispatcher.register("beacon/screen/action", ControlMode.MUTATING, ctx ->
                clientExecutor.supplyAsync(() -> screenService.action(client, ctx), ctx.timeoutMs())
        );

        dispatcher.register("beacon/input/mouse", ControlMode.MUTATING, ctx ->
                inputService.handleMouse(client, ctx)
        );

        dispatcher.register("beacon/input/keyboard", ControlMode.MUTATING, ctx ->
                inputService.handleKeyboard(client, ctx)
        );

        dispatcher.register("beacon/keybindings/list", ControlMode.READ_ONLY, ctx -> {
            String filter = ctx.optString("filter", null);
            boolean onlyModified = ctx.optBoolean("onlyModified", false);
            return clientExecutor.supplyAsync(
                    () -> keyMappingService.list(client, filter, onlyModified),
                    ctx.timeoutMs()
            );
        });

        dispatcher.register("beacon/keybindings/control", ControlMode.MUTATING, ctx ->
                clientExecutor.supplyAsync(
                        () -> keyMappingService.control(client, safetyController, ctx),
                        ctx.timeoutMs()
                )
        );

        // Viewport & Autonomous Runtime Control
        dispatcher.register("beacon/viewport/get", ControlMode.READ_ONLY, ctx ->
                clientExecutor.supplyAsync(() -> viewportService.getViewport(client), ctx.timeoutMs())
        );

        dispatcher.register("beacon/viewport/set", ControlMode.MUTATING, ctx ->
                clientExecutor.supplyAsync(() -> viewportService.setViewport(client, ctx), ctx.timeoutMs())
        );

        dispatcher.register("beacon/viewport/reset", ControlMode.MUTATING, ctx ->
                clientExecutor.supplyAsync(() -> viewportService.resetViewport(client), ctx.timeoutMs())
        );

        dispatcher.register("beacon/runtime/get", ControlMode.READ_ONLY, ctx ->
                clientExecutor.supplyAsync(() -> viewportService.getRuntime(client), ctx.timeoutMs())
        );

        dispatcher.register("beacon/runtime/set", ControlMode.MUTATING, ctx ->
                clientExecutor.supplyAsync(() -> viewportService.setRuntime(client, ctx), ctx.timeoutMs())
        );

        // PTC primitives: consistent single-tick observation & tick-driven read-only condition wait
        dispatcher.register("beacon/observe", ControlMode.READ_ONLY, ctx ->
                clientExecutor.supplyAsync(() -> observeService.observe(client, ctx), ctx.timeoutMs())
        );

        dispatcher.register("beacon/wait_until", ControlMode.READ_ONLY, waitUntilService::waitUntil);
    }
}
