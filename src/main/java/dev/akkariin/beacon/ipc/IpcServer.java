/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.ipc;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.akkariin.beacon.compat.BeaconCompat;
import dev.akkariin.beacon.config.BeaconConfig;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

/**
 * Embedded HTTP/1.1 IPC server backed by {@link HttpServer} and Java 25 virtual threads.
 *
 * <p>Exposes {@code GET /health} and {@code POST /rpc} with constant-time Bearer token
 * authentication and optional {@link RuntimeDiscoveryFile} lifecycle management.</p>
 */
public final class IpcServer implements AutoCloseable {

    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();
    private static final int MAX_REQUEST_BYTES = 16 * 1024 * 1024;

    private final BeaconConfig config;
    private final RpcDispatcher dispatcher;
    private final ClientThreadExecutor clientExecutor;
    private final RuntimeDiscoveryFile discoveryFile;
    private final String modVersion;
    private final String minecraftVersion;
    private final long startedAtMs;

    private volatile Supplier<HealthSnapshot> healthSnapshotSupplier;
    private volatile Supplier<String> displayNameSupplier;
    private HttpServer server;
    private ExecutorService executor;
    private volatile int boundPort = -1;
    private volatile boolean started = false;

    public record HealthSnapshot(boolean inWorld, String currentScreen) {
    }

    public IpcServer(
            BeaconConfig config,
            RpcDispatcher dispatcher,
            ClientThreadExecutor clientExecutor,
            Path configDir
    ) {
        this(config, dispatcher, clientExecutor, configDir, "1.0.0", BeaconCompat.resolveRuntimeMinecraftVersion());
    }

    public IpcServer(
            BeaconConfig config,
            RpcDispatcher dispatcher,
            ClientThreadExecutor clientExecutor,
            Path configDir,
            String modVersion,
            String minecraftVersion
    ) {
        this.config = Objects.requireNonNull(config, "config");
        this.dispatcher = Objects.requireNonNull(dispatcher, "dispatcher");
        this.clientExecutor = Objects.requireNonNull(clientExecutor, "clientExecutor");
        this.discoveryFile = configDir != null ? new RuntimeDiscoveryFile(configDir) : null;
        this.modVersion = modVersion != null ? modVersion : "1.0.0";
        this.minecraftVersion = minecraftVersion != null ? minecraftVersion : BeaconCompat.resolveRuntimeMinecraftVersion();
        this.startedAtMs = System.currentTimeMillis();
        this.dispatcher.setHealthSupplier(this::buildHealthJson);
    }

    public void setHealthSnapshotSupplier(Supplier<HealthSnapshot> supplier) {
        this.healthSnapshotSupplier = supplier;
    }

    public void setDisplayNameSupplier(Supplier<String> supplier) {
        this.displayNameSupplier = supplier;
    }

    public String resolveDisplayName() {
        String configured = BeaconConfig.sanitizeDisplayName(config.getDisplayName());
        if (!configured.isEmpty()) {
            return configured;
        }
        Supplier<String> supplier = this.displayNameSupplier;
        if (supplier != null) {
            String supplied = BeaconConfig.sanitizeDisplayName(supplier.get());
            if (!supplied.isEmpty()) {
                return supplied;
            }
        }
        String relayFallback = BeaconConfig.sanitizeDisplayName(config.getRelayName());
        if (!relayFallback.isEmpty()) {
            return relayFallback;
        }
        return "Beacon";
    }

    public synchronized void start() throws IOException {
        if (started) {
            return;
        }
        InetSocketAddress bindAddr = new InetSocketAddress(config.getHost(), config.getPort());
        HttpServer httpServer = HttpServer.create(bindAddr, 64);
        ExecutorService vtExecutor = Executors.newVirtualThreadPerTaskExecutor();
        httpServer.setExecutor(vtExecutor);
        httpServer.createContext("/health", this::handleHealth);
        httpServer.createContext("/rpc", this::handleRpc);
        httpServer.start();

        this.server = httpServer;
        this.executor = vtExecutor;
        this.boundPort = httpServer.getAddress().getPort();
        this.started = true;

        if (discoveryFile != null) {
            discoveryFile.write(config, boundPort, modVersion, minecraftVersion, startedAtMs, resolveDisplayName());
        }
    }

    public synchronized void stop() {
        if (!started) {
            if (discoveryFile != null) {
                discoveryFile.deleteQuietly();
            }
            return;
        }
        started = false;
        if (server != null) {
            server.stop(0);
            server = null;
        }
        if (executor != null) {
            executor.shutdownNow();
            executor = null;
        }
        if (discoveryFile != null) {
            discoveryFile.deleteQuietly();
        }
        boundPort = -1;
    }

    @Override
    public void close() {
        stop();
    }

    public boolean isRunning() {
        return started;
    }

    public int getPort() {
        return boundPort;
    }

    public String getHost() {
        return config.getHost();
    }

    public RuntimeDiscoveryFile getDiscoveryFile() {
        return discoveryFile;
    }

    public synchronized void refreshDiscoveryFile() throws IOException {
        if (started && discoveryFile != null && boundPort > 0) {
            discoveryFile.write(config, boundPort, modVersion, minecraftVersion, startedAtMs, resolveDisplayName());
        }
    }

    public JsonObject buildHealthJson() {
        JsonObject obj = new JsonObject();
        obj.addProperty("ok", true);
        obj.addProperty("modId", "beacon");
        obj.addProperty("modVersion", modVersion);
        obj.addProperty("minecraftVersion", minecraftVersion);
        obj.addProperty("displayName", resolveDisplayName());
        obj.addProperty("pid", ProcessHandle.current().pid());
        obj.addProperty("uptimeMs", Math.max(0L, System.currentTimeMillis() - startedAtMs));

        HealthSnapshot hs = healthSnapshotSupplier != null ? healthSnapshotSupplier.get() : null;
        obj.addProperty("inWorld", hs != null && hs.inWorld());
        if (hs != null && hs.currentScreen() != null) {
            obj.addProperty("currentScreen", hs.currentScreen());
        } else {
            obj.add("currentScreen", com.google.gson.JsonNull.INSTANCE);
        }
        obj.add("safety", dispatcher.getSafetyController().getSnapshot().toJson());
        return obj;
    }

    private void handleHealth(HttpExchange exchange) throws IOException {
        try {
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendJson(exchange, 405, RpcResponse.error(null, RpcErrorCode.INVALID_PARAMS, "Method not allowed; expected GET").toJson());
                return;
            }
            sendJson(exchange, 200, buildHealthJson());
        } finally {
            exchange.close();
        }
    }

    private void handleRpc(HttpExchange exchange) throws IOException {
        try {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendJson(exchange, 405, RpcResponse.error(null, RpcErrorCode.INVALID_PARAMS, "Method not allowed; expected POST").toJson());
                return;
            }

            if (config.isAuthEnabled() && !isAuthorized(exchange.getRequestHeaders().getFirst("Authorization"))) {
                sendJson(exchange, 401, RpcResponse.error(
                        null,
                        RpcErrorCode.UNAUTHORIZED,
                        "Missing or invalid Bearer token"
                ).toJson());
                return;
            }

            byte[] rawBytes = readBounded(exchange.getRequestBody(), MAX_REQUEST_BYTES);
            if (rawBytes == null) {
                sendJson(exchange, 400, RpcResponse.error(
                        null,
                        RpcErrorCode.INVALID_PARAMS,
                        "Request body exceeds maximum size of " + MAX_REQUEST_BYTES + " bytes"
                ).toJson());
                return;
            }

            String body = new String(rawBytes, StandardCharsets.UTF_8);
            final RpcRequest request;
            try {
                request = RpcRequest.parse(body, config.getDefaultRpcTimeoutMs());
            } catch (IllegalArgumentException e) {
                sendJson(exchange, 400, RpcResponse.error(
                        null,
                        RpcErrorCode.INVALID_PARAMS,
                        e.getMessage()
                ).toJson());
                return;
            }

            long waitMs = request.timeoutMs() + 2000L;
            CompletableFuture<RpcResponse> dispatchFuture = dispatcher.dispatch(request, clientExecutor);
            RpcResponse response;
            try {
                response = dispatchFuture.get(waitMs, TimeUnit.MILLISECONDS);
            } catch (TimeoutException te) {
                dispatchFuture.cancel(true);
                response = RpcResponse.error(
                        request.id(),
                        RpcErrorCode.CLIENT_THREAD_TIMEOUT,
                        "RPC call exceeded timeout of " + request.timeoutMs() + "ms"
                );
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                dispatchFuture.cancel(true);
                response = dispatcher.toErrorResponse(request.id(), ie);
            } catch (Exception e) {
                dispatchFuture.cancel(true);
                response = dispatcher.toErrorResponse(request.id(), e);
            }

            sendJson(exchange, 200, response.toJson());
        } finally {
            exchange.close();
        }
    }

    private boolean isAuthorized(String authHeader) {
        if (authHeader == null) {
            return false;
        }
        String prefix = "Bearer ";
        if (authHeader.length() <= prefix.length()
                || !authHeader.regionMatches(true, 0, prefix, 0, prefix.length())) {
            return false;
        }
        String provided = authHeader.substring(prefix.length()).trim();
        byte[] expectedBytes = config.getToken().getBytes(StandardCharsets.UTF_8);
        byte[] providedBytes = provided.getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(expectedBytes, providedBytes);
    }

    private static byte[] readBounded(InputStream in, int maxBytes) throws IOException {
        byte[] chunk = in.readNBytes(maxBytes + 1);
        if (chunk.length > maxBytes) {
            return null;
        }
        return chunk;
    }

    private static void sendJson(HttpExchange exchange, int statusCode, JsonObject payload) throws IOException {
        byte[] bytes = GSON.toJson(payload).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.sendResponseHeaders(statusCode, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
