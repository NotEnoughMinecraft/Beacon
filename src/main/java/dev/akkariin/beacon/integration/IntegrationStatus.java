package dev.akkariin.beacon.integration;

import com.google.gson.JsonObject;

/**
 * Runtime availability & metadata descriptor for a soft-integrated mod.
 */
public record IntegrationStatus(
        boolean available,
        String modId,
        String version,
        String adapterType,
        String reason
) {
    public JsonObject toJson() {
        JsonObject obj = new JsonObject();
        obj.addProperty("available", available);
        obj.addProperty("modId", modId);
        if (version != null) {
            obj.addProperty("version", version);
        } else {
            obj.add("version", com.google.gson.JsonNull.INSTANCE);
        }
        obj.addProperty("adapterType", adapterType != null ? adapterType : (available ? "reflective" : "absent"));
        if (reason != null) {
            obj.addProperty("reason", reason);
        } else {
            obj.add("reason", com.google.gson.JsonNull.INSTANCE);
        }
        return obj;
    }

    public JsonObject toModDetailsJson() {
        JsonObject obj = new JsonObject();
        obj.addProperty("available", available);
        obj.addProperty("mod", modId);
        if (version != null) {
            obj.addProperty("version", version);
        }
        obj.addProperty("adapterType", adapterType != null ? adapterType : (available ? "reflective" : "absent"));
        if (reason != null) {
            obj.addProperty("reason", reason);
        }
        return obj;
    }
}
