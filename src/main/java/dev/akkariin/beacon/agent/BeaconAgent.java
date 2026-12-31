/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.agent;

import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Java Agent entrypoint for Beacon.
 *
 * <p>Stores the {@link Instrumentation} instance in {@link System#getProperties()} under
 * {@link #INSTRUMENTATION_PROPERTY} so both the AppClassLoader (agent) and Fabric's
 * KnotClassLoader (mod) resolve the exact same {@link Instrumentation} instance cleanly.</p>
 */
public final class BeaconAgent {

    public static final String INSTRUMENTATION_PROPERTY = "beacon.agent.instrumentation";
    private static final int MAX_CACHED_CLASSES = 128;

    private static final Map<String, byte[]> ORIGINAL_CLASS_CACHE = Collections.synchronizedMap(
            new LinkedHashMap<>(32, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, byte[]> eldest) {
                    return size() > MAX_CACHED_CLASSES;
                }
            }
    );

    private static final Map<String, byte[]> LIVE_CLASS_CACHE = Collections.synchronizedMap(
            new LinkedHashMap<>(32, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, byte[]> eldest) {
                    return size() > MAX_CACHED_CLASSES;
                }
            }
    );

    private BeaconAgent() {
    }

    public static void premain(String agentArgs, Instrumentation inst) {
        publishInstrumentation(inst);
    }

    public static void agentmain(String agentArgs, Instrumentation inst) {
        publishInstrumentation(inst);
    }

    private static void publishInstrumentation(Instrumentation inst) {
        if (inst != null) {
            System.getProperties().put(INSTRUMENTATION_PROPERTY, inst);
        }
    }

    public static Instrumentation getInstrumentation() {
        Object value = System.getProperties().get(INSTRUMENTATION_PROPERTY);
        return value instanceof Instrumentation inst ? inst : null;
    }

    public static boolean isAttached() {
        return getInstrumentation() != null;
    }

    /**
     * Captures the live JVM classfile bytes (post-Mixin/post-redefine) for {@code targetClass}
     * via an on-demand {@link Instrumentation#retransformClasses(Class[])} pass.
     *
     * @return cloned bytecode, or {@code null} if Instrumentation is absent or retransform is unsupported/fails.
     */
    public static byte[] captureLiveClassBytes(Class<?> targetClass) {
        if (targetClass == null) {
            return null;
        }
        Instrumentation inst = getInstrumentation();
        if (inst == null || !inst.isRetransformClassesSupported() || !inst.isModifiableClass(targetClass)) {
            return null;
        }

        String internalTarget = targetClass.getName().replace('.', '/');
        AtomicReference<byte[]> captured = new AtomicReference<>();
        ClassFileTransformer transformer = new ClassFileTransformer() {
            @Override
            public byte[] transform(
                    Module module,
                    ClassLoader loader,
                    String className,
                    Class<?> classBeingRedefined,
                    ProtectionDomain protectionDomain,
                    byte[] classfileBuffer
            ) {
                if (classBeingRedefined == targetClass
                        || (className != null && className.equals(internalTarget) && loader == targetClass.getClassLoader())) {
                    if (classfileBuffer != null) {
                        captured.compareAndSet(null, classfileBuffer.clone());
                    }
                }
                return null;
            }
        };

        inst.addTransformer(transformer, true);
        try {
            inst.retransformClasses(targetClass);
        } catch (Throwable ignored) {
            return LIVE_CLASS_CACHE.get(targetClass.getName());
        } finally {
            inst.removeTransformer(transformer);
        }

        byte[] bytes = captured.get();
        if (bytes != null) {
            LIVE_CLASS_CACHE.put(targetClass.getName(), bytes.clone());
        }
        return bytes;
    }

    /**
     * Captures and retains the pre-patch class bytes for {@code targetClass} if not already snapshotted.
     */
    public static byte[] snapshotOriginalIfAbsent(Class<?> targetClass) {
        if (targetClass == null) {
            return null;
        }
        String name = targetClass.getName();
        byte[] existing = ORIGINAL_CLASS_CACHE.get(name);
        if (existing != null) {
            return existing.clone();
        }
        byte[] live = captureLiveClassBytes(targetClass);
        if (live != null) {
            ORIGINAL_CLASS_CACHE.putIfAbsent(name, live.clone());
            return live;
        }
        return null;
    }

    public static byte[] getOriginalClassBytes(String className) {
        if (className == null) {
            return null;
        }
        byte[] bytes = ORIGINAL_CLASS_CACHE.get(className);
        return bytes != null ? bytes.clone() : null;
    }

    public static byte[] getCachedLiveClassBytes(String className) {
        if (className == null) {
            return null;
        }
        byte[] bytes = LIVE_CLASS_CACHE.get(className);
        return bytes != null ? bytes.clone() : null;
    }

    public static void cacheLiveClassBytes(String className, byte[] bytes) {
        if (className != null && bytes != null) {
            LIVE_CLASS_CACHE.put(className, bytes.clone());
        }
    }

    public static void clearCaches() {
        ORIGINAL_CLASS_CACHE.clear();
        LIVE_CLASS_CACHE.clear();
    }
}
