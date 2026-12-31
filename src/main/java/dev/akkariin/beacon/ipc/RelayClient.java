/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.ipc;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.akkariin.beacon.BeaconMod;
import dev.akkariin.beacon.config.BeaconConfig;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Outbound HTTPS long-poll client that bridges this Beacon client to a standalone
 * Beacon relay server (assumed to sit behind an HTTPS reverse proxy) for remote OAuth MCP clients.
 *
 * <p>Reuses {@link RpcDispatcher} directly in-process so all tools and R5 safety locks
 * behave identically to local IPC.</p>
 */
public final class RelayClient implements AutoCloseable {

    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

    public enum State {
        DISABLED,
        CONNECTING,
        CONNECTED,
        ERROR
    }

    public record Status(
            State state,
            String relayUrl,
            String beaconId,
            String pairCode,
            long pairExpiresAtMs,
            String lastError
    ) {
        public boolean hasActivePairCode() {
            return pairCode != null && !pairCode.isBlank() && pairExpiresAtMs > System.currentTimeMillis();
        }
    }

    public record PairResult(boolean ok, String pairCode, long expiresAtMs, String error) {
    }

    public record RevokeResult(boolean ok, int revoked, String error) {
    }

    private record RegistrationResult(long retryDelayMs, String beaconId, String sessionSecret) {
    }

    private final BeaconConfig config;
    private final RpcDispatcher dispatcher;
    private final ClientThreadExecutor clientExecutor;
    private final Supplier<JsonObject> healthSupplier;
    private final Consumer<String> eventNotifier;
    private final Supplier<String> defaultNameSupplier;
    private final String modVersion;
    private final String minecraftVersion;
    private final boolean allowInsecureHttpForTest;
    private final HttpClient httpClient;

    private final AtomicLong generation = new AtomicLong(0L);
    private volatile Thread loopThread;
    private volatile State state = State.DISABLED;
    private volatile String activeRelayUrl = "";
    private volatile String beaconId = "";
    private volatile String sessionSecret = "";
    private volatile String pairCode = "";
    private volatile long pairExpiresAtMs = 0L;
    private volatile String lastError = "";

    public RelayClient(
            BeaconConfig config,
            RpcDispatcher dispatcher,
            ClientThreadExecutor clientExecutor,
            Supplier<JsonObject> healthSupplier,
            Consumer<String> eventNotifier,
            Supplier<String> defaultNameSupplier,
            String modVersion,
            String minecraftVersion
    ) {
        this(config, dispatcher, clientExecutor, healthSupplier, eventNotifier, defaultNameSupplier,
                modVersion, minecraftVersion, false);
    }

    RelayClient(
            BeaconConfig config,
            RpcDispatcher dispatcher,
            ClientThreadExecutor clientExecutor,
            Supplier<JsonObject> healthSupplier,
            Consumer<String> eventNotifier,
            Supplier<String> defaultNameSupplier,
            String modVersion,
            String minecraftVersion,
            boolean allowInsecureHttpForTest
    ) {
        this.config = Objects.requireNonNull(config, "config");
        this.dispatcher = Objects.requireNonNull(dispatcher, "dispatcher");
        this.clientExecutor = Objects.requireNonNull(clientExecutor, "clientExecutor");
        this.healthSupplier = Objects.requireNonNull(healthSupplier, "healthSupplier");
        this.eventNotifier = eventNotifier != null ? eventNotifier : msg -> {};
        this.defaultNameSupplier = defaultNameSupplier != null ? defaultNameSupplier : () -> "Beacon";
        this.modVersion = modVersion != null ? modVersion : BeaconMod.MOD_VERSION;
        this.minecraftVersion = minecraftVersion != null ? minecraftVersion : BeaconMod.MINECRAFT_VERSION;
        this.allowInsecureHttpForTest = allowInsecureHttpForTest;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }

    public synchronized void syncWithConfig() {
        stop(false);
        if (config.isRelayEnabled()) {
            start();
        }
    }

    public synchronized void start() {
        if (!config.isRelayEnabled()) {
            state = State.DISABLED;
            return;
        }
        String url = BeaconConfig.normalizeRelayUrl(config.getRelayUrl());
        String token = config.getRelayToken();
        if (!isValidRelayUrl(url, allowInsecureHttpForTest) || token == null || token.isBlank()) {
            state = State.ERROR;
            activeRelayUrl = url;
            lastError = "Set a valid https:// relayUrl and relayToken";
            return;
        }

        long gen = generation.incrementAndGet();
        activeRelayUrl = url;
        lastError = "";
        state = State.CONNECTING;
        loopThread = Thread.startVirtualThread(() -> runLoop(gen, url, token));
    }

    public synchronized void stop() {
        stop(false);
    }

    public synchronized void stop(boolean awaitUnregister) {
        generation.incrementAndGet();
        String url = activeRelayUrl;
        String id = beaconId;
        String secret = sessionSecret;
        beaconId = "";
        sessionSecret = "";
        pairCode = "";
        pairExpiresAtMs = 0L;
        lastError = "";
        state = State.DISABLED;

        Thread t = loopThread;
        loopThread = null;
        if (t != null) {
            t.interrupt();
        }
        if (!url.isBlank() && !id.isBlank() && !secret.isBlank()) {
            if (awaitUnregister) {
                unregisterQuietly(url, id, secret);
            } else {
                Thread.startVirtualThread(() -> unregisterQuietly(url, id, secret));
            }
        }
    }

    @Override
    public void close() {
        stop(false);
    }

    public Status getStatus() {
        return new Status(state, activeRelayUrl, beaconId, pairCode, pairExpiresAtMs, lastError);
    }

    public PairResult requestNewPairCode() {
        long myGen;
        State st;
        String url;
        String id;
        String secret;
        synchronized (this) {
            myGen = generation.get();
            st = state;
            url = activeRelayUrl;
            id = beaconId;
            secret = sessionSecret;
        }
        if (st != State.CONNECTED || url.isBlank() || id.isBlank() || secret.isBlank()) {
            return new PairResult(false, "", 0L, "Relay is not connected");
        }
        try {
            HttpRequest req = HttpRequest.newBuilder(beaconEndpoint(url, "/beacon/pair", id))
                    .timeout(Duration.ofSeconds(10))
                    .header("Authorization", "Bearer " + secret)
                    .POST(HttpRequest.BodyPublishers.noBody())
                    .build();
            HttpResponse<String> res = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (res.statusCode() != 200) {
                return new PairResult(false, "", 0L, "Pair failed (HTTP " + res.statusCode() + ")");
            }
            JsonObject obj = JsonParser.parseString(res.body()).getAsJsonObject();
            String code = obj.get("pairCode").getAsString();
            long expires = obj.get("expiresAt").getAsLong();
            synchronized (this) {
                if (generation.get() == myGen) {
                    this.pairCode = code;
                    this.pairExpiresAtMs = expires;
                }
            }
            return new PairResult(true, code, expires, null);
        } catch (Exception e) {
            return new PairResult(false, "", 0L, safeMessage(e));
        }
    }

    public void requestNewPairCodeAsync(Consumer<PairResult> callback) {
        Thread.startVirtualThread(() -> callback.accept(requestNewPairCode()));
    }

    public RevokeResult revokeTokens() {
        long myGen;
        State st;
        String url;
        String id;
        String secret;
        synchronized (this) {
            myGen = generation.get();
            st = state;
            url = activeRelayUrl;
            id = beaconId;
            secret = sessionSecret;
        }
        if (st != State.CONNECTED || url.isBlank() || id.isBlank() || secret.isBlank()) {
            return new RevokeResult(false, 0, "Relay is not connected");
        }
        try {
            HttpRequest req = HttpRequest.newBuilder(beaconEndpoint(url, "/beacon/revoke", id))
                    .timeout(Duration.ofSeconds(10))
                    .header("Authorization", "Bearer " + secret)
                    .POST(HttpRequest.BodyPublishers.noBody())
                    .build();
            HttpResponse<String> res = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (res.statusCode() != 200) {
                return new RevokeResult(false, 0, "Revoke failed (HTTP " + res.statusCode() + ")");
            }
            JsonObject obj = JsonParser.parseString(res.body()).getAsJsonObject();
            int revoked = obj.has("revoked") ? obj.get("revoked").getAsInt() : 0;
            synchronized (this) {
                if (generation.get() == myGen) {
                    this.pairCode = "";
                    this.pairExpiresAtMs = 0L;
                }
            }
            return new RevokeResult(true, revoked, null);
        } catch (Exception e) {
            return new RevokeResult(false, 0, safeMessage(e));
        }
    }

    public void revokeTokensAsync(Consumer<RevokeResult> callback) {
        Thread.startVirtualThread(() -> callback.accept(revokeTokens()));
    }

    private void runLoop(long myGen, String baseUrl, String serverToken) {
        long backoffMs = 1_000L;
        while (generation.get() == myGen && !Thread.currentThread().isInterrupted()) {
            try {
                synchronized (this) {
                    if (generation.get() != myGen) {
                        return;
                    }
                    state = State.CONNECTING;
                }
                RegistrationResult reg = register(myGen, baseUrl, serverToken);
                if (reg.retryDelayMs() < 0L || generation.get() != myGen) {
                    return;
                }
                if (reg.retryDelayMs() > 0L) {
                    sleepQuietly(myGen, Math.max(reg.retryDelayMs(), backoffMs));
                    backoffMs = Math.min(backoffMs * 2L, 15_000L);
                    continue;
                }
                boolean healthy = pollLoop(myGen, baseUrl, reg.beaconId(), reg.sessionSecret());
                if (generation.get() != myGen) {
                    return;
                }
                if (healthy) {
                    backoffMs = 1_000L;
                }
                sleepQuietly(myGen, backoffMs);
                backoffMs = Math.min(backoffMs * 2L, 15_000L);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return;
            } catch (Exception e) {
                synchronized (this) {
                    if (generation.get() != myGen) {
                        return;
                    }
                    state = State.ERROR;
                    lastError = safeMessage(e);
                }
                sleepQuietly(myGen, backoffMs);
                backoffMs = Math.min(backoffMs * 2L, 15_000L);
            }
        }
    }

    private RegistrationResult register(long myGen, String baseUrl, String serverToken) throws Exception {
        String configuredName = config.getRelayName();
        String name = (configuredName != null && !configuredName.isBlank()) ? configuredName : defaultNameSupplier.get();

        JsonObject payload = new JsonObject();
        payload.addProperty("name", name != null ? name : "Beacon");
        payload.addProperty("minecraftVersion", minecraftVersion);
        payload.addProperty("modVersion", modVersion);

        HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + "/beacon/register"))
                .timeout(Duration.ofSeconds(15))
                .header("Authorization", "Bearer " + serverToken)
                .header("Content-Type", "application/json; charset=utf-8")
                .POST(HttpRequest.BodyPublishers.ofString(GSON.toJson(payload), StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> res = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (generation.get() != myGen) {
            return new RegistrationResult(-1L, "", "");
        }
        if (res.statusCode() == 401) {
            synchronized (this) {
                if (generation.get() != myGen) {
                    return new RegistrationResult(-1L, "", "");
                }
                state = State.ERROR;
                lastError = "Invalid relay server token (HTTP 401)";
            }
            return new RegistrationResult(10_000L, "", "");
        }
        if (res.statusCode() != 200) {
            synchronized (this) {
                if (generation.get() != myGen) {
                    return new RegistrationResult(-1L, "", "");
                }
                state = State.ERROR;
                lastError = "Relay register failed (HTTP " + res.statusCode() + ")";
            }
            return new RegistrationResult(1_000L, "", "");
        }

        JsonObject obj = JsonParser.parseString(res.body()).getAsJsonObject();
        String newId = obj.get("beaconId").getAsString();
        String newSecret = obj.get("sessionSecret").getAsString();
        String newPairCode = obj.has("pairCode") ? obj.get("pairCode").getAsString() : "";
        long newPairExpires = obj.has("pairExpiresAt") ? obj.get("pairExpiresAt").getAsLong() : 0L;
        synchronized (this) {
            if (generation.get() != myGen) {
                Thread.startVirtualThread(() -> unregisterQuietly(baseUrl, newId, newSecret));
                return new RegistrationResult(-1L, "", "");
            }
            this.beaconId = newId;
            this.sessionSecret = newSecret;
            this.pairCode = newPairCode;
            this.pairExpiresAtMs = newPairExpires;
            this.lastError = "";
            this.state = State.CONNECTED;
        }
        BeaconMod.LOGGER.info("Beacon relay connected to {} (id={})", baseUrl, newId);
        return new RegistrationResult(0L, newId, newSecret);
    }

    private boolean pollLoop(long myGen, String baseUrl, String id, String secret) throws Exception {
        URI pollUri = beaconEndpoint(baseUrl, "/beacon/poll", id);
        boolean hadHealthyPoll = false;
        while (generation.get() == myGen && !Thread.currentThread().isInterrupted()) {
            HttpRequest req = HttpRequest.newBuilder(pollUri)
                    .timeout(Duration.ofSeconds(35))
                    .header("Authorization", "Bearer " + secret)
                    .GET()
                    .build();
            HttpResponse<String> res = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (generation.get() != myGen) {
                return hadHealthyPoll;
            }
            if (res.statusCode() == 204) {
                hadHealthyPoll = true;
                continue;
            }
            if (res.statusCode() == 401) {
                synchronized (this) {
                    if (generation.get() != myGen) {
                        return hadHealthyPoll;
                    }
                    this.beaconId = "";
                    this.sessionSecret = "";
                    this.pairCode = "";
                    this.pairExpiresAtMs = 0L;
                    this.state = State.CONNECTING;
                }
                return hadHealthyPoll;
            }
            if (res.statusCode() != 200) {
                synchronized (this) {
                    if (generation.get() != myGen) {
                        return hadHealthyPoll;
                    }
                    this.state = State.ERROR;
                    this.lastError = "Relay poll failed (HTTP " + res.statusCode() + ")";
                }
                return hadHealthyPoll;
            }
            hadHealthyPoll = true;

            JsonObject task = JsonParser.parseString(res.body()).getAsJsonObject();
            String kind = task.has("kind") && task.get("kind").isJsonPrimitive() ? task.get("kind").getAsString() : "";
            if ("paired".equals(kind)) {
                synchronized (this) {
                    if (generation.get() != myGen) {
                        return hadHealthyPoll;
                    }
                    this.pairCode = "";
                    this.pairExpiresAtMs = 0L;
                }
                String rawName = task.has("clientName") && task.get("clientName").isJsonPrimitive()
                        ? task.get("clientName").getAsString() : "MCP Client";
                String clientName = sanitizeChatText(rawName);
                BeaconMod.LOGGER.info("Beacon relay authorized MCP client: {}", clientName);
                eventNotifier.accept("Authorized MCP client: " + clientName);
            } else if ("request".equals(kind)) {
                Thread.startVirtualThread(() -> handleTask(myGen, baseUrl, id, secret, task));
            }
        }
        return hadHealthyPoll;
    }

    private void handleTask(long myGen, String baseUrl, String id, String secret, JsonObject task) {
        if (generation.get() != myGen) {
            return;
        }
        if (!task.has("reqId") || !task.get("reqId").isJsonPrimitive()) {
            return;
        }
        String reqId = task.get("reqId").getAsString();
        String method = task.has("method") && task.get("method").isJsonPrimitive() ? task.get("method").getAsString() : "GET";
        String path = task.has("path") && task.get("path").isJsonPrimitive() ? task.get("path").getAsString() : "/";

        int status = 200;
        JsonObject bodyJson;
        try {
            if ("GET".equalsIgnoreCase(method) && "/health".equals(path)) {
                bodyJson = healthSupplier.get();
            } else if ("POST".equalsIgnoreCase(method) && "/rpc".equals(path)) {
                JsonElement rawBody = task.get("body");
                String rawStr = rawBody != null && !rawBody.isJsonNull() ? GSON.toJson(rawBody) : "{}";
                RpcRequest rpcReq;
                try {
                    rpcReq = RpcRequest.parse(rawStr, config.getDefaultRpcTimeoutMs());
                } catch (IllegalArgumentException e) {
                    sendReply(myGen, baseUrl, id, secret, reqId, 400,
                            RpcResponse.error(null, RpcErrorCode.INVALID_PARAMS, e.getMessage()).toJson());
                    return;
                }
                long waitMs = rpcReq.timeoutMs() + 2_000L;
                CompletableFuture<RpcResponse> future = dispatcher.dispatch(rpcReq, clientExecutor);
                RpcResponse response;
                try {
                    response = future.get(waitMs, TimeUnit.MILLISECONDS);
                } catch (TimeoutException te) {
                    future.cancel(true);
                    response = RpcResponse.error(
                            rpcReq.id(),
                            RpcErrorCode.CLIENT_THREAD_TIMEOUT,
                            "RPC call exceeded timeout of " + rpcReq.timeoutMs() + "ms"
                    );
                } catch (Exception e) {
                    future.cancel(true);
                    response = dispatcher.toErrorResponse(rpcReq.id(), e);
                }
                bodyJson = response.toJson();
            } else {
                status = 404;
                bodyJson = RpcResponse.error(null, RpcErrorCode.METHOD_NOT_FOUND, "Unknown relay route: " + path).toJson();
            }
        } catch (Exception e) {
            bodyJson = RpcResponse.error(null, RpcErrorCode.EXECUTION_ERROR, safeMessage(e)).toJson();
        }

        sendReply(myGen, baseUrl, id, secret, reqId, status, bodyJson);
    }

    private void sendReply(long myGen, String baseUrl, String id, String secret, String reqId, int status, JsonObject body) {
        if (generation.get() != myGen) {
            return;
        }
        try {
            JsonObject envelope = new JsonObject();
            envelope.addProperty("reqId", reqId);
            envelope.addProperty("status", status);
            envelope.add("body", body);
            HttpRequest req = HttpRequest.newBuilder(beaconEndpoint(baseUrl, "/beacon/reply", id))
                    .timeout(Duration.ofSeconds(15))
                    .header("Authorization", "Bearer " + secret)
                    .header("Content-Type", "application/json; charset=utf-8")
                    .POST(HttpRequest.BodyPublishers.ofString(GSON.toJson(envelope), StandardCharsets.UTF_8))
                    .build();
            httpClient.send(req, HttpResponse.BodyHandlers.discarding());
        } catch (Exception e) {
            BeaconMod.LOGGER.debug("Failed to send relay reply {}: {}", reqId, e.getMessage());
        }
    }

    private void unregisterQuietly(String baseUrl, String id, String secret) {
        try {
            HttpRequest req = HttpRequest.newBuilder(beaconEndpoint(baseUrl, "/beacon/unregister", id))
                    .timeout(Duration.ofSeconds(2))
                    .header("Authorization", "Bearer " + secret)
                    .POST(HttpRequest.BodyPublishers.noBody())
                    .build();
            httpClient.send(req, HttpResponse.BodyHandlers.discarding());
        } catch (Exception ignored) {
        }
    }

    private void sleepQuietly(long myGen, long ms) {
        if (generation.get() != myGen) {
            return;
        }
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    private static URI beaconEndpoint(String baseUrl, String path, String beaconId) {
        return URI.create(baseUrl + path + "?beaconId=" + URLEncoder.encode(beaconId, StandardCharsets.UTF_8));
    }

    public static boolean isValidRelayUrl(String url) {
        return isValidRelayUrl(url, false);
    }

    static boolean isValidRelayUrl(String url, boolean allowInsecureHttpForTest) {
        if (url == null || url.isBlank()) {
            return false;
        }
        try {
            URI uri = URI.create(url);
            String scheme = uri.getScheme();
            boolean okScheme = "https".equalsIgnoreCase(scheme)
                    || (allowInsecureHttpForTest && "http".equalsIgnoreCase(scheme));
            return okScheme
                    && uri.getHost() != null
                    && !uri.getHost().isBlank()
                    && uri.getRawUserInfo() == null
                    && uri.getRawQuery() == null
                    && uri.getRawFragment() == null;
        } catch (Exception e) {
            return false;
        }
    }

    private static String sanitizeChatText(String raw) {
        if (raw == null) {
            return "MCP Client";
        }
        String cleaned = raw.replaceAll("[\\p{Cntrl}§]", "").trim();
        return cleaned.isEmpty() ? "MCP Client" : cleaned.substring(0, Math.min(cleaned.length(), 120));
    }

    private static String safeMessage(Throwable e) {
        String msg = e.getMessage();
        return (msg != null && !msg.isBlank()) ? msg : e.getClass().getSimpleName();
    }
}
