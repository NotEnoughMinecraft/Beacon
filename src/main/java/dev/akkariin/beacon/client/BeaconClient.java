package dev.akkariin.beacon.client;

import dev.akkariin.beacon.BeaconMod;
import dev.akkariin.beacon.command.BeaconCommands;
import dev.akkariin.beacon.compat.BeaconCompat;
import dev.akkariin.beacon.config.BeaconConfig;
import dev.akkariin.beacon.ipc.ClientThreadExecutor;
import dev.akkariin.beacon.ipc.IpcServer;
import dev.akkariin.beacon.ipc.RpcDispatcher;
import dev.akkariin.beacon.safety.SafetyController;
import dev.akkariin.beacon.service.debug.DebugRpcRegistrar;
import dev.akkariin.beacon.service.debug.FabricEventService;
import dev.akkariin.beacon.service.debug.LogService;
import dev.akkariin.beacon.service.server.ServerAndIntegrationRpcRegistrar;
import dev.akkariin.beacon.service.ui.BeaconKeyMappings;
import dev.akkariin.beacon.service.ui.SafetyOverlayRenderer;
import dev.akkariin.beacon.service.ui.WorldAndUiRpcRegistrar;
import dev.akkariin.beacon.test.BeaconAutoValidator;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;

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

    private final AtomicBoolean stopped = new AtomicBoolean(false);
    private BeaconConfig config;
    private SafetyController safetyController;
    private ClientThreadExecutor clientExecutor;
    private RpcDispatcher dispatcher;
    private IpcServer ipcServer;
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

        this.config = BeaconConfig.load(configDir);
        this.clientExecutor = new ClientThreadExecutor(minecraft::execute, minecraft::isSameThread);
        this.safetyController = new SafetyController(config, () -> {
            if (minecraft.isSameThread()) {
                KeyMapping.releaseAll();
            } else {
                minecraft.execute(KeyMapping::releaseAll);
            }
        });

        BeaconKeyMappings.register();
        BeaconKeyMappings.syncAbortKeyLabel(this.safetyController);
        SafetyOverlayRenderer.register(this.safetyController);

        this.dispatcher = new RpcDispatcher(safetyController);
        WorldAndUiRpcRegistrar.register(this.dispatcher, minecraft, this.clientExecutor, this.safetyController);
        DebugRpcRegistrar.register(this.dispatcher);
        ServerAndIntegrationRpcRegistrar.register(this.dispatcher);

        this.ipcServer = new IpcServer(
                config,
                dispatcher,
                clientExecutor,
                configDir,
                resolveModVersion(),
                BeaconMod.MINECRAFT_VERSION
        );
        this.ipcServer.setHealthSnapshotSupplier(() -> readHealthSnapshot(minecraft));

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

        BeaconCommands.register(this);
        BeaconAutoValidator.register(this);

        ClientLifecycleEvents.CLIENT_STOPPING.register(client -> shutdown());
        this.shutdownHook = new Thread(this::shutdown, "beacon-shutdown");
        Runtime.getRuntime().addShutdownHook(this.shutdownHook);
    }

    public void shutdown() {
        if (!stopped.compareAndSet(false, true)) {
            return;
        }
        if (ipcServer != null) {
            ipcServer.stop();
        }
        if (safetyController != null) {
            safetyController.shutdown();
        }
        if (clientExecutor != null) {
            clientExecutor.shutdown();
        }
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
