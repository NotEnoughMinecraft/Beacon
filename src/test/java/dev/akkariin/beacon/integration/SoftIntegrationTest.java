package dev.akkariin.beacon.integration;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.akkariin.beacon.BeaconMod;
import dev.akkariin.beacon.config.BeaconConfig;
import dev.akkariin.beacon.ipc.ClientThreadExecutor;
import dev.akkariin.beacon.ipc.RpcDispatcher;
import dev.akkariin.beacon.ipc.RpcErrorCode;
import dev.akkariin.beacon.ipc.RpcRequest;
import dev.akkariin.beacon.ipc.RpcResponse;
import dev.akkariin.beacon.safety.SafetyController;
import dev.akkariin.beacon.service.server.ServerAndIntegrationRpcRegistrar;
import dev.akkariin.beacon.service.server.ServerConnectionService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class SoftIntegrationTest {

    private SafetyController safetyController;
    private ClientThreadExecutor clientExecutor;

    @AfterEach
    void tearDown() {
        IntegrationRegistry.getInstance().resetDefaults();
        if (safetyController != null) {
            safetyController.shutdown();
        }
        if (clientExecutor != null) {
            clientExecutor.shutdown();
        }
    }

    private RpcDispatcher createDispatcher(IntegrationRegistry registry) {
        safetyController = new SafetyController(BeaconConfig.createDefault());
        clientExecutor = ClientThreadExecutor.directForTest();
        RpcDispatcher dispatcher = new RpcDispatcher(safetyController);
        ServerAndIntegrationRpcRegistrar registrar = new ServerAndIntegrationRpcRegistrar(
                registry,
                new ServerConnectionService(registry),
                () -> new ServerAndIntegrationRpcRegistrar.ActiveUserInfo(
                        "BeaconPlayer",
                        "00000000-0000-0000-0000-000000000001",
                        "offline"
                )
        );
        registrar.registerAll(dispatcher);
        return dispatcher;
    }

    @Test
    void absentModsNeverCrashAndReturnModNotAvailable() {
        IntegrationRegistry registry = new IntegrationRegistry();
        RpcDispatcher dispatcher = createDispatcher(registry);

        assertFalse(registry.getAccountSwitchAdapter().getStatus().available());
        assertFalse(registry.getViaFabricPlusAdapter().getStatus().available());
        assertTrue(registry.getAccountSwitchAdapter().listAccounts().isEmpty());
        assertTrue(registry.getViaFabricPlusAdapter().listVersions().isEmpty());

        RpcResponse statusResp = dispatcher.dispatch(
                new RpcRequest("1", "beacon/integrations/status", new JsonObject(), 5000),
                clientExecutor
        ).join();
        assertTrue(statusResp.ok());
        JsonObject statusJson = statusResp.result().getAsJsonObject();
        assertFalse(statusJson.getAsJsonObject("accountswitch").get("available").getAsBoolean());
        assertEquals("absent", statusJson.getAsJsonObject("accountswitch").get("adapterType").getAsString());
        assertFalse(statusJson.getAsJsonObject("viafabricplus").get("available").getAsBoolean());

        RpcResponse accountListResp = dispatcher.dispatch(
                new RpcRequest("2", "beacon/account/list", new JsonObject(), 5000),
                clientExecutor
        ).join();
        assertTrue(accountListResp.ok());
        JsonObject accJson = accountListResp.result().getAsJsonObject();
        assertEquals("BeaconPlayer", accJson.getAsJsonObject("activeAccount").get("username").getAsString());
        assertEquals(0, accJson.getAsJsonArray("accounts").size());
        assertFalse(accJson.getAsJsonObject("integration").get("available").getAsBoolean());

        JsonObject switchParams = new JsonObject();
        switchParams.addProperty("identifier", "AltPlayer");
        RpcResponse switchResp = dispatcher.dispatch(
                new RpcRequest("3", "beacon/account/switch", switchParams, 5000),
                clientExecutor
        ).join();
        assertFalse(switchResp.ok());
        assertEquals(RpcErrorCode.MOD_NOT_AVAILABLE.name(), switchResp.error().code());
        assertEquals("accountswitch", switchResp.error().details().get("mod").getAsString());

        RpcResponse viaVersionsResp = dispatcher.dispatch(
                new RpcRequest("4", "beacon/via/versions", new JsonObject(), 5000),
                clientExecutor
        ).join();
        assertTrue(viaVersionsResp.ok());
        JsonObject viaJson = viaVersionsResp.result().getAsJsonObject();
        assertFalse(viaJson.get("available").getAsBoolean());
        assertEquals(BeaconMod.MINECRAFT_VERSION, viaJson.get("nativeVersion").getAsString());
        assertEquals(0, viaJson.getAsJsonArray("versions").size());

        JsonObject setVerParams = new JsonObject();
        setVerParams.addProperty("version", "1.21.4");
        RpcResponse setVerResp = dispatcher.dispatch(
                new RpcRequest("5", "beacon/via/set_version", setVerParams, 5000),
                clientExecutor
        ).join();
        assertFalse(setVerResp.ok());
        assertEquals(RpcErrorCode.MOD_NOT_AVAILABLE.name(), setVerResp.error().code());
        assertEquals("viafabricplus", setVerResp.error().details().get("mod").getAsString());

        // servers/connect with viaVersion fails cleanly with MOD_NOT_AVAILABLE
        JsonObject connectParams = new JsonObject();
        connectParams.addProperty("action", "connect");
        connectParams.addProperty("address", "127.0.0.1:25565");
        connectParams.addProperty("viaVersion", "1.21.4");
        RpcResponse connectResp = dispatcher.dispatch(
                new RpcRequest("6", "beacon/servers/connect", connectParams, 5000),
                clientExecutor
        ).join();
        assertFalse(connectResp.ok());
        assertEquals(RpcErrorCode.MOD_NOT_AVAILABLE.name(), connectResp.error().code());
        assertEquals("viafabricplus", connectResp.error().details().get("mod").getAsString());
    }

    @Test
    void mockedAdaptersDelegateAccountSwitchAndViaVersionCleanly() {
        IntegrationRegistry registry = new IntegrationRegistry();
        AtomicReference<String> activeAccount = new AtomicReference<>("BeaconPlayer");
        AtomicReference<String> currentVia = new AtomicReference<>("26.4");

        registry.setAccountSwitchAdapter(new AccountSwitchAdapter() {
            @Override
            public IntegrationStatus getStatus() {
                return new IntegrationStatus(true, "accountswitch", "1.2.0", "mock", "Mock AccountSwitch");
            }

            @Override
            public List<AccountEntry> listAccounts() {
                return List.of(
                        new AccountEntry("acc-1", "BeaconPlayer", "uuid-1", "msa", "BeaconPlayer".equals(activeAccount.get())),
                        new AccountEntry("acc-2", "TesterAlt", "uuid-2", "offline", "TesterAlt".equals(activeAccount.get()))
                );
            }

            @Override
            public SwitchResult switchAccount(String identifier, Boolean offline) {
                activeAccount.set(identifier);
                return new SwitchResult(true, identifier, "uuid-2", Boolean.TRUE.equals(offline) ? "offline" : "msa", "Switched");
            }
        });

        registry.setViaFabricPlusAdapter(new ViaFabricPlusAdapter() {
            @Override
            public IntegrationStatus getStatus() {
                return new IntegrationStatus(true, "viafabricplus", "4.0.0", "mock", "Mock ViaFabricPlus");
            }

            @Override
            public String getCurrentTargetVersion() {
                return currentVia.get();
            }

            @Override
            public List<ProtocolVersionEntry> listVersions() {
                return List.of(
                        new ProtocolVersionEntry("26.4", "26.4", 770, "26.4".equals(currentVia.get())),
                        new ProtocolVersionEntry("1.21.4", "1.21.4", 769, "1.21.4".equals(currentVia.get())),
                        new ProtocolVersionEntry("1.20.1", "1.20.1", 763, "1.20.1".equals(currentVia.get()))
                );
            }

            @Override
            public String setTargetVersion(String version) {
                currentVia.set(version);
                return version;
            }
        });

        RpcDispatcher dispatcher = createDispatcher(registry);

        RpcResponse modsResp = dispatcher.dispatch(
                new RpcRequest("m1", "beacon/mods/list", new JsonObject(), 5000),
                clientExecutor
        ).join();
        assertTrue(modsResp.ok());
        assertTrue(modsResp.result().getAsJsonObject()
                .getAsJsonObject("integrations")
                .getAsJsonObject("accountswitch")
                .get("available").getAsBoolean());

        RpcResponse accList = dispatcher.dispatch(
                new RpcRequest("a1", "beacon/account/list", new JsonObject(), 5000),
                clientExecutor
        ).join();
        assertTrue(accList.ok());
        JsonArray accounts = accList.result().getAsJsonObject().getAsJsonArray("accounts");
        assertEquals(2, accounts.size());

        JsonObject switchParams = new JsonObject();
        switchParams.addProperty("identifier", "TesterAlt");
        switchParams.addProperty("offline", true);
        RpcResponse switchResp = dispatcher.dispatch(
                new RpcRequest("a2", "beacon/account/switch", switchParams, 5000),
                clientExecutor
        ).join();
        assertTrue(switchResp.ok());
        assertTrue(switchResp.result().getAsJsonObject().get("switched").getAsBoolean());
        assertEquals("TesterAlt", activeAccount.get());

        JsonObject setVerParams = new JsonObject();
        setVerParams.addProperty("version", "1.21.4");
        RpcResponse setVerResp = dispatcher.dispatch(
                new RpcRequest("v1", "beacon/via/set_version", setVerParams, 5000),
                clientExecutor
        ).join();
        assertTrue(setVerResp.ok());
        assertEquals("1.21.4", setVerResp.result().getAsJsonObject().get("currentTargetVersion").getAsString());

        RpcResponse viaVersions = dispatcher.dispatch(
                new RpcRequest("v2", "beacon/via/versions", new JsonObject(), 5000),
                clientExecutor
        ).join();
        assertTrue(viaVersions.ok());
        assertEquals("1.21.4", viaVersions.result().getAsJsonObject().get("currentTargetVersion").getAsString());
        assertEquals(3, viaVersions.result().getAsJsonObject().getAsJsonArray("versions").size());
    }
}
