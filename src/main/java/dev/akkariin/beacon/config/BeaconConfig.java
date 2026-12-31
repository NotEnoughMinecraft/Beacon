/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.Objects;

/**
 * JSON configuration for the Beacon mod IPC server, safety controller, and automated validator.
 * Stored at {@code config/beacon.json} with no JVM system property or environment variable overrides.
 */
public final class BeaconConfig {

    public static final String FILE_NAME = "beacon.json";
    public static final String DEFAULT_HOST = "127.0.0.1";
    public static final int DEFAULT_PORT = 25580;
    public static final String DEFAULT_ABORT_KEY = "F8";
    public static final long MIN_SESSION_TTL_MS = 1_000L;
    public static final long DEFAULT_SESSION_TTL_MS = 15_000L;
    public static final long MAX_SESSION_TTL_MS = 30_000L;
    public static final long MIN_RPC_TIMEOUT_MS = 500L;
    public static final long DEFAULT_RPC_TIMEOUT_MS = 10_000L;
    public static final long MAX_RPC_TIMEOUT_MS = 300_000L;

    public static final int DEFAULT_BACKGROUND_FPS = 0;
    public static final int MIN_BACKGROUND_FPS = 10;
    public static final int MAX_BACKGROUND_FPS = 260;

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
    private static final SecureRandom RANDOM = new SecureRandom();

    public record ApplyResult(boolean bindChanged, boolean runtimeChanged) {
    }

    private volatile String host;
    private volatile int port;
    private volatile String configuredToken;
    private volatile String token;
    private volatile boolean authEnabled;
    private volatile String abortKey;
    private volatile long defaultSessionTtlMs;
    private volatile long defaultRpcTimeoutMs;
    private volatile boolean autoTest;
    private volatile boolean autoTestExit;
    private volatile boolean noHostMouseGrab;
    private volatile boolean runInBackground;
    private volatile int backgroundFps;
    private volatile boolean relayEnabled;
    private volatile String relayUrl;
    private volatile String relayToken;
    private volatile String relayName;
    private volatile String displayName;

    public BeaconConfig(
            String host,
            int port,
            String token,
            boolean authEnabled,
            String abortKey,
            long defaultSessionTtlMs,
            long defaultRpcTimeoutMs
    ) {
        this(host, port, token, authEnabled, abortKey, defaultSessionTtlMs, defaultRpcTimeoutMs, false, false, true, true, DEFAULT_BACKGROUND_FPS);
    }

    public BeaconConfig(
            String host,
            int port,
            String token,
            boolean authEnabled,
            String abortKey,
            long defaultSessionTtlMs,
            long defaultRpcTimeoutMs,
            boolean autoTest,
            boolean autoTestExit
    ) {
        this(host, port, token, authEnabled, abortKey, defaultSessionTtlMs, defaultRpcTimeoutMs, autoTest, autoTestExit, true, true, DEFAULT_BACKGROUND_FPS);
    }

    public BeaconConfig(
            String host,
            int port,
            String token,
            boolean authEnabled,
            String abortKey,
            long defaultSessionTtlMs,
            long defaultRpcTimeoutMs,
            boolean autoTest,
            boolean autoTestExit,
            boolean noHostMouseGrab,
            boolean runInBackground,
            int backgroundFps
    ) {
        this(host, port, token, authEnabled, abortKey, defaultSessionTtlMs, defaultRpcTimeoutMs,
                autoTest, autoTestExit, noHostMouseGrab, runInBackground, backgroundFps,
                false, "", "", "", "");
    }

    public BeaconConfig(
            String host,
            int port,
            String token,
            boolean authEnabled,
            String abortKey,
            long defaultSessionTtlMs,
            long defaultRpcTimeoutMs,
            boolean autoTest,
            boolean autoTestExit,
            boolean noHostMouseGrab,
            boolean runInBackground,
            int backgroundFps,
            boolean relayEnabled,
            String relayUrl,
            String relayToken,
            String relayName
    ) {
        this(host, port, token, authEnabled, abortKey, defaultSessionTtlMs, defaultRpcTimeoutMs,
                autoTest, autoTestExit, noHostMouseGrab, runInBackground, backgroundFps,
                relayEnabled, relayUrl, relayToken, relayName, "");
    }

    public BeaconConfig(
            String host,
            int port,
            String token,
            boolean authEnabled,
            String abortKey,
            long defaultSessionTtlMs,
            long defaultRpcTimeoutMs,
            boolean autoTest,
            boolean autoTestExit,
            boolean noHostMouseGrab,
            boolean runInBackground,
            int backgroundFps,
            boolean relayEnabled,
            String relayUrl,
            String relayToken,
            String relayName,
            String displayName
    ) {
        this.host = (host == null || host.isBlank()) ? DEFAULT_HOST : host.trim();
        this.port = port < 0 || port > 65535 ? DEFAULT_PORT : port;
        String normalizedToken = token == null ? "" : token.trim();
        this.configuredToken = normalizedToken;
        this.token = normalizedToken.isEmpty() ? generateToken() : normalizedToken;
        this.authEnabled = authEnabled;
        this.abortKey = (abortKey == null || abortKey.isBlank()) ? DEFAULT_ABORT_KEY : abortKey.trim();
        this.defaultSessionTtlMs = clampSessionTtl(defaultSessionTtlMs);
        this.defaultRpcTimeoutMs = clampRpcTimeout(defaultRpcTimeoutMs);
        this.autoTest = autoTest;
        this.autoTestExit = autoTestExit;
        this.noHostMouseGrab = noHostMouseGrab;
        this.runInBackground = runInBackground;
        this.backgroundFps = clampBackgroundFps(backgroundFps);
        this.relayEnabled = relayEnabled;
        this.relayUrl = normalizeRelayUrl(relayUrl);
        this.relayToken = relayToken == null ? "" : relayToken.trim();
        this.relayName = relayName == null ? "" : relayName.trim();
        this.displayName = sanitizeDisplayName(displayName);
    }

    public static BeaconConfig createDefault() {
        return new BeaconConfig(
                DEFAULT_HOST,
                DEFAULT_PORT,
                "",
                true,
                DEFAULT_ABORT_KEY,
                DEFAULT_SESSION_TTL_MS,
                DEFAULT_RPC_TIMEOUT_MS,
                false,
                false,
                true,
                true,
                DEFAULT_BACKGROUND_FPS
        );
    }

    public static BeaconConfig createForTest(String host, int port, String token, boolean authEnabled) {
        return new BeaconConfig(
                host,
                port,
                token,
                authEnabled,
                DEFAULT_ABORT_KEY,
                DEFAULT_SESSION_TTL_MS,
                DEFAULT_RPC_TIMEOUT_MS,
                false,
                false,
                true,
                true,
                DEFAULT_BACKGROUND_FPS
        );
    }

    public static int clampBackgroundFps(int value) {
        if (value <= 0) {
            return DEFAULT_BACKGROUND_FPS;
        }
        return Math.clamp(value, MIN_BACKGROUND_FPS, MAX_BACKGROUND_FPS);
    }

    public static long clampSessionTtl(long value) {
        long candidate = value <= 0 ? DEFAULT_SESSION_TTL_MS : value;
        return Math.clamp(candidate, MIN_SESSION_TTL_MS, MAX_SESSION_TTL_MS);
    }

    public static long clampRpcTimeout(long value) {
        long candidate = value <= 0 ? DEFAULT_RPC_TIMEOUT_MS : value;
        return Math.clamp(candidate, MIN_RPC_TIMEOUT_MS, MAX_RPC_TIMEOUT_MS);
    }

    public static BeaconConfig load(Path configDir) {
        Objects.requireNonNull(configDir, "configDir");
        Path configFile = configDir.resolve(FILE_NAME);

        String host = DEFAULT_HOST;
        int port = DEFAULT_PORT;
        String token = "";
        boolean authEnabled = true;
        String abortKey = DEFAULT_ABORT_KEY;
        long sessionTtlMs = DEFAULT_SESSION_TTL_MS;
        long rpcTimeoutMs = DEFAULT_RPC_TIMEOUT_MS;
        boolean autoTest = false;
        boolean autoTestExit = false;
        boolean noHostMouseGrab = true;
        boolean runInBackground = true;
        int backgroundFps = DEFAULT_BACKGROUND_FPS;
        boolean relayEnabled = false;
        String relayUrl = "";
        String relayToken = "";
        String relayName = "";
        String displayName = "";

        boolean fileExisted = Files.isRegularFile(configFile);
        if (fileExisted) {
            try {
                String raw = Files.readString(configFile, StandardCharsets.UTF_8);
                if (JsonParser.parseString(raw) instanceof JsonObject obj) {
                    host = readString(obj, "host", host);
                    port = readInt(obj, "port", port);
                    token = readString(obj, "token", token);
                    authEnabled = readBoolean(obj, "authEnabled", authEnabled);
                    abortKey = readString(obj, "abortKey", abortKey);
                    sessionTtlMs = readLong(obj, "defaultSessionTtlMs", sessionTtlMs);
                    rpcTimeoutMs = readLong(obj, "defaultRpcTimeoutMs", rpcTimeoutMs);
                    autoTest = readBoolean(obj, "autoTest", autoTest);
                    autoTestExit = readBoolean(obj, "autoTestExit", autoTestExit);
                    noHostMouseGrab = readBoolean(obj, "noHostMouseGrab", noHostMouseGrab);
                    runInBackground = readBoolean(obj, "runInBackground", runInBackground);
                    backgroundFps = readInt(obj, "backgroundFps", backgroundFps);
                    relayEnabled = readBoolean(obj, "relayEnabled", relayEnabled);
                    relayUrl = readString(obj, "relayUrl", relayUrl);
                    relayToken = readString(obj, "relayToken", relayToken);
                    relayName = readString(obj, "relayName", relayName);
                    displayName = readString(obj, "displayName", displayName);
                }
            } catch (Exception ignored) {
                // Fall back cleanly to defaults if beacon.json is unreadable or malformed.
            }
        }

        BeaconConfig config = new BeaconConfig(
                host,
                port,
                token,
                authEnabled,
                abortKey,
                sessionTtlMs,
                rpcTimeoutMs,
                autoTest,
                autoTestExit,
                noHostMouseGrab,
                runInBackground,
                backgroundFps,
                relayEnabled,
                relayUrl,
                relayToken,
                relayName,
                displayName
        );

        if (!fileExisted) {
            config.saveQuietly(configDir);
        }

        return config;
    }

    public synchronized BeaconConfig copy() {
        BeaconConfig clone = new BeaconConfig(
                host,
                port,
                configuredToken,
                authEnabled,
                abortKey,
                defaultSessionTtlMs,
                defaultRpcTimeoutMs,
                autoTest,
                autoTestExit,
                noHostMouseGrab,
                runInBackground,
                backgroundFps,
                relayEnabled,
                relayUrl,
                relayToken,
                relayName,
                displayName
        );
        clone.token = this.token;
        return clone;
    }

    /**
     * Applies updated settings in-place and reports whether the IPC server must rebind
     * or only refresh {@code beacon-runtime.json}.
     *
     * <p>When {@code configuredToken} stays empty before and after the update, the existing
     * ephemeral session token is preserved so unrelated changes do not drop connected clients.</p>
     */
    public synchronized ApplyResult applyFrom(BeaconConfig updated) {
        Objects.requireNonNull(updated, "updated");
        boolean bindChanged = !Objects.equals(this.host, updated.host) || this.port != updated.port;
        boolean authChanged = this.authEnabled != updated.authEnabled;
        boolean tokenConfigChanged = !Objects.equals(this.configuredToken, updated.configuredToken);
        boolean displayNameChanged = !Objects.equals(this.displayName, updated.displayName);

        this.host = updated.host;
        this.port = updated.port;
        this.authEnabled = updated.authEnabled;
        this.abortKey = updated.abortKey;
        this.defaultSessionTtlMs = updated.defaultSessionTtlMs;
        this.defaultRpcTimeoutMs = updated.defaultRpcTimeoutMs;
        this.autoTest = updated.autoTest;
        this.autoTestExit = updated.autoTestExit;
        this.noHostMouseGrab = updated.noHostMouseGrab;
        this.runInBackground = updated.runInBackground;
        this.backgroundFps = updated.backgroundFps;
        this.relayEnabled = updated.relayEnabled;
        this.relayUrl = updated.relayUrl;
        this.relayToken = updated.relayToken;
        this.relayName = updated.relayName;
        this.displayName = updated.displayName;

        boolean effectiveTokenChanged = false;
        if (tokenConfigChanged) {
            this.configuredToken = updated.configuredToken;
            this.token = updated.configuredToken.isEmpty() ? generateToken() : updated.configuredToken;
            effectiveTokenChanged = true;
        }

        return new ApplyResult(bindChanged, bindChanged || authChanged || effectiveTokenChanged || displayNameChanged);
    }

    /**
     * Restores an exact snapshot including its active ephemeral token (used on IPC rebind rollback).
     */
    public synchronized void restoreFrom(BeaconConfig snapshot) {
        Objects.requireNonNull(snapshot, "snapshot");
        this.host = snapshot.host;
        this.port = snapshot.port;
        this.configuredToken = snapshot.configuredToken;
        this.token = snapshot.token;
        this.authEnabled = snapshot.authEnabled;
        this.abortKey = snapshot.abortKey;
        this.defaultSessionTtlMs = snapshot.defaultSessionTtlMs;
        this.defaultRpcTimeoutMs = snapshot.defaultRpcTimeoutMs;
        this.autoTest = snapshot.autoTest;
        this.autoTestExit = snapshot.autoTestExit;
        this.noHostMouseGrab = snapshot.noHostMouseGrab;
        this.runInBackground = snapshot.runInBackground;
        this.backgroundFps = snapshot.backgroundFps;
        this.relayEnabled = snapshot.relayEnabled;
        this.relayUrl = snapshot.relayUrl;
        this.relayToken = snapshot.relayToken;
        this.relayName = snapshot.relayName;
        this.displayName = snapshot.displayName;
    }

    public synchronized boolean hasRelayChanged(BeaconConfig other) {
        if (other == null) {
            return false;
        }
        boolean effectiveRelayNameChanged = !Objects.equals(this.relayName, other.relayName)
                || (this.relayName.isEmpty() && !Objects.equals(this.displayName, other.displayName));
        return this.relayEnabled != other.relayEnabled
                || !Objects.equals(this.relayUrl, other.relayUrl)
                || !Objects.equals(this.relayToken, other.relayToken)
                || effectiveRelayNameChanged;
    }

    public JsonObject toJson() {
        JsonObject obj = new JsonObject();
        obj.addProperty("displayName", displayName);
        obj.addProperty("host", host);
        obj.addProperty("port", port);
        obj.addProperty("token", configuredToken);
        obj.addProperty("authEnabled", authEnabled);
        obj.addProperty("abortKey", abortKey);
        obj.addProperty("defaultSessionTtlMs", defaultSessionTtlMs);
        obj.addProperty("defaultRpcTimeoutMs", defaultRpcTimeoutMs);
        obj.addProperty("autoTest", autoTest);
        obj.addProperty("autoTestExit", autoTestExit);
        obj.addProperty("noHostMouseGrab", noHostMouseGrab);
        obj.addProperty("runInBackground", runInBackground);
        obj.addProperty("backgroundFps", backgroundFps);
        obj.addProperty("relayEnabled", relayEnabled);
        obj.addProperty("relayUrl", relayUrl);
        obj.addProperty("relayToken", relayToken);
        obj.addProperty("relayName", relayName);
        return obj;
    }

    public void save(Path configDir) throws IOException {
        Objects.requireNonNull(configDir, "configDir");
        Files.createDirectories(configDir);
        Path configFile = configDir.resolve(FILE_NAME);
        String content = GSON.toJson(toJson()) + "\n";
        Path tempFile = configFile.resolveSibling(FILE_NAME + ".tmp");
        Files.writeString(tempFile, content, StandardCharsets.UTF_8);
        try {
            Files.move(tempFile, configFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException ignored) {
            Files.move(tempFile, configFile, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    public void saveQuietly(Path configDir) {
        try {
            save(configDir);
        } catch (IOException ignored) {
        }
    }

    public static String generateToken() {
        byte[] bytes = new byte[16];
        RANDOM.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    public String getHost() {
        return host;
    }

    public int getPort() {
        return port;
    }

    /**
     * Returns the token persisted in {@code beacon.json} ({@code ""} means auto-generate per launch).
     */
    public String getConfiguredToken() {
        return configuredToken;
    }

    /**
     * Returns the active non-blank bearer token used by the IPC server and discovery file.
     */
    public String getToken() {
        return token;
    }

    public boolean isAuthEnabled() {
        return authEnabled;
    }

    public String getAbortKey() {
        return abortKey;
    }

    public void setAbortKey(String abortKey) {
        if (abortKey != null && !abortKey.isBlank()) {
            this.abortKey = abortKey.trim();
        }
    }

    public long getDefaultSessionTtlMs() {
        return defaultSessionTtlMs;
    }

    public long getDefaultRpcTimeoutMs() {
        return defaultRpcTimeoutMs;
    }

    public boolean isAutoTestEnabled() {
        return autoTest;
    }

    public boolean isAutoTestExitEnabled() {
        return autoTestExit;
    }

    public boolean isNoHostMouseGrab() {
        return noHostMouseGrab;
    }

    public boolean isRunInBackground() {
        return runInBackground;
    }

    public int getBackgroundFps() {
        return backgroundFps;
    }

    public boolean isRelayEnabled() {
        return relayEnabled;
    }

    public String getRelayUrl() {
        return relayUrl;
    }

    public String getRelayToken() {
        return relayToken;
    }

    public String getRelayName() {
        return relayName;
    }

    public String getDisplayName() {
        return displayName;
    }

    public static String sanitizeDisplayName(String raw) {
        if (raw == null) {
            return "";
        }
        String cleaned = raw.replaceAll("[\\p{Cntrl}§]", "").trim();
        return cleaned.length() > 64 ? cleaned.substring(0, 64) : cleaned;
    }

    public static String normalizeRelayUrl(String raw) {
        if (raw == null) {
            return "";
        }
        String trimmed = raw.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }

    private static String readString(JsonObject obj, String key, String fallback) {
        JsonElement el = obj.get(key);
        if (el instanceof JsonPrimitive prim && prim.isString()) {
            return prim.getAsString();
        }
        return fallback;
    }

    private static boolean readBoolean(JsonObject obj, String key, boolean fallback) {
        JsonElement el = obj.get(key);
        if (el instanceof JsonPrimitive prim && prim.isBoolean()) {
            return prim.getAsBoolean();
        }
        return fallback;
    }

    private static int readInt(JsonObject obj, String key, int fallback) {
        JsonElement el = obj.get(key);
        if (el instanceof JsonPrimitive prim && prim.isNumber()) {
            try {
                return prim.getAsInt();
            } catch (Exception ignored) {
            }
        }
        return fallback;
    }

    private static long readLong(JsonObject obj, String key, long fallback) {
        JsonElement el = obj.get(key);
        if (el instanceof JsonPrimitive prim && prim.isNumber()) {
            try {
                return prim.getAsLong();
            } catch (Exception ignored) {
            }
        }
        return fallback;
    }
}
