/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.mixin.network;

import io.netty.channel.ChannelFuture;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.Connection;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Accessor for aborting an active {@link ConnectScreen} cleanly (matching its Cancel button).
 */
@Mixin(ConnectScreen.class)
public interface ConnectScreenAccessor {

    @Accessor("aborted")
    void beacon$setAborted(boolean aborted);

    @Accessor("channelFuture")
    ChannelFuture beacon$getChannelFuture();

    @Accessor("channelFuture")
    void beacon$setChannelFuture(ChannelFuture channelFuture);

    @Accessor("connection")
    Connection beacon$getConnection();

    @Accessor("parent")
    Screen beacon$getParent();
}
