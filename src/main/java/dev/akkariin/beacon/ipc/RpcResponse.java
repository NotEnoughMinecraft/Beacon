/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.ipc;

import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;

/**
 * Outbound JSON RPC response envelope for {@code POST /rpc}.
 */
public record RpcResponse(String id, boolean ok, JsonElement result, RpcError error) {

    public static RpcResponse success(String id, JsonElement result) {
        return new RpcResponse(id, true, result != null ? result : new JsonObject(), null);
    }

    public static RpcResponse error(String id, RpcError error) {
        return new RpcResponse(id, false, null, error);
    }

    public static RpcResponse error(String id, RpcErrorCode code, String message) {
        return error(id, new RpcError(code, message));
    }

    public static RpcResponse error(String id, RpcErrorCode code, String message, JsonObject details) {
        return error(id, new RpcError(code, message, details));
    }

    public JsonObject toJson() {
        JsonObject obj = new JsonObject();
        if (id != null) {
            obj.addProperty("id", id);
        } else {
            obj.add("id", JsonNull.INSTANCE);
        }
        obj.addProperty("ok", ok);
        if (ok) {
            obj.add("result", result != null ? result : new JsonObject());
        } else {
            obj.add("error", (error != null ? error : new RpcError(RpcErrorCode.EXECUTION_ERROR, "Unknown error")).toJson());
        }
        return obj;
    }
}
