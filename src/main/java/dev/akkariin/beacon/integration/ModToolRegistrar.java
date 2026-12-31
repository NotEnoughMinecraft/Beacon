/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.integration;

/**
 * Optional Fabric entrypoint contract ({@code "entrypoints": { "beacon": [...] }}) allowing
 * third-party mods to register dynamic tools on Beacon without a hard runtime dependency.
 */
@FunctionalInterface
public interface ModToolRegistrar {
    void register(ModToolRegistry registry);
}
