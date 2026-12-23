package dev.akkariin.beacon.safety;

import com.google.gson.JsonObject;

/**
 * Thrown when a MUTATING MCP/RPC call is attempted while AI control has been aborted by the player.
 */
public class AiControlAbortedException extends RuntimeException {

    private final String abortedBy;
    private final long abortedAtMs;
    private final String abortKey;

    public AiControlAbortedException(String abortedBy, long abortedAtMs, String abortKey) {
        super(buildMessage(abortedBy, abortKey));
        this.abortedBy = abortedBy;
        this.abortedAtMs = abortedAtMs;
        this.abortKey = abortKey != null && !abortKey.isBlank() ? abortKey : "F8";
    }

    private static String buildMessage(String abortedBy, String abortKey) {
        String key = (abortKey != null && !abortKey.isBlank()) ? abortKey : "F8";
        String trigger = (abortedBy != null && !abortedBy.isBlank()) ? abortedBy : "player";
        return "AI control is aborted by player (trigger=" + trigger + "). Unlock via " + key + " or /beacon unlock.";
    }

    public String getAbortedBy() {
        return abortedBy;
    }

    public long getAbortedAtMs() {
        return abortedAtMs;
    }

    public String getAbortKey() {
        return abortKey;
    }

    public String getUnlockHint() {
        return "Press [" + abortKey + "] or run /beacon unlock";
    }

    public JsonObject toDetailsJson() {
        JsonObject details = new JsonObject();
        details.addProperty("aborted", true);
        if (abortedBy != null) {
            details.addProperty("abortedBy", abortedBy);
        }
        details.addProperty("abortedAtMs", abortedAtMs);
        details.addProperty("unlockHint", getUnlockHint());
        return details;
    }
}
