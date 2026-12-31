/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.integration;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import dev.akkariin.beacon.ipc.ControlMode;
import dev.akkariin.beacon.ipc.RpcContext;
import dev.akkariin.beacon.ipc.RpcDispatcher;
import dev.akkariin.beacon.ipc.RpcErrorCode;
import dev.akkariin.beacon.ipc.RpcException;
import dev.akkariin.beacon.safety.ControlGuard;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Dynamic registry for tools contributed at runtime by loaded Fabric mods.
 *
 * <p>Exposes two RPC methods ({@code beacon/mod_tools/list} and {@code beacon/mod_tools/call})
 * backing the single {@code beacon_mod_tool} MCP tool. Each registered tool declares its own
 * {@link ControlMode}, which {@link #call(RpcContext)} enforces atomically against Beacon's
 * {@link dev.akkariin.beacon.safety.SafetyController} and read-only caller restrictions.</p>
 */
public final class ModToolRegistry {

    @FunctionalInterface
    public interface SyncModToolHandler {
        JsonElement handle(ModToolContext context) throws Exception;
    }

    public record RegisteredModTool(ModToolDefinition definition, ModToolHandler handler) {
    }

    private static final ModToolRegistry INSTANCE = new ModToolRegistry();

    private final ConcurrentHashMap<String, RegisteredModTool> tools = new ConcurrentHashMap<>();

    public ModToolRegistry() {
    }

    public static ModToolRegistry getInstance() {
        return INSTANCE;
    }

    public ModToolDefinition register(ModToolDefinition definition, ModToolHandler handler) {
        Objects.requireNonNull(definition, "definition");
        Objects.requireNonNull(handler, "handler");
        tools.put(definition.fullName(), new RegisteredModTool(definition, handler));
        return definition;
    }

    public ModToolDefinition registerSync(ModToolDefinition definition, SyncModToolHandler handler) {
        Objects.requireNonNull(handler, "handler");
        return register(definition, ctx -> CompletableFuture.completedFuture(handler.handle(ctx)));
    }

    public boolean unregister(String fullName) {
        if (fullName == null || fullName.isBlank()) {
            return false;
        }
        return tools.remove(fullName.trim()) != null;
    }

    public boolean unregister(String modId, String toolName) {
        if (modId == null || toolName == null) {
            return false;
        }
        return unregister(modId.trim() + ":" + toolName.trim());
    }

    public int unregisterAll(String modId) {
        if (modId == null || modId.isBlank()) {
            return 0;
        }
        String target = modId.trim();
        int removed = 0;
        for (RegisteredModTool entry : new ArrayList<>(tools.values())) {
            if (entry.definition().modId().equals(target)
                    && tools.remove(entry.definition().fullName(), entry)) {
                removed++;
            }
        }
        return removed;
    }

    public void clear() {
        tools.clear();
    }

    public int size() {
        return tools.size();
    }

    public boolean isEmpty() {
        return tools.isEmpty();
    }

    public List<String> getRegisteredModIds() {
        TreeSet<String> ids = new TreeSet<>();
        for (RegisteredModTool entry : tools.values()) {
            ids.add(entry.definition().modId());
        }
        return List.copyOf(ids);
    }

    public JsonObject getSummaryJson() {
        List<String> modIds = getRegisteredModIds();
        JsonObject summary = new JsonObject();
        summary.addProperty("count", tools.size());
        JsonArray idsArr = new JsonArray();
        for (String id : modIds) {
            idsArr.add(id);
        }
        summary.add("modIds", idsArr);
        return summary;
    }

    public RegisteredModTool resolve(String name, String modId) {
        if (name == null || name.isBlank()) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Missing required string parameter 'name'");
        }
        String trimmedName = name.trim();
        String trimmedModId = (modId != null && !modId.isBlank()) ? modId.trim() : null;

        if (trimmedName.contains(":")) {
            RegisteredModTool entry = tools.get(trimmedName);
            if (entry == null) {
                throw new RpcException(
                        RpcErrorCode.METHOD_NOT_FOUND,
                        "Unknown dynamic mod tool: " + trimmedName,
                        toolNotFoundDetails(trimmedName, trimmedModId)
                );
            }
            if (trimmedModId != null && !entry.definition().modId().equals(trimmedModId)) {
                throw new RpcException(
                        RpcErrorCode.INVALID_PARAMS,
                        "Mod tool '" + trimmedName + "' does not belong to modId '" + trimmedModId + "'"
                );
            }
            return entry;
        }

        if (trimmedModId != null) {
            String canonical = trimmedModId + ":" + trimmedName;
            RegisteredModTool entry = tools.get(canonical);
            if (entry == null) {
                throw new RpcException(
                        RpcErrorCode.METHOD_NOT_FOUND,
                        "Unknown dynamic mod tool: " + canonical,
                        toolNotFoundDetails(trimmedName, trimmedModId)
                );
            }
            return entry;
        }

        List<RegisteredModTool> matches = new ArrayList<>();
        for (RegisteredModTool entry : tools.values()) {
            if (entry.definition().toolName().equals(trimmedName)) {
                matches.add(entry);
            }
        }
        if (matches.isEmpty()) {
            throw new RpcException(
                    RpcErrorCode.METHOD_NOT_FOUND,
                    "Unknown dynamic mod tool: " + trimmedName,
                    toolNotFoundDetails(trimmedName, null)
            );
        }
        if (matches.size() > 1) {
            matches.sort(Comparator.comparing(e -> e.definition().fullName()));
            JsonArray matchArr = new JsonArray();
            for (RegisteredModTool match : matches) {
                matchArr.add(match.definition().fullName());
            }
            JsonObject details = new JsonObject();
            details.addProperty("name", trimmedName);
            details.add("matches", matchArr);
            throw new RpcException(
                    RpcErrorCode.INVALID_PARAMS,
                    "Ambiguous dynamic mod tool name '" + trimmedName + "'; specify '<modId>:<toolName>' or 'modId'",
                    details
            );
        }
        return matches.get(0);
    }

    public JsonObject listJson(String modIdFilter, String textFilter, boolean includeSchema) {
        String normalizedModId = (modIdFilter != null && !modIdFilter.isBlank()) ? modIdFilter.trim() : null;
        String normalizedFilter = (textFilter != null && !textFilter.isBlank())
                ? textFilter.trim().toLowerCase(Locale.ROOT)
                : null;

        List<RegisteredModTool> sorted = new ArrayList<>(tools.values());
        sorted.sort(Comparator.comparing(e -> e.definition().fullName()));

        JsonArray toolsArr = new JsonArray();
        for (RegisteredModTool entry : sorted) {
            ModToolDefinition def = entry.definition();
            if (normalizedModId != null && !def.modId().equals(normalizedModId)) {
                continue;
            }
            if (normalizedFilter != null && !matchesFilter(def, normalizedFilter)) {
                continue;
            }
            toolsArr.add(def.toJson(includeSchema));
        }

        List<String> modIds = getRegisteredModIds();
        JsonArray modIdsArr = new JsonArray();
        for (String id : modIds) {
            modIdsArr.add(id);
        }

        JsonObject res = new JsonObject();
        res.addProperty("count", toolsArr.size());
        res.addProperty("totalCount", sorted.size());
        res.add("modIds", modIdsArr);
        res.add("tools", toolsArr);
        return res;
    }

    /**
     * Registers {@code beacon/mod_tools/list} and {@code beacon/mod_tools/call} on the dispatcher.
     * {@code beacon/mod_tools/call} uses {@link ControlMode#READ_ONLY} at the outer dispatcher
     * layer so read-only mod tools remain available during {@code ABORTED}; per-tool
     * {@link ControlMode#MUTATING} enforcement occurs atomically inside {@link #call(RpcContext)}.
     */
    public void registerRpcMethods(RpcDispatcher dispatcher) {
        Objects.requireNonNull(dispatcher, "dispatcher");
        dispatcher.registerSync("beacon/mod_tools/list", ControlMode.READ_ONLY, this::handleList);
        dispatcher.register("beacon/mod_tools/call", ControlMode.READ_ONLY, this::call);
    }

    private JsonObject handleList(RpcContext ctx) {
        if (ctx.hasParam("name")) {
            String name = ctx.reqString("name");
            String modId = ctx.optString("modId", null);
            boolean includeSchema = ctx.optBoolean("includeSchema", true);
            return resolve(name, modId).definition().toJson(includeSchema);
        }
        String modIdFilter = ctx.optString("modId", null);
        String filter = ctx.optString("filter", null);
        boolean includeSchema = ctx.optBoolean("includeSchema", false);
        return listJson(modIdFilter, filter, includeSchema);
    }

    public CompletableFuture<JsonElement> call(RpcContext ctx) {
        String name = ctx.reqString("name");
        String modId = ctx.optString("modId", null);
        boolean readOnlyOnly = ctx.optBoolean("readOnlyOnly", false);
        JsonObject args = extractArgsObject(ctx);

        RegisteredModTool entry = resolve(name, modId);
        ModToolDefinition def = entry.definition();

        if (readOnlyOnly && def.mode() != ControlMode.READ_ONLY) {
            JsonObject details = new JsonObject();
            details.addProperty("reason", "READ_ONLY_VIOLATION");
            details.addProperty("tool", def.fullName());
            details.addProperty("modId", def.modId());
            details.addProperty("mode", def.mode().name());
            throw new RpcException(
                    RpcErrorCode.INVALID_PARAMS,
                    "Mod tool '" + def.fullName() + "' is MUTATING and cannot be called from a read-only context",
                    details
            );
        }

        validateTopLevelRequired(def, args);

        ControlGuard guard = null;
        if (def.mode() == ControlMode.MUTATING) {
            guard = ctx.safetyController().beginControl("beacon/mod_tools/call", def.fullName());
        }

        ControlGuard activeGuard = guard;
        AtomicBoolean guardClosed = new AtomicBoolean(false);
        Runnable closeGuardOnce = () -> {
            if (activeGuard != null && guardClosed.compareAndSet(false, true)) {
                activeGuard.close();
            }
        };

        try {
            ModToolContext toolCtx = new ModToolContext(ctx, def, args);
            CompletableFuture<JsonElement> rawFuture = entry.handler().handle(toolCtx);
            if (rawFuture == null) {
                rawFuture = CompletableFuture.completedFuture(JsonNull.INSTANCE);
            }
            return rawFuture
                    .orTimeout(ctx.timeoutMs(), TimeUnit.MILLISECONDS)
                    .handle((result, err) -> {
                        closeGuardOnce.run();
                        if (err != null) {
                            Throwable root = unwrap(err);
                            if (root instanceof RpcException rpcEx) {
                                throw attachModeIfMutating(rpcEx, def);
                            }
                            if (root instanceof RuntimeException re) {
                                throw re;
                            }
                            throw new CompletionException(root);
                        }
                        return (JsonElement) wrapResult(def, result);
                    });
        } catch (Throwable t) {
            closeGuardOnce.run();
            if (t instanceof RpcException rpcEx) {
                throw attachModeIfMutating(rpcEx, def);
            }
            if (t instanceof RuntimeException re) {
                throw re;
            }
            throw new RpcException(
                    RpcErrorCode.EXECUTION_ERROR,
                    t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName(),
                    t
            );
        }
    }

    private static JsonObject extractArgsObject(RpcContext ctx) {
        if (!ctx.hasParam("args")) {
            return new JsonObject();
        }
        JsonElement el = ctx.params().get("args");
        if (!el.isJsonObject()) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Parameter 'args' must be a JSON object");
        }
        return el.getAsJsonObject();
    }

    private static void validateTopLevelRequired(ModToolDefinition def, JsonObject args) {
        JsonObject schema = def.inputSchema();
        if (!schema.has("required") || !schema.get("required").isJsonArray()) {
            return;
        }
        for (JsonElement el : schema.getAsJsonArray("required")) {
            if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isString()) {
                continue;
            }
            String field = el.getAsString();
            if (!args.has(field) || args.get(field).isJsonNull()) {
                JsonObject details = new JsonObject();
                details.addProperty("tool", def.fullName());
                details.addProperty("missingArg", field);
                throw new RpcException(
                        RpcErrorCode.INVALID_PARAMS,
                        "Missing required argument '" + field + "' for mod tool '" + def.fullName() + "'",
                        details
                );
            }
        }
    }

    private static JsonObject wrapResult(ModToolDefinition def, JsonElement result) {
        JsonObject envelope = new JsonObject();
        envelope.addProperty("name", def.fullName());
        envelope.addProperty("modId", def.modId());
        envelope.addProperty("toolName", def.toolName());
        envelope.addProperty("mode", def.mode().name());
        envelope.add("result", result != null ? result : JsonNull.INSTANCE);
        return envelope;
    }

    private static RpcException attachModeIfMutating(RpcException rpcEx, ModToolDefinition def) {
        if (def.mode() != ControlMode.MUTATING) {
            return rpcEx;
        }
        JsonObject details = rpcEx.getDetails() != null ? rpcEx.getDetails().deepCopy() : new JsonObject();
        if (!details.has("mode")) {
            details.addProperty("mode", def.mode().name());
        }
        if (!details.has("tool")) {
            details.addProperty("tool", def.fullName());
        }
        if (!details.has("modId")) {
            details.addProperty("modId", def.modId());
        }
        return new RpcException(rpcEx.getCode(), rpcEx.getMessage(), details, rpcEx.getCause());
    }

    private static boolean matchesFilter(ModToolDefinition def, String lowerFilter) {
        return def.fullName().toLowerCase(Locale.ROOT).contains(lowerFilter)
                || def.toolName().toLowerCase(Locale.ROOT).contains(lowerFilter)
                || def.modId().toLowerCase(Locale.ROOT).contains(lowerFilter)
                || def.description().toLowerCase(Locale.ROOT).contains(lowerFilter);
    }

    private JsonObject toolNotFoundDetails(String name, String modId) {
        JsonObject details = new JsonObject();
        details.addProperty("name", name);
        if (modId != null) {
            details.addProperty("modId", modId);
        }
        details.addProperty("registeredCount", tools.size());
        JsonArray modIdsArr = new JsonArray();
        for (String id : getRegisteredModIds()) {
            modIdsArr.add(id);
        }
        details.add("modIds", modIdsArr);
        return details;
    }

    private static Throwable unwrap(Throwable t) {
        Throwable cur = t;
        while (cur.getCause() != null && (cur instanceof CompletionException || cur instanceof ExecutionException)) {
            cur = cur.getCause();
        }
        return cur;
    }
}
