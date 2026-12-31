/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.ipc;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import dev.akkariin.beacon.compat.BeaconCompat;
import dev.akkariin.beacon.safety.AiControlAbortedException;
import dev.akkariin.beacon.safety.ControlGuard;
import dev.akkariin.beacon.safety.SafetyController;

import java.util.Collections;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

/**
 * Central RPC method registry & dispatcher enforcing {@link ControlMode} safety guards
 * and mapping domain/runtime errors into canonical {@link RpcResponse} envelopes.
 */
public final class RpcDispatcher {

    @FunctionalInterface
    public interface SyncRpcHandler {
        JsonElement handle(RpcContext context) throws Exception;
    }

    public record RegisteredMethod(String method, ControlMode mode, RpcHandler handler) {
    }

    private final SafetyController safetyController;
    private final Map<String, RegisteredMethod> handlers = new ConcurrentHashMap<>();
    private volatile Supplier<JsonObject> healthSupplier;

    public RpcDispatcher(SafetyController safetyController) {
        this(safetyController, null);
    }

    public RpcDispatcher(SafetyController safetyController, Supplier<JsonObject> healthSupplier) {
        this.safetyController = Objects.requireNonNull(safetyController, "safetyController");
        this.healthSupplier = healthSupplier;

        registerSync("beacon/health", ControlMode.READ_ONLY, ctx -> buildDefaultHealth());
        this.safetyController.registerRpcMethods(this);
    }

    public void setHealthSupplier(Supplier<JsonObject> healthSupplier) {
        this.healthSupplier = healthSupplier;
    }

    public SafetyController getSafetyController() {
        return safetyController;
    }

    public void register(String method, ControlMode mode, RpcHandler handler) {
        Objects.requireNonNull(method, "method");
        Objects.requireNonNull(mode, "mode");
        Objects.requireNonNull(handler, "handler");
        handlers.put(method, new RegisteredMethod(method, mode, handler));
    }

    public void registerSync(String method, ControlMode mode, SyncRpcHandler handler) {
        Objects.requireNonNull(handler, "handler");
        register(method, mode, ctx -> CompletableFuture.completedFuture(handler.handle(ctx)));
    }

    public boolean hasMethod(String method) {
        return method != null && handlers.containsKey(method);
    }

    public Set<String> getRegisteredMethods() {
        return Collections.unmodifiableSet(handlers.keySet());
    }

    public CompletableFuture<RpcResponse> dispatch(RpcRequest request, ClientThreadExecutor clientExecutor) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(clientExecutor, "clientExecutor");

        RegisteredMethod entry = handlers.get(request.method());
        if (entry == null) {
            return CompletableFuture.completedFuture(RpcResponse.error(
                    request.id(),
                    RpcErrorCode.METHOD_NOT_FOUND,
                    "Unknown RPC method: " + request.method()
            ));
        }

        ControlGuard guard = null;
        try {
            if (entry.mode() == ControlMode.MUTATING) {
                guard = safetyController.beginControl(request.method(), summarizeParams(request.params()));
            }
            RpcContext context = new RpcContext(request, clientExecutor, safetyController);
            CompletableFuture<JsonElement> future = entry.handler().handle(context);
            if (future == null) {
                future = CompletableFuture.completedFuture(new JsonObject());
            }

            ControlGuard activeGuard = guard;
            long timeoutMs = request.timeoutMs();
            CompletableFuture<JsonElement> boundedFuture = future.orTimeout(timeoutMs, TimeUnit.MILLISECONDS);
            CompletableFuture<RpcResponse> responseFuture = boundedFuture.handle((result, err) -> {
                if (activeGuard != null) {
                    activeGuard.close();
                }
                if (err != null) {
                    if (unwrap(err) instanceof TimeoutException) {
                        return RpcResponse.error(
                                request.id(),
                                RpcErrorCode.CLIENT_THREAD_TIMEOUT,
                                "RPC call exceeded timeout of " + timeoutMs + "ms"
                        );
                    }
                    return toErrorResponse(request.id(), err);
                }
                return RpcResponse.success(request.id(), result);
            });
            responseFuture.whenComplete((res, err) -> {
                if (activeGuard != null) {
                    activeGuard.close();
                }
                if (err != null) {
                    boundedFuture.cancel(true);
                }
            });
            return responseFuture;
        } catch (Throwable t) {
            if (guard != null) {
                guard.close();
            }
            return CompletableFuture.completedFuture(toErrorResponse(request.id(), t));
        }
    }

    public RpcResponse toErrorResponse(String requestId, Throwable error) {
        Throwable root = unwrap(error);
        if (root instanceof AiControlAbortedException abortedEx) {
            return RpcResponse.error(
                    requestId,
                    RpcErrorCode.AI_CONTROL_ABORTED,
                    abortedEx.getMessage(),
                    abortedEx.toDetailsJson()
            );
        }
        if (root instanceof RpcException rpcEx) {
            return RpcResponse.error(requestId, rpcEx.toRpcError());
        }
        if (root instanceof TimeoutException) {
            return RpcResponse.error(
                    requestId,
                    RpcErrorCode.CLIENT_THREAD_TIMEOUT,
                    root.getMessage() != null ? root.getMessage() : "Client thread execution timed out"
            );
        }
        if (root instanceof IllegalArgumentException) {
            return RpcResponse.error(
                    requestId,
                    RpcErrorCode.INVALID_PARAMS,
                    root.getMessage() != null ? root.getMessage() : "Invalid parameters"
            );
        }
        String msg = root.getMessage() != null && !root.getMessage().isBlank()
                ? root.getMessage()
                : root.getClass().getSimpleName();
        return RpcResponse.error(requestId, RpcErrorCode.EXECUTION_ERROR, msg);
    }

    private JsonObject buildDefaultHealth() {
        Supplier<JsonObject> supplier = this.healthSupplier;
        if (supplier != null) {
            JsonObject provided = supplier.get();
            if (provided != null) {
                return provided;
            }
        }
        JsonObject obj = new JsonObject();
        obj.addProperty("ok", true);
        obj.addProperty("modId", "beacon");
        obj.addProperty("modVersion", "1.0.0");
        obj.addProperty("minecraftVersion", BeaconCompat.resolveRuntimeMinecraftVersion());
        obj.addProperty("pid", ProcessHandle.current().pid());
        obj.add("safety", safetyController.getSnapshot().toJson());
        return obj;
    }

    private static String summarizeParams(JsonObject params) {
        if (params == null || params.isEmpty()) {
            return null;
        }
        if (params.has("action") && params.get("action").isJsonPrimitive()) {
            return "action=" + params.get("action").getAsString();
        }
        return null;
    }

    private static Throwable unwrap(Throwable t) {
        Throwable cur = t;
        while (cur.getCause() != null && (cur instanceof CompletionException || cur instanceof ExecutionException)) {
            cur = cur.getCause();
        }
        return cur;
    }
}
