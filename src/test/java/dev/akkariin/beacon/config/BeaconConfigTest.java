/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.config;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class BeaconConfigTest {

    @TempDir
    Path tempDir;

    @Test
    void createsDefaultJsonAndIgnoresSystemProperties() throws Exception {
        String prevHost = System.getProperty("beacon.ipc.host");
        String prevPort = System.getProperty("beacon.ipc.port");
        String prevToken = System.getProperty("beacon.ipc.token");
        String prevAuth = System.getProperty("beacon.ipc.auth");
        String prevAutoTest = System.getProperty("beacon.auto_test");
        try {
            System.setProperty("beacon.ipc.host", "0.0.0.0");
            System.setProperty("beacon.ipc.port", "12345");
            System.setProperty("beacon.ipc.token", "override-should-not-apply");
            System.setProperty("beacon.ipc.auth", "false");
            System.setProperty("beacon.auto_test", "true");

            BeaconConfig cfg = BeaconConfig.load(tempDir);
            assertEquals(BeaconConfig.DEFAULT_HOST, cfg.getHost());
            assertEquals(BeaconConfig.DEFAULT_PORT, cfg.getPort());
            assertEquals("", cfg.getConfiguredToken());
            assertNotEquals("override-should-not-apply", cfg.getToken());
            assertFalse(cfg.getToken().isBlank());
            assertTrue(cfg.isAuthEnabled());
            assertFalse(cfg.isAutoTestEnabled());
            assertFalse(cfg.isAutoTestExitEnabled());
            assertTrue(cfg.isNoHostMouseGrab());
            assertTrue(cfg.isRunInBackground());
            assertEquals(0, cfg.getBackgroundFps());

            Path file = tempDir.resolve(BeaconConfig.FILE_NAME);
            assertTrue(Files.isRegularFile(file));
            JsonObject saved = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).getAsJsonObject();
            assertEquals("127.0.0.1", saved.get("host").getAsString());
            assertEquals(25580, saved.get("port").getAsInt());
            assertEquals("", saved.get("token").getAsString());
            assertTrue(saved.get("authEnabled").getAsBoolean());
            assertFalse(saved.get("autoTest").getAsBoolean());
            assertFalse(saved.get("autoTestExit").getAsBoolean());
        } finally {
            restoreProp("beacon.ipc.host", prevHost);
            restoreProp("beacon.ipc.port", prevPort);
            restoreProp("beacon.ipc.token", prevToken);
            restoreProp("beacon.ipc.auth", prevAuth);
            restoreProp("beacon.auto_test", prevAutoTest);
        }
    }

    @Test
    void loadsPersistsAndAppliesUpdatesCleanly() throws Exception {
        String raw = """
                {
                  "host": "127.0.0.2",
                  "port": 0,
                  "token": "pinned-secret",
                  "authEnabled": false,
                  "abortKey": "F9",
                  "defaultSessionTtlMs": 20000,
                  "defaultRpcTimeoutMs": 5000,
                  "autoTest": true,
                  "autoTestExit": true,
                  "unknownLegacyField": 42
                }
                """;
        Files.writeString(tempDir.resolve(BeaconConfig.FILE_NAME), raw, StandardCharsets.UTF_8);

        BeaconConfig loaded = BeaconConfig.load(tempDir);
        assertEquals("127.0.0.2", loaded.getHost());
        assertEquals(0, loaded.getPort());
        assertEquals("pinned-secret", loaded.getConfiguredToken());
        assertEquals("pinned-secret", loaded.getToken());
        assertFalse(loaded.isAuthEnabled());
        assertEquals("F9", loaded.getAbortKey());
        assertEquals(20_000L, loaded.getDefaultSessionTtlMs());
        assertEquals(5_000L, loaded.getDefaultRpcTimeoutMs());
        assertTrue(loaded.isAutoTestEnabled());
        assertTrue(loaded.isAutoTestExitEnabled());

        BeaconConfig snapshot = loaded.copy();

        // Changing non-bind, non-auth, non-token fields requires neither rebind nor runtime rewrite
        BeaconConfig timingUpdate = new BeaconConfig(
                "127.0.0.2", 0, "pinned-secret", false, "F9", 12_000L, 8_000L, false, false
        );
        BeaconConfig.ApplyResult timingDiff = loaded.applyFrom(timingUpdate);
        assertFalse(timingDiff.bindChanged());
        assertFalse(timingDiff.runtimeChanged());
        assertEquals(12_000L, loaded.getDefaultSessionTtlMs());
        assertEquals(8_000L, loaded.getDefaultRpcTimeoutMs());

        // Switching to empty configuredToken rotates to a fresh ephemeral token and marks runtimeChanged
        BeaconConfig ephemeralUpdate = new BeaconConfig(
                "127.0.0.1", 25581, "", true, "F8", 15_000L, 10_000L, false, false
        );
        BeaconConfig.ApplyResult bindDiff = loaded.applyFrom(ephemeralUpdate);
        assertTrue(bindDiff.bindChanged());
        assertTrue(bindDiff.runtimeChanged());
        assertEquals("", loaded.getConfiguredToken());
        String ephemeralToken = loaded.getToken();
        assertFalse(ephemeralToken.isBlank());
        assertNotEquals("pinned-secret", ephemeralToken);

        // Unrelated edit with configuredToken staying "" preserves active ephemeral token
        BeaconConfig keepEphemeral = new BeaconConfig(
                "127.0.0.1", 25581, "", true, "F8", 16_000L, 10_000L, false, false
        );
        BeaconConfig.ApplyResult keepDiff = loaded.applyFrom(keepEphemeral);
        assertFalse(keepDiff.bindChanged());
        assertFalse(keepDiff.runtimeChanged());
        assertEquals(ephemeralToken, loaded.getToken());

        // restoreFrom brings back exact snapshot including token
        loaded.restoreFrom(snapshot);
        assertEquals("127.0.0.2", loaded.getHost());
        assertEquals("pinned-secret", loaded.getToken());
        assertTrue(loaded.isAutoTestEnabled());
    }

    @Test
    void handlesMalformedJsonAndClampsOutOfRangeValues() throws Exception {
        Files.writeString(tempDir.resolve(BeaconConfig.FILE_NAME), "{not-valid-json", StandardCharsets.UTF_8);
        BeaconConfig fallback = BeaconConfig.load(tempDir);
        assertEquals(BeaconConfig.DEFAULT_HOST, fallback.getHost());
        assertEquals(BeaconConfig.DEFAULT_PORT, fallback.getPort());

        BeaconConfig clamped = new BeaconConfig(" ", 99999, "  ", true, " ", 50L, 9_999_999L, false, false);
        assertEquals(BeaconConfig.DEFAULT_HOST, clamped.getHost());
        assertEquals(BeaconConfig.DEFAULT_PORT, clamped.getPort());
        assertEquals(BeaconConfig.DEFAULT_ABORT_KEY, clamped.getAbortKey());
        assertEquals(BeaconConfig.MIN_SESSION_TTL_MS, clamped.getDefaultSessionTtlMs());
        assertEquals(BeaconConfig.MAX_RPC_TIMEOUT_MS, clamped.getDefaultRpcTimeoutMs());
        assertEquals("", clamped.getConfiguredToken());
        assertFalse(clamped.getToken().isBlank());
    }

    @Test
    void persistsAndDiffsRelaySettings() throws Exception {
        BeaconConfig cfg = new BeaconConfig(
                "127.0.0.1", 25580, "tok", true, "F8", 15_000L, 10_000L,
                false, false, true, true, 0,
                true, "https://relay.example.com///", "  srv-secret  ", " Alice "
        );
        assertTrue(cfg.isRelayEnabled());
        assertEquals("https://relay.example.com", cfg.getRelayUrl());
        assertEquals("srv-secret", cfg.getRelayToken());
        assertEquals("Alice", cfg.getRelayName());
        cfg.save(tempDir);

        BeaconConfig loaded = BeaconConfig.load(tempDir);
        assertTrue(loaded.isRelayEnabled());
        assertEquals("https://relay.example.com", loaded.getRelayUrl());
        assertEquals("srv-secret", loaded.getRelayToken());
        assertEquals("Alice", loaded.getRelayName());
        assertFalse(cfg.hasRelayChanged(loaded));

        BeaconConfig changed = new BeaconConfig(
                "127.0.0.1", 25580, "tok", true, "F8", 15_000L, 10_000L,
                false, false, true, true, 0,
                true, "https://relay2.example.com", "srv-secret", "Alice"
        );
        assertTrue(cfg.hasRelayChanged(changed));
        BeaconConfig.ApplyResult diff = loaded.applyFrom(changed);
        assertFalse(diff.bindChanged());
        assertEquals("https://relay2.example.com", loaded.getRelayUrl());
    }

    @Test
    void persistsSanitizesAndDiffsDisplayName() throws Exception {
        BeaconConfig cfg = new BeaconConfig(
                "127.0.0.1", 25580, "tok", true, "F8", 15_000L, 10_000L,
                false, false, true, true, 0,
                false, "", "", "", " §aSurvival\nMain "
        );
        assertEquals("aSurvivalMain", cfg.getDisplayName());
        cfg.save(tempDir);

        BeaconConfig loaded = BeaconConfig.load(tempDir);
        assertEquals("aSurvivalMain", loaded.getDisplayName());

        BeaconConfig renamed = new BeaconConfig(
                "127.0.0.1", 25580, "tok", true, "F8", 15_000L, 10_000L,
                false, false, true, true, 0,
                false, "", "", "", "Creative Lab"
        );
        assertTrue(loaded.hasRelayChanged(renamed));
        BeaconConfig.ApplyResult diff = loaded.applyFrom(renamed);
        assertFalse(diff.bindChanged());
        assertTrue(diff.runtimeChanged());
        assertEquals("Creative Lab", loaded.getDisplayName());

        // When relayName is explicitly pinned, changing displayName does not mark relay as changed
        BeaconConfig pinnedRelay1 = new BeaconConfig(
                "127.0.0.1", 25580, "tok", true, "F8", 15_000L, 10_000L,
                false, false, true, true, 0,
                true, "https://relay.example.com", "srv", "PinnedName", "Name A"
        );
        BeaconConfig pinnedRelay2 = new BeaconConfig(
                "127.0.0.1", 25580, "tok", true, "F8", 15_000L, 10_000L,
                false, false, true, true, 0,
                true, "https://relay.example.com", "srv", "PinnedName", "Name B"
        );
        assertFalse(pinnedRelay1.hasRelayChanged(pinnedRelay2));
    }

    private static void restoreProp(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }
}
