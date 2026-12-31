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

import java.lang.management.ClassLoadingMXBean;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryUsage;
import java.lang.management.RuntimeMXBean;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * R3 JVM inspection service (summary, threads, GC) with sensitive system property redaction.
 */
public final class JvmInspectService {

    private static final List<String> SENSITIVE_KEY_TOKENS = List.of(
            "token", "secret", "password", "passwd", "key", "auth", "credential", "cookie", "session", "bearer"
    );

    public JsonObject handle(RpcContext ctx) {
        String action = ctx.reqString("action").trim().toLowerCase(Locale.ROOT);
        return switch (action) {
            case "summary" -> buildSummary();
            case "threads" -> buildThreads();
            case "gc" -> buildGc();
            default -> throw new RpcException(
                    RpcErrorCode.INVALID_PARAMS,
                    "Unknown jvm inspect action '" + action + "'; expected summary, threads, or gc"
            );
        };
    }

    public JsonObject buildSummary() {
        RuntimeMXBean runtime = ManagementFactory.getRuntimeMXBean();
        MemoryMXBean memory = ManagementFactory.getMemoryMXBean();
        ClassLoadingMXBean classLoading = ManagementFactory.getClassLoadingMXBean();
        ThreadMXBean threads = ManagementFactory.getThreadMXBean();

        JsonObject res = new JsonObject();
        res.addProperty("action", "summary");
        res.addProperty("pid", ProcessHandle.current().pid());
        res.addProperty("uptimeMs", runtime.getUptime());
        res.addProperty("vmName", runtime.getVmName());
        res.addProperty("vmVersion", runtime.getVmVersion());
        res.addProperty("javaVersion", System.getProperty("java.version"));
        res.addProperty("availableProcessors", Runtime.getRuntime().availableProcessors());

        JsonObject classesObj = new JsonObject();
        classesObj.addProperty("loaded", classLoading.getLoadedClassCount());
        classesObj.addProperty("totalLoaded", classLoading.getTotalLoadedClassCount());
        classesObj.addProperty("unloaded", classLoading.getUnloadedClassCount());
        res.add("classes", classesObj);

        JsonObject memObj = new JsonObject();
        memObj.add("heap", memoryUsageToJson(memory.getHeapMemoryUsage()));
        memObj.add("nonHeap", memoryUsageToJson(memory.getNonHeapMemoryUsage()));
        res.add("memory", memObj);

        JsonArray poolsArr = new JsonArray();
        for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
            JsonObject pObj = new JsonObject();
            pObj.addProperty("name", pool.getName());
            pObj.addProperty("type", pool.getType() != null ? pool.getType().name() : "UNKNOWN");
            MemoryUsage usage = pool.getUsage();
            if (usage != null) {
                pObj.add("usage", memoryUsageToJson(usage));
            }
            poolsArr.add(pObj);
        }
        res.add("memoryPools", poolsArr);

        res.addProperty("threadCount", threads.getThreadCount());
        res.addProperty("daemonThreadCount", threads.getDaemonThreadCount());
        res.addProperty("peakThreadCount", threads.getPeakThreadCount());

        JsonObject propsObj = new JsonObject();
        Map<String, String> sortedProps = new TreeMap<>();
        for (Map.Entry<String, String> e : runtime.getSystemProperties().entrySet()) {
            sortedProps.put(e.getKey(), redactIfSensitive(e.getKey(), e.getValue()));
        }
        for (Map.Entry<String, String> e : sortedProps.entrySet()) {
            propsObj.addProperty(e.getKey(), e.getValue());
        }
        res.add("systemProperties", propsObj);
        return res;
    }

    public JsonObject buildThreads() {
        ThreadMXBean bean = ManagementFactory.getThreadMXBean();
        ThreadInfo[] infos = bean.dumpAllThreads(false, false, 6);

        JsonObject res = new JsonObject();
        res.addProperty("action", "threads");
        res.addProperty("threadCount", bean.getThreadCount());
        res.addProperty("daemonThreadCount", bean.getDaemonThreadCount());

        JsonArray arr = new JsonArray();
        for (ThreadInfo info : infos) {
            if (info == null) {
                continue;
            }
            JsonObject tObj = new JsonObject();
            tObj.addProperty("id", info.getThreadId());
            tObj.addProperty("name", info.getThreadName());
            tObj.addProperty("state", info.getThreadState().name());
            tObj.addProperty("daemon", info.isDaemon());
            if (info.getLockName() != null) {
                tObj.addProperty("lockName", info.getLockName());
            }
            JsonArray stackArr = new JsonArray();
            StackTraceElement[] stack = info.getStackTrace();
            if (stack != null) {
                for (int i = 0; i < Math.min(stack.length, 6); i++) {
                    stackArr.add(stack[i].toString());
                }
            }
            tObj.add("stackTop", stackArr);
            arr.add(tObj);
        }
        res.add("threads", arr);
        return res;
    }

    public JsonObject buildGc() {
        JsonObject res = new JsonObject();
        res.addProperty("action", "gc");
        JsonArray collectors = new JsonArray();
        long totalCollections = 0;
        long totalTimeMs = 0;

        for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
            JsonObject gcObj = new JsonObject();
            gcObj.addProperty("name", gc.getName());
            long count = gc.getCollectionCount();
            long time = gc.getCollectionTime();
            gcObj.addProperty("collectionCount", count);
            gcObj.addProperty("collectionTimeMs", time);
            if (count > 0) {
                totalCollections += count;
            }
            if (time > 0) {
                totalTimeMs += time;
            }
            collectors.add(gcObj);
        }

        res.addProperty("totalCollections", totalCollections);
        res.addProperty("totalCollectionTimeMs", totalTimeMs);
        res.add("collectors", collectors);
        res.add("heap", memoryUsageToJson(ManagementFactory.getMemoryMXBean().getHeapMemoryUsage()));
        return res;
    }

    public static String redactIfSensitive(String key, String value) {
        if (key == null) {
            return value;
        }
        String lower = key.toLowerCase(Locale.ROOT);
        for (String token : SENSITIVE_KEY_TOKENS) {
            if (lower.contains(token)) {
                return "<REDACTED>";
            }
        }
        return value;
    }

    private static JsonObject memoryUsageToJson(MemoryUsage usage) {
        JsonObject obj = new JsonObject();
        obj.addProperty("initBytes", usage.getInit());
        obj.addProperty("usedBytes", usage.getUsed());
        obj.addProperty("committedBytes", usage.getCommitted());
        obj.addProperty("maxBytes", usage.getMax());
        return obj;
    }
}
