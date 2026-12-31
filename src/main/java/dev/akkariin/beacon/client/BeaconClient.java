/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.client;

import dev.akkariin.beacon.BeaconMod;
import dev.akkariin.beacon.command.BeaconCommands;
import dev.akkariin.beacon.compat.BeaconCompat;
import dev.akkariin.beacon.config.BeaconConfig;
import dev.akkariin.beacon.control.BeaconRuntime;
import dev.akkariin.beacon.integration.ModToolRegistrar;
import dev.akkariin.beacon.integration.ModToolRegistry;
import dev.akkariin.beacon.ipc.ClientThreadExecutor;
import dev.akkariin.beacon.ipc.IpcServer;
import dev.akkariin.beacon.ipc.RelayClient;
import dev.akkariin.beacon.ipc.RpcDispatcher;
import dev.akkariin.beacon.safety.SafetyController;
import dev.akkariin.beacon.service.debug.ChatService;
import dev.akkariin.beacon.service.debug.DebugRpcRegistrar;
import dev.akkariin.beacon.service.debug.FabricEventService;
import dev.akkariin.beacon.service.debug.LogService;
import dev.akkariin.beacon.service.expr.ObserveService;
import dev.akkariin.beacon.service.expr.WaitUntilService;
import dev.akkariin.beacon.service.server.ServerAndIntegrationRpcRegistrar;
import dev.akkariin.beacon.service.ui.BeaconKeyMappings;
import dev.akkariin.beacon.service.ui.SafetyOverlayRenderer;
import dev.akkariin.beacon.service.ui.WorldAndUiRpcRegistrar;
import dev.akkariin.beacon.test.BeaconAutoValidator;
import dev.akkariin.beacon.ui.BeaconConfigScreen;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.ChatFormatting;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Client entrypoint for Beacon.
 *
 * <p>Initializes {@link BeaconConfig}, {@link SafetyController}, {@link ClientThreadExecutor},
 * {@link RpcDispatcher}, and {@link IpcServer}, and exposes clean registration points for
 * M3a/M3b/M4 capability modules.</p>
 */
public final class BeaconClient implements ClientModInitializer {

    @FunctionalInterface
    public interface ModuleRegistrar {
        void register(BeaconClient client);
    }

    private static volatile BeaconClient instance;
    private static final List<ModuleRegistrar> PENDING_REGISTRARS = new CopyOnWriteArrayList<>();

    public record ConfigApplyOutcome(boolean saved, boolean ipcRestarted, boolean ipcRunning, String error) {
    }

    private final AtomicBoolean stopped = new AtomicBoolean(false);
    private final Object ipcLock = new Object();
    private Path configDir;
    private BeaconConfig config;
    private SafetyController safetyController;
    private ClientThreadExecutor clientExecutor;
    private WaitUntilService waitUntilService;
    private RpcDispatcher dispatcher;
    private volatile IpcServer ipcServer;
    private volatile RelayClient relayClient;
    private Thread shutdownHook;

    public BeaconClient() {
        instance = this;
    }

    public static BeaconClient getInstance() {
        BeaconClient current = instance;
        if (current == null) {
            throw new IllegalStateException("BeaconClient has not been initialized yet");
        }
        return current;
    }

    public static boolean isInitialized() {
        return instance != null && instance.ipcServer != null;
    }

    /**
     * Allows feature modules or M4 integration wiring to register hooks either before or after
     * {@link #onInitializeClient()} runs.
     */
    public static void addModuleRegistrar(ModuleRegistrar registrar) {
        if (registrar == null) {
            return;
        }
        BeaconClient current = instance;
        if (current != null && current.dispatcher != null) {
            registrar.register(current);
        } else {
            PENDING_REGISTRARS.add(registrar);
        }
    }

    @Override
    public void onInitializeClient() {
        LogService.init();
        FabricEventService.init();

        Minecraft minecraft = Minecraft.getInstance();
        Path configDir = FabricLoader.getInstance().getConfigDir();
        this.configDir = configDir;

        this.config = BeaconConfig.load(configDir);
        this.clientExecutor = new ClientThreadExecutor(minecraft::execute, minecraft::isSameThread);
        this.safetyController = new SafetyController(
                config,
                () -> {
                    BeaconRuntime.markAiActivityAndReleaseHostGrab(minecraft);
                    Runnable task = () -> releaseNonVirtualKeyMappings(minecraft);
                    if (minecraft.isSameThread()) {
                        task.run();
                    } else {
                        minecraft.execute(task);
                    }
                },
                aborted -> BeaconRuntime.onAiControlEnded(minecraft, aborted)
        );

        BeaconKeyMappings.register();
        BeaconKeyMappings.syncAbortKeyLabel(this.safetyController);
        SafetyOverlayRenderer.register(this.safetyController);

        this.dispatcher = new RpcDispatcher(safetyController);
        ObserveService observeService = new ObserveService(this.safetyController, this.clientExecutor);
        this.waitUntilService = new WaitUntilService(observeService, minecraft, this.safetyController);
        ClientTickEvents.END_CLIENT_TICK.register(client -> this.waitUntilService.onClientTick());
        WorldAndUiRpcRegistrar.register(
                this.dispatcher,
                minecraft,
                this.clientExecutor,
                this.safetyController,
                observeService,
                this.waitUntilService
        );
        DebugRpcRegistrar.register(this.dispatcher);
        ServerAndIntegrationRpcRegistrar.register(this.dispatcher);

        for (ModToolRegistrar registrar : FabricLoader.getInstance().getEntrypoints("beacon", ModToolRegistrar.class)) {
            try {
                registrar.register(ModToolRegistry.getInstance());
            } catch (Throwable t) {
                BeaconMod.LOGGER.error("Failed to run Beacon mod tool registrar entrypoint", t);
            }
        }

        this.ipcServer = createIpcServer(minecraft);

        for (ModuleRegistrar registrar : PENDING_REGISTRARS) {
            try {
                registrar.register(this);
            } catch (Throwable t) {
                BeaconMod.LOGGER.error("Failed to run Beacon module registrar", t);
            }
        }
        PENDING_REGISTRARS.clear();

        try {
            this.ipcServer.start();
            BeaconMod.LOGGER.info("Beacon IPC listening on http://{}:{} (auth={})",
                    ipcServer.getHost(), ipcServer.getPort(), config.isAuthEnabled());
        } catch (Exception e) {
            BeaconMod.LOGGER.error("Failed to start Beacon IPC server on {}:{}",
                    config.getHost(), config.getPort(), e);
        }

        this.relayClient = new RelayClient(
                this.config,
                this.dispatcher,
                this.clientExecutor,
                () -> {
                    IpcServer current = this.ipcServer;
                    return current != null ? current.buildHealthJson() : dispatcher.getSafetyController().getSnapshot().toJson();
                },
                msg -> {
                    ChatService.recordIncomingStatic("relay", "beacon", msg, false);
                    minecraft.execute(() -> {
                        if (minecraft.player != null) {
                            minecraft.player.sendSystemMessage(
                                    Component.literal("[Beacon Relay] " + msg).withStyle(ChatFormatting.AQUA)
                            );
                        }
                    });
                },
                () -> {
                    IpcServer current = this.ipcServer;
                    return current != null ? current.resolveDisplayName() : resolveFallbackDisplayName(minecraft);
                },
                resolveModVersion(),
                BeaconMod.MINECRAFT_VERSION
        );
        this.relayClient.start();

        BeaconCommands.register(this);
        BeaconConfigScreen.registerHooks(this);
        BeaconAutoValidator.register(this);

        ClientLifecycleEvents.CLIENT_STOPPING.register(client -> shutdown());
        this.shutdownHook = new Thread(this::shutdown, "beacon-shutdown");
        Runtime.getRuntime().addShutdownHook(this.shutdownHook);
    }

    public void shutdown() {
        if (!stopped.compareAndSet(false, true)) {
            return;
        }
        if (relayClient != null) {
            relayClient.stop(true);
        }
        if (ipcServer != null) {
            ipcServer.stop();
        }
        if (waitUntilService != null) {
            waitUntilService.shutdown();
        }
        if (safetyController != null) {
            safetyController.shutdown();
        }
        if (clientExecutor != null) {
            clientExecutor.shutdown();
        }
        BeaconRuntime.virtualInput().clearAll();
        BeaconRuntime.viewport().reset();
        if (shutdownHook != null) {
            try {
                Runtime.getRuntime().removeShutdownHook(shutdownHook);
            } catch (IllegalStateException ignored) {
                // JVM is already shutting down.
            }
        }
    }

    public BeaconConfig getConfig() {
        return config;
    }

    public Path getConfigDir() {
        return configDir;
    }

    /**
     * Validates, persists, and applies an updated {@link BeaconConfig}.
     * Rebinds the embedded IPC server when host/port changed or the server is currently stopped;
     * otherwise refreshes {@code beacon-runtime.json} without dropping active listeners.
     */
    public ConfigApplyOutcome applyAndSaveConfig(BeaconConfig updated) {
        if (updated == null || config == null || configDir == null) {
            return new ConfigApplyOutcome(false, false, isIpcRunning(), "Beacon is not initialized");
        }

        synchronized (ipcLock) {
            BeaconConfig previous = config.copy();
            boolean relayChanged = config.hasRelayChanged(updated);
            boolean wasRunning = ipcServer != null && ipcServer.isRunning();
            BeaconConfig.ApplyResult diff = config.applyFrom(updated);
            boolean needRestart = diff.bindChanged() || !wasRunning;
            boolean restarted = false;

            if (needRestart) {
                if (ipcServer != null) {
                    ipcServer.stop();
                }
                IpcServer candidate = createIpcServer(Minecraft.getInstance());
                try {
                    candidate.start();
                    this.ipcServer = candidate;
                    restarted = true;
                    BeaconMod.LOGGER.info("Beacon IPC restarted on http://{}:{} (auth={})",
                            candidate.getHost(), candidate.getPort(), config.isAuthEnabled());
                } catch (Exception e) {
                    BeaconMod.LOGGER.error("Failed to restart Beacon IPC on {}:{}",
                            config.getHost(), config.getPort(), e);
                    config.restoreFrom(previous);
                    boolean restoredRunning = false;
                    if (wasRunning) {
                        IpcServer rollback = createIpcServer(Minecraft.getInstance());
                        try {
                            rollback.start();
                            this.ipcServer = rollback;
                            restoredRunning = true;
                        } catch (Exception rollbackError) {
                            BeaconMod.LOGGER.error("Failed to restore previous Beacon IPC listener", rollbackError);
                        }
                    }
                    return new ConfigApplyOutcome(false, false, restoredRunning,
                            "Bind failed (" + updated.getHost() + ":" + updated.getPort() + "): " + e.getMessage());
                }
            } else if (diff.runtimeChanged() && ipcServer != null) {
                try {
                    ipcServer.refreshDiscoveryFile();
                } catch (Exception e) {
                    BeaconMod.LOGGER.warn("Failed to refresh beacon-runtime.json: {}", e.getMessage());
                }
            }

            try {
                config.save(configDir);
            } catch (Exception e) {
                BeaconMod.LOGGER.error("Failed to save config/beacon.json", e);
                return new ConfigApplyOutcome(false, restarted, isIpcRunning(),
                        "Save failed: " + e.getMessage());
            }

            BeaconKeyMappings.syncAbortKeyLabel(safetyController);
            if (relayChanged && relayClient != null) {
                relayClient.syncWithConfig();
            }
            return new ConfigApplyOutcome(true, restarted, isIpcRunning(), null);
        }
    }

    private boolean isIpcRunning() {
        IpcServer server = this.ipcServer;
        return server != null && server.isRunning();
    }

    private IpcServer createIpcServer(Minecraft minecraft) {
        IpcServer server = new IpcServer(
                config,
                dispatcher,
                clientExecutor,
                configDir,
                resolveModVersion(),
                BeaconMod.MINECRAFT_VERSION
        );
        server.setHealthSnapshotSupplier(() -> readHealthSnapshot(minecraft));
        server.setDisplayNameSupplier(() -> resolveFallbackDisplayName(minecraft));
        return server;
    }

    private static String resolveFallbackDisplayName(Minecraft minecraft) {
        if (minecraft != null && minecraft.getUser() != null) {
            String name = BeaconConfig.sanitizeDisplayName(minecraft.getUser().getName());
            if (!name.isEmpty()) {
                return name;
            }
        }
        return "Beacon";
    }

    public SafetyController getSafetyController() {
        return safetyController;
    }

    public ClientThreadExecutor getClientExecutor() {
        return clientExecutor;
    }

    public RpcDispatcher getDispatcher() {
        return dispatcher;
    }

    public IpcServer getIpcServer() {
        return ipcServer;
    }

    public RelayClient getRelayClient() {
        return relayClient;
    }

    private static void releaseNonVirtualKeyMappings(Minecraft client) {
        if (client == null || client.options == null || client.options.keyMappings == null) {
            return;
        }
        var vi = BeaconRuntime.virtualInput();
        var backend = BeaconCompat.get().inputBackend();
        var heldKeys = vi.getHeldKeyCodes();
        var heldMouse = vi.getHeldNativeMouseButtons(backend);
        for (KeyMapping mapping : client.options.keyMappings) {
            var bound = net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper.getBoundKeyOf(mapping);
            if (bound == null) {
                mapping.setDown(false);
                continue;
            }
            boolean isHeldByAi = switch (bound.getType()) {
                case MOUSE -> heldMouse.contains(bound.getValue());
                default -> heldKeys.contains(bound.getValue());
            };
            if (!isHeldByAi) {
                mapping.setDown(false);
            }
        }
    }

    private static IpcServer.HealthSnapshot readHealthSnapshot(Minecraft minecraft) {
        try {
            boolean inWorld = minecraft.player != null && minecraft.level != null;
            Screen screen = BeaconCompat.get().getScreen(minecraft);
            String screenClass = screen != null ? screen.getClass().getName() : null;
            return new IpcServer.HealthSnapshot(inWorld, screenClass);
        } catch (Throwable ignored) {
            return new IpcServer.HealthSnapshot(false, null);
        }
    }

    private static String resolveModVersion() {
        return FabricLoader.getInstance()
                .getModContainer(BeaconMod.MOD_ID)
                .map(c -> c.getMetadata().getVersion().getFriendlyString())
                .orElse(BeaconMod.MOD_VERSION);
    }
}
