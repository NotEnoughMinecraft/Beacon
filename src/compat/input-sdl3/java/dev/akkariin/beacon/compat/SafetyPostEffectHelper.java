/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.compat;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.resource.CrossFrameResourcePool;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import dev.akkariin.beacon.BeaconMod;
import dev.akkariin.beacon.mixin.compat.PostPassAccessor;
import dev.akkariin.beacon.mixin.render.PostChainAccessor;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.LevelTargetBundle;
import net.minecraft.client.renderer.PostChain;
import net.minecraft.client.renderer.PostPass;
import net.minecraft.resources.Identifier;
import org.lwjgl.system.MemoryStack;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.Map;

/**
 * Updates the {@code BeaconOverlayConfig} uniform buffer and executes the Beacon post-processing
 * shader chain on Minecraft 26.3–26.4 (RenderPearl {@code GpuBuffer}).
 */
public final class SafetyPostEffectHelper {

    public static final Identifier POST_CHAIN_ID = Identifier.fromNamespaceAndPath("beacon", "ai_overlay");
    private static final String UNIFORM_BLOCK_NAME = "BeaconOverlayConfig";
    private static final int UBO_SIZE_BYTES = 48; // three vec4s

    private static PostPass patchedPass;
    private static GpuBuffer patchedBuffer;
    private static boolean loggedError = false;

    private SafetyPostEffectHelper() {
    }

    public static boolean apply(
            Minecraft client,
            CrossFrameResourcePool resourcePool,
            float timeSec,
            float intensity,
            float mode,
            float activityPulse,
            float cursorUvX,
            float cursorUvY,
            float cursorStyle,
            float clickRipple,
            float prevCursorUvX,
            float prevCursorUvY,
            float mouseHeld,
            float cursorScale
    ) {
        if (client == null || resourcePool == null || intensity <= 0.001f) {
            return false;
        }
        try {
            PostChain chain = client.getShaderManager().getPostChain(POST_CHAIN_ID, LevelTargetBundle.MAIN_TARGETS);
            if (chain == null) {
                return false;
            }
            RenderTarget mainTarget = BeaconCompat.get().getMainRenderTarget(client);
            if (mainTarget == null) {
                return false;
            }

            List<PostPass> passes = ((PostChainAccessor) chain).beacon$getPasses();
            if (passes == null || passes.isEmpty()) {
                return false;
            }
            PostPass firstPass = passes.get(0);
            Map<String, GpuBuffer> uniforms = ((PostPassAccessor) firstPass).beacon$getCustomUniforms();
            if (uniforms == null) {
                return false;
            }

            GpuBuffer targetBuf = uniforms.get(UNIFORM_BLOCK_NAME);
            if (firstPass != patchedPass || targetBuf != patchedBuffer || targetBuf == null) {
                GpuBuffer writable = RenderSystem.getDevice().createBuffer(
                        () -> "BeaconOverlayConfig UBO",
                        GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_COPY_DST,
                        UBO_SIZE_BYTES
                );
                GpuBuffer previous = uniforms.put(UNIFORM_BLOCK_NAME, writable);
                if (previous != null && previous != writable) {
                    try {
                        previous.close();
                    } catch (Throwable ignored) {
                    }
                }
                patchedPass = firstPass;
                patchedBuffer = writable;
                targetBuf = writable;
            }

            try (MemoryStack stack = MemoryStack.stackPush()) {
                ByteBuffer data = stack.malloc(UBO_SIZE_BYTES);
                // Params0
                data.putFloat(timeSec);
                data.putFloat(intensity);
                data.putFloat(mode);
                data.putFloat(activityPulse);
                // Params1
                data.putFloat(cursorUvX);
                data.putFloat(cursorUvY);
                data.putFloat(cursorStyle);
                data.putFloat(clickRipple);
                // Params2
                data.putFloat(prevCursorUvX);
                data.putFloat(prevCursorUvY);
                data.putFloat(mouseHeld);
                data.putFloat(cursorScale);
                data.flip();
                RenderSystem.getDevice().createCommandEncoder().writeToBuffer(targetBuf.slice(), data);
            }

            chain.process(mainTarget, resourcePool);
            loggedError = false;
            return true;
        } catch (Throwable t) {
            if (!loggedError) {
                loggedError = true;
                BeaconMod.LOGGER.warn("Failed to apply Beacon safety post-processing shader: {}", t.getMessage());
            }
            return false;
        }
    }
}
