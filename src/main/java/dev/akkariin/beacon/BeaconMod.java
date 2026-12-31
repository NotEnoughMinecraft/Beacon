/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon;

import dev.akkariin.beacon.agent.BeaconAgent;
import dev.akkariin.beacon.compat.BeaconCompat;
import net.fabricmc.api.ModInitializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Common entrypoint for the Beacon mod.
 */
public final class BeaconMod implements ModInitializer {

    public static final String MOD_ID = "beacon";
    public static final String MOD_VERSION = "1.0.0";
    public static final String MINECRAFT_VERSION = BeaconCompat.resolveRuntimeMinecraftVersion();
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    @Override
    public void onInitialize() {
        LOGGER.info("Initializing Beacon {} for Minecraft {} (Java Agent attached={})",
                MOD_VERSION, MINECRAFT_VERSION, BeaconAgent.isAttached());
    }
}
