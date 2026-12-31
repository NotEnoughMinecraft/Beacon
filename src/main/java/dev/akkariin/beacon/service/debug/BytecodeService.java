/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.service.debug;

import com.google.gson.JsonObject;
import dev.akkariin.beacon.agent.BeaconAgent;
import dev.akkariin.beacon.ipc.RpcContext;
import dev.akkariin.beacon.ipc.RpcErrorCode;
import dev.akkariin.beacon.ipc.RpcException;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.util.CheckClassAdapter;
import org.objectweb.asm.util.TraceClassVisitor;
import org.spongepowered.asm.service.MixinService;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.instrument.ClassDefinition;
import java.lang.instrument.Instrumentation;
import java.lang.instrument.UnmodifiableClassException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Locale;

/**
 * R3 Bytecode export & live Instrumentation patch/restore service.
 */
public final class BytecodeService {

    public static final String JVM_LIMITS_DESCRIPTION =
            "JVM requires -javaagent:<beacon.jar>; even with agent, redefineClasses forbids "
                    + "adding/removing fields, methods, or changing superclass/interfaces.";

    public JsonObject export(RpcContext ctx) {
        String className = validateClassName(ctx.reqString("className"));
        String format = ctx.optString("format", "asm_text").trim().toLowerCase(Locale.ROOT);
        if (!"asm_text".equals(format) && !"base64".equals(format) && !"both".equals(format)) {
            throw new RpcException(
                    RpcErrorCode.INVALID_PARAMS,
                    "Invalid format '" + format + "'; expected asm_text, base64, or both"
            );
        }
        String source = ctx.optString("source", "auto").trim().toLowerCase(Locale.ROOT);
        if (!"auto".equals(source) && !"live".equals(source) && !"mixin".equals(source) && !"classloader".equals(source)) {
            throw new RpcException(
                    RpcErrorCode.INVALID_PARAMS,
                    "Invalid source '" + source + "'; expected auto, live, mixin, or classloader"
            );
        }

        Class<?> loadedClass = findLoadedClass(className);
        byte[] bytes = null;
        String resolvedSource = null;

        switch (source) {
            case "live" -> {
                if (!BeaconAgent.isAttached()) {
                    throw new RpcException(
                            RpcErrorCode.BYTECODE_MODIFY_UNAVAILABLE,
                            "Live bytecode capture requires JVM Instrumentation (-javaagent:<beacon.jar>)",
                            buildCapabilitiesReport(BeaconAgent.getInstrumentation())
                    );
                }
                bytes = tryLoadLive(className, loadedClass);
                if (bytes == null) {
                    throw new RpcException(
                            RpcErrorCode.EXECUTION_ERROR,
                            "Unable to capture live bytecode for class: " + className
                    );
                }
                resolvedSource = "live";
            }
            case "mixin" -> {
                bytes = tryLoadFromMixin(className);
                if (bytes == null) {
                    throw new RpcException(
                            RpcErrorCode.EXECUTION_ERROR,
                            "Mixin bytecode provider could not load class: " + className
                    );
                }
                resolvedSource = "mixin";
            }
            case "classloader" -> {
                bytes = tryLoadFromClassLoader(className, loadedClass);
                if (bytes == null) {
                    throw new RpcException(
                            RpcErrorCode.INVALID_PARAMS,
                            "ClassLoader resource not found for class: " + className
                    );
                }
                resolvedSource = "classloader";
            }
            default -> {
                // "auto": (1) live Instrumentation, (2) MixinService, (3) ClassLoader .class resource
                bytes = tryLoadLive(className, loadedClass);
                if (bytes != null) {
                    resolvedSource = "live";
                } else {
                    bytes = tryLoadFromMixin(className);
                    if (bytes != null) {
                        resolvedSource = "mixin";
                    } else {
                        bytes = tryLoadFromClassLoader(className, loadedClass);
                        if (bytes != null) {
                            resolvedSource = "classloader";
                        }
                    }
                }
                if (bytes == null) {
                    throw new RpcException(
                            RpcErrorCode.INVALID_PARAMS,
                            "Unable to resolve bytecode for class: " + className
                    );
                }
            }
        }

        JsonObject res = new JsonObject();
        res.addProperty("className", className);
        res.addProperty("source", resolvedSource);
        res.addProperty("sizeBytes", bytes.length);
        res.addProperty("sha256", sha256Hex(bytes));
        res.addProperty("hasInstrumentation", BeaconAgent.isAttached());

        if ("asm_text".equals(format) || "both".equals(format)) {
            res.addProperty("disassembly", disassemble(bytes));
        }
        if ("base64".equals(format) || "both".equals(format)) {
            res.addProperty("base64", Base64.getEncoder().encodeToString(bytes));
        }
        return res;
    }

    public JsonObject patch(RpcContext ctx) {
        String action = ctx.reqString("action").trim().toLowerCase(Locale.ROOT);
        Instrumentation inst = BeaconAgent.getInstrumentation();

        if ("capabilities".equals(action)) {
            return buildCapabilitiesReport(inst);
        }

        if (!"redefine".equals(action) && !"restore".equals(action)) {
            throw new RpcException(
                    RpcErrorCode.INVALID_PARAMS,
                    "Unknown bytecode patch action '" + action + "'; expected capabilities, redefine, or restore"
            );
        }

        if (inst == null || !inst.isRedefineClassesSupported()) {
            throw new RpcException(
                    RpcErrorCode.BYTECODE_MODIFY_UNAVAILABLE,
                    "Live bytecode modification is unavailable: JVM Instrumentation agent is not attached or redefineClasses is unsupported.",
                    buildCapabilitiesReport(inst)
            );
        }

        String className = validateClassName(ctx.reqString("className"));
        Class<?> targetClass = findLoadedClass(className);
        if (targetClass == null) {
            throw new RpcException(
                    RpcErrorCode.BYTECODE_PATCH_FAILED,
                    "Target class is not loaded in the JVM: " + className
            );
        }
        if (!inst.isModifiableClass(targetClass)) {
            throw new RpcException(
                    RpcErrorCode.BYTECODE_PATCH_FAILED,
                    "JVM reports class is not modifiable: " + className
            );
        }

        if ("restore".equals(action)) {
            byte[] original = BeaconAgent.getOriginalClassBytes(className);
            if (original == null) {
                throw new RpcException(
                        RpcErrorCode.BYTECODE_PATCH_FAILED,
                        "No original bytecode snapshot available for class: " + className
                );
            }
            redefineClass(inst, targetClass, original);
            BeaconAgent.cacheLiveClassBytes(className, original);

            JsonObject res = new JsonObject();
            res.addProperty("restored", true);
            res.addProperty("action", "restore");
            res.addProperty("className", className);
            res.addProperty("sizeBytes", original.length);
            res.addProperty("sha256", sha256Hex(original));
            return res;
        }

        // "redefine"
        String b64 = ctx.reqString("classBytesBase64");
        byte[] newBytes;
        try {
            newBytes = Base64.getDecoder().decode(b64.trim());
        } catch (IllegalArgumentException e) {
            throw new RpcException(
                    RpcErrorCode.BYTECODE_PATCH_FAILED,
                    "Invalid base64 in classBytesBase64: " + e.getMessage(),
                    e
            );
        }

        validateClassBytes(className, newBytes);
        byte[] snapshot = BeaconAgent.snapshotOriginalIfAbsent(targetClass);
        redefineClass(inst, targetClass, newBytes);
        BeaconAgent.cacheLiveClassBytes(className, newBytes);

        JsonObject res = new JsonObject();
        res.addProperty("patched", true);
        res.addProperty("action", "redefine");
        res.addProperty("className", className);
        res.addProperty("sizeBytes", newBytes.length);
        res.addProperty("sha256", sha256Hex(newBytes));
        res.addProperty("originalSnapshotted", snapshot != null);
        return res;
    }

    public static JsonObject buildCapabilitiesReport(Instrumentation inst) {
        boolean attached = inst != null;
        boolean canRedefine = attached && inst.isRedefineClassesSupported();
        boolean canRetransform = attached && inst.isRetransformClassesSupported();
        JsonObject report = new JsonObject();
        report.addProperty("instrumentationAttached", attached);
        report.addProperty("canRedefine", canRedefine);
        report.addProperty("canRetransform", canRetransform);
        report.addProperty("limits", JVM_LIMITS_DESCRIPTION);
        return report;
    }

    public static String disassemble(byte[] classBytes) {
        ClassReader reader = new ClassReader(classBytes);
        StringWriter sw = new StringWriter();
        try (PrintWriter pw = new PrintWriter(sw)) {
            try {
                reader.accept(new TraceClassVisitor(pw), ClassReader.EXPAND_FRAMES);
            } catch (Throwable ignored) {
                sw.getBuffer().setLength(0);
                reader.accept(new TraceClassVisitor(pw), 0);
            }
        }
        return sw.toString();
    }

    private static void validateClassBytes(String expectedClassName, byte[] classBytes) {
        if (classBytes == null || classBytes.length < 16) {
            throw new RpcException(RpcErrorCode.BYTECODE_PATCH_FAILED, "Class bytecode is empty or truncated");
        }
        try {
            ClassReader reader = new ClassReader(classBytes);
            String internalExpected = expectedClassName.replace('.', '/');
            if (!internalExpected.equals(reader.getClassName())) {
                throw new RpcException(
                        RpcErrorCode.BYTECODE_PATCH_FAILED,
                        "Bytecode class name '" + reader.getClassName().replace('/', '.')
                                + "' does not match target '" + expectedClassName + "'"
                );
            }
            reader.accept(new CheckClassAdapter(new ClassWriter(0), false), 0);
        } catch (RpcException e) {
            throw e;
        } catch (Throwable t) {
            throw new RpcException(
                    RpcErrorCode.BYTECODE_PATCH_FAILED,
                    "ASM bytecode validation failed: " + t.getMessage(),
                    t
            );
        }
    }

    private static void redefineClass(Instrumentation inst, Class<?> targetClass, byte[] classBytes) {
        try {
            inst.redefineClasses(new ClassDefinition(targetClass, classBytes));
        } catch (VerifyError | UnmodifiableClassException | ClassNotFoundException
                 | UnsupportedOperationException | ClassFormatError e) {
            throw new RpcException(
                    RpcErrorCode.BYTECODE_PATCH_FAILED,
                    "redefineClasses failed (" + e.getClass().getSimpleName() + "): " + e.getMessage(),
                    e
            );
        } catch (Throwable t) {
            throw new RpcException(
                    RpcErrorCode.BYTECODE_PATCH_FAILED,
                    "redefineClasses failed (" + t.getClass().getSimpleName() + "): " + t.getMessage(),
                    t
            );
        }
    }

    private static byte[] tryLoadLive(String className, Class<?> loadedClass) {
        if (loadedClass != null) {
            byte[] captured = BeaconAgent.captureLiveClassBytes(loadedClass);
            if (captured != null) {
                return captured;
            }
        }
        return BeaconAgent.getCachedLiveClassBytes(className);
    }

    private static byte[] tryLoadFromMixin(String className) {
        try {
            var service = MixinService.getService();
            if (service == null || service.getBytecodeProvider() == null) {
                return null;
            }
            ClassNode node = service.getBytecodeProvider().getClassNode(className, true);
            if (node == null) {
                return null;
            }
            ClassWriter cw = new ClassWriter(0);
            node.accept(cw);
            return cw.toByteArray();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static byte[] tryLoadFromClassLoader(String className, Class<?> loadedClass) {
        String resource = className.replace('.', '/') + ".class";
        ClassLoader[] loaders = new ClassLoader[]{
                loadedClass != null ? loadedClass.getClassLoader() : null,
                BytecodeService.class.getClassLoader(),
                Thread.currentThread().getContextClassLoader(),
                ClassLoader.getSystemClassLoader()
        };
        for (ClassLoader cl : loaders) {
            if (cl == null) {
                continue;
            }
            try (InputStream in = cl.getResourceAsStream(resource)) {
                if (in != null) {
                    return in.readAllBytes();
                }
            } catch (IOException ignored) {
            }
        }
        try (InputStream in = ClassLoader.getSystemResourceAsStream(resource)) {
            if (in != null) {
                return in.readAllBytes();
            }
        } catch (IOException ignored) {
        }
        return null;
    }

    private static Class<?> findLoadedClass(String className) {
        ClassLoader[] loaders = new ClassLoader[]{
                BytecodeService.class.getClassLoader(),
                Thread.currentThread().getContextClassLoader(),
                ClassLoader.getSystemClassLoader()
        };
        for (ClassLoader cl : loaders) {
            if (cl == null) {
                continue;
            }
            try {
                return Class.forName(className, false, cl);
            } catch (Throwable ignored) {
            }
        }
        Instrumentation inst = BeaconAgent.getInstrumentation();
        if (inst != null) {
            for (Class<?> cls : inst.getAllLoadedClasses()) {
                if (className.equals(cls.getName())) {
                    return cls;
                }
            }
        }
        return null;
    }

    static String validateClassName(String className) {
        if (className == null || className.isBlank()) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Parameter 'className' must not be blank");
        }
        String trimmed = className.trim();
        if (trimmed.contains("..") || trimmed.contains("/") || trimmed.contains("\\") || trimmed.indexOf('\0') >= 0) {
            throw new RpcException(
                    RpcErrorCode.INVALID_PARAMS,
                    "Parameter 'className' contains illegal characters: " + trimmed
            );
        }
        return trimmed;
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }
}
