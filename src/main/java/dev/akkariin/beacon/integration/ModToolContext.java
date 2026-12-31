/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.integration;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import dev.akkariin.beacon.ipc.ClientThreadExecutor;
import dev.akkariin.beacon.ipc.RpcContext;
import dev.akkariin.beacon.ipc.RpcErrorCode;
import dev.akkariin.beacon.ipc.RpcException;
import dev.akkariin.beacon.safety.SafetyController;

import java.util.Objects;

/**
 * Per-invocation context passed to dynamically registered {@link ModToolHandler} implementations.
 * Provides typed accessors over the tool's {@code args} object alongside Beacon's client executor.
 */
public final class ModToolContext {

    private final RpcContext rpcContext;
    private final ModToolDefinition definition;
    private final JsonObject args;

    public ModToolContext(RpcContext rpcContext, ModToolDefinition definition, JsonObject args) {
        this.rpcContext = Objects.requireNonNull(rpcContext, "rpcContext");
        this.definition = Objects.requireNonNull(definition, "definition");
        this.args = args != null ? args : new JsonObject();
    }

    public RpcContext rpcContext() {
        return rpcContext;
    }

    public ModToolDefinition definition() {
        return definition;
    }

    public JsonObject args() {
        return args;
    }

    public String requestId() {
        return rpcContext.requestId();
    }

    public long timeoutMs() {
        return rpcContext.timeoutMs();
    }

    public ClientThreadExecutor clientExecutor() {
        return rpcContext.clientExecutor();
    }

    public SafetyController safetyController() {
        return rpcContext.safetyController();
    }

    public boolean hasArg(String key) {
        return args.has(key) && !args.get(key).isJsonNull();
    }

    public String optString(String key, String defaultValue) {
        if (!hasArg(key)) {
            return defaultValue;
        }
        JsonElement el = args.get(key);
        if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isString()) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Argument '" + key + "' must be a string");
        }
        return el.getAsString();
    }

    public String reqString(String key) {
        String value = optString(key, null);
        if (value == null || value.isBlank()) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Missing required string argument '" + key + "'");
        }
        return value;
    }

    public int optInt(String key, int defaultValue) {
        if (!hasArg(key)) {
            return defaultValue;
        }
        JsonElement el = args.get(key);
        if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isNumber()) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Argument '" + key + "' must be an integer");
        }
        return el.getAsInt();
    }

    public int reqInt(String key) {
        if (!hasArg(key)) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Missing required integer argument '" + key + "'");
        }
        return optInt(key, 0);
    }

    public long optLong(String key, long defaultValue) {
        if (!hasArg(key)) {
            return defaultValue;
        }
        JsonElement el = args.get(key);
        if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isNumber()) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Argument '" + key + "' must be a number");
        }
        return el.getAsLong();
    }

    public double optDouble(String key, double defaultValue) {
        if (!hasArg(key)) {
            return defaultValue;
        }
        JsonElement el = args.get(key);
        if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isNumber()) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Argument '" + key + "' must be a number");
        }
        return el.getAsDouble();
    }

    public double reqDouble(String key) {
        if (!hasArg(key)) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Missing required number argument '" + key + "'");
        }
        return optDouble(key, 0.0);
    }

    public boolean optBoolean(String key, boolean defaultValue) {
        if (!hasArg(key)) {
            return defaultValue;
        }
        JsonElement el = args.get(key);
        if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isBoolean()) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Argument '" + key + "' must be a boolean");
        }
        return el.getAsBoolean();
    }

    public JsonObject optObject(String key) {
        if (!hasArg(key)) {
            return null;
        }
        JsonElement el = args.get(key);
        if (!el.isJsonObject()) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Argument '" + key + "' must be an object");
        }
        return el.getAsJsonObject();
    }

    public JsonArray optArray(String key) {
        if (!hasArg(key)) {
            return null;
        }
        JsonElement el = args.get(key);
        if (!el.isJsonArray()) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Argument '" + key + "' must be an array");
        }
        return el.getAsJsonArray();
    }
}
