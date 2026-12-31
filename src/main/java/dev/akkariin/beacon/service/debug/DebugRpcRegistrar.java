/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.service.debug;

import com.google.gson.JsonElement;
import dev.akkariin.beacon.ipc.ControlMode;
import dev.akkariin.beacon.ipc.RpcDispatcher;

import java.util.Objects;

/**
 * Registers all R3 debug, logging, packet capture, bytecode, chat, Fabric event, and options RPC methods.
 */
public final class DebugRpcRegistrar {

    private final LogService logService;
    private final PacketCaptureService packetCaptureService;
    private final BytecodeService bytecodeService;
    private final ChatService chatService;
    private final CommandCompletionService commandCompletionService;
    private final FabricEventService fabricEventService;
    private final MixinAuditService mixinAuditService;
    private final JvmInspectService jvmInspectService;
    private final OptionsDebugService optionsDebugService;

    public DebugRpcRegistrar() {
        this(
                LogService.getInstance(),
                PacketCaptureService.getInstance(),
                new BytecodeService(),
                ChatService.getInstance(),
                CommandCompletionService.getInstance(),
                FabricEventService.getInstance(),
                new MixinAuditService(),
                new JvmInspectService(),
                new OptionsDebugService()
        );
    }

    public DebugRpcRegistrar(
            LogService logService,
            PacketCaptureService packetCaptureService,
            BytecodeService bytecodeService,
            ChatService chatService,
            FabricEventService fabricEventService,
            MixinAuditService mixinAuditService,
            JvmInspectService jvmInspectService,
            OptionsDebugService optionsDebugService
    ) {
        this(
                logService,
                packetCaptureService,
                bytecodeService,
                chatService,
                CommandCompletionService.getInstance(),
                fabricEventService,
                mixinAuditService,
                jvmInspectService,
                optionsDebugService
        );
    }

    public DebugRpcRegistrar(
            LogService logService,
            PacketCaptureService packetCaptureService,
            BytecodeService bytecodeService,
            ChatService chatService,
            CommandCompletionService commandCompletionService,
            FabricEventService fabricEventService,
            MixinAuditService mixinAuditService,
            JvmInspectService jvmInspectService,
            OptionsDebugService optionsDebugService
    ) {
        this.logService = Objects.requireNonNull(logService, "logService");
        this.packetCaptureService = Objects.requireNonNull(packetCaptureService, "packetCaptureService");
        this.bytecodeService = Objects.requireNonNull(bytecodeService, "bytecodeService");
        this.chatService = Objects.requireNonNull(chatService, "chatService");
        this.commandCompletionService = Objects.requireNonNull(commandCompletionService, "commandCompletionService");
        this.fabricEventService = Objects.requireNonNull(fabricEventService, "fabricEventService");
        this.mixinAuditService = Objects.requireNonNull(mixinAuditService, "mixinAuditService");
        this.jvmInspectService = Objects.requireNonNull(jvmInspectService, "jvmInspectService");
        this.optionsDebugService = Objects.requireNonNull(optionsDebugService, "optionsDebugService");
    }

    public static void register(RpcDispatcher dispatcher) {
        new DebugRpcRegistrar().registerAll(dispatcher);
    }

    public void registerAll(RpcDispatcher dispatcher) {
        Objects.requireNonNull(dispatcher, "dispatcher");

        dispatcher.registerSync("beacon/logs/read", ControlMode.READ_ONLY, logService::read);
        dispatcher.registerSync("beacon/logs/copy", ControlMode.READ_ONLY, logService::copy);
        dispatcher.registerSync("beacon/packets/capture", ControlMode.READ_ONLY, packetCaptureService::handleRpc);
        dispatcher.registerSync("beacon/bytecode/export", ControlMode.READ_ONLY, bytecodeService::export);
        dispatcher.registerSync("beacon/bytecode/patch", ControlMode.MUTATING, bytecodeService::patch);
        dispatcher.register("beacon/chat/send", ControlMode.MUTATING,
                ctx -> chatService.send(ctx).thenApply(o -> (JsonElement) o));
        dispatcher.registerSync("beacon/chat/read", ControlMode.READ_ONLY, chatService::read);
        dispatcher.register("beacon/commands/complete", ControlMode.READ_ONLY,
                ctx -> commandCompletionService.complete(ctx).thenApply(o -> (JsonElement) o));
        dispatcher.registerSync("beacon/events/fabric", ControlMode.READ_ONLY, fabricEventService::handleRpc);
        dispatcher.registerSync("beacon/debug/mixins", ControlMode.READ_ONLY, ctx -> mixinAuditService.audit());
        dispatcher.registerSync("beacon/debug/jvm", ControlMode.READ_ONLY, jvmInspectService::handle);
        dispatcher.register("beacon/debug/options/get", ControlMode.READ_ONLY,
                ctx -> optionsDebugService.getOptions(ctx).thenApply(o -> (JsonElement) o));
        dispatcher.register("beacon/debug/options/set", ControlMode.MUTATING,
                ctx -> optionsDebugService.setOptions(ctx).thenApply(o -> (JsonElement) o));
    }
}
