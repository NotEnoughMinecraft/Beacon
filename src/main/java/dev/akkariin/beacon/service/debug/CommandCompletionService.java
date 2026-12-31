/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.service.debug;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mojang.brigadier.ParseResults;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.context.CommandContextBuilder;
import com.mojang.brigadier.context.StringRange;
import com.mojang.brigadier.context.SuggestionContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.suggestion.Suggestion;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.tree.CommandNode;
import com.mojang.brigadier.tree.LiteralCommandNode;
import dev.akkariin.beacon.compat.BeaconCompat;
import dev.akkariin.beacon.ipc.RpcContext;
import dev.akkariin.beacon.ipc.RpcErrorCode;
import dev.akkariin.beacon.ipc.RpcException;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ServerboundCommandSuggestionPacket;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Read-only command completion service ({@code beacon/commands/complete}).
 *
 * <p>Supports local Brigadier tree completion (including Fabric client-side commands),
 * isolated {@code ASK_SERVER} interception without clobbering the player's open chat box,
 * and direct {@link ServerboundCommandSuggestionPacket} server queries.</p>
 */
public final class CommandCompletionService {

    public static final int MAX_INPUT_LENGTH = 32500;
    public static final int DEFAULT_LIMIT = 100;
    public static final int MAX_LIMIT = 500;
    public static final int DEFAULT_TIMEOUT_MS = 2000;
    public static final int MIN_TIMEOUT_MS = 100;
    public static final int MAX_TIMEOUT_MS = 10000;
    public static final int MAX_PENDING_REQUESTS = 64;

    private static final int REQUEST_ID_BASE = 0x4000_0000;
    private static final int REQUEST_ID_MASK = 0x3FFF_FFFF;
    private static final Suggestions EMPTY_SUGGESTIONS = new Suggestions(StringRange.at(0), List.of());
    private static final Set<String> VALID_SOURCES = Set.of("auto", "client", "server");
    private static final Pattern WHITESPACE_PATTERN = Pattern.compile("(\\s+)");

    private static volatile CommandCompletionService instance = new CommandCompletionService();

    private final AtomicInteger requestIdSeq = new AtomicInteger(0);
    private final ConcurrentHashMap<Integer, CompletableFuture<Suggestions>> pendingServerRequests = new ConcurrentHashMap<>();
    private final ThreadLocal<InterceptSession> activeIntercept = new ThreadLocal<>();

    public enum SourceMode {
        AUTO,
        CLIENT,
        SERVER;

        public String wireName() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    public record CompletionRequest(
            String input,
            int cursor,
            String queryInput,
            boolean hasSlash,
            SourceMode source,
            boolean includeUsage,
            boolean includeTooltips,
            int limit,
            int timeoutMs
    ) {
    }

    private enum InterceptKind {
        SUPPRESS_CLIENT_ONLY,
        ISOLATED_SERVER
    }

    private static final class InterceptSession {
        final InterceptKind kind;
        final Consumer<Packet<?>> packetSender;
        final List<Integer> requestIds = new ArrayList<>();
        boolean serverQueried;
        boolean serverQuerySkipped;

        InterceptSession(InterceptKind kind, Consumer<Packet<?>> packetSender) {
            this.kind = kind;
            this.packetSender = packetSender;
        }
    }

    public static CommandCompletionService getInstance() {
        return instance;
    }

    public static void setInstance(CommandCompletionService service) {
        if (service != null) {
            instance = service;
        }
    }

    public static boolean completePendingStatic(int id, Suggestions suggestions) {
        CommandCompletionService current = instance;
        return current != null && current.completePending(id, suggestions);
    }

    public static CompletableFuture<Suggestions> interceptCustomSuggestionStatic(CommandContext<?> context) {
        CommandCompletionService current = instance;
        return current != null ? current.interceptCustomSuggestion(context) : null;
    }

    public CompletableFuture<JsonObject> complete(RpcContext ctx) {
        CompletionRequest req = validateAndNormalizeRequest(ctx);

        if (req.hasSlash() && req.cursor() == 0 && req.source() != SourceMode.SERVER) {
            JsonObject empty = buildResultJson(
                    req,
                    new Suggestions(StringRange.at(0), List.of()),
                    List.of(),
                    null,
                    "client",
                    false,
                    false,
                    false
            );
            return CompletableFuture.completedFuture(empty);
        }

        if (req.source() == SourceMode.SERVER) {
            return completeDirectServerOnClient(ctx, req);
        }

        return completeLocalOnClient(ctx, req);
    }

    private CompletableFuture<JsonObject> completeDirectServerOnClient(RpcContext ctx, CompletionRequest req) {
        record DirectDispatch(int requestId, CompletableFuture<Suggestions> future) {
        }

        return ctx.clientExecutor().supplyAsync(() -> {
            ClientPacketListener conn = requireConnection();
            int id = allocateRequestId();
            CompletableFuture<Suggestions> future = registerPendingRequest(id);
            try {
                conn.send(new ServerboundCommandSuggestionPacket(id, req.queryInput()));
            } catch (Throwable t) {
                pendingServerRequests.remove(id, future);
                throw t;
            }
            return new DirectDispatch(id, future);
        }, ctx.timeoutMs()).thenCompose(dispatch ->
                awaitSuggestions(
                        dispatch.future(),
                        List.of(dispatch.requestId()),
                        req,
                        List.of(),
                        null,
                        "server",
                        true,
                        false
                )
        );
    }

    private CompletableFuture<JsonObject> completeLocalOnClient(RpcContext ctx, CompletionRequest req) {
        record LocalDispatch(
                BeaconCompat.CommandCompletionResult result,
                List<Integer> requestIds,
                boolean serverQueried,
                boolean serverQuerySkipped
        ) {
        }

        return ctx.clientExecutor().supplyAsync(() -> {
            ClientPacketListener conn = requireConnection();
            InterceptKind kind = req.source() == SourceMode.CLIENT
                    ? InterceptKind.SUPPRESS_CLIENT_ONLY
                    : InterceptKind.ISOLATED_SERVER;
            InterceptSession session = new InterceptSession(kind, conn::send);
            activeIntercept.set(session);
            BeaconCompat.CommandCompletionResult localResult;
            boolean handedOff = false;
            try {
                localResult = BeaconCompat.get().computeLocalCommandSuggestions(
                        conn,
                        req.queryInput(),
                        req.cursor(),
                        req.includeUsage()
                );
                handedOff = true;
            } finally {
                activeIntercept.remove();
                if (!handedOff) {
                    removePendingIds(session.requestIds);
                }
            }
            return new LocalDispatch(
                    localResult,
                    List.copyOf(session.requestIds),
                    session.serverQueried,
                    session.serverQuerySkipped
            );
        }, ctx.timeoutMs()).thenCompose(dispatch -> {
            String effectiveSource = dispatch.serverQueried() ? "client+server" : "client";
            CompletableFuture<Suggestions> future = dispatch.result().suggestionsFuture();
            if (future == null) {
                removePendingIds(dispatch.requestIds());
                future = Suggestions.empty();
            }
            return awaitSuggestions(
                    future,
                    dispatch.requestIds(),
                    req,
                    dispatch.result().usage(),
                    dispatch.result().parseError(),
                    effectiveSource,
                    dispatch.serverQueried(),
                    dispatch.serverQuerySkipped()
            );
        });
    }

    /**
     * Evaluates local completions against a caller-supplied Brigadier launcher using Beacon's
     * isolated {@code customSuggestion} interceptor. Exposed for pure unit tests.
     */
    CompletableFuture<JsonObject> completeLocalWithProvider(
            CompletionRequest req,
            Consumer<Packet<?>> packetSender,
            Function<CompletionRequest, BeaconCompat.CommandCompletionResult> localLauncher
    ) {
        InterceptKind kind = req.source() == SourceMode.CLIENT
                ? InterceptKind.SUPPRESS_CLIENT_ONLY
                : InterceptKind.ISOLATED_SERVER;
        InterceptSession session = new InterceptSession(kind, Objects.requireNonNull(packetSender, "packetSender"));
        activeIntercept.set(session);
        BeaconCompat.CommandCompletionResult localResult;
        boolean handedOff = false;
        try {
            localResult = localLauncher.apply(req);
            handedOff = true;
        } finally {
            activeIntercept.remove();
            if (!handedOff) {
                removePendingIds(session.requestIds);
            }
        }
        String effectiveSource = session.serverQueried ? "client+server" : "client";
        CompletableFuture<Suggestions> future = localResult.suggestionsFuture() != null
                ? localResult.suggestionsFuture()
                : Suggestions.empty();
        return awaitSuggestions(
                future,
                List.copyOf(session.requestIds),
                req,
                localResult.usage(),
                localResult.parseError(),
                effectiveSource,
                session.serverQueried,
                session.serverQuerySkipped
        );
    }

    /**
     * Sends a direct server suggestion query using Beacon's isolated request ID map.
     * Exposed for pure unit tests.
     */
    CompletableFuture<JsonObject> completeDirectServerWithSender(
            CompletionRequest req,
            Consumer<Packet<?>> packetSender
    ) {
        int id = allocateRequestId();
        CompletableFuture<Suggestions> future = registerPendingRequest(id);
        try {
            packetSender.accept(new ServerboundCommandSuggestionPacket(id, req.queryInput()));
        } catch (Throwable t) {
            pendingServerRequests.remove(id, future);
            throw t;
        }
        return awaitSuggestions(future, List.of(id), req, List.of(), null, "server", true, false);
    }

    private CompletableFuture<JsonObject> awaitSuggestions(
            CompletableFuture<Suggestions> future,
            List<Integer> requestIds,
            CompletionRequest req,
            List<String> usage,
            String parseError,
            String effectiveSource,
            boolean serverQueried,
            boolean serverQuerySkipped
    ) {
        return future
                .orTimeout(req.timeoutMs(), TimeUnit.MILLISECONDS)
                .handle((suggestions, err) -> {
                    removePendingIds(requestIds);
                    if (err != null) {
                        Throwable cause = unwrap(err);
                        if (cause instanceof TimeoutException) {
                            return buildResultJson(
                                    req,
                                    EMPTY_SUGGESTIONS,
                                    usage,
                                    parseError,
                                    effectiveSource,
                                    serverQueried,
                                    serverQuerySkipped,
                                    true
                            );
                        }
                        if (cause instanceof RpcException rpcEx) {
                            throw rpcEx;
                        }
                        throw new RpcException(
                                RpcErrorCode.EXECUTION_ERROR,
                                "Failed to compute command completions: " + (cause.getMessage() != null ? cause.getMessage() : cause.getClass().getSimpleName()),
                                cause
                        );
                    }
                    Suggestions safeSuggestions = suggestions != null ? suggestions : EMPTY_SUGGESTIONS;
                    return buildResultJson(
                            req,
                            safeSuggestions,
                            usage,
                            parseError,
                            effectiveSource,
                            serverQueried,
                            serverQuerySkipped,
                            false
                    );
                });
    }

    public boolean completePending(int id, Suggestions suggestions) {
        CompletableFuture<Suggestions> future = pendingServerRequests.remove(id);
        if (future == null) {
            return false;
        }
        future.complete(suggestions != null ? suggestions : EMPTY_SUGGESTIONS);
        return true;
    }

    public int pendingRequestCount() {
        return pendingServerRequests.size();
    }

    public CompletableFuture<Suggestions> interceptCustomSuggestion(CommandContext<?> context) {
        InterceptSession session = activeIntercept.get();
        if (session == null) {
            return null;
        }
        if (session.kind == InterceptKind.SUPPRESS_CLIENT_ONLY) {
            session.serverQuerySkipped = true;
            return Suggestions.empty();
        }
        int id = allocateRequestId();
        CompletableFuture<Suggestions> future = registerPendingRequest(id);
        String commandText = context != null && context.getInput() != null ? context.getInput() : "";
        try {
            session.packetSender.accept(new ServerboundCommandSuggestionPacket(id, commandText));
            session.requestIds.add(id);
            session.serverQueried = true;
            return future;
        } catch (Throwable t) {
            pendingServerRequests.remove(id, future);
            throw t;
        }
    }

    private int allocateRequestId() {
        return REQUEST_ID_BASE | (requestIdSeq.getAndIncrement() & REQUEST_ID_MASK);
    }

    private CompletableFuture<Suggestions> registerPendingRequest(int id) {
        if (pendingServerRequests.size() >= MAX_PENDING_REQUESTS) {
            throw new RpcException(
                    RpcErrorCode.EXECUTION_ERROR,
                    "Too many concurrent command completion requests (max " + MAX_PENDING_REQUESTS + ")"
            );
        }
        CompletableFuture<Suggestions> future = new CompletableFuture<>();
        pendingServerRequests.put(id, future);
        return future;
    }

    private void removePendingIds(List<Integer> requestIds) {
        if (requestIds == null || requestIds.isEmpty()) {
            return;
        }
        for (Integer id : requestIds) {
            CompletableFuture<Suggestions> pending = pendingServerRequests.remove(id);
            if (pending != null && !pending.isDone()) {
                pending.cancel(false);
            }
        }
    }

    private static ClientPacketListener requireConnection() {
        Minecraft client = Minecraft.getInstance();
        ClientPacketListener conn = client.getConnection();
        if (conn == null || client.player == null) {
            throw new RpcException(
                    RpcErrorCode.NOT_IN_WORLD,
                    "Cannot query command completions when not connected to a world/server"
            );
        }
        return conn;
    }

    public static CompletionRequest validateAndNormalizeRequest(RpcContext ctx) {
        if (!ctx.hasParam("input") || !ctx.params().get("input").isJsonPrimitive()
                || !ctx.params().get("input").getAsJsonPrimitive().isString()) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Missing required string parameter 'input'");
        }
        String input = ctx.params().get("input").getAsString();
        if (input.length() > MAX_INPUT_LENGTH) {
            throw new RpcException(
                    RpcErrorCode.INVALID_PARAMS,
                    "Parameter 'input' exceeds maximum length of " + MAX_INPUT_LENGTH
            );
        }

        int cursor = ctx.hasParam("cursor") ? ctx.reqInt("cursor") : input.length();
        if (cursor < 0 || cursor > input.length()) {
            throw new RpcException(
                    RpcErrorCode.INVALID_PARAMS,
                    "Parameter 'cursor' must be between 0 and input length (" + input.length() + "), got " + cursor
            );
        }

        String sourceRaw = ctx.optString("source", "auto").trim().toLowerCase(Locale.ROOT);
        if (!VALID_SOURCES.contains(sourceRaw)) {
            throw new RpcException(
                    RpcErrorCode.INVALID_PARAMS,
                    "Invalid 'source' value '" + sourceRaw + "'; expected one of [auto, client, server]"
            );
        }
        SourceMode source = switch (sourceRaw) {
            case "client" -> SourceMode.CLIENT;
            case "server" -> SourceMode.SERVER;
            default -> SourceMode.AUTO;
        };

        boolean includeUsage = ctx.optBoolean("includeUsage", true);
        boolean includeTooltips = ctx.optBoolean("includeTooltips", true);

        int limit = ctx.optInt("limit", DEFAULT_LIMIT);
        if (limit < 1 || limit > MAX_LIMIT) {
            throw new RpcException(
                    RpcErrorCode.INVALID_PARAMS,
                    "Parameter 'limit' must be between 1 and " + MAX_LIMIT + ", got " + limit
            );
        }

        int timeoutMs = ctx.optInt("timeoutMs", DEFAULT_TIMEOUT_MS);
        if (timeoutMs < MIN_TIMEOUT_MS || timeoutMs > MAX_TIMEOUT_MS) {
            throw new RpcException(
                    RpcErrorCode.INVALID_PARAMS,
                    "Parameter 'timeoutMs' must be between " + MIN_TIMEOUT_MS + " and " + MAX_TIMEOUT_MS + ", got " + timeoutMs
            );
        }

        boolean hasSlash = input.startsWith("/");
        String queryInput = input.substring(0, cursor);
        return new CompletionRequest(input, cursor, queryInput, hasSlash, source, includeUsage, includeTooltips, limit, timeoutMs);
    }

    public static <S> List<String> extractUsage(
            ParseResults<S> parseResults,
            int cursor,
            Function<CommandNode<S>, Map<CommandNode<S>, String>> smartUsageLookup
    ) {
        if (parseResults == null || smartUsageLookup == null) {
            return List.of();
        }
        try {
            CommandContextBuilder<S> context = parseResults.getContext();
            if (context == null) {
                return List.of();
            }
            SuggestionContext<S> suggestionContext = context.findSuggestionContext(cursor);
            if (suggestionContext == null || suggestionContext.parent == null) {
                return List.of();
            }
            Map<CommandNode<S>, String> smartUsage = smartUsageLookup.apply(suggestionContext.parent);
            if (smartUsage == null || smartUsage.isEmpty()) {
                return List.of();
            }
            List<String> usage = new ArrayList<>();
            for (Map.Entry<CommandNode<S>, String> entry : smartUsage.entrySet()) {
                if (!(entry.getKey() instanceof LiteralCommandNode<?>)) {
                    String text = entry.getValue();
                    if (text != null && !text.isBlank()) {
                        usage.add(text);
                    }
                }
            }
            return usage;
        } catch (RuntimeException ignored) {
            return List.of();
        }
    }

    public static <S> String extractParseError(ParseResults<S> parseResults) {
        if (parseResults == null || parseResults.getExceptions().isEmpty()) {
            return null;
        }
        CommandSyntaxException fallback = null;
        for (CommandSyntaxException ex : parseResults.getExceptions().values()) {
            if (ex == null) {
                continue;
            }
            if (ex.getType() != CommandSyntaxException.BUILT_IN_EXCEPTIONS.literalIncorrect()) {
                return ex.getMessage();
            }
            if (fallback == null) {
                fallback = ex;
            }
        }
        return fallback != null ? fallback.getMessage() : null;
    }

    public static List<Suggestion> sortSuggestions(String queryInput, int cursor, Suggestions raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        int safeCursor = Math.clamp(cursor, 0, queryInput.length());
        String prefix = queryInput.substring(0, safeCursor);
        int lastWordIdx = getLastWordIndex(prefix);
        if (lastWordIdx == 0 && prefix.startsWith("/")) {
            lastWordIdx = 1;
        }
        String lastWord = prefix.substring(lastWordIdx).toLowerCase(Locale.ROOT);
        if (lastWord.isEmpty()) {
            return List.copyOf(raw.getList());
        }
        String namespacedPrefix = "minecraft:" + lastWord;
        List<Suggestion> prioritized = new ArrayList<>();
        List<Suggestion> rest = new ArrayList<>();
        for (Suggestion suggestion : raw.getList()) {
            String lower = suggestion.getText().toLowerCase(Locale.ROOT);
            if (lower.startsWith(lastWord) || lower.startsWith(namespacedPrefix)) {
                prioritized.add(suggestion);
            } else {
                rest.add(suggestion);
            }
        }
        prioritized.addAll(rest);
        return prioritized;
    }

    public static String safeApplySuggestion(String input, Suggestion suggestion) {
        if (suggestion == null) {
            return input;
        }
        StringRange range = suggestion.getRange();
        if (range == null || range.getStart() < 0 || range.getEnd() < range.getStart() || range.getEnd() > input.length()) {
            return suggestion.getText();
        }
        return suggestion.apply(input);
    }

    static JsonObject buildResultJson(
            CompletionRequest req,
            Suggestions rawSuggestions,
            List<String> usage,
            String parseError,
            String effectiveSource,
            boolean serverQueried,
            boolean serverQuerySkipped,
            boolean timedOut
    ) {
        List<Suggestion> sorted = sortSuggestions(req.queryInput(), req.cursor(), rawSuggestions);
        int total = sorted.size();
        int returned = Math.min(total, req.limit());
        boolean truncated = total > returned;

        StringRange range = rawSuggestions != null ? rawSuggestions.getRange() : StringRange.at(req.cursor());

        JsonObject out = new JsonObject();
        out.addProperty("input", req.input());
        out.addProperty("cursor", req.cursor());
        out.addProperty("queryInput", req.queryInput());
        out.addProperty("source", req.source().wireName());
        out.addProperty("effectiveSource", effectiveSource);
        out.addProperty("serverQueried", serverQueried);
        out.addProperty("serverQuerySkipped", serverQuerySkipped);
        out.addProperty("timedOut", timedOut);

        JsonObject rangeObj = new JsonObject();
        rangeObj.addProperty("start", range.getStart());
        rangeObj.addProperty("end", range.getEnd());
        out.add("range", rangeObj);

        out.addProperty("total", total);
        out.addProperty("returned", returned);
        out.addProperty("truncated", truncated);

        JsonArray suggestionsArr = new JsonArray();
        for (int i = 0; i < returned; i++) {
            Suggestion suggestion = sorted.get(i);
            JsonObject entry = new JsonObject();
            entry.addProperty("text", suggestion.getText());
            entry.addProperty("apply", safeApplySuggestion(req.input(), suggestion));
            if (req.includeTooltips() && suggestion.getTooltip() != null) {
                entry.addProperty("tooltip", suggestion.getTooltip().getString());
            }
            suggestionsArr.add(entry);
        }
        out.add("suggestions", suggestionsArr);

        if (req.includeUsage()) {
            JsonArray usageArr = new JsonArray();
            if (usage != null) {
                for (String u : usage) {
                    usageArr.add(u);
                }
            }
            out.add("usage", usageArr);
            if (sorted.isEmpty() && !timedOut && parseError != null && !parseError.isBlank()) {
                out.addProperty("parseError", parseError);
            }
        }
        return out;
    }

    private static int getLastWordIndex(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        int last = 0;
        Matcher matcher = WHITESPACE_PATTERN.matcher(text);
        while (matcher.find()) {
            last = matcher.end();
        }
        return last;
    }

    private static Throwable unwrap(Throwable t) {
        Throwable cur = t;
        while (cur.getCause() != null && (cur instanceof java.util.concurrent.CompletionException
                || cur instanceof java.util.concurrent.ExecutionException)) {
            cur = cur.getCause();
        }
        return cur;
    }
}
