package dev.akkariin.beacon.service.server;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.akkariin.beacon.compat.BeaconCompat;
import dev.akkariin.beacon.integration.IntegrationRegistry;
import dev.akkariin.beacon.integration.IntegrationStatus;
import dev.akkariin.beacon.integration.ViaFabricPlusAdapter;
import dev.akkariin.beacon.ipc.RpcContext;
import dev.akkariin.beacon.ipc.RpcErrorCode;
import dev.akkariin.beacon.ipc.RpcException;
import dev.akkariin.beacon.mixin.network.ConnectScreenAccessor;
import io.netty.channel.ChannelFuture;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.gui.screens.multiplayer.JoinMultiplayerScreen;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.ServerList;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.minecraft.network.Connection;
import net.minecraft.network.chat.Component;

import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;

/**
 * R4 multiplayer server list & connection control service with ViaFabricPlus soft-integration.
 */
public final class ServerConnectionService {

    private final IntegrationRegistry integrationRegistry;

    public ServerConnectionService() {
        this(IntegrationRegistry.getInstance());
    }

    public ServerConnectionService(IntegrationRegistry integrationRegistry) {
        this.integrationRegistry = Objects.requireNonNull(integrationRegistry, "integrationRegistry");
    }

    public CompletableFuture<JsonObject> listServers(RpcContext ctx) {
        return ctx.clientExecutor().supplyAsync(() -> {
            Minecraft client = Minecraft.getInstance();
            ServerList serverList = new ServerList(client);
            serverList.load();

            ViaFabricPlusAdapter viaAdapter = integrationRegistry.getViaFabricPlusAdapter();
            IntegrationStatus viaStatus = viaAdapter.getStatus();
            String globalViaVersion = viaStatus.available() ? viaAdapter.getCurrentTargetVersion() : null;

            JsonArray serversArr = new JsonArray();
            for (int i = 0; i < serverList.size(); i++) {
                ServerData data = serverList.get(i);
                if (data == null) {
                    continue;
                }
                JsonObject entry = new JsonObject();
                entry.addProperty("index", i);
                entry.addProperty("name", data.name != null ? data.name : "");
                entry.addProperty("ip", data.ip != null ? data.ip : "");
                entry.addProperty("resourcePackStatus",
                        data.getResourcePackStatus() != null ? data.getResourcePackStatus().name() : "PROMPT");
                entry.addProperty("ping", data.ping);
                if (data.motd != null) {
                    entry.addProperty("motd", data.motd.getString());
                }
                if (data.players != null) {
                    JsonObject playersObj = new JsonObject();
                    playersObj.addProperty("online", data.players.online());
                    playersObj.addProperty("max", data.players.max());
                    entry.add("players", playersObj);
                }
                if (globalViaVersion != null) {
                    entry.addProperty("viaVersion", globalViaVersion);
                }
                serversArr.add(entry);
            }

            JsonObject res = new JsonObject();
            res.addProperty("count", serversArr.size());
            res.add("servers", serversArr);
            return res;
        }, ctx.timeoutMs());
    }

    public CompletableFuture<JsonObject> connect(RpcContext ctx) {
        String action = ctx.reqString("action").trim().toLowerCase(Locale.ROOT);
        if (!"connect".equals(action) && !"disconnect".equals(action) && !"cancel".equals(action)) {
            throw new RpcException(
                    RpcErrorCode.INVALID_PARAMS,
                    "Unknown server action '" + action + "'; expected connect, disconnect, or cancel"
            );
        }

        if ("cancel".equals(action)) {
            return ctx.clientExecutor().supplyAsync(() -> {
                Minecraft client = Minecraft.getInstance();
                Screen current = BeaconCompat.get().getScreen(client);
                if (!(current instanceof ConnectScreen connectScreen)) {
                    throw new RpcException(
                            RpcErrorCode.NO_ACTIVE_SCREEN,
                            "No active ConnectScreen to cancel"
                    );
                }
                abortConnectScreen(client, connectScreen);
                JsonObject res = new JsonObject();
                res.addProperty("action", "cancel");
                res.addProperty("cancelled", true);
                res.addProperty("screenClass", connectScreen.getClass().getName());
                return res;
            }, ctx.timeoutMs());
        }

        if ("disconnect".equals(action)) {
            return ctx.clientExecutor().supplyAsync(() -> {
                Minecraft client = Minecraft.getInstance();
                boolean wasConnected = client.level != null || client.getConnection() != null;
                if (wasConnected) {
                    client.disconnectFromWorld(Component.literal("Disconnected by Beacon"));
                } else if (BeaconCompat.get().getScreen(client) instanceof ConnectScreen connectScreen) {
                    abortConnectScreen(client, connectScreen);
                    wasConnected = true;
                }
                JsonObject res = new JsonObject();
                res.addProperty("action", "disconnect");
                res.addProperty("disconnected", wasConnected);
                return res;
            }, ctx.timeoutMs());
        }

        // "connect"
        String address = ctx.optString("address", null);
        boolean hasIndex = ctx.hasParam("serverIndex");
        Integer serverIndex = hasIndex ? ctx.reqInt("serverIndex") : null;
        if ((address == null || address.isBlank()) && serverIndex == null) {
            throw new RpcException(
                    RpcErrorCode.INVALID_PARAMS,
                    "Either 'address' or 'serverIndex' is required for action 'connect'"
            );
        }
        if (serverIndex != null && serverIndex < 0) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Parameter 'serverIndex' must be >= 0");
        }
        if (address != null && !address.isBlank() && !ServerAddress.isValidAddress(address.trim())) {
            throw new RpcException(
                    RpcErrorCode.INVALID_PARAMS,
                    "Invalid server address: " + address
            );
        }

        String label = ctx.optString("name", null);
        String viaVersion = ctx.optString("viaVersion", null);
        String appliedViaVersion = null;
        if (viaVersion != null && !viaVersion.isBlank()) {
            ViaFabricPlusAdapter viaAdapter = integrationRegistry.getViaFabricPlusAdapter();
            IntegrationStatus viaStatus = viaAdapter.getStatus();
            if (!viaStatus.available()) {
                throw new RpcException(
                        RpcErrorCode.MOD_NOT_AVAILABLE,
                        "ViaFabricPlus is not available to set viaVersion '" + viaVersion + "': " + viaStatus.reason(),
                        viaStatus.toModDetailsJson()
                );
            }
            appliedViaVersion = viaAdapter.setTargetVersion(viaVersion.trim());
        }

        final String finalAddress = address != null ? address.trim() : null;
        final String finalViaVersion = appliedViaVersion;

        return ctx.clientExecutor().supplyAsync(() -> {
            Minecraft client = Minecraft.getInstance();
            ServerData targetData;
            if (finalAddress != null && !finalAddress.isBlank()) {
                String serverName = (label != null && !label.isBlank()) ? label.trim() : finalAddress;
                targetData = new ServerData(serverName, finalAddress, ServerData.Type.OTHER);
            } else {
                ServerList serverList = new ServerList(client);
                serverList.load();
                if (serverIndex >= serverList.size()) {
                    throw new RpcException(
                            RpcErrorCode.INVALID_PARAMS,
                            "serverIndex " + serverIndex + " out of range (serverList size=" + serverList.size() + ")"
                    );
                }
                targetData = serverList.get(serverIndex);
                if (targetData == null || targetData.ip == null || !ServerAddress.isValidAddress(targetData.ip)) {
                    throw new RpcException(
                            RpcErrorCode.INVALID_PARAMS,
                            "Selected server entry at index " + serverIndex + " has an invalid address"
                    );
                }
            }

            if (BeaconCompat.get().getScreen(client) instanceof ConnectScreen existingConnectScreen) {
                abortConnectScreen(client, existingConnectScreen);
            }
            if (client.level != null || client.getConnection() != null) {
                client.disconnectFromWorld(Component.literal("Connecting to " + targetData.ip));
            }

            Screen currentScreen = BeaconCompat.get().getScreen(client);
            Screen parent = currentScreen != null
                    ? currentScreen
                    : new JoinMultiplayerScreen(new TitleScreen());

            ServerAddress parsed = ServerAddress.parseString(targetData.ip);
            ConnectScreen.startConnecting(parent, client, parsed, targetData, false, null);

            JsonObject res = new JsonObject();
            res.addProperty("action", "connect");
            res.addProperty("connecting", true);
            res.addProperty("name", targetData.name);
            res.addProperty("address", targetData.ip);
            if (finalViaVersion != null) {
                res.addProperty("viaVersion", finalViaVersion);
            }
            return res;
        }, ctx.timeoutMs());
    }

    private static void abortConnectScreen(Minecraft client, ConnectScreen connectScreen) {
        Screen parent = null;
        if ((Object) connectScreen instanceof ConnectScreenAccessor acc) {
            synchronized (connectScreen) {
                acc.beacon$setAborted(true);
                ChannelFuture cf = acc.beacon$getChannelFuture();
                if (cf != null) {
                    cf.cancel(true);
                    acc.beacon$setChannelFuture(null);
                }
                Connection conn = acc.beacon$getConnection();
                if (conn != null) {
                    conn.disconnect(ConnectScreen.ABORT_CONNECTION);
                }
            }
            parent = acc.beacon$getParent();
        } else {
            connectScreen.onClose();
        }
        BeaconCompat.get().setScreen(client, parent);
    }
}
