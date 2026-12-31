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
import net.minecraft.network.protocol.Packet;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * R3 Netty packet capture ring buffer service hooked from {@code MixinConnection}.
 */
public final class PacketCaptureService {

    public static final int DEFAULT_CAPACITY = 2000;
    public static final int DEFAULT_LIMIT = 100;
    public static final int MAX_LIMIT = 1000;

    public enum Direction {
        INBOUND,
        OUTBOUND
    }

    public record CapturedPacket(
            long seq,
            long timestampMs,
            Direction direction,
            String packetClass,
            String summary
    ) {
        public JsonObject toJson() {
            JsonObject obj = new JsonObject();
            obj.addProperty("seq", seq);
            obj.addProperty("timestampMs", timestampMs);
            obj.addProperty("direction", direction.name());
            obj.addProperty("packetClass", packetClass);
            obj.addProperty("summary", summary);
            return obj;
        }
    }

    private static volatile PacketCaptureService instance = new PacketCaptureService(DEFAULT_CAPACITY);

    private final int capacity;
    private final Deque<CapturedPacket> buffer;
    private final Object lock = new Object();
    private final AtomicBoolean capturing = new AtomicBoolean(false);
    private final AtomicLong seqGenerator = new AtomicLong(0L);
    private final AtomicLong totalCaptured = new AtomicLong(0L);

    public PacketCaptureService() {
        this(DEFAULT_CAPACITY);
    }

    public PacketCaptureService(int capacity) {
        if (capacity < 1) {
            throw new IllegalArgumentException("capacity must be >= 1");
        }
        this.capacity = capacity;
        this.buffer = new ArrayDeque<>(Math.min(capacity, 256));
    }

    public static PacketCaptureService getInstance() {
        return instance;
    }

    public static void setInstance(PacketCaptureService service) {
        if (service != null) {
            instance = service;
        }
    }

    public static void recordPacket(Direction direction, Packet<?> packet) {
        PacketCaptureService current = instance;
        if (current == null || !current.isCapturing() || packet == null) {
            return;
        }
        String className = packet.getClass().getName();
        String summary;
        try {
            summary = summarizePacket(packet);
        } catch (Throwable t) {
            summary = packet.getClass().getSimpleName();
        }
        current.record(direction, className, summary);
    }

    private static String summarizePacket(Packet<?> packet) {
        String packetType = packet.type() != null && packet.type().id() != null
                ? packet.type().id().toString()
                : packet.getClass().getSimpleName();
        if (packet instanceof Record) {
            String raw = packet.toString();
            if (raw != null && raw.length() > 240) {
                raw = raw.substring(0, 237) + "...";
            }
            return packetType + " " + raw;
        }
        return packetType;
    }

    public void start() {
        capturing.set(true);
    }

    public void stop() {
        capturing.set(false);
    }

    public boolean isCapturing() {
        return capturing.get();
    }

    public int getCapacity() {
        return capacity;
    }

    public long getTotalCaptured() {
        return totalCaptured.get();
    }

    public long getLatestSeq() {
        return seqGenerator.get();
    }

    public CapturedPacket record(Direction direction, String packetClass, String summary) {
        if (direction == null || packetClass == null) {
            return null;
        }
        long now = System.currentTimeMillis();
        String safeSummary = summary != null ? summary : "";
        CapturedPacket entry;
        synchronized (lock) {
            long seq = seqGenerator.incrementAndGet();
            entry = new CapturedPacket(seq, now, direction, packetClass, safeSummary);
            if (buffer.size() >= capacity) {
                buffer.removeFirst();
            }
            buffer.addLast(entry);
        }
        totalCaptured.incrementAndGet();
        return entry;
    }

    public int clear() {
        synchronized (lock) {
            int removed = buffer.size();
            buffer.clear();
            return removed;
        }
    }

    public int getBufferSize() {
        synchronized (lock) {
            return buffer.size();
        }
    }

    public List<CapturedPacket> inspect(String directionFilter, String classFilter, int limit, long sinceSeq) {
        Direction dirFilter = parseDirectionFilter(directionFilter);
        String normalizedFilter = (classFilter != null && !classFilter.isBlank())
                ? classFilter.trim().toLowerCase(Locale.ROOT)
                : null;
        int effectiveLimit = Math.max(1, Math.min(limit, MAX_LIMIT));

        List<CapturedPacket> snapshot;
        synchronized (lock) {
            snapshot = new ArrayList<>(buffer);
        }

        List<CapturedPacket> matched = new ArrayList<>(Math.min(effectiveLimit, snapshot.size()));
        for (int i = snapshot.size() - 1; i >= 0 && matched.size() < effectiveLimit; i--) {
            CapturedPacket entry = snapshot.get(i);
            if (entry.seq() <= sinceSeq) {
                break;
            }
            if (dirFilter != null && entry.direction() != dirFilter) {
                continue;
            }
            if (normalizedFilter != null) {
                String clsLower = entry.packetClass().toLowerCase(Locale.ROOT);
                String sumLower = entry.summary().toLowerCase(Locale.ROOT);
                if (!clsLower.contains(normalizedFilter) && !sumLower.contains(normalizedFilter)) {
                    continue;
                }
            }
            matched.add(entry);
        }
        // Reverse into chronological order (oldest -> newest among matched window)
        java.util.Collections.reverse(matched);
        return matched;
    }

    public JsonObject handleRpc(RpcContext ctx) {
        String action = ctx.reqString("action").trim().toLowerCase(Locale.ROOT);
        switch (action) {
            case "start" -> {
                start();
                return buildStatus();
            }
            case "stop" -> {
                stop();
                return buildStatus();
            }
            case "status" -> {
                return buildStatus();
            }
            case "clear" -> {
                int cleared = clear();
                JsonObject res = buildStatus();
                res.addProperty("cleared", cleared);
                return res;
            }
            case "inspect" -> {
                String direction = ctx.optString("direction", "ALL");
                String filter = ctx.optString("filter", null);
                int limit = ctx.optInt("limit", DEFAULT_LIMIT);
                if (limit < 1) {
                    throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Parameter 'limit' must be >= 1");
                }
                long sinceSeq = ctx.optLong("sinceSeq", 0L);
                if (sinceSeq < 0L) {
                    throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Parameter 'sinceSeq' must be >= 0");
                }

                List<CapturedPacket> packets = inspect(direction, filter, limit, sinceSeq);
                JsonObject res = buildStatus();
                res.addProperty("count", packets.size());
                JsonArray arr = new JsonArray();
                for (CapturedPacket p : packets) {
                    arr.add(p.toJson());
                }
                res.add("packets", arr);
                return res;
            }
            default -> throw new RpcException(
                    RpcErrorCode.INVALID_PARAMS,
                    "Unknown packet capture action '" + action + "'; expected start, stop, status, inspect, or clear"
            );
        }
    }

    public JsonObject buildStatus() {
        JsonObject status = new JsonObject();
        status.addProperty("capturing", isCapturing());
        status.addProperty("bufferSize", getBufferSize());
        status.addProperty("capacity", capacity);
        status.addProperty("totalCaptured", getTotalCaptured());
        status.addProperty("latestSeq", getLatestSeq());
        return status;
    }

    private static Direction parseDirectionFilter(String direction) {
        if (direction == null || direction.isBlank() || "ALL".equalsIgnoreCase(direction.trim())) {
            return null;
        }
        String upper = direction.trim().toUpperCase(Locale.ROOT);
        if ("INBOUND".equals(upper)) {
            return Direction.INBOUND;
        }
        if ("OUTBOUND".equals(upper)) {
            return Direction.OUTBOUND;
        }
        throw new RpcException(
                RpcErrorCode.INVALID_PARAMS,
                "Invalid direction '" + direction + "'; expected ALL, INBOUND, or OUTBOUND"
        );
    }
}
