package dev.akkariin.beacon.integration;

import com.google.gson.JsonObject;

import java.util.List;

/**
 * Soft-integration contract for ViaFabricPlus multi-version protocol translation.
 */
public interface ViaFabricPlusAdapter {

    record ProtocolVersionEntry(
            String name,
            String id,
            int protocolVersion,
            boolean current
    ) {
        public JsonObject toJson() {
            JsonObject obj = new JsonObject();
            obj.addProperty("name", name);
            obj.addProperty("id", id);
            obj.addProperty("protocolVersion", protocolVersion);
            obj.addProperty("current", current);
            return obj;
        }
    }

    IntegrationStatus getStatus();

    String getCurrentTargetVersion();

    List<ProtocolVersionEntry> listVersions();

    String setTargetVersion(String version);
}
