/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.mixin.network;

import dev.akkariin.beacon.compat.BeaconCompat;
import dev.akkariin.beacon.service.debug.ChatService;
import dev.akkariin.beacon.service.debug.CommandCompletionService;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.protocol.game.ClientboundCommandSuggestionsPacket;
import net.minecraft.network.protocol.game.ClientboundDisguisedChatPacket;
import net.minecraft.network.protocol.game.ClientboundPlayerChatPacket;
import net.minecraft.network.protocol.game.ClientboundSystemChatPacket;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Captures incoming system, player, and disguised chat packets for {@link ChatService}
 * and intercepts Beacon-owned command completion packets for {@link CommandCompletionService}.
 */
@Mixin(ClientPacketListener.class)
public abstract class MixinClientPacketListener {

    @Inject(method = "handleCommandSuggestions", at = @At("HEAD"), cancellable = true, order = 500)
    private void beacon$onHandleCommandSuggestions(ClientboundCommandSuggestionsPacket packet, CallbackInfo ci) {
        if (packet == null || !Minecraft.getInstance().isSameThread()) {
            return;
        }
        if (CommandCompletionService.completePendingStatic(packet.id(), packet.toSuggestions())) {
            ci.cancel();
        }
    }

    @Inject(method = "handleSystemChat", at = @At("HEAD"), order = 500)
    private void beacon$onHandleSystemChat(ClientboundSystemChatPacket packet, CallbackInfo ci) {
        if (packet == null || !Minecraft.getInstance().isSameThread()) {
            return;
        }
        String text = packet.content() != null ? packet.content().getString() : "";
        ChatService.recordIncomingStatic("system", null, text, packet.overlay());
    }

    @Inject(method = "handlePlayerChat", at = @At("HEAD"), order = 500)
    private void beacon$onHandlePlayerChat(ClientboundPlayerChatPacket packet, CallbackInfo ci) {
        if (packet == null || !Minecraft.getInstance().isSameThread()) {
            return;
        }
        String text = BeaconCompat.get().extractPlayerChatText(packet);
        String sender = packet.chatType() != null && packet.chatType().name() != null
                ? packet.chatType().name().getString()
                : (packet.sender() != null ? packet.sender().toString() : null);
        ChatService.recordIncomingStatic("player", sender, text, false);
    }

    @Inject(method = "handleDisguisedChat", at = @At("HEAD"), order = 500)
    private void beacon$onHandleDisguisedChat(ClientboundDisguisedChatPacket packet, CallbackInfo ci) {
        if (packet == null || !Minecraft.getInstance().isSameThread()) {
            return;
        }
        String text = packet.message() != null ? packet.message().getString() : "";
        String sender = packet.chatType() != null && packet.chatType().name() != null
                ? packet.chatType().name().getString()
                : null;
        ChatService.recordIncomingStatic("disguised", sender, text, false);
    }
}
