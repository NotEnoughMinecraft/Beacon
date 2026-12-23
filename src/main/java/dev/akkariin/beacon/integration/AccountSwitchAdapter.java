package dev.akkariin.beacon.integration;

import com.google.gson.JsonObject;

import java.util.List;

/**
 * Soft-integration contract for AccountSwitch / In-Game Account Switcher mods.
 */
public interface AccountSwitchAdapter {

    record AccountEntry(
            String id,
            String username,
            String uuid,
            String type,
            boolean active
    ) {
        public JsonObject toJson() {
            JsonObject obj = new JsonObject();
            if (id != null) {
                obj.addProperty("id", id);
            }
            obj.addProperty("username", username);
            if (uuid != null) {
                obj.addProperty("uuid", uuid);
            }
            obj.addProperty("type", type != null ? type : "unknown");
            obj.addProperty("active", active);
            return obj;
        }
    }

    record SwitchResult(
            boolean switched,
            String username,
            String uuid,
            String accountType,
            String message
    ) {
        public JsonObject toJson() {
            JsonObject obj = new JsonObject();
            obj.addProperty("switched", switched);
            obj.addProperty("username", username);
            if (uuid != null) {
                obj.addProperty("uuid", uuid);
            }
            if (accountType != null) {
                obj.addProperty("accountType", accountType);
            }
            if (message != null) {
                obj.addProperty("message", message);
            }
            return obj;
        }
    }

    IntegrationStatus getStatus();

    List<AccountEntry> listAccounts();

    SwitchResult switchAccount(String identifier, Boolean offline);
}
