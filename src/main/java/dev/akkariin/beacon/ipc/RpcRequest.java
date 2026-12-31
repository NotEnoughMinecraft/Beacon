/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.ipc;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonSyntaxException;

/**
 * Inbound JSON RPC request envelope for {@code POST /rpc}.
 */
public record RpcRequest(String id, String method, JsonObject params, long timeoutMs) {

    public static final long DEFAULT_TIMEOUT_MS = 10_000L;
    public static final long MAX_TIMEOUT_MS = 120_000L;

    public RpcRequest {
        params = params != null ? params : new JsonObject();
        timeoutMs = timeoutMs <= 0 ? DEFAULT_TIMEOUT_MS : Math.min(timeoutMs, MAX_TIMEOUT_MS);
    }

    public static RpcRequest parse(String jsonBody, long defaultTimeoutMs) {
        if (jsonBody == null || jsonBody.isBlank()) {
            throw new IllegalArgumentException("Empty RPC request body");
        }
        final JsonElement root;
        try {
            root = JsonParser.parseString(jsonBody);
        } catch (JsonSyntaxException e) {
            throw new IllegalArgumentException("Malformed JSON: " + e.getMessage(), e);
        }
        if (!(root instanceof JsonObject obj)) {
            throw new IllegalArgumentException("RPC request must be a JSON object");
        }

        String id = null;
        if (obj.has("id") && !obj.get("id").isJsonNull()) {
            if (!obj.get("id").isJsonPrimitive()) {
                throw new IllegalArgumentException("Field 'id' must be a primitive");
            }
            id = obj.get("id").getAsString();
        }

        if (!obj.has("method") || !obj.get("method").isJsonPrimitive() || obj.get("method").getAsString().isBlank()) {
            throw new IllegalArgumentException("Field 'method' is required and must be a non-empty string");
        }
        String method = obj.get("method").getAsString().trim();

        JsonObject params = new JsonObject();
        if (obj.has("params") && !obj.get("params").isJsonNull()) {
            if (!(obj.get("params") instanceof JsonObject p)) {
                throw new IllegalArgumentException("Field 'params' must be a JSON object");
            }
            params = p;
        }

        long timeoutMs = defaultTimeoutMs > 0 ? defaultTimeoutMs : DEFAULT_TIMEOUT_MS;
        if (obj.has("timeoutMs") && !obj.get("timeoutMs").isJsonNull()) {
            if (!obj.get("timeoutMs").isJsonPrimitive() || !obj.get("timeoutMs").getAsJsonPrimitive().isNumber()) {
                throw new IllegalArgumentException("Field 'timeoutMs' must be a number");
            }
            timeoutMs = obj.get("timeoutMs").getAsLong();
        }

        return new RpcRequest(id, method, params, timeoutMs);
    }
}
