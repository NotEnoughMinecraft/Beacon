package dev.akkariin.beacon.integration;

import com.google.gson.JsonObject;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Registry of soft-integration adapters with explicit test seams for deterministic testing.
 */
public final class IntegrationRegistry {

    private static final IntegrationRegistry INSTANCE = new IntegrationRegistry();

    private volatile AccountSwitchAdapter accountSwitchAdapter = new ReflectiveAccountSwitchAdapter();
    private volatile ViaFabricPlusAdapter viaFabricPlusAdapter = new ReflectiveViaFabricPlusAdapter();

    public IntegrationRegistry() {
    }

    public static IntegrationRegistry getInstance() {
        return INSTANCE;
    }

    public AccountSwitchAdapter getAccountSwitchAdapter() {
        return accountSwitchAdapter;
    }

    public void setAccountSwitchAdapter(AccountSwitchAdapter adapter) {
        this.accountSwitchAdapter = Objects.requireNonNull(adapter, "adapter");
    }

    public ViaFabricPlusAdapter getViaFabricPlusAdapter() {
        return viaFabricPlusAdapter;
    }

    public void setViaFabricPlusAdapter(ViaFabricPlusAdapter adapter) {
        this.viaFabricPlusAdapter = Objects.requireNonNull(adapter, "adapter");
    }

    public void resetDefaults() {
        this.accountSwitchAdapter = new ReflectiveAccountSwitchAdapter();
        this.viaFabricPlusAdapter = new ReflectiveViaFabricPlusAdapter();
    }

    public Map<String, IntegrationStatus> getAllStatuses() {
        Map<String, IntegrationStatus> statuses = new LinkedHashMap<>();
        statuses.put("accountswitch", safeStatus(accountSwitchAdapter));
        statuses.put("viafabricplus", safeStatus(viaFabricPlusAdapter));
        return statuses;
    }

    public JsonObject getAllStatusesJson() {
        JsonObject obj = new JsonObject();
        for (Map.Entry<String, IntegrationStatus> entry : getAllStatuses().entrySet()) {
            obj.add(entry.getKey(), entry.getValue().toJson());
        }
        return obj;
    }

    private static IntegrationStatus safeStatus(AccountSwitchAdapter adapter) {
        try {
            return adapter.getStatus();
        } catch (Throwable t) {
            return new IntegrationStatus(false, "accountswitch", null, "error", t.getMessage());
        }
    }

    private static IntegrationStatus safeStatus(ViaFabricPlusAdapter adapter) {
        try {
            return adapter.getStatus();
        } catch (Throwable t) {
            return new IntegrationStatus(false, "viafabricplus", null, "error", t.getMessage());
        }
    }
}
