package dev.akkariin.beacon.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.Objects;

/**
 * Configuration for the Beacon mod IPC server and safety controller.
 * Reads from {@code config/beacon.json} and applies JVM system property overrides.
 */
public final class BeaconConfig {

    public static final String DEFAULT_HOST = "127.0.0.1";
    public static final int DEFAULT_PORT = 25580;
    public static final String DEFAULT_ABORT_KEY = "F8";
    public static final long DEFAULT_SESSION_TTL_MS = 15_000L;
    public static final long MAX_SESSION_TTL_MS = 30_000L;
    public static final long DEFAULT_RPC_TIMEOUT_MS = 10_000L;

    public static final String PROP_IPC_HOST = "beacon.ipc.host";
    public static final String PROP_IPC_PORT = "beacon.ipc.port";
    public static final String PROP_IPC_TOKEN = "beacon.ipc.token";
    public static final String PROP_IPC_AUTH = "beacon.ipc.auth";
    public static final String PROP_ABORT_KEY = "beacon.safety.abortKey";

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final SecureRandom RANDOM = new SecureRandom();

    private String host;
    private int port;
    private String token;
    private boolean authEnabled;
    private String abortKey;
    private long defaultSessionTtlMs;
    private long defaultRpcTimeoutMs;

    public BeaconConfig(
            String host,
            int port,
            String token,
            boolean authEnabled,
            String abortKey,
            long defaultSessionTtlMs,
            long defaultRpcTimeoutMs
    ) {
        this.host = (host == null || host.isBlank()) ? DEFAULT_HOST : host.trim();
        this.port = port < 0 || port > 65535 ? DEFAULT_PORT : port;
        this.token = (token == null || token.isBlank()) ? generateToken() : token.trim();
        this.authEnabled = authEnabled;
        this.abortKey = (abortKey == null || abortKey.isBlank()) ? DEFAULT_ABORT_KEY : abortKey.trim();
        this.defaultSessionTtlMs = Math.clamp(defaultSessionTtlMs <= 0 ? DEFAULT_SESSION_TTL_MS : defaultSessionTtlMs, 1000L, MAX_SESSION_TTL_MS);
        this.defaultRpcTimeoutMs = defaultRpcTimeoutMs <= 0 ? DEFAULT_RPC_TIMEOUT_MS : defaultRpcTimeoutMs;
    }

    public static BeaconConfig createDefault() {
        return new BeaconConfig(
                DEFAULT_HOST,
                DEFAULT_PORT,
                generateToken(),
                true,
                DEFAULT_ABORT_KEY,
                DEFAULT_SESSION_TTL_MS,
                DEFAULT_RPC_TIMEOUT_MS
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
                DEFAULT_RPC_TIMEOUT_MS
        );
    }

    public static BeaconConfig load(Path configDir) {
        Objects.requireNonNull(configDir, "configDir");
        Path configFile = configDir.resolve("beacon.json");

        String host = DEFAULT_HOST;
        int port = DEFAULT_PORT;
        String token = null;
        boolean authEnabled = true;
        String abortKey = DEFAULT_ABORT_KEY;
        long sessionTtlMs = DEFAULT_SESSION_TTL_MS;
        long rpcTimeoutMs = DEFAULT_RPC_TIMEOUT_MS;

        boolean fileExisted = Files.isRegularFile(configFile);
        if (fileExisted) {
            try {
                String raw = Files.readString(configFile, StandardCharsets.UTF_8);
                if (JsonParser.parseString(raw) instanceof JsonObject obj) {
                    if (obj.has("host") && obj.get("host").isJsonPrimitive()) {
                        host = obj.get("host").getAsString();
                    }
                    if (obj.has("port") && obj.get("port").isJsonPrimitive()) {
                        port = obj.get("port").getAsInt();
                    }
                    if (obj.has("token") && obj.get("token").isJsonPrimitive()) {
                        token = obj.get("token").getAsString();
                    }
                    if (obj.has("authEnabled") && obj.get("authEnabled").isJsonPrimitive()) {
                        authEnabled = obj.get("authEnabled").getAsBoolean();
                    }
                    if (obj.has("abortKey") && obj.get("abortKey").isJsonPrimitive()) {
                        abortKey = obj.get("abortKey").getAsString();
                    }
                    if (obj.has("defaultSessionTtlMs") && obj.get("defaultSessionTtlMs").isJsonPrimitive()) {
                        sessionTtlMs = obj.get("defaultSessionTtlMs").getAsLong();
                    }
                    if (obj.has("defaultRpcTimeoutMs") && obj.get("defaultRpcTimeoutMs").isJsonPrimitive()) {
                        rpcTimeoutMs = obj.get("defaultRpcTimeoutMs").getAsLong();
                    }
                }
            } catch (Exception ignored) {
                // Fall back cleanly to defaults + system properties.
            }
        }

        BeaconConfig config = new BeaconConfig(
                host,
                port,
                token,
                authEnabled,
                abortKey,
                sessionTtlMs,
                rpcTimeoutMs
        );

        if (!fileExisted) {
            config.saveQuietly(configDir);
        }

        config.applySystemProperties();
        return config;
    }

    public void applySystemProperties() {
        String propHost = System.getProperty(PROP_IPC_HOST);
        if (propHost != null && !propHost.isBlank()) {
            this.host = propHost.trim();
        }
        String propPort = System.getProperty(PROP_IPC_PORT);
        if (propPort != null && !propPort.isBlank()) {
            try {
                int parsed = Integer.parseInt(propPort.trim());
                if (parsed >= 0 && parsed <= 65535) {
                    this.port = parsed;
                }
            } catch (NumberFormatException ignored) {
            }
        }
        String propToken = System.getProperty(PROP_IPC_TOKEN);
        if (propToken != null && !propToken.isBlank()) {
            this.token = propToken.trim();
        }
        String propAuth = System.getProperty(PROP_IPC_AUTH);
        if (propAuth != null && !propAuth.isBlank()) {
            this.authEnabled = Boolean.parseBoolean(propAuth.trim());
        }
        String propAbortKey = System.getProperty(PROP_ABORT_KEY);
        if (propAbortKey != null && !propAbortKey.isBlank()) {
            this.abortKey = propAbortKey.trim();
        }
    }

    public void save(Path configDir) throws IOException {
        Files.createDirectories(configDir);
        Path configFile = configDir.resolve("beacon.json");
        JsonObject obj = new JsonObject();
        obj.addProperty("host", host);
        obj.addProperty("port", port);
        obj.addProperty("authEnabled", authEnabled);
        obj.addProperty("abortKey", abortKey);
        obj.addProperty("defaultSessionTtlMs", defaultSessionTtlMs);
        obj.addProperty("defaultRpcTimeoutMs", defaultRpcTimeoutMs);
        Files.writeString(configFile, GSON.toJson(obj) + "\n", StandardCharsets.UTF_8);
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
}
