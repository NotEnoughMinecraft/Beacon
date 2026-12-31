/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.ipc;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import dev.akkariin.beacon.safety.SafetyController;

import java.util.Objects;

/**
 * Per-call context passed to {@link RpcHandler} implementations, including typed parameter helpers.
 */
public final class RpcContext {

    private final RpcRequest request;
    private final ClientThreadExecutor clientExecutor;
    private final SafetyController safetyController;

    public RpcContext(
            RpcRequest request,
            ClientThreadExecutor clientExecutor,
            SafetyController safetyController
    ) {
        this.request = Objects.requireNonNull(request, "request");
        this.clientExecutor = Objects.requireNonNull(clientExecutor, "clientExecutor");
        this.safetyController = Objects.requireNonNull(safetyController, "safetyController");
    }

    public RpcRequest request() {
        return request;
    }

    public String requestId() {
        return request.id();
    }

    public String method() {
        return request.method();
    }

    public JsonObject params() {
        return request.params();
    }

    public long timeoutMs() {
        return request.timeoutMs();
    }

    public ClientThreadExecutor clientExecutor() {
        return clientExecutor;
    }

    public SafetyController safetyController() {
        return safetyController;
    }

    public boolean hasParam(String key) {
        JsonObject p = request.params();
        return p.has(key) && !p.get(key).isJsonNull();
    }

    public String optString(String key, String defaultValue) {
        if (!hasParam(key)) {
            return defaultValue;
        }
        JsonElement el = request.params().get(key);
        if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isString()) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Parameter '" + key + "' must be a string");
        }
        return el.getAsString();
    }

    public String reqString(String key) {
        String value = optString(key, null);
        if (value == null || value.isBlank()) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Missing required string parameter '" + key + "'");
        }
        return value;
    }

    public int optInt(String key, int defaultValue) {
        if (!hasParam(key)) {
            return defaultValue;
        }
        JsonElement el = request.params().get(key);
        if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isNumber()) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Parameter '" + key + "' must be an integer");
        }
        return el.getAsInt();
    }

    public int reqInt(String key) {
        if (!hasParam(key)) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Missing required integer parameter '" + key + "'");
        }
        return optInt(key, 0);
    }

    public long optLong(String key, long defaultValue) {
        if (!hasParam(key)) {
            return defaultValue;
        }
        JsonElement el = request.params().get(key);
        if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isNumber()) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Parameter '" + key + "' must be a number");
        }
        return el.getAsLong();
    }

    public double optDouble(String key, double defaultValue) {
        if (!hasParam(key)) {
            return defaultValue;
        }
        JsonElement el = request.params().get(key);
        if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isNumber()) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Parameter '" + key + "' must be a number");
        }
        return el.getAsDouble();
    }

    public double reqDouble(String key) {
        if (!hasParam(key)) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Missing required number parameter '" + key + "'");
        }
        return optDouble(key, 0.0);
    }

    public boolean optBoolean(String key, boolean defaultValue) {
        if (!hasParam(key)) {
            return defaultValue;
        }
        JsonElement el = request.params().get(key);
        if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isBoolean()) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Parameter '" + key + "' must be a boolean");
        }
        return el.getAsBoolean();
    }
}
