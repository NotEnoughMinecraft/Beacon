/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.service.ui;

import com.google.gson.JsonObject;
import dev.akkariin.beacon.config.BeaconConfig;
import dev.akkariin.beacon.ipc.ClientThreadExecutor;
import dev.akkariin.beacon.ipc.RpcContext;
import dev.akkariin.beacon.ipc.RpcErrorCode;
import dev.akkariin.beacon.ipc.RpcException;
import dev.akkariin.beacon.ipc.RpcRequest;
import dev.akkariin.beacon.safety.SafetyController;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ScreenshotOptionsTest {

    private ClientThreadExecutor exec;
    private SafetyController safety;

    @BeforeEach
    void setUp() {
        exec = ClientThreadExecutor.directForTest();
        safety = new SafetyController(BeaconConfig.createDefault());
    }

    @AfterEach
    void tearDown() {
        safety.shutdown();
        exec.shutdown();
    }

    private RpcContext ctx(String method, JsonObject params) {
        return new RpcContext(new RpcRequest("1", method, params, 5000L), exec, safety);
    }

    @Test
    void defaultsProduceUnchangedTransform() {
        ScreenshotOptions opts = ScreenshotOptions.fromContext(ctx("beacon/screenshot", new JsonObject()));
        assertFalse(opts.includeOverlay());
        assertNull(opts.scale());
        assertNull(opts.maxWidth());
        assertNull(opts.maxHeight());
        assertNull(opts.crop());
        assertFalse(ScreenshotOptions.hasAnyImageParam(ctx("beacon/screen/inspect", new JsonObject())));

        ScreenshotOptions.ResolvedTransform tr = opts.resolveTransform(1280, 720, 640, 360);
        assertEquals(1280, tr.outWidth());
        assertEquals(720, tr.outHeight());
        assertEquals(1280, tr.originalWidth());
        assertEquals(720, tr.originalHeight());
        assertFalse(tr.scaled());
        assertFalse(tr.cropped());
        assertEquals(1.0, tr.scaleFactor(), 1e-9);
        assertFalse(tr.requiresPixelCopyOrResize());

        JsonObject meta = new JsonObject();
        tr.applyMetadata(meta);
        assertEquals(1280, meta.get("width").getAsInt());
        assertEquals(720, meta.get("height").getAsInt());
        assertEquals(1280, meta.get("originalWidth").getAsInt());
        assertEquals(720, meta.get("originalHeight").getAsInt());
        assertFalse(meta.get("scaled").getAsBoolean());
        assertFalse(meta.get("cropped").getAsBoolean());
        assertFalse(meta.has("crop"));
    }

    @Test
    void downscalesByScaleMaxWidthAndMaxHeightPreservingAspect() {
        JsonObject scaleParams = new JsonObject();
        scaleParams.addProperty("scale", 0.5);
        ScreenshotOptions.ResolvedTransform byScale = ScreenshotOptions.fromContext(ctx("beacon/screenshot", scaleParams))
                .resolveTransform(1280, 720, 640, 360);
        assertEquals(640, byScale.outWidth());
        assertEquals(360, byScale.outHeight());
        assertTrue(byScale.scaled());
        assertEquals(0.5, byScale.scaleFactor(), 1e-9);
        assertTrue(byScale.requiresPixelCopyOrResize());

        JsonObject maxParams = new JsonObject();
        maxParams.addProperty("maxWidth", 320);
        maxParams.addProperty("maxHeight", 200);
        ScreenshotOptions.ResolvedTransform byMax = ScreenshotOptions.fromContext(ctx("beacon/screenshot", maxParams))
                .resolveTransform(1280, 720, 640, 360);
        assertEquals(320, byMax.outWidth());
        assertEquals(180, byMax.outHeight());
        assertTrue(byMax.scaled());

        JsonObject heightBoundParams = new JsonObject();
        heightBoundParams.addProperty("maxWidth", 800);
        heightBoundParams.addProperty("maxHeight", 180);
        ScreenshotOptions.ResolvedTransform byHeight = ScreenshotOptions.fromContext(ctx("beacon/screenshot", heightBoundParams))
                .resolveTransform(1280, 720, 640, 360);
        assertEquals(320, byHeight.outWidth());
        assertEquals(180, byHeight.outHeight());

        // No upscaling when max dimensions exceed source image
        JsonObject largerParams = new JsonObject();
        largerParams.addProperty("maxWidth", 2560);
        largerParams.addProperty("maxHeight", 1440);
        ScreenshotOptions.ResolvedTransform noUpscale = ScreenshotOptions.fromContext(ctx("beacon/screenshot", largerParams))
                .resolveTransform(1280, 720, 640, 360);
        assertEquals(1280, noUpscale.outWidth());
        assertEquals(720, noUpscale.outHeight());
        assertFalse(noUpscale.scaled());
        assertFalse(noUpscale.requiresPixelCopyOrResize());
    }

    @Test
    void combinesScaleAndMaxDimensionsAndTallNarrowAspect() {
        JsonObject params = new JsonObject();
        params.addProperty("scale", 0.5);
        params.addProperty("maxWidth", 400);
        ScreenshotOptions.ResolvedTransform tr = ScreenshotOptions.fromContext(ctx("beacon/screenshot", params))
                .resolveTransform(1280, 720, 640, 360);
        assertEquals(400, tr.outWidth());
        assertEquals(225, tr.outHeight());
        assertTrue(tr.scaled());

        JsonObject tallParams = new JsonObject();
        tallParams.addProperty("maxHeight", 100);
        ScreenshotOptions.ResolvedTransform tall = ScreenshotOptions.fromContext(ctx("beacon/screenshot", tallParams))
                .resolveTransform(1, 1000, 1, 1000);
        assertEquals(1, tall.outWidth());
        assertEquals(100, tall.outHeight());
        assertTrue(tall.scaled());
        assertEquals(0.1, tall.scaleFactor(), 1e-6);
    }

    @Test
    void cropsInPixelAndGuiCoordsAndClampsRightBottomEdges() {
        // Pixel crop + downscale
        JsonObject pixelParams = new JsonObject();
        JsonObject pixelCrop = new JsonObject();
        pixelCrop.addProperty("x", 100);
        pixelCrop.addProperty("y", 50);
        pixelCrop.addProperty("width", 400);
        pixelCrop.addProperty("height", 200);
        pixelParams.add("crop", pixelCrop);
        pixelParams.addProperty("maxWidth", 200);

        ScreenshotOptions.ResolvedTransform pixelTr = ScreenshotOptions.fromContext(ctx("beacon/screenshot", pixelParams))
                .resolveTransform(1280, 720, 640, 360);
        assertTrue(pixelTr.cropped());
        assertFalse(pixelTr.clamped());
        assertEquals(100, pixelTr.cropX());
        assertEquals(50, pixelTr.cropY());
        assertEquals(400, pixelTr.cropWidth());
        assertEquals(200, pixelTr.cropHeight());
        assertEquals(200, pixelTr.outWidth());
        assertEquals(100, pixelTr.outHeight());
        assertTrue(pixelTr.scaled());

        JsonObject meta = new JsonObject();
        pixelTr.applyMetadata(meta);
        JsonObject cropMeta = meta.getAsJsonObject("crop");
        assertEquals("pixel", cropMeta.get("coordMode").getAsString());
        assertEquals(100, cropMeta.get("x").getAsInt());
        assertEquals(400, cropMeta.get("width").getAsInt());
        assertFalse(cropMeta.get("clamped").getAsBoolean());

        // GUI crop on 2x scale viewport with partial bottom-right overflow clamped
        JsonObject guiParams = new JsonObject();
        JsonObject guiCrop = new JsonObject();
        guiCrop.addProperty("x", 500);
        guiCrop.addProperty("y", 300);
        guiCrop.addProperty("width", 300);
        guiCrop.addProperty("height", 100);
        guiCrop.addProperty("coordMode", "gui");
        guiParams.add("crop", guiCrop);

        ScreenshotOptions.ResolvedTransform guiTr = ScreenshotOptions.fromContext(ctx("beacon/screen/inspect", guiParams))
                .resolveTransform(1280, 720, 640, 360);
        assertTrue(guiTr.cropped());
        assertTrue(guiTr.clamped());
        assertEquals(1000, guiTr.cropX());
        assertEquals(600, guiTr.cropY());
        assertEquals(280, guiTr.cropWidth());
        assertEquals(120, guiTr.cropHeight());
        assertEquals(280, guiTr.outWidth());
        assertEquals(120, guiTr.outHeight());
        assertFalse(guiTr.scaled());
        assertTrue(guiTr.requiresPixelCopyOrResize());
    }

    @Test
    void fullImageCropSkipsPixelCopyButReportsCroppedMetadata() {
        JsonObject params = new JsonObject();
        JsonObject crop = new JsonObject();
        crop.addProperty("x", 0);
        crop.addProperty("y", 0);
        crop.addProperty("width", 1280);
        crop.addProperty("height", 720);
        params.add("crop", crop);

        ScreenshotOptions.ResolvedTransform tr = ScreenshotOptions.fromContext(ctx("beacon/screenshot", params))
                .resolveTransform(1280, 720, 640, 360);
        assertTrue(tr.cropped());
        assertFalse(tr.scaled());
        assertFalse(tr.clamped());
        assertFalse(tr.requiresPixelCopyOrResize());
    }

    @Test
    void rejectsInvalidScaleDimensionsAndCropParameters() {
        for (double badScale : new double[]{0.0, -0.5, 1.01, Double.NaN, Double.POSITIVE_INFINITY}) {
            JsonObject p = new JsonObject();
            p.addProperty("scale", badScale);
            RpcException ex = assertThrows(RpcException.class,
                    () -> ScreenshotOptions.fromContext(ctx("beacon/screenshot", p)));
            assertEquals(RpcErrorCode.INVALID_PARAMS, ex.getCode());
        }

        JsonObject floatMaxW = new JsonObject();
        floatMaxW.addProperty("maxWidth", 320.5);
        assertEquals(RpcErrorCode.INVALID_PARAMS,
                assertThrows(RpcException.class, () -> ScreenshotOptions.fromContext(ctx("beacon/screenshot", floatMaxW))).getCode());

        JsonObject zeroMaxH = new JsonObject();
        zeroMaxH.addProperty("maxHeight", 0);
        assertEquals(RpcErrorCode.INVALID_PARAMS,
                assertThrows(RpcException.class, () -> ScreenshotOptions.fromContext(ctx("beacon/screenshot", zeroMaxH))).getCode());

        JsonObject badKeyCrop = new JsonObject();
        JsonObject cropObj = new JsonObject();
        cropObj.addProperty("x", 0);
        cropObj.addProperty("y", 0);
        cropObj.addProperty("width", 10);
        cropObj.addProperty("height", 10);
        cropObj.addProperty("extra", 1);
        badKeyCrop.add("crop", cropObj);
        assertEquals(RpcErrorCode.INVALID_PARAMS,
                assertThrows(RpcException.class, () -> ScreenshotOptions.fromContext(ctx("beacon/screenshot", badKeyCrop))).getCode());

        JsonObject missingHeight = new JsonObject();
        JsonObject cropNoH = new JsonObject();
        cropNoH.addProperty("x", 0);
        cropNoH.addProperty("y", 0);
        cropNoH.addProperty("width", 10);
        missingHeight.add("crop", cropNoH);
        assertEquals(RpcErrorCode.INVALID_PARAMS,
                assertThrows(RpcException.class, () -> ScreenshotOptions.fromContext(ctx("beacon/screenshot", missingHeight))).getCode());

        JsonObject negX = new JsonObject();
        JsonObject cropNegX = new JsonObject();
        cropNegX.addProperty("x", -1);
        cropNegX.addProperty("y", 0);
        cropNegX.addProperty("width", 10);
        cropNegX.addProperty("height", 10);
        negX.add("crop", cropNegX);
        assertEquals(RpcErrorCode.INVALID_PARAMS,
                assertThrows(RpcException.class, () -> ScreenshotOptions.fromContext(ctx("beacon/screenshot", negX))).getCode());

        JsonObject zeroW = new JsonObject();
        JsonObject cropZeroW = new JsonObject();
        cropZeroW.addProperty("x", 0);
        cropZeroW.addProperty("y", 0);
        cropZeroW.addProperty("width", 0);
        cropZeroW.addProperty("height", 10);
        zeroW.add("crop", cropZeroW);
        assertEquals(RpcErrorCode.INVALID_PARAMS,
                assertThrows(RpcException.class, () -> ScreenshotOptions.fromContext(ctx("beacon/screenshot", zeroW))).getCode());

        JsonObject badMode = new JsonObject();
        JsonObject cropBadMode = new JsonObject();
        cropBadMode.addProperty("x", 0);
        cropBadMode.addProperty("y", 0);
        cropBadMode.addProperty("width", 10);
        cropBadMode.addProperty("height", 10);
        cropBadMode.addProperty("coordMode", "window");
        badMode.add("crop", cropBadMode);
        assertEquals(RpcErrorCode.INVALID_PARAMS,
                assertThrows(RpcException.class, () -> ScreenshotOptions.fromContext(ctx("beacon/screenshot", badMode))).getCode());

        // Origin outside image bounds
        JsonObject outOfBounds = new JsonObject();
        JsonObject oobCrop = new JsonObject();
        oobCrop.addProperty("x", 1280);
        oobCrop.addProperty("y", 0);
        oobCrop.addProperty("width", 100);
        oobCrop.addProperty("height", 100);
        outOfBounds.add("crop", oobCrop);
        ScreenshotOptions oobOpts = ScreenshotOptions.fromContext(ctx("beacon/screenshot", outOfBounds));
        assertEquals(RpcErrorCode.INVALID_PARAMS,
                assertThrows(RpcException.class, () -> oobOpts.resolveTransform(1280, 720, 640, 360)).getCode());

        assertTrue(ScreenshotOptions.hasAnyImageParam(ctx("beacon/screen/inspect", badScaleParam())));
    }

    private static JsonObject badScaleParam() {
        JsonObject p = new JsonObject();
        p.addProperty("scale", 0.5);
        return p;
    }
}
