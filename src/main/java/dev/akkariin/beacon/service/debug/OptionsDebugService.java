package dev.akkariin.beacon.service.debug;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import dev.akkariin.beacon.ipc.RpcContext;
import dev.akkariin.beacon.ipc.RpcErrorCode;
import dev.akkariin.beacon.ipc.RpcException;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Options;

import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * R3 safe Minecraft options inspection & testing control service.
 *
 * <p>Supports {@code pauseOnLostFocus}, {@code fov}, {@code renderDistance}, {@code guiScale},
 * {@code gamma}, {@code maxFps}, and {@code hideGui}.</p>
 */
public final class OptionsDebugService {

    public CompletableFuture<JsonObject> getOptions(RpcContext ctx) {
        return ctx.clientExecutor().supplyAsync(() -> {
            Minecraft client = Minecraft.getInstance();
            return readSnapshot(client);
        }, ctx.timeoutMs());
    }

    public CompletableFuture<JsonObject> setOptions(RpcContext ctx) {
        JsonElement rawOptions = ctx.params().get("options");
        if (rawOptions == null || !rawOptions.isJsonObject()) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Parameter 'options' object is required");
        }
        JsonObject requested = rawOptions.getAsJsonObject();
        if (requested.isEmpty()) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Parameter 'options' must not be empty");
        }

        // Validate keys & types up front before mutating on client thread
        for (Map.Entry<String, JsonElement> entry : requested.entrySet()) {
            validateOptionValue(entry.getKey(), entry.getValue());
        }

        return ctx.clientExecutor().supplyAsync(() -> {
            Minecraft client = Minecraft.getInstance();
            Options opts = client.options;
            if (opts == null) {
                throw new RpcException(RpcErrorCode.EXECUTION_ERROR, "Minecraft Options is not initialized");
            }

            for (Map.Entry<String, JsonElement> entry : requested.entrySet()) {
                String key = entry.getKey();
                JsonElement val = entry.getValue();
                switch (key) {
                    case "pauseOnLostFocus" -> opts.pauseOnLostFocus = val.getAsBoolean();
                    case "fov" -> opts.fov().set(val.getAsInt());
                    case "renderDistance" -> opts.renderDistance().set(val.getAsInt());
                    case "guiScale" -> opts.guiScale().set(val.getAsInt());
                    case "gamma" -> opts.gamma().set(val.getAsDouble());
                    case "maxFps" -> opts.framerateLimit().set(val.getAsInt());
                    case "hideGui" -> {
                        boolean target = val.getAsBoolean();
                        if (client.gui != null && client.gui.hud != null && client.gui.hud.isHidden() != target) {
                            client.gui.hud.toggle();
                        }
                    }
                    default -> throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Unsupported option: " + key);
                }
            }
            opts.save();
            return readSnapshot(client);
        }, ctx.timeoutMs());
    }

    private static JsonObject readSnapshot(Minecraft client) {
        Options opts = client.options;
        if (opts == null) {
            throw new RpcException(RpcErrorCode.EXECUTION_ERROR, "Minecraft Options is not initialized");
        }
        JsonObject res = new JsonObject();
        res.addProperty("pauseOnLostFocus", opts.pauseOnLostFocus);
        res.addProperty("fov", opts.fov().get());
        res.addProperty("renderDistance", opts.renderDistance().get());
        res.addProperty("guiScale", opts.guiScale().get());
        res.addProperty("gamma", opts.gamma().get());
        res.addProperty("maxFps", opts.framerateLimit().get());
        boolean hideGui = client.gui != null && client.gui.hud != null && client.gui.hud.isHidden();
        res.addProperty("hideGui", hideGui);
        return res;
    }

    private static void validateOptionValue(String key, JsonElement val) {
        if (val == null || !val.isJsonPrimitive()) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Option '" + key + "' must be a primitive value");
        }
        switch (key) {
            case "pauseOnLostFocus", "hideGui" -> {
                if (!val.getAsJsonPrimitive().isBoolean()) {
                    throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Option '" + key + "' must be a boolean");
                }
            }
            case "fov", "renderDistance", "guiScale", "maxFps" -> {
                if (!val.getAsJsonPrimitive().isNumber()) {
                    throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Option '" + key + "' must be an integer");
                }
                int v = val.getAsInt();
                if ("fov".equals(key) && (v < 30 || v > 110)) {
                    throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Option 'fov' must be between 30 and 110");
                }
                if ("renderDistance".equals(key) && (v < 2 || v > 32)) {
                    throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Option 'renderDistance' must be between 2 and 32");
                }
                if ("guiScale".equals(key) && (v < 0 || v > 8)) {
                    throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Option 'guiScale' must be between 0 and 8");
                }
                if ("maxFps".equals(key) && (v < 10 || v > 260)) {
                    throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Option 'maxFps' must be between 10 and 260");
                }
            }
            case "gamma" -> {
                if (!val.getAsJsonPrimitive().isNumber()) {
                    throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Option 'gamma' must be a number");
                }
                double d = val.getAsDouble();
                if (Double.isNaN(d) || d < 0.0 || d > 5.0) {
                    throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Option 'gamma' must be between 0.0 and 5.0");
                }
            }
            default -> throw new RpcException(
                    RpcErrorCode.INVALID_PARAMS,
                    "Unsupported option '" + key + "'; allowed: pauseOnLostFocus, fov, renderDistance, guiScale, gamma, maxFps, hideGui"
            );
        }
    }
}
