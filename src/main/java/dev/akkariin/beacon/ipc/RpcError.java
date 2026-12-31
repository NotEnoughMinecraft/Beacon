/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.ipc;

import com.google.gson.JsonObject;

/**
 * Structured error payload inside {@link RpcResponse}.
 */
public record RpcError(String code, String message, JsonObject details) {

    public RpcError(RpcErrorCode code, String message) {
        this(code.name(), message, null);
    }

    public RpcError(RpcErrorCode code, String message, JsonObject details) {
        this(code.name(), message, details);
    }

    public JsonObject toJson() {
        JsonObject obj = new JsonObject();
        obj.addProperty("code", code != null ? code : RpcErrorCode.EXECUTION_ERROR.name());
        obj.addProperty("message", message != null ? message : "");
        if (details != null) {
            obj.add("details", details);
        }
        return obj;
    }
}
