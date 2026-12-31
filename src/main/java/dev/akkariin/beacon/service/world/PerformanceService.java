/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.service.world;

import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import net.minecraft.client.Minecraft;
import net.minecraft.client.server.IntegratedServer;

import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.management.MemoryUsage;
import java.lang.management.ThreadMXBean;

/**
 * R1 service for client FPS, frame time, integrated server MSPT/TPS, and JVM memory/threads ({@code beacon/performance/get}).
 */
public final class PerformanceService {

    public JsonObject getPerformance(Minecraft client) {
        JsonObject result = new JsonObject();
        result.addProperty("fps", client.getFps());
        result.addProperty("frameTimeNs", client.getFrameTimeNs());
        result.addProperty("frameTimeMs", client.getFrameTimeNs() / 1_000_000.0);

        IntegratedServer server = client.hasSingleplayerServer() ? client.getSingleplayerServer() : null;
        if (server != null) {
            double mspt = server.getCurrentSmoothedTickTime();
            if (mspt <= 0.0) {
                mspt = server.getAverageTickTimeNanos() / 1_000_000.0;
            }
            double tps = mspt > 0.0 ? Math.min(20.0, 1000.0 / mspt) : 20.0;
            JsonObject serverObj = new JsonObject();
            serverObj.addProperty("mspt", mspt);
            serverObj.addProperty("tps", tps);
            serverObj.addProperty("paused", server.isPaused());
            result.add("integratedServer", serverObj);
        } else {
            result.add("integratedServer", JsonNull.INSTANCE);
        }

        MemoryMXBean memoryBean = ManagementFactory.getMemoryMXBean();
        MemoryUsage heap = memoryBean.getHeapMemoryUsage();
        MemoryUsage nonHeap = memoryBean.getNonHeapMemoryUsage();
        ThreadMXBean threadBean = ManagementFactory.getThreadMXBean();

        JsonObject jvm = new JsonObject();
        JsonObject heapObj = new JsonObject();
        heapObj.addProperty("usedBytes", heap.getUsed());
        heapObj.addProperty("committedBytes", heap.getCommitted());
        heapObj.addProperty("maxBytes", heap.getMax());
        jvm.add("heap", heapObj);

        JsonObject nonHeapObj = new JsonObject();
        nonHeapObj.addProperty("usedBytes", nonHeap.getUsed());
        nonHeapObj.addProperty("committedBytes", nonHeap.getCommitted());
        nonHeapObj.addProperty("maxBytes", nonHeap.getMax());
        jvm.add("nonHeap", nonHeapObj);

        jvm.addProperty("threadCount", threadBean.getThreadCount());
        jvm.addProperty("daemonThreadCount", threadBean.getDaemonThreadCount());
        result.add("jvm", jvm);

        return result;
    }
}
