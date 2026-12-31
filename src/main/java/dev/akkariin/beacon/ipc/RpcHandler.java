/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.ipc;

import com.google.gson.JsonElement;

import java.util.concurrent.CompletableFuture;

/**
 * Asynchronous RPC handler contract.
 */
@FunctionalInterface
public interface RpcHandler {
    CompletableFuture<JsonElement> handle(RpcContext context) throws Exception;
}
