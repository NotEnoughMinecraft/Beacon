package dev.akkariin.beacon.command;

import dev.akkariin.beacon.client.BeaconClient;
import dev.akkariin.beacon.config.BeaconConfig;
import dev.akkariin.beacon.integration.IntegrationRegistry;
import dev.akkariin.beacon.integration.IntegrationStatus;
import dev.akkariin.beacon.ipc.IpcServer;
import dev.akkariin.beacon.ipc.RelayClient;
import dev.akkariin.beacon.safety.SafetyController;
import dev.akkariin.beacon.safety.SafetyStateSnapshot;
import dev.akkariin.beacon.service.debug.ChatService;
import dev.akkariin.beacon.service.ui.BeaconKeyMappings;
import dev.akkariin.beacon.test.BeaconAutoValidator;
import dev.akkariin.beacon.ui.BeaconConfigScreen;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.minecraft.ChatFormatting;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;

import java.nio.file.Path;
import java.util.Map;
import java.util.Objects;

/**
 * Registers client-side {@code /beacon} commands for status inspection, local R5 safety abort/unlock,
 * IPC discovery inspection, and live automated self-testing.
 */
public final class BeaconCommands {

    private static volatile boolean registered = false;

    private BeaconCommands() {
    }

    public static synchronized void register(BeaconClient beaconClient) {
        Objects.requireNonNull(beaconClient, "beaconClient");
        if (registered) {
            return;
        }
        registered = true;

        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) ->
                dispatcher.register(ClientCommands.literal("beacon")
                        .executes(ctx -> showStatus(beaconClient, ctx.getSource()))
                        .then(ClientCommands.literal("status")
                                .executes(ctx -> showStatus(beaconClient, ctx.getSource())))
                        .then(ClientCommands.literal("abort")
                                .executes(ctx -> triggerAbort(beaconClient, ctx.getSource())))
                        .then(ClientCommands.literal("unlock")
                                .executes(ctx -> clearAbort(beaconClient, ctx.getSource())))
                        .then(ClientCommands.literal("ipc")
                                .executes(ctx -> showIpcInfo(beaconClient, ctx.getSource())))
                        .then(ClientCommands.literal("test")
                                .executes(ctx -> runValidator(beaconClient, ctx.getSource())))
                        .then(ClientCommands.literal("config")
                                .executes(ctx -> openConfig(beaconClient, ctx.getSource())))
                        .then(ClientCommands.literal("relay")
                                .executes(ctx -> showRelayStatus(beaconClient, ctx.getSource()))
                                .then(ClientCommands.literal("status")
                                        .executes(ctx -> showRelayStatus(beaconClient, ctx.getSource())))
                                .then(ClientCommands.literal("pair")
                                        .executes(ctx -> pairRelay(beaconClient, ctx.getSource())))
                                .then(ClientCommands.literal("revoke")
                                        .executes(ctx -> revokeRelay(beaconClient, ctx.getSource())))
                                .then(ClientCommands.literal("reconnect")
                                        .executes(ctx -> reconnectRelay(beaconClient, ctx.getSource()))))
                )
        );
    }

    private static int showStatus(BeaconClient beaconClient, FabricClientCommandSource source) {
        IpcServer ipc = beaconClient.getIpcServer();
        BeaconConfig config = beaconClient.getConfig();
        SafetyController safety = beaconClient.getSafetyController();
        BeaconKeyMappings.syncAbortKeyLabel(safety);
        SafetyStateSnapshot snap = safety.getSnapshot();

        String ipcText = (ipc != null && ipc.isRunning())
                ? "http://" + ipc.getHost() + ":" + ipc.getPort() + " (auth=" + config.isAuthEnabled() + ")"
                : "stopped";

        sendFeedback(source, Component.literal("[Beacon] ")
                .withStyle(ChatFormatting.GOLD, ChatFormatting.BOLD)
                .append(Component.literal("IPC: " + ipcText).withStyle(ChatFormatting.WHITE)));

        ChatFormatting stateColor = switch (snap.state()) {
            case IDLE -> ChatFormatting.GREEN;
            case ACTIVE_CONTROL -> ChatFormatting.RED;
            case ABORTED -> ChatFormatting.YELLOW;
        };
        String sessionDesc = snap.activeSessionId() != null
                ? snap.activeSessionId() + (snap.activeAction() != null ? " (" + snap.activeAction() + ")" : "")
                : "none";
        sendFeedback(source, Component.literal("  Safety: ")
                .withStyle(ChatFormatting.GRAY)
                .append(Component.literal(snap.state().name()).withStyle(stateColor))
                .append(Component.literal(" | abortKey=" + snap.abortKey() + " | session=" + sessionDesc)
                        .withStyle(ChatFormatting.WHITE)));

        Map<String, IntegrationStatus> integrations = IntegrationRegistry.getInstance().getAllStatuses();
        IntegrationStatus asStatus = integrations.get("accountswitch");
        IntegrationStatus viaStatus = integrations.get("viafabricplus");
        sendFeedback(source, Component.literal("  Integrations: ")
                .withStyle(ChatFormatting.GRAY)
                .append(Component.literal("AccountSwitch=" + formatIntegration(asStatus)
                        + ", ViaFabricPlus=" + formatIntegration(viaStatus))
                        .withStyle(ChatFormatting.AQUA)));
        return 1;
    }

    private static int triggerAbort(BeaconClient beaconClient, FabricClientCommandSource source) {
        SafetyController safety = beaconClient.getSafetyController();
        BeaconKeyMappings.syncAbortKeyLabel(safety);
        boolean transitioned = safety.triggerAbort("command");
        KeyMapping.releaseAll();

        if (transitioned) {
            sendFeedback(source, Component.translatable("beacon.command.aborted")
                    .withStyle(ChatFormatting.YELLOW));
        } else {
            sendFeedback(source, Component.translatable("beacon.command.already_aborted")
                    .withStyle(ChatFormatting.YELLOW));
        }
        return 1;
    }

    private static int clearAbort(BeaconClient beaconClient, FabricClientCommandSource source) {
        SafetyController safety = beaconClient.getSafetyController();
        boolean unlocked = safety.clearAbort();
        if (unlocked) {
            sendFeedback(source, Component.translatable("beacon.command.unlocked")
                    .withStyle(ChatFormatting.GREEN));
        } else {
            sendFeedback(source, Component.translatable("beacon.command.already_unlocked")
                    .withStyle(ChatFormatting.GREEN));
        }
        return 1;
    }

    private static int showIpcInfo(BeaconClient beaconClient, FabricClientCommandSource source) {
        IpcServer ipc = beaconClient.getIpcServer();
        BeaconConfig config = beaconClient.getConfig();

        String host = ipc != null && ipc.isRunning() ? ipc.getHost() : config.getHost();
        int port = ipc != null && ipc.isRunning() ? ipc.getPort() : config.getPort();
        Path discoveryPath = ipc != null && ipc.getDiscoveryFile() != null
                ? ipc.getDiscoveryFile().getFilePath()
                : null;

        sendFeedback(source, Component.translatable("beacon.command.ipc", host, port, config.isAuthEnabled())
                .withStyle(ChatFormatting.AQUA));
        if (discoveryPath != null) {
            sendFeedback(source, Component.literal("  Discovery file: " + discoveryPath.toAbsolutePath())
                    .withStyle(ChatFormatting.GRAY));
        }
        if (config.isAuthEnabled()) {
            sendFeedback(source, Component.literal("  Bearer token: " + maskToken(config.getToken()))
                    .withStyle(ChatFormatting.GRAY));
        } else {
            sendFeedback(source, Component.literal("  Bearer auth disabled (config/beacon.json: authEnabled=false)")
                    .withStyle(ChatFormatting.YELLOW));
        }
        return 1;
    }

    private static int openConfig(BeaconClient beaconClient, FabricClientCommandSource source) {
        BeaconConfigScreen.openDeferred(beaconClient);
        return 1;
    }

    private static int showRelayStatus(BeaconClient beaconClient, FabricClientCommandSource source) {
        RelayClient relay = beaconClient.getRelayClient();
        if (relay == null) {
            sendFeedback(source, Component.literal("[Beacon Relay] Not initialized").withStyle(ChatFormatting.YELLOW));
            return 1;
        }
        RelayClient.Status status = relay.getStatus();
        ChatFormatting color = switch (status.state()) {
            case CONNECTED -> ChatFormatting.GREEN;
            case CONNECTING -> ChatFormatting.YELLOW;
            case ERROR -> ChatFormatting.RED;
            case DISABLED -> ChatFormatting.GRAY;
        };
        sendFeedback(source, Component.literal("[Beacon Relay] ")
                .withStyle(ChatFormatting.GOLD, ChatFormatting.BOLD)
                .append(Component.literal(status.state().name()).withStyle(color))
                .append(Component.literal(status.relayUrl().isBlank() ? "" : " (" + status.relayUrl() + ")")
                        .withStyle(ChatFormatting.GRAY)));
        if (status.hasActivePairCode()) {
            long secLeft = Math.max(0L, (status.pairExpiresAtMs() - System.currentTimeMillis()) / 1000L);
            sendFeedback(source, Component.literal("  Pairing code: " + status.pairCode() + " (" + secLeft + "s left)")
                    .withStyle(ChatFormatting.AQUA));
        }
        if (status.lastError() != null && !status.lastError().isBlank()) {
            sendFeedback(source, Component.literal("  Error: " + status.lastError()).withStyle(ChatFormatting.RED));
        }
        return 1;
    }

    private static int pairRelay(BeaconClient beaconClient, FabricClientCommandSource source) {
        RelayClient relay = beaconClient.getRelayClient();
        if (relay == null) {
            sendFeedback(source, Component.literal("[Beacon Relay] Not initialized").withStyle(ChatFormatting.RED));
            return 1;
        }
        Minecraft client = Minecraft.getInstance();
        relay.requestNewPairCodeAsync(result -> client.execute(() -> {
            if (result.ok()) {
                long secLeft = Math.max(0L, (result.expiresAtMs() - System.currentTimeMillis()) / 1000L);
                sendFeedback(source, Component.literal("[Beacon Relay] Pairing code: ")
                        .withStyle(ChatFormatting.GOLD)
                        .append(Component.literal(result.pairCode()).withStyle(ChatFormatting.AQUA, ChatFormatting.BOLD))
                        .append(Component.literal(" (" + secLeft + "s)").withStyle(ChatFormatting.GRAY)));
            } else {
                sendFeedback(source, Component.literal("[Beacon Relay] Pair failed: " + result.error())
                        .withStyle(ChatFormatting.RED));
            }
        }));
        return 1;
    }

    private static int revokeRelay(BeaconClient beaconClient, FabricClientCommandSource source) {
        RelayClient relay = beaconClient.getRelayClient();
        if (relay == null) {
            sendFeedback(source, Component.literal("[Beacon Relay] Not initialized").withStyle(ChatFormatting.RED));
            return 1;
        }
        Minecraft client = Minecraft.getInstance();
        relay.revokeTokensAsync(result -> client.execute(() -> {
            if (result.ok()) {
                sendFeedback(source, Component.literal("[Beacon Relay] Revoked " + result.revoked() + " MCP token(s).")
                        .withStyle(ChatFormatting.GREEN));
            } else {
                sendFeedback(source, Component.literal("[Beacon Relay] Revoke failed: " + result.error())
                        .withStyle(ChatFormatting.RED));
            }
        }));
        return 1;
    }

    private static int reconnectRelay(BeaconClient beaconClient, FabricClientCommandSource source) {
        RelayClient relay = beaconClient.getRelayClient();
        if (relay == null) {
            sendFeedback(source, Component.literal("[Beacon Relay] Not initialized").withStyle(ChatFormatting.RED));
            return 1;
        }
        relay.syncWithConfig();
        sendFeedback(source, Component.literal("[Beacon Relay] Reconnecting...").withStyle(ChatFormatting.AQUA));
        return 1;
    }

    private static int runValidator(BeaconClient beaconClient, FabricClientCommandSource source) {
        Minecraft client = Minecraft.getInstance();
        sendFeedback(source, Component.literal("[Beacon] Starting live R1-R5 automated self-test...")
                .withStyle(ChatFormatting.GOLD));
        BeaconAutoValidator.runAsync(client, beaconClient, msg -> {
            if (client.isSameThread()) {
                sendFeedback(source, msg);
            } else {
                client.execute(() -> sendFeedback(source, msg));
            }
        });
        return 1;
    }

    private static void sendFeedback(FabricClientCommandSource source, Component message) {
        if (message != null) {
            ChatService.recordIncomingStatic("client_command", "beacon", message.getString(), false);
        }
        source.sendFeedback(message);
    }

    private static String formatIntegration(IntegrationStatus status) {
        if (status == null) {
            return "absent";
        }
        if (status.available()) {
            String ver = status.version() != null ? status.version() : "unknown";
            return "available (" + ver + ", " + status.adapterType() + ")";
        }
        return "absent (" + status.adapterType() + ")";
    }

    private static String maskToken(String token) {
        if (token == null || token.isBlank()) {
            return "<none>";
        }
        if (token.length() <= 8) {
            return "****";
        }
        return token.substring(0, 4) + "..." + token.substring(token.length() - 4) + " (see beacon-runtime.json)";
    }
}
