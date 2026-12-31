/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.service.ui;

import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.platform.Window;
import dev.akkariin.beacon.compat.BeaconCompat;
import dev.akkariin.beacon.control.BeaconRuntime;
import dev.akkariin.beacon.ipc.ClientThreadExecutor;
import dev.akkariin.beacon.ipc.RpcErrorCode;
import dev.akkariin.beacon.ipc.RpcException;
import dev.akkariin.beacon.mixin.render.MouseHandlerAccessor;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.gui.screens.Screen;
import org.jetbrains.annotations.Nullable;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * R2 frame-synchronized screenshot service ({@code beacon/screenshot} and optional image capture
 * for {@code beacon/screen/inspect}).
 *
 * <p>Requests are queued and drained at {@code GameRenderer#render()} {@code @At("TAIL")} so captures
 * always contain a complete rendered frame, and {@code includeOverlay=false} suppresses the R5
 * safety overlay for that frame only. Optional crop and downscale transforms are applied directly
 * on {@link NativeImage} before PNG encoding.</p>
 */
public final class ScreenshotService {

    private record CaptureRequest(
            CompletableFuture<JsonObject> future,
            ScreenshotOptions options,
            @Nullable ScreenService screenService
    ) {
    }

    private static final ConcurrentLinkedDeque<CaptureRequest> PENDING = new ConcurrentLinkedDeque<>();
    private static volatile boolean suppressedForCurrentFrame = false;

    public CompletableFuture<JsonObject> capture(
            ClientThreadExecutor executor,
            ScreenshotOptions options,
            long timeoutMs
    ) {
        return enqueueCapture(executor, options, null, timeoutMs);
    }

    public CompletableFuture<JsonObject> captureWithScreen(
            ClientThreadExecutor executor,
            ScreenService screenService,
            ScreenshotOptions options,
            long timeoutMs
    ) {
        return enqueueCapture(executor, options, screenService, timeoutMs);
    }

    private CompletableFuture<JsonObject> enqueueCapture(
            ClientThreadExecutor executor,
            ScreenshotOptions options,
            @Nullable ScreenService screenService,
            long timeoutMs
    ) {
        ScreenshotOptions effectiveOptions = options != null ? options : ScreenshotOptions.defaults();
        long effectiveTimeout = timeoutMs > 0 ? timeoutMs : 15000L;
        CompletableFuture<JsonObject> future = new CompletableFuture<>();
        CaptureRequest req = new CaptureRequest(future, effectiveOptions, screenService);
        PENDING.addLast(req);

        ScheduledFuture<?> timeoutTask = executor.scheduler().schedule(() -> {
            if (PENDING.remove(req) && !future.isDone()) {
                future.completeExceptionally(new RpcException(
                        RpcErrorCode.CLIENT_THREAD_TIMEOUT,
                        "Timed out waiting for rendered frame screenshot after " + effectiveTimeout + "ms"
                ));
            }
        }, effectiveTimeout, TimeUnit.MILLISECONDS);

        future.whenComplete((res, err) -> {
            timeoutTask.cancel(false);
            PENDING.remove(req);
        });

        return future;
    }

    /**
     * Called at {@code @At("HEAD")} of {@code Gui#extractRenderState} on the render thread.
     * Latches whether the R5 safety overlay should be suppressed for the current frame.
     */
    public static boolean consumeSuppressOverlayForFrame() {
        CaptureRequest head = PENDING.peekFirst();
        boolean suppress = head != null && !head.options().includeOverlay();
        suppressedForCurrentFrame = suppress;
        return suppress;
    }

    /**
     * Called at {@code @At("TAIL")} of {@code GameRenderer#render()} on the render thread.
     */
    public static void onFrameRendered(Minecraft client) {
        if (PENDING.isEmpty()) {
            suppressedForCurrentFrame = false;
            return;
        }

        boolean frameWasSuppressed = suppressedForCurrentFrame;
        suppressedForCurrentFrame = false;

        CaptureRequest head = PENDING.peekFirst();
        if (head == null) {
            return;
        }
        if (!head.options().includeOverlay() && !frameWasSuppressed) {
            // Request arrived mid-frame after Gui#extractRenderState already ran; wait for next clean frame.
            return;
        }

        CaptureRequest req = PENDING.pollFirst();
        if (req == null || req.future().isDone()) {
            return;
        }

        try {
            if (client == null) {
                req.future().completeExceptionally(new RpcException(
                        RpcErrorCode.EXECUTION_ERROR,
                        "Minecraft client is not available"
                ));
                return;
            }
            RenderTarget target = BeaconCompat.get().getMainRenderTarget(client);
            if (target == null) {
                req.future().completeExceptionally(new RpcException(
                        RpcErrorCode.EXECUTION_ERROR,
                        "Main RenderTarget is not available"
                ));
                return;
            }

            Window window = client.getWindow();
            int guiScaledWidth = window != null ? window.getGuiScaledWidth() : 0;
            int guiScaledHeight = window != null ? window.getGuiScaledHeight() : 0;
            int guiScale = window != null ? window.getGuiScale() : 1;
            Screen currentScreen = BeaconCompat.get().getScreen(client);
            String screenClass = currentScreen != null ? currentScreen.getClass().getName() : null;
            JsonObject viewportMeta = ViewportService.buildViewportSnapshot(client).toJson();
            boolean mouseGrabbed = client.mouseHandler instanceof MouseHandlerAccessor acc && acc.beacon$isMouseGrabbed();
            viewportMeta.addProperty("mouseGrabbed", mouseGrabbed);
            viewportMeta.addProperty("noHostMouseGrabActive", BeaconRuntime.shouldSuppressHostMouseGrab());
            viewportMeta.addProperty("runInBackgroundActive", BeaconRuntime.shouldRunInBackground());

            JsonObject screenSnapshot = req.screenService() != null
                    ? req.screenService().inspect(client)
                    : null;

            Screenshot.takeScreenshot(target, image -> handleCapturedImage(
                    req.future(),
                    image,
                    req.options(),
                    guiScaledWidth,
                    guiScaledHeight,
                    guiScale,
                    screenClass,
                    viewportMeta,
                    screenSnapshot
            ));
        } catch (RpcException re) {
            req.future().completeExceptionally(re);
        } catch (Throwable t) {
            req.future().completeExceptionally(new RpcException(
                    RpcErrorCode.EXECUTION_ERROR,
                    "Failed to capture framebuffer screenshot: " + t.getMessage(),
                    t
            ));
        }
    }

    private static void handleCapturedImage(
            CompletableFuture<JsonObject> future,
            NativeImage image,
            ScreenshotOptions options,
            int guiScaledWidth,
            int guiScaledHeight,
            int guiScale,
            String screenClass,
            JsonObject viewportMeta,
            @Nullable JsonObject screenSnapshot
    ) {
        if (image == null) {
            future.completeExceptionally(new RpcException(
                    RpcErrorCode.EXECUTION_ERROR,
                    "Screenshot.takeScreenshot returned null image"
            ));
            return;
        }
        Path tempFile = null;
        try (image) {
            ScreenshotOptions.ResolvedTransform transform = options.resolveTransform(
                    image.getWidth(),
                    image.getHeight(),
                    guiScaledWidth,
                    guiScaledHeight
            );
            tempFile = Files.createTempFile("beacon-screenshot-", ".png");
            if (transform.requiresPixelCopyOrResize()) {
                try (NativeImage processed = new NativeImage(
                        image.format(),
                        transform.outWidth(),
                        transform.outHeight(),
                        false
                )) {
                    if (transform.scaled()) {
                        image.resizeSubRectTo(
                                transform.cropX(),
                                transform.cropY(),
                                transform.cropWidth(),
                                transform.cropHeight(),
                                processed
                        );
                    } else {
                        image.copyRect(
                                processed,
                                transform.cropX(),
                                transform.cropY(),
                                0,
                                0,
                                transform.cropWidth(),
                                transform.cropHeight(),
                                false,
                                false
                        );
                    }
                    processed.writeToFile(tempFile);
                }
            } else {
                image.writeToFile(tempFile);
            }
            byte[] pngBytes = Files.readAllBytes(tempFile);
            String base64 = Base64.getEncoder().encodeToString(pngBytes);

            JsonObject screenshotResult = new JsonObject();
            screenshotResult.addProperty("imageBase64", base64);
            screenshotResult.addProperty("mimeType", "image/png");
            transform.applyMetadata(screenshotResult);
            screenshotResult.addProperty("guiScaledWidth", guiScaledWidth);
            screenshotResult.addProperty("guiScaledHeight", guiScaledHeight);
            screenshotResult.addProperty("guiScale", guiScale);
            if (screenClass != null) {
                screenshotResult.addProperty("screenClass", screenClass);
            } else {
                screenshotResult.add("screenClass", JsonNull.INSTANCE);
            }
            if (viewportMeta != null) {
                screenshotResult.add("viewport", viewportMeta);
            }
            if (screenSnapshot != null) {
                screenSnapshot.add("screenshot", screenshotResult);
                future.complete(screenSnapshot);
            } else {
                future.complete(screenshotResult);
            }
        } catch (RpcException re) {
            future.completeExceptionally(re);
        } catch (Throwable t) {
            future.completeExceptionally(new RpcException(
                    RpcErrorCode.EXECUTION_ERROR,
                    "Failed to encode screenshot PNG: " + t.getMessage(),
                    t
            ));
        } finally {
            if (tempFile != null) {
                try {
                    Files.deleteIfExists(tempFile);
                } catch (Throwable ignored) {
                }
            }
        }
    }
}
