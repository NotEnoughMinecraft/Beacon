/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.integration;

import com.google.gson.JsonElement;

import java.util.concurrent.CompletableFuture;

/**
 * Asynchronous invocation handler for a mod-registered dynamic Beacon tool.
 */
@FunctionalInterface
public interface ModToolHandler {
    CompletableFuture<JsonElement> handle(ModToolContext context) throws Exception;
}
