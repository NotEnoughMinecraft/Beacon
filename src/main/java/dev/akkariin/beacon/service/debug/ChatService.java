/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.service.debug;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.akkariin.beacon.ipc.RpcContext;
import dev.akkariin.beacon.ipc.RpcErrorCode;
import dev.akkariin.beacon.ipc.RpcException;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * R3 chat/command dispatch service with async feedback capture from {@code MixinClientPacketListener}.
 */
public final class ChatService {

    public static final int DEFAULT_CAPACITY = 500;
    public static final int DEFAULT_WAIT_MS = 200;
    public static final int MAX_WAIT_MS = 3000;

    public record ChatMessageEntry(
            long seq,
            long timestampMs,
            String source,
            String sender,
            String message,
            boolean overlay
    ) {
        public JsonObject toJson() {
            JsonObject obj = new JsonObject();
            obj.addProperty("seq", seq);
            obj.addProperty("timestampMs", timestampMs);
            obj.addProperty("source", source);
            if (sender != null) {
                obj.addProperty("sender", sender);
            }
            obj.addProperty("message", message);
            obj.addProperty("overlay", overlay);
            return obj;
        }
    }

    private static volatile ChatService instance = new ChatService(DEFAULT_CAPACITY);

    private final int capacity;
    private final Deque<ChatMessageEntry> buffer;
    private final Object lock = new Object();
    private final AtomicLong seqGenerator = new AtomicLong(0L);

    public ChatService() {
        this(DEFAULT_CAPACITY);
    }

    public ChatService(int capacity) {
        this.capacity = Math.max(16, capacity);
        this.buffer = new ArrayDeque<>(Math.min(this.capacity, 128));
    }

    public static ChatService getInstance() {
        return instance;
    }

    public static void setInstance(ChatService service) {
        if (service != null) {
            instance = service;
        }
    }

    public static void recordIncomingStatic(String source, String sender, String message, boolean overlay) {
        ChatService current = instance;
        if (current != null) {
            current.recordIncoming(source, sender, message, overlay);
        }
    }

    public ChatMessageEntry recordIncoming(String source, String sender, String message, boolean overlay) {
        if (message == null) {
            return null;
        }
        long now = System.currentTimeMillis();
        String safeSource = source != null ? source : "system";
        ChatMessageEntry entry;
        synchronized (lock) {
            long seq = seqGenerator.incrementAndGet();
            entry = new ChatMessageEntry(seq, now, safeSource, sender, message, overlay);
            if (buffer.size() >= capacity) {
                buffer.removeFirst();
            }
            buffer.addLast(entry);
        }
        return entry;
    }

    public long getLatestSeq() {
        return seqGenerator.get();
    }

    public List<ChatMessageEntry> getMessagesSince(long sinceSeq, int limit) {
        int effectiveLimit = Math.max(1, limit);
        List<ChatMessageEntry> result = new ArrayList<>();
        synchronized (lock) {
            for (ChatMessageEntry entry : buffer) {
                if (entry.seq() > sinceSeq) {
                    result.add(entry);
                    if (result.size() >= effectiveLimit) {
                        break;
                    }
                }
            }
        }
        return result;
    }

    public JsonObject read(RpcContext ctx) {
        long sinceSeq = Math.max(0L, ctx.optLong("sinceSeq", 0L));
        int limit = Math.clamp(ctx.optInt("limit", 50), 1, DEFAULT_CAPACITY);
        List<ChatMessageEntry> messages = getMessagesSince(sinceSeq, limit);
        JsonObject res = new JsonObject();
        res.addProperty("latestSeq", getLatestSeq());
        res.addProperty("returned", messages.size());
        JsonArray arr = new JsonArray();
        for (ChatMessageEntry entry : messages) {
            arr.add(entry.toJson());
        }
        res.add("messages", arr);
        return res;
    }

    public CompletableFuture<JsonObject> send(RpcContext ctx) {
        String message = ctx.reqString("message");
        int requestedWaitMs = ctx.optInt("waitForFeedbackMs", DEFAULT_WAIT_MS);
        if (requestedWaitMs < 0) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Parameter 'waitForFeedbackMs' must be >= 0");
        }
        int effectiveWaitMs = Math.min(requestedWaitMs, MAX_WAIT_MS);

        boolean isCommand = message.startsWith("/");
        if (isCommand && message.substring(1).isBlank()) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Command after '/' must not be blank");
        }

        long baselineSeq = getLatestSeq();

        return ctx.clientExecutor().supplyAsync(() -> {
            Minecraft client = Minecraft.getInstance();
            ClientPacketListener conn = client.getConnection();
            if (conn == null || client.player == null) {
                throw new RpcException(
                        RpcErrorCode.NOT_IN_WORLD,
                        "Cannot send chat or command when not connected to a world/server"
                );
            }
            if (isCommand) {
                conn.sendCommand(message.substring(1));
            } else {
                conn.sendChat(message);
            }
            return Boolean.TRUE;
        }, ctx.timeoutMs()).thenCompose(ignored -> {
            if (effectiveWaitMs == 0) {
                return CompletableFuture.completedFuture(buildSendResponse(message, isCommand, effectiveWaitMs, baselineSeq));
            }
            CompletableFuture<JsonObject> delayed = new CompletableFuture<>();
            ctx.clientExecutor().scheduler().schedule(() -> {
                try {
                    delayed.complete(buildSendResponse(message, isCommand, effectiveWaitMs, baselineSeq));
                } catch (Throwable t) {
                    delayed.completeExceptionally(t);
                }
            }, effectiveWaitMs, TimeUnit.MILLISECONDS);
            return delayed;
        });
    }

    private JsonObject buildSendResponse(String message, boolean isCommand, int waitMs, long baselineSeq) {
        List<ChatMessageEntry> feedback = getMessagesSince(baselineSeq, 100);
        JsonObject res = new JsonObject();
        res.addProperty("sent", true);
        res.addProperty("type", isCommand ? "command" : "chat");
        res.addProperty("message", message);
        res.addProperty("waitForFeedbackMs", waitMs);
        res.addProperty("feedbackCount", feedback.size());
        JsonArray feedbackArr = new JsonArray();
        for (ChatMessageEntry entry : feedback) {
            feedbackArr.add(entry.toJson());
        }
        res.add("feedback", feedbackArr);
        return res;
    }
}
