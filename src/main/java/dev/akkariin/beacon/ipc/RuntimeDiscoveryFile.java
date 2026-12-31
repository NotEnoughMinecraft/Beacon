/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.ipc;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import dev.akkariin.beacon.compat.BeaconCompat;
import dev.akkariin.beacon.config.BeaconConfig;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Objects;

/**
 * Manages {@code <gameDir>/config/beacon-runtime.json} so the MCP bridge can auto-discover
 * the active IPC host, bound port (including ephemeral port {@code 0}), and bearer token.
 */
public final class RuntimeDiscoveryFile {

    public static final String FILE_NAME = "beacon-runtime.json";
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    private final Path filePath;

    public RuntimeDiscoveryFile(Path configDir) {
        Objects.requireNonNull(configDir, "configDir");
        this.filePath = configDir.resolve(FILE_NAME);
    }

    public Path getFilePath() {
        return filePath;
    }

    public void write(
            BeaconConfig config,
            int boundPort,
            String modVersion,
            String minecraftVersion,
            long startedAtMs
    ) throws IOException {
        write(config, boundPort, modVersion, minecraftVersion, startedAtMs, config.getDisplayName());
    }

    public void write(
            BeaconConfig config,
            int boundPort,
            String modVersion,
            String minecraftVersion,
            long startedAtMs,
            String displayName
    ) throws IOException {
        Path parent = filePath.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }

        JsonObject obj = new JsonObject();
        obj.addProperty("pid", ProcessHandle.current().pid());
        String effectiveDisplayName = BeaconConfig.sanitizeDisplayName(displayName);
        if (!effectiveDisplayName.isEmpty()) {
            obj.addProperty("displayName", effectiveDisplayName);
        }
        obj.addProperty("host", config.getHost());
        obj.addProperty("port", boundPort);
        obj.addProperty("token", config.getToken());
        obj.addProperty("authEnabled", config.isAuthEnabled());
        obj.addProperty("modVersion", modVersion != null ? modVersion : "1.0.0");
        obj.addProperty("minecraftVersion",
                minecraftVersion != null ? minecraftVersion : BeaconCompat.resolveRuntimeMinecraftVersion());
        obj.addProperty("startedAtMs", startedAtMs);

        String content = GSON.toJson(obj) + "\n";
        Path tempFile = filePath.resolveSibling(FILE_NAME + ".tmp");
        Files.writeString(tempFile, content, StandardCharsets.UTF_8);
        try {
            Files.move(tempFile, filePath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException ignored) {
            Files.move(tempFile, filePath, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    public void deleteQuietly() {
        try {
            Files.deleteIfExists(filePath);
        } catch (IOException ignored) {
        }
    }
}
