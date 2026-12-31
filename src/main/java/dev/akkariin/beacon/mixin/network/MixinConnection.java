/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.mixin.network;

import dev.akkariin.beacon.service.debug.PacketCaptureService;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Hooks client-side Netty inbound/outbound packets into {@link PacketCaptureService}.
 */
@Mixin(Connection.class)
public abstract class MixinConnection {

    @Shadow
    @Final
    private PacketFlow receiving;

    @Inject(
            method = "channelRead0(Lio/netty/channel/ChannelHandlerContext;Lnet/minecraft/network/protocol/Packet;)V",
            at = @At("HEAD"),
            order = 500
    )
    private void beacon$onChannelRead0(ChannelHandlerContext ctx, Packet<?> packet, CallbackInfo ci) {
        if (this.receiving == PacketFlow.CLIENTBOUND) {
            PacketCaptureService.recordPacket(PacketCaptureService.Direction.INBOUND, packet);
        }
    }

    @Inject(
            method = "doSendPacket(Lnet/minecraft/network/protocol/Packet;Lio/netty/channel/ChannelFutureListener;Z)V",
            at = @At("HEAD"),
            order = 500
    )
    private void beacon$onDoSendPacket(
            Packet<?> packet,
            ChannelFutureListener listener,
            boolean flush,
            CallbackInfo ci
    ) {
        if (this.receiving == PacketFlow.CLIENTBOUND) {
            PacketCaptureService.recordPacket(PacketCaptureService.Direction.OUTBOUND, packet);
        }
    }
}
