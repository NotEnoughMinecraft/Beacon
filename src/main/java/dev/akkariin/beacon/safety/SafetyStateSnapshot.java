/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.safety;

import com.google.gson.JsonNull;
import com.google.gson.JsonObject;

/**
 * Immutable snapshot of the R5 anti-interference &amp; abort safety state.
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
        long controlExpiresAtMs,
        long lastActivityAtMs,
        String abortKey
) {
    /**
     * Convenience constructor preserving compatibility with callers that omit auto-lease timestamps.
     */
    public SafetyStateSnapshot(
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
        this(
                state,
                aborted,
                abortedBy,
                abortedAtMs,
                inputBlocked,
                activeAction,
                activeSessionId,
                sessionExpiresAtMs,
                sessionExpiresAtMs,
                0L,
                abortKey
        );
    }

    public JsonObject toJson() {
        JsonObject obj = new JsonObject();
        obj.addProperty("state", state != null ? state.name() : SafetyController.State.IDLE.name());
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
        obj.addProperty("controlExpiresAtMs", controlExpiresAtMs);
        obj.addProperty("lastActivityAtMs", lastActivityAtMs);
        obj.addProperty("abortKey", abortKey != null ? abortKey : "F8");
        return obj;
    }
}
