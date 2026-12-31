/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.service.debug;

import com.google.gson.JsonObject;
import dev.akkariin.beacon.agent.BeaconAgent;
import dev.akkariin.beacon.config.BeaconConfig;
import dev.akkariin.beacon.ipc.ClientThreadExecutor;
import dev.akkariin.beacon.ipc.RpcDispatcher;
import dev.akkariin.beacon.ipc.RpcErrorCode;
import dev.akkariin.beacon.ipc.RpcRequest;
import dev.akkariin.beacon.ipc.RpcResponse;
import dev.akkariin.beacon.safety.SafetyController;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import java.lang.instrument.ClassDefinition;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Proxy;
import java.util.Base64;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class BytecodeServiceTest {

    public static class SampleTarget {
        public int value() {
            return 42;
        }
    }

    private SafetyController safetyController;
    private ClientThreadExecutor clientExecutor;
    private Object previousInstrumentation;

    @AfterEach
    void tearDown() {
        if (previousInstrumentation != null) {
            System.getProperties().put(BeaconAgent.INSTRUMENTATION_PROPERTY, previousInstrumentation);
            previousInstrumentation = null;
        } else {
            System.getProperties().remove(BeaconAgent.INSTRUMENTATION_PROPERTY);
        }
        BeaconAgent.clearCaches();
        if (safetyController != null) {
            safetyController.shutdown();
        }
        if (clientExecutor != null) {
            clientExecutor.shutdown();
        }
    }

    private RpcDispatcher createDispatcher() {
        safetyController = new SafetyController(BeaconConfig.createDefault());
        clientExecutor = ClientThreadExecutor.directForTest();
        RpcDispatcher dispatcher = new RpcDispatcher(safetyController);
        DebugRpcRegistrar.register(dispatcher);
        return dispatcher;
    }

    @Test
    void exportClassLoaderBytecodeAndDisassembly() {
        RpcDispatcher dispatcher = createDispatcher();

        JsonObject params = new JsonObject();
        params.addProperty("className", SampleTarget.class.getName());
        params.addProperty("format", "both");
        params.addProperty("source", "classloader");

        RpcResponse resp = dispatcher.dispatch(
                new RpcRequest("1", "beacon/bytecode/export", params, 5000),
                clientExecutor
        ).join();

        assertTrue(resp.ok());
        JsonObject res = resp.result().getAsJsonObject();
        assertEquals(SampleTarget.class.getName(), res.get("className").getAsString());
        assertEquals("classloader", res.get("source").getAsString());
        assertTrue(res.get("sizeBytes").getAsInt() > 16);
        assertEquals(64, res.get("sha256").getAsString().length());

        byte[] decoded = Base64.getDecoder().decode(res.get("base64").getAsString());
        assertEquals((byte) 0xCA, decoded[0]);
        assertEquals((byte) 0xFE, decoded[1]);
        assertEquals((byte) 0xBA, decoded[2]);
        assertEquals((byte) 0xBE, decoded[3]);

        String disasm = res.get("disassembly").getAsString();
        assertTrue(disasm.contains("SampleTarget"));
        assertTrue(disasm.contains("value()I"));
    }

    @Test
    void rejectsPathTraversalInClassName() {
        RpcDispatcher dispatcher = createDispatcher();

        JsonObject params = new JsonObject();
        params.addProperty("className", "../java.lang.String");
        RpcResponse resp = dispatcher.dispatch(
                new RpcRequest("2", "beacon/bytecode/export", params, 5000),
                clientExecutor
        ).join();

        assertFalse(resp.ok());
        assertEquals(RpcErrorCode.INVALID_PARAMS.name(), resp.error().code());
    }

    @Test
    void reportsBytecodeModifyUnavailableWithoutAgent() {
        previousInstrumentation = System.getProperties().remove(BeaconAgent.INSTRUMENTATION_PROPERTY);
        RpcDispatcher dispatcher = createDispatcher();

        JsonObject capParams = new JsonObject();
        capParams.addProperty("action", "capabilities");
        RpcResponse capResp = dispatcher.dispatch(
                new RpcRequest("c1", "beacon/bytecode/patch", capParams, 5000),
                clientExecutor
        ).join();
        assertTrue(capResp.ok());
        JsonObject cap = capResp.result().getAsJsonObject();
        assertFalse(cap.get("instrumentationAttached").getAsBoolean());
        assertFalse(cap.get("canRedefine").getAsBoolean());
        assertFalse(cap.get("canRetransform").getAsBoolean());
        assertTrue(cap.get("limits").getAsString().contains("-javaagent"));

        JsonObject redefParams = new JsonObject();
        redefParams.addProperty("action", "redefine");
        redefParams.addProperty("className", SampleTarget.class.getName());
        redefParams.addProperty("classBytesBase64", "AAAA");
        RpcResponse redefResp = dispatcher.dispatch(
                new RpcRequest("c2", "beacon/bytecode/patch", redefParams, 5000),
                clientExecutor
        ).join();
        assertFalse(redefResp.ok());
        assertEquals(RpcErrorCode.BYTECODE_MODIFY_UNAVAILABLE.name(), redefResp.error().code());
        assertFalse(redefResp.error().details().get("instrumentationAttached").getAsBoolean());
    }

    @Test
    void patchValidationAndRedefineRestoreWithBridgedInstrumentation() {
        previousInstrumentation = System.getProperties().get(BeaconAgent.INSTRUMENTATION_PROPERTY);

        byte[] origBytes = buildMinimalSampleTargetBytes(42);
        byte[] validBytes = buildMinimalSampleTargetBytes(99);
        AtomicReference<byte[]> currentBytes = new AtomicReference<>(origBytes);
        AtomicReference<java.lang.instrument.ClassFileTransformer> activeTransformer = new AtomicReference<>();

        Instrumentation fakeInst = (Instrumentation) Proxy.newProxyInstance(
                Instrumentation.class.getClassLoader(),
                new Class<?>[]{Instrumentation.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "isRedefineClassesSupported" -> true;
                    case "isRetransformClassesSupported" -> true;
                    case "isModifiableClass" -> true;
                    case "getAllLoadedClasses" -> new Class<?>[]{SampleTarget.class};
                    case "addTransformer" -> {
                        activeTransformer.set((java.lang.instrument.ClassFileTransformer) args[0]);
                        yield null;
                    }
                    case "removeTransformer" -> {
                        activeTransformer.compareAndSet((java.lang.instrument.ClassFileTransformer) args[0], null);
                        yield true;
                    }
                    case "retransformClasses" -> {
                        var transformer = activeTransformer.get();
                        if (transformer != null) {
                            transformer.transform(
                                    SampleTarget.class.getModule(),
                                    SampleTarget.class.getClassLoader(),
                                    SampleTarget.class.getName().replace('.', '/'),
                                    SampleTarget.class,
                                    null,
                                    currentBytes.get()
                            );
                        }
                        yield null;
                    }
                    case "redefineClasses" -> {
                        ClassDefinition[] defs = (ClassDefinition[]) args[0];
                        currentBytes.set(defs[0].getDefinitionClassFile());
                        yield null;
                    }
                    default -> null;
                }
        );
        System.getProperties().put(BeaconAgent.INSTRUMENTATION_PROPERTY, fakeInst);

        RpcDispatcher dispatcher = createDispatcher();

        // Invalid ASM bytes -> BYTECODE_PATCH_FAILED
        JsonObject badParams = new JsonObject();
        badParams.addProperty("action", "redefine");
        badParams.addProperty("className", SampleTarget.class.getName());
        badParams.addProperty("classBytesBase64", Base64.getEncoder().encodeToString(new byte[]{1, 2, 3, 4, 5}));
        RpcResponse badResp = dispatcher.dispatch(
                new RpcRequest("p1", "beacon/bytecode/patch", badParams, 5000),
                clientExecutor
        ).join();
        assertFalse(badResp.ok());
        assertEquals(RpcErrorCode.BYTECODE_PATCH_FAILED.name(), badResp.error().code());

        // Valid ASM bytes -> snapshots original and redefines
        JsonObject okParams = new JsonObject();
        okParams.addProperty("action", "redefine");
        okParams.addProperty("className", SampleTarget.class.getName());
        okParams.addProperty("classBytesBase64", Base64.getEncoder().encodeToString(validBytes));
        RpcResponse okResp = dispatcher.dispatch(
                new RpcRequest("p2", "beacon/bytecode/patch", okParams, 5000),
                clientExecutor
        ).join();
        assertTrue(okResp.ok());
        assertTrue(okResp.result().getAsJsonObject().get("patched").getAsBoolean());
        assertTrue(okResp.result().getAsJsonObject().get("originalSnapshotted").getAsBoolean());
        assertArrayEquals(validBytes, currentBytes.get());

        // Restore original bytes
        JsonObject restoreParams = new JsonObject();
        restoreParams.addProperty("action", "restore");
        restoreParams.addProperty("className", SampleTarget.class.getName());
        RpcResponse restoreResp = dispatcher.dispatch(
                new RpcRequest("p3", "beacon/bytecode/patch", restoreParams, 5000),
                clientExecutor
        ).join();
        assertTrue(restoreResp.ok());
        assertTrue(restoreResp.result().getAsJsonObject().get("restored").getAsBoolean());
        assertArrayEquals(origBytes, currentBytes.get());
    }

    private static byte[] buildMinimalSampleTargetBytes(int returnValue) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        cw.visit(
                Opcodes.V21,
                Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER,
                SampleTarget.class.getName().replace('.', '/'),
                null,
                "java/lang/Object",
                null
        );
        MethodVisitor init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        init.visitCode();
        init.visitVarInsn(Opcodes.ALOAD, 0);
        init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        init.visitInsn(Opcodes.RETURN);
        init.visitMaxs(1, 1);
        init.visitEnd();

        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "value", "()I", null, null);
        mv.visitCode();
        mv.visitIntInsn(Opcodes.BIPUSH, returnValue);
        mv.visitInsn(Opcodes.IRETURN);
        mv.visitMaxs(1, 1);
        mv.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }
}
