package dev.akkariin.beacon.safety;

import com.google.gson.JsonNull;
import com.google.gson.JsonObject;

/**
 * Immutable snapshot of the R5 anti-interference & abort safety state.
 */
public record SafetyStateSnapshot(
        SafetyController.State state,
        boolean aborted,
        String abortedBy,
        long abortedAtMs,
        boolean inputBlocked,
        String activeAction,
        String activeSessionId,
        long sessionExpiresAtMs,
        String abortKey
) {
    public JsonObject toJson() {
        JsonObject obj = new JsonObject();
        obj.addProperty("aborted", aborted);
        if (abortedBy != null) {
            obj.addProperty("abortedBy", abortedBy);
        } else {
            obj.add("abortedBy", JsonNull.INSTANCE);
        }
        obj.addProperty("abortedAtMs", abortedAtMs);
        obj.addProperty("inputBlocked", inputBlocked);
        if (activeAction != null) {
            obj.addProperty("activeAction", activeAction);
        } else {
            obj.add("activeAction", JsonNull.INSTANCE);
        }
        if (activeSessionId != null) {
            obj.addProperty("activeSessionId", activeSessionId);
        } else {
            obj.add("activeSessionId", JsonNull.INSTANCE);
        }
        obj.addProperty("sessionExpiresAtMs", sessionExpiresAtMs);
        obj.addProperty("abortKey", abortKey != null ? abortKey : "F8");
        return obj;
    }
}
