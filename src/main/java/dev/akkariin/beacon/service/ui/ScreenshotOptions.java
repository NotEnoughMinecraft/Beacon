/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.service.ui;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import dev.akkariin.beacon.ipc.RpcContext;
import dev.akkariin.beacon.ipc.RpcErrorCode;
import dev.akkariin.beacon.ipc.RpcException;

import java.util.Locale;
import java.util.Set;

/**
 * Validated screenshot capture, crop, and downscale options shared by
 * {@code beacon/screenshot} and {@code beacon/screen/inspect} ({@code includeScreenshot=true}).
 *
 * <p>When both crop and downscale options are specified, cropping is performed first in the
 * original framebuffer coordinate space (or mapped from GUI-scaled coordinates), and downscaling
 * is applied to the cropped region while preserving aspect ratio.</p>
 */
public record ScreenshotOptions(
        boolean includeOverlay,
        Double scale,
        Integer maxWidth,
        Integer maxHeight,
        CropRect crop
) {

    public static final int MAX_DIMENSION_WIDTH = 7680;
    public static final int MAX_DIMENSION_HEIGHT = 4320;
    private static final Set<String> ALLOWED_CROP_KEYS = Set.of("x", "y", "width", "height", "coordMode");

    public static ScreenshotOptions defaults() {
        return new ScreenshotOptions(false, null, null, null, null);
    }

    public static ScreenshotOptions ofOverlay(boolean includeOverlay) {
        return new ScreenshotOptions(includeOverlay, null, null, null, null);
    }

    public static boolean hasAnyImageParam(RpcContext ctx) {
        return ctx.hasParam("includeOverlay")
                || ctx.hasParam("scale")
                || ctx.hasParam("maxWidth")
                || ctx.hasParam("maxHeight")
                || ctx.hasParam("crop");
    }

    public static ScreenshotOptions fromContext(RpcContext ctx) {
        boolean includeOverlay = ctx.optBoolean("includeOverlay", false);

        Double scale = null;
        if (ctx.hasParam("scale")) {
            double s = ctx.reqDouble("scale");
            if (!Double.isFinite(s) || s <= 0.0 || s > 1.0) {
                throw new RpcException(
                        RpcErrorCode.INVALID_PARAMS,
                        "Parameter 'scale' must be a finite number in (0, 1]"
                );
            }
            scale = s;
        }

        Integer maxWidth = optStrictInt(ctx, "maxWidth", 1, MAX_DIMENSION_WIDTH);
        Integer maxHeight = optStrictInt(ctx, "maxHeight", 1, MAX_DIMENSION_HEIGHT);
        CropRect crop = optCrop(ctx);

        return new ScreenshotOptions(includeOverlay, scale, maxWidth, maxHeight, crop);
    }

    public ResolvedTransform resolveTransform(
            int origWidth,
            int origHeight,
            int guiScaledWidth,
            int guiScaledHeight
    ) {
        if (origWidth <= 0 || origHeight <= 0) {
            throw new RpcException(
                    RpcErrorCode.EXECUTION_ERROR,
                    "Invalid source screenshot dimensions: " + origWidth + "x" + origHeight
            );
        }

        int cropX = 0;
        int cropY = 0;
        int cropW = origWidth;
        int cropH = origHeight;
        boolean cropped = false;
        boolean clamped = false;

        if (crop != null) {
            double scaleX = 1.0;
            double scaleY = 1.0;
            if ("gui".equals(crop.coordMode())) {
                if (guiScaledWidth <= 0 || guiScaledHeight <= 0) {
                    throw new RpcException(
                            RpcErrorCode.EXECUTION_ERROR,
                            "GUI-scaled viewport dimensions are unavailable for crop coordMode='gui'"
                    );
                }
                scaleX = origWidth / (double) guiScaledWidth;
                scaleY = origHeight / (double) guiScaledHeight;
            }

            double rightEdge = crop.x() + crop.width();
            double bottomEdge = crop.y() + crop.height();
            if (!Double.isFinite(rightEdge) || !Double.isFinite(bottomEdge)) {
                throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Crop region overflows numeric range");
            }

            double rawX0 = crop.x() * scaleX;
            double rawY0 = crop.y() * scaleY;
            double rawX1 = rightEdge * scaleX;
            double rawY1 = bottomEdge * scaleY;
            if (!Double.isFinite(rawX0) || !Double.isFinite(rawY0)
                    || !Double.isFinite(rawX1) || !Double.isFinite(rawY1)) {
                throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Scaled crop region overflows numeric range");
            }

            double flooredX0 = Math.floor(rawX0);
            double flooredY0 = Math.floor(rawY0);
            double ceiledX1 = Math.ceil(rawX1);
            double ceiledY1 = Math.ceil(rawY1);

            if (flooredX0 >= origWidth || flooredY0 >= origHeight) {
                throw new RpcException(
                        RpcErrorCode.INVALID_PARAMS,
                        "Crop origin (" + crop.x() + ", " + crop.y() + ", coordMode=" + crop.coordMode()
                                + ") is outside image bounds (" + origWidth + "x" + origHeight + ")"
                );
            }

            int px0 = (int) Math.max(0.0, flooredX0);
            int py0 = (int) Math.max(0.0, flooredY0);
            int px1Unclamped = ceiledX1 > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) ceiledX1;
            int py1Unclamped = ceiledY1 > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) ceiledY1;
            int px1 = Math.min(px1Unclamped, origWidth);
            int py1 = Math.min(py1Unclamped, origHeight);

            if (px1 <= px0 || py1 <= py0) {
                throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Crop region produces an empty image");
            }

            cropped = true;
            clamped = (px1Unclamped > origWidth) || (py1Unclamped > origHeight);
            cropX = px0;
            cropY = py0;
            cropW = px1 - px0;
            cropH = py1 - py0;
        }

        double factor = 1.0;
        if (scale != null) {
            factor = Math.min(factor, scale);
        }
        if (maxWidth != null && cropW * factor > maxWidth) {
            factor = Math.min(factor, maxWidth / (double) cropW);
        }
        if (maxHeight != null && cropH * factor > maxHeight) {
            factor = Math.min(factor, maxHeight / (double) cropH);
        }

        int outW = Math.max(1, (int) Math.round(cropW * factor));
        int outH = Math.max(1, (int) Math.round(cropH * factor));

        if (maxWidth != null && outW > maxWidth) {
            outW = maxWidth;
            outH = Math.max(1, (int) Math.round(cropH * (outW / (double) cropW)));
        }
        if (maxHeight != null && outH > maxHeight) {
            outH = maxHeight;
            outW = Math.max(1, (int) Math.round(cropW * (outH / (double) cropH)));
        }
        if (maxWidth != null && outW > maxWidth) {
            outW = maxWidth;
        }
        if (maxHeight != null && outH > maxHeight) {
            outH = maxHeight;
        }

        boolean scaled = (outW != cropW) || (outH != cropH);
        double appliedScaleFactor = scaled ? Math.min(1.0, factor) : 1.0;

        return new ResolvedTransform(
                origWidth,
                origHeight,
                cropX,
                cropY,
                cropW,
                cropH,
                outW,
                outH,
                scaled,
                appliedScaleFactor,
                cropped,
                clamped,
                crop
        );
    }

    private static Integer optStrictInt(RpcContext ctx, String key, int min, int max) {
        if (!ctx.hasParam(key)) {
            return null;
        }
        JsonElement el = ctx.params().get(key);
        if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isNumber()) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Parameter '" + key + "' must be an integer");
        }
        double d = el.getAsDouble();
        if (!Double.isFinite(d) || d != Math.rint(d) || d < min || d > max) {
            throw new RpcException(
                    RpcErrorCode.INVALID_PARAMS,
                    "Parameter '" + key + "' must be an integer between " + min + " and " + max
            );
        }
        return (int) d;
    }

    private static CropRect optCrop(RpcContext ctx) {
        if (!ctx.hasParam("crop")) {
            return null;
        }
        JsonElement el = ctx.params().get("crop");
        if (!el.isJsonObject()) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Parameter 'crop' must be an object");
        }
        JsonObject obj = el.getAsJsonObject();
        for (String key : obj.keySet()) {
            if (!ALLOWED_CROP_KEYS.contains(key)) {
                throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Unknown property '" + key + "' in 'crop'");
            }
        }

        double x = reqCropNumber(obj, "x");
        double y = reqCropNumber(obj, "y");
        double width = reqCropNumber(obj, "width");
        double height = reqCropNumber(obj, "height");
        if (x < 0.0 || y < 0.0) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Crop 'x' and 'y' must be >= 0");
        }
        if (width <= 0.0 || height <= 0.0) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Crop 'width' and 'height' must be > 0");
        }
        if (!Double.isFinite(x + width) || !Double.isFinite(y + height)) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Crop region overflows numeric range");
        }

        String coordMode = "pixel";
        if (obj.has("coordMode") && !obj.get("coordMode").isJsonNull()) {
            JsonElement cmEl = obj.get("coordMode");
            if (!cmEl.isJsonPrimitive() || !cmEl.getAsJsonPrimitive().isString()) {
                throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Parameter 'crop.coordMode' must be a string");
            }
            coordMode = cmEl.getAsString().trim().toLowerCase(Locale.ROOT);
            if (!"pixel".equals(coordMode) && !"gui".equals(coordMode)) {
                throw new RpcException(
                        RpcErrorCode.INVALID_PARAMS,
                        "Parameter 'crop.coordMode' must be 'pixel' or 'gui'"
                );
            }
        }
        return new CropRect(x, y, width, height, coordMode);
    }

    private static double reqCropNumber(JsonObject obj, String key) {
        if (!obj.has(key) || obj.get(key).isJsonNull()) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Missing required parameter 'crop." + key + "'");
        }
        JsonElement el = obj.get(key);
        if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isNumber()) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Parameter 'crop." + key + "' must be a number");
        }
        double value = el.getAsDouble();
        if (!Double.isFinite(value)) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Parameter 'crop." + key + "' must be finite");
        }
        return value;
    }

    public record CropRect(double x, double y, double width, double height, String coordMode) {
    }

    public record ResolvedTransform(
            int originalWidth,
            int originalHeight,
            int cropX,
            int cropY,
            int cropWidth,
            int cropHeight,
            int outWidth,
            int outHeight,
            boolean scaled,
            double scaleFactor,
            boolean cropped,
            boolean clamped,
            CropRect requestedCrop
    ) {
        public boolean requiresPixelCopyOrResize() {
            return scaled || cropX != 0 || cropY != 0
                    || cropWidth != originalWidth || cropHeight != originalHeight;
        }

        public void applyMetadata(JsonObject target) {
            target.addProperty("width", outWidth);
            target.addProperty("height", outHeight);
            target.addProperty("originalWidth", originalWidth);
            target.addProperty("originalHeight", originalHeight);
            target.addProperty("scaled", scaled);
            target.addProperty("scaleFactor", scaleFactor);
            target.addProperty("cropped", cropped);
            if (cropped && requestedCrop != null) {
                JsonObject cropMeta = new JsonObject();
                cropMeta.addProperty("coordMode", requestedCrop.coordMode());
                cropMeta.addProperty("x", cropX);
                cropMeta.addProperty("y", cropY);
                cropMeta.addProperty("width", cropWidth);
                cropMeta.addProperty("height", cropHeight);
                cropMeta.addProperty("requestedX", requestedCrop.x());
                cropMeta.addProperty("requestedY", requestedCrop.y());
                cropMeta.addProperty("requestedWidth", requestedCrop.width());
                cropMeta.addProperty("requestedHeight", requestedCrop.height());
                cropMeta.addProperty("clamped", clamped);
                target.add("crop", cropMeta);
            }
        }
    }
}
