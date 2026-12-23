package dev.akkariin.beacon.service.server;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import dev.akkariin.beacon.BeaconMod;
import dev.akkariin.beacon.integration.AccountSwitchAdapter;
import dev.akkariin.beacon.integration.IntegrationRegistry;
import dev.akkariin.beacon.integration.IntegrationStatus;
import dev.akkariin.beacon.integration.ViaFabricPlusAdapter;
import dev.akkariin.beacon.ipc.ControlMode;
import dev.akkariin.beacon.ipc.RpcContext;
import dev.akkariin.beacon.ipc.RpcDispatcher;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.ModContainer;
import net.fabricmc.loader.api.metadata.ModMetadata;
import net.fabricmc.loader.api.metadata.Person;
import net.minecraft.client.Minecraft;
import net.minecraft.client.User;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * Registers R1/R4 mods list, server connection, and AccountSwitch/ViaFabricPlus soft-integration RPC methods.
 */
public final class ServerAndIntegrationRpcRegistrar {

    public record ActiveUserInfo(String username, String uuid, String type) {
        public JsonObject toJson() {
            JsonObject obj = new JsonObject();
            obj.addProperty("username", username);
            if (uuid != null) {
                obj.addProperty("uuid", uuid);
            }
            obj.addProperty("type", type != null ? type : "unknown");
            return obj;
        }
    }

    private final IntegrationRegistry integrationRegistry;
    private final ServerConnectionService serverConnectionService;
    private final Supplier<ActiveUserInfo> activeUserSupplier;

    public ServerAndIntegrationRpcRegistrar() {
        this(
                IntegrationRegistry.getInstance(),
                new ServerConnectionService(IntegrationRegistry.getInstance()),
                ServerAndIntegrationRpcRegistrar::readMinecraftUser
        );
    }

    public ServerAndIntegrationRpcRegistrar(IntegrationRegistry integrationRegistry) {
        this(
                integrationRegistry,
                new ServerConnectionService(integrationRegistry),
                ServerAndIntegrationRpcRegistrar::readMinecraftUser
        );
    }

    public ServerAndIntegrationRpcRegistrar(
            IntegrationRegistry integrationRegistry,
            ServerConnectionService serverConnectionService,
            Supplier<ActiveUserInfo> activeUserSupplier
    ) {
        this.integrationRegistry = Objects.requireNonNull(integrationRegistry, "integrationRegistry");
        this.serverConnectionService = Objects.requireNonNull(serverConnectionService, "serverConnectionService");
        this.activeUserSupplier = Objects.requireNonNull(activeUserSupplier, "activeUserSupplier");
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
        dispatcher.registerSync("beacon/integrations/status", ControlMode.READ_ONLY, ctx -> integrationRegistry.getAllStatusesJson());
        dispatcher.registerSync("beacon/account/list", ControlMode.READ_ONLY, this::listAccounts);
        dispatcher.registerSync("beacon/account/switch", ControlMode.MUTATING, this::switchAccount);
        dispatcher.registerSync("beacon/via/versions", ControlMode.READ_ONLY, this::listViaVersions);
        dispatcher.registerSync("beacon/via/set_version", ControlMode.MUTATING, this::setViaVersion);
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
        res.add("integrations", integrationRegistry.getAllStatusesJson());
        return res;
    }

    private JsonObject listAccounts(RpcContext ctx) {
        AccountSwitchAdapter adapter = integrationRegistry.getAccountSwitchAdapter();
        IntegrationStatus status = adapter.getStatus();
        List<AccountSwitchAdapter.AccountEntry> accounts = adapter.listAccounts();

        JsonObject res = new JsonObject();
        ActiveUserInfo active = activeUserSupplier.get();
        if (active != null) {
            res.add("activeAccount", active.toJson());
        } else {
            res.add("activeAccount", com.google.gson.JsonNull.INSTANCE);
        }

        JsonArray accountsArr = new JsonArray();
        for (AccountSwitchAdapter.AccountEntry entry : accounts) {
            accountsArr.add(entry.toJson());
        }
        res.add("accounts", accountsArr);
        res.add("integration", status.toModDetailsJson());
        return res;
    }

    private JsonObject switchAccount(RpcContext ctx) {
        String identifier = ctx.reqString("identifier");
        Boolean offline = ctx.hasParam("offline") ? ctx.optBoolean("offline", false) : null;

        AccountSwitchAdapter adapter = integrationRegistry.getAccountSwitchAdapter();
        AccountSwitchAdapter.SwitchResult result = adapter.switchAccount(identifier, offline);
        JsonObject res = result.toJson();
        res.add("integration", adapter.getStatus().toModDetailsJson());
        return res;
    }

    private JsonObject listViaVersions(RpcContext ctx) {
        ViaFabricPlusAdapter adapter = integrationRegistry.getViaFabricPlusAdapter();
        IntegrationStatus status = adapter.getStatus();
        String current = status.available() ? adapter.getCurrentTargetVersion() : null;
        List<ViaFabricPlusAdapter.ProtocolVersionEntry> versions = status.available() ? adapter.listVersions() : List.of();

        JsonObject res = new JsonObject();
        res.addProperty("available", status.available());
        res.addProperty("mod", "viafabricplus");
        res.addProperty("nativeVersion", BeaconMod.MINECRAFT_VERSION);
        if (current != null) {
            res.addProperty("currentTargetVersion", current);
        } else {
            res.add("currentTargetVersion", com.google.gson.JsonNull.INSTANCE);
        }

        JsonArray arr = new JsonArray();
        for (ViaFabricPlusAdapter.ProtocolVersionEntry v : versions) {
            arr.add(v.toJson());
        }
        res.add("versions", arr);
        res.add("integration", status.toModDetailsJson());
        return res;
    }

    private JsonObject setViaVersion(RpcContext ctx) {
        String version = ctx.reqString("version");
        ViaFabricPlusAdapter adapter = integrationRegistry.getViaFabricPlusAdapter();
        String updated = adapter.setTargetVersion(version);

        JsonObject res = new JsonObject();
        res.addProperty("updated", true);
        res.addProperty("mod", "viafabricplus");
        res.addProperty("currentTargetVersion", updated);
        res.add("integration", adapter.getStatus().toModDetailsJson());
        return res;
    }

    private static ActiveUserInfo readMinecraftUser() {
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc == null) {
                return null;
            }
            User user = mc.getUser();
            if (user == null) {
                return null;
            }
            String uuid = user.getProfileId() != null ? user.getProfileId().toString() : null;
            String token = user.getAccessToken();
            String type = (token == null || token.isBlank() || "0".equals(token)) ? "offline" : "msa";
            return new ActiveUserInfo(user.getName(), uuid, type);
        } catch (Throwable ignored) {
            return null;
        }
    }
}
