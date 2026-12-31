/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.ipc;

import com.google.gson.JsonObject;

/**
 * Domain RPC exception carrying a canonical {@link RpcErrorCode} and optional structured details.
 */
public class RpcException extends RuntimeException {

    private final RpcErrorCode code;
    private final JsonObject details;

    public RpcException(RpcErrorCode code, String message) {
        this(code, message, null, null);
    }

    public RpcException(RpcErrorCode code, String message, JsonObject details) {
        this(code, message, details, null);
    }

    public RpcException(RpcErrorCode code, String message, Throwable cause) {
        this(code, message, null, cause);
    }

    public RpcException(RpcErrorCode code, String message, JsonObject details, Throwable cause) {
        super(message, cause);
        this.code = code != null ? code : RpcErrorCode.EXECUTION_ERROR;
        this.details = details;
    }

    public RpcErrorCode getCode() {
        return code;
    }

    public JsonObject getDetails() {
        return details;
    }

    public RpcError toRpcError() {
        return new RpcError(code, getMessage(), details);
    }
}
