/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.test;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.blaze3d.platform.InputConstants;
import dev.akkariin.beacon.agent.BeaconAgent;
import dev.akkariin.beacon.client.BeaconClient;
import dev.akkariin.beacon.compat.BeaconCompat;
import dev.akkariin.beacon.config.BeaconConfig;
import dev.akkariin.beacon.integration.ModToolDefinition;
import dev.akkariin.beacon.integration.ModToolRegistry;
import dev.akkariin.beacon.ipc.ControlMode;
import dev.akkariin.beacon.ipc.IpcServer;
import dev.akkariin.beacon.ipc.RpcErrorCode;
import dev.akkariin.beacon.mixin.render.MouseHandlerAccessor;
import dev.akkariin.beacon.safety.SafetyController;
import dev.akkariin.beacon.service.ui.BeaconKeyMappings;
import dev.akkariin.beacon.service.ui.InputService;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.AccessibilityOnboardingScreen;
import net.minecraft.client.gui.screens.PauseScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonInfo;
import net.minecraft.network.chat.Component;
import net.minecraft.world.Difficulty;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.LevelSettings;
import net.minecraft.world.level.WorldDataConfiguration;
import net.minecraft.world.level.levelgen.WorldOptions;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.stream.Stream;

/**
 * Automated end-to-end validator for Beacon against a live Minecraft 26.1-26.4 client &amp; IPC server.
 *
 * <p>When {@code autoTest: true} is enabled in {@code config/beacon.json}, automatically creates/opens
 * an ephemeral singleplayer test world from {@link TitleScreen}, exercises R1–R5 RPC endpoints over
 * HTTP/1.1 with Bearer authentication, writes a JSON report, and exits cleanly when
 * {@code autoTestExit: true} is set.</p>
 */
public final class BeaconAutoValidator {

    private static final Logger LOGGER = LoggerFactory.getLogger("Beacon-AutoTest");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final String TEST_WORLD_ID = "beacon_autotest";

    private static final AtomicBoolean REGISTERED = new AtomicBoolean(false);
    private static final AtomicBoolean RUNNING = new AtomicBoolean(false);
    private static final AtomicBoolean WORLD_LAUNCH_TRIGGERED = new AtomicBoolean(false);
    private static final AtomicBoolean AUTO_TEST_TRIGGERED = new AtomicBoolean(false);
    private static final AtomicInteger TITLE_TICKS = new AtomicInteger(0);
    private static final AtomicInteger IN_WORLD_TICKS = new AtomicInteger(0);

    private BeaconAutoValidator() {
    }

    public static void register(BeaconClient beaconClient) {
        if (!REGISTERED.compareAndSet(false, true)) {
            return;
        }
        BeaconConfig config = beaconClient != null ? beaconClient.getConfig() : null;
        if (config == null || !config.isAutoTestEnabled()) {
            return;
        }

        LOGGER.info("Beacon automated client validator armed (config autoTest=true, autoTestExit={})",
                config.isAutoTestExitEnabled());

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            if (client == null) {
                return;
            }
            if (client.level == null) {
                IN_WORLD_TICKS.set(0);
                if (!WORLD_LAUNCH_TRIGGERED.get() && BeaconCompat.get().getOverlay(client) == null) {
                    Screen screen = BeaconCompat.get().getScreen(client);
                    if (screen instanceof AccessibilityOnboardingScreen onboarding) {
                        LOGGER.info("[Beacon AutoTest] Dismissing AccessibilityOnboardingScreen...");
                        onboarding.onClose();
                    } else if (screen instanceof TitleScreen) {
                        if (TITLE_TICKS.incrementAndGet() >= 5
                                && WORLD_LAUNCH_TRIGGERED.compareAndSet(false, true)) {
                            launchAutoTestWorld(client);
                        }
                    }
                }
                return;
            }

            if (client.player != null && client.getConnection() != null && !AUTO_TEST_TRIGGERED.get()) {
                if (IN_WORLD_TICKS.incrementAndGet() >= 30
                        && AUTO_TEST_TRIGGERED.compareAndSet(false, true)) {
                    runAsync(client, beaconClient, null);
                }
            }
        });
    }

    public static boolean isAutoTestEnabled() {
        return BeaconClient.isInitialized()
                && BeaconClient.getInstance().getConfig() != null
                && BeaconClient.getInstance().getConfig().isAutoTestEnabled();
    }

    public static boolean isAutoExitEnabled() {
        return BeaconClient.isInitialized()
                && BeaconClient.getInstance().getConfig() != null
                && BeaconClient.getInstance().getConfig().isAutoTestExitEnabled();
    }

    public static void runAsync(Minecraft client, @Nullable Consumer<Component> feedback) {
        runAsync(client, BeaconClient.getInstance(), feedback);
    }

    public static void runAsync(
            Minecraft client,
            BeaconClient beaconClient,
            @Nullable Consumer<Component> feedback
    ) {
        if (!RUNNING.compareAndSet(false, true)) {
            notify(feedback, Component.literal("[Beacon] Automated validator is already running.")
                    .withStyle(ChatFormatting.YELLOW));
            return;
        }

        Thread worker = new Thread(() -> {
            try {
                ValidationReport report = runValidationSuite(client, beaconClient, feedback);
                writeReportFile(client, report);

                boolean autoExit = beaconClient.getConfig() != null && beaconClient.getConfig().isAutoTestExitEnabled();
                if (autoExit) {
                    if (report.isSuccess()) {
                        LOGGER.info("[Beacon AutoTest] All {} checks passed; stopping client cleanly.",
                                report.passed().size());
                        client.execute(client::stop);
                    } else {
                        LOGGER.error("[Beacon AutoTest] {} check(s) failed; exiting with code 1.",
                                report.failed().size());
                        beaconClient.shutdown();
                        System.exit(1);
                    }
                }
            } catch (Throwable t) {
                LOGGER.error("[Beacon AutoTest] Unhandled validator error", t);
                notify(feedback, Component.literal("[Beacon] Validator crashed: " + t.getMessage())
                        .withStyle(ChatFormatting.RED));
                if (beaconClient.getConfig() != null && beaconClient.getConfig().isAutoTestExitEnabled()) {
                    beaconClient.shutdown();
                    System.exit(1);
                }
            } finally {
                RUNNING.set(false);
            }
        }, "beacon-auto-validator");
        worker.setDaemon(true);
        worker.start();
    }

    private static void launchAutoTestWorld(Minecraft client) {
        try {
            Path worldDir = client.getLevelSource().getLevelPath(TEST_WORLD_ID);
            if (Files.exists(worldDir)) {
                deleteDirectoryQuietly(worldDir);
            }
            LOGGER.info("[Beacon AutoTest] Launching ephemeral test world '{}'...", TEST_WORLD_ID);
            LevelSettings settings = new LevelSettings(
                    "Beacon AutoTest",
                    GameType.CREATIVE,
                    new LevelSettings.DifficultySettings(Difficulty.PEACEFUL, false, false),
                    true,
                    WorldDataConfiguration.DEFAULT
            );
            WorldOptions options = new WorldOptions(123456789L, false, false);
            client.createWorldOpenFlows().createFreshLevel(
                    TEST_WORLD_ID,
                    settings,
                    options,
                    BeaconCompat.get()::createAutoTestWorldDimensions,
                    BeaconCompat.get().getScreen(client)
            );
        } catch (Throwable t) {
            LOGGER.error("[Beacon AutoTest] Failed to launch ephemeral test world", t);
            if (isAutoExitEnabled()) {
                System.exit(1);
            }
        }
    }

    private static ValidationReport runValidationSuite(
            Minecraft client,
            BeaconClient beaconClient,
            @Nullable Consumer<Component> feedback
    ) {
        LOGGER.info("=== Starting Beacon Live R1-R5 End-to-End Validation ===");
        List<String> passed = new ArrayList<>();
        List<String> failed = new ArrayList<>();

        IpcServer ipc = beaconClient.getIpcServer();
        BeaconConfig config = beaconClient.getConfig();
        SafetyController safety = beaconClient.getSafetyController();

        if (ipc == null || !ipc.isRunning()) {
            failed.add("IPC server is not running");
            return finishReport(passed, failed, feedback);
        }

        // Ensure clean initial safety state
        safety.clearAbort();

        String baseUrl = "http://" + ipc.getHost() + ":" + ipc.getPort();
        String token = config.isAuthEnabled() ? config.getToken() : null;
        HttpClient http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();
        AtomicInteger seq = new AtomicInteger(1);

        // 0. Health & Auth
        runCheck("IPC GET /health & discovery", passed, failed, () -> {
            HttpResponse<String> resp = get(http, baseUrl + "/health");
            assertTrue(resp.statusCode() == 200, "Expected HTTP 200 from /health, got " + resp.statusCode());
            JsonObject obj = JsonParser.parseString(resp.body()).getAsJsonObject();
            assertTrue(obj.get("ok").getAsBoolean(), "/health ok != true");
            assertTrue(obj.get("inWorld").getAsBoolean(), "/health inWorld != true");
            assertTrue(obj.has("safety") && obj.get("safety").isJsonObject(), "missing safety object");
            if (ipc.getDiscoveryFile() != null) {
                assertTrue(Files.isRegularFile(ipc.getDiscoveryFile().getFilePath()),
                        "Runtime discovery file missing");
            }
        });

        if (config.isAuthEnabled()) {
            runCheck("IPC Bearer Auth rejection (401)", passed, failed, () -> {
                JsonObject body = new JsonObject();
                body.addProperty("id", "auth-neg");
                body.addProperty("method", "beacon/health");
                body.add("params", new JsonObject());
                HttpResponse<String> resp = postRaw(http, baseUrl + "/rpc", body.toString(), null);
                assertTrue(resp.statusCode() == 401, "Expected 401 without token, got " + resp.statusCode());
                JsonObject err = JsonParser.parseString(resp.body()).getAsJsonObject().getAsJsonObject("error");
                assertEquals(RpcErrorCode.UNAUTHORIZED.name(), err.get("code").getAsString(), "auth error code");
            });
        }

        // 1. R1 — Player, World, Inventory, Performance, Registries, Player Control
        runCheck("R1 beacon/player/get", passed, failed, () -> {
            JsonObject res = callSuccess(http, baseUrl, token, seq, "beacon/player/get", null);
            assertNonBlank(res.get("name").getAsString(), "player name");
            assertTrue(res.has("health") && res.has("pos"), "player health/pos");
        });

        runCheck("R1 beacon/world/get", passed, failed, () -> {
            JsonObject params = new JsonObject();
            params.addProperty("entityRadius", 32);
            params.addProperty("entityLimit", 25);
            JsonObject res = callSuccess(http, baseUrl, token, seq, "beacon/world/get", params);
            assertNonBlank(res.get("dimension").getAsString(), "dimension");
            assertTrue(res.get("nearbyEntities").isJsonArray(), "nearbyEntities array");
        });

        runCheck("R1 beacon/inventory/get", passed, failed, () -> {
            JsonObject res = callSuccess(http, baseUrl, token, seq, "beacon/inventory/get", null);
            assertTrue(res.get("slots").isJsonArray() && res.getAsJsonArray("slots").size() >= 41,
                    "expected >= 41 inventory slots");
        });

        runCheck("R1 beacon/performance/get", passed, failed, () -> {
            JsonObject res = callSuccess(http, baseUrl, token, seq, "beacon/performance/get", null);
            assertTrue(res.has("fps") && res.has("jvm"), "fps and jvm");
        });

        runCheck("R1 beacon/registries/query", passed, failed, () -> {
            JsonObject params = new JsonObject();
            params.addProperty("registry", "item");
            params.addProperty("filter", "diamond");
            params.addProperty("limit", 20);
            JsonObject res = callSuccess(http, baseUrl, token, seq, "beacon/registries/query", params);
            assertTrue(res.getAsJsonArray("entries").size() > 0, "expected diamond item entries");
        });

        runCheck("R1 beacon/player/control (swing_hand)", passed, failed, () -> {
            JsonObject params = new JsonObject();
            params.addProperty("action", "swing_hand");
            params.addProperty("hand", "main");
            JsonObject res = callSuccess(http, baseUrl, token, seq, "beacon/player/control", params);
            assertEquals("swing_hand", res.get("action").getAsString(), "action");
        });

        // 2. R2 — Screenshot, Screen Inspect/Action, Mouse/Keyboard Input, KeyMappings
        runCheck("R2 beacon/screenshot (includeOverlay=true & false)", passed, failed, () -> {
            JsonObject p1 = new JsonObject();
            p1.addProperty("includeOverlay", true);
            JsonObject r1 = callSuccess(http, baseUrl, token, seq, "beacon/screenshot", p1);
            verifyPngBase64(r1);

            JsonObject p2 = new JsonObject();
            p2.addProperty("includeOverlay", false);
            JsonObject r2 = callSuccess(http, baseUrl, token, seq, "beacon/screenshot", p2);
            verifyPngBase64(r2);

            int origW = r2.get("width").getAsInt();
            int origH = r2.get("height").getAsInt();
            JsonObject pScaled = new JsonObject();
            pScaled.addProperty("scale", 0.5);
            JsonObject rScaled = callSuccess(http, baseUrl, token, seq, "beacon/screenshot", pScaled);
            verifyPngBase64(rScaled);
            assertEquals(origW, rScaled.get("originalWidth").getAsInt(), "scaled originalWidth");
            assertEquals(origH, rScaled.get("originalHeight").getAsInt(), "scaled originalHeight");
            assertEquals(Math.max(1, (int) Math.round(origW * 0.5)), rScaled.get("width").getAsInt(), "scaled width");
            assertEquals(Math.max(1, (int) Math.round(origH * 0.5)), rScaled.get("height").getAsInt(), "scaled height");
            assertTrue(rScaled.get("scaled").getAsBoolean(), "expected scaled=true");

            JsonObject pCrop = new JsonObject();
            JsonObject cropObj = new JsonObject();
            cropObj.addProperty("x", Math.min(20, origW - 1));
            cropObj.addProperty("y", Math.min(10, origH - 1));
            cropObj.addProperty("width", Math.min(200, origW));
            cropObj.addProperty("height", Math.min(100, origH));
            pCrop.add("crop", cropObj);
            pCrop.addProperty("maxWidth", 100);
            JsonObject rCrop = callSuccess(http, baseUrl, token, seq, "beacon/screenshot", pCrop);
            verifyPngBase64(rCrop);
            assertTrue(rCrop.get("cropped").getAsBoolean(), "expected cropped=true");
            assertTrue(rCrop.get("width").getAsInt() <= 100, "expected cropped+scaled width <= 100");
        });

        runCheck("R2 beacon/screen/inspect & beacon/screen/action (PauseScreen)", passed, failed, () -> {
            runOnClientAndWait(client, () -> BeaconCompat.get().setScreen(client, new PauseScreen(true)));
            try {
                JsonObject inspect = callSuccess(http, baseUrl, token, seq, "beacon/screen/inspect", null);
                assertTrue(inspect.get("active").getAsBoolean(), "expected PauseScreen active");
                assertTrue(inspect.get("className").getAsString().contains("PauseScreen"),
                        "expected PauseScreen class");
                assertTrue(inspect.getAsJsonArray("widgets").size() > 0, "expected PauseScreen widgets");

                JsonObject inspectImgParams = new JsonObject();
                inspectImgParams.addProperty("includeScreenshot", true);
                inspectImgParams.addProperty("maxWidth", 320);
                JsonObject inspectWithImg = callSuccess(http, baseUrl, token, seq, "beacon/screen/inspect", inspectImgParams);
                assertTrue(inspectWithImg.get("active").getAsBoolean(), "expected PauseScreen active with screenshot");
                assertTrue(inspectWithImg.has("screenshot"), "expected screenshot object");
                JsonObject screenShot = inspectWithImg.getAsJsonObject("screenshot");
                verifyPngBase64(screenShot);
                assertTrue(screenShot.get("width").getAsInt() <= 320, "expected screen inspect screenshot width <= 320");

                JsonObject closeParams = new JsonObject();
                closeParams.addProperty("action", "close");
                JsonObject closeRes = callSuccess(http, baseUrl, token, seq, "beacon/screen/action", closeParams);
                assertTrue(closeRes.get("closed").getAsBoolean(), "expected screen closed");
            } finally {
                runOnClientAndWait(client, () -> {
                    if (BeaconCompat.get().getScreen(client) != null) {
                        BeaconCompat.get().setScreen(client, null);
                    }
                });
            }
        });

        runCheck("R2 beacon/input/mouse & beacon/input/keyboard", passed, failed, () -> {
            JsonObject mouseParams = new JsonObject();
            mouseParams.addProperty("action", "move");
            mouseParams.addProperty("coordMode", "gui");
            mouseParams.addProperty("x", 100);
            mouseParams.addProperty("y", 100);
            JsonObject mouseRes = callSuccess(http, baseUrl, token, seq, "beacon/input/mouse", mouseParams);
            assertEquals("move", mouseRes.get("action").getAsString(), "mouse action");

            JsonObject keyParams = new JsonObject();
            keyParams.addProperty("action", "tap");
            keyParams.addProperty("key", "KEY_W");
            keyParams.addProperty("holdMs", 25);
            JsonObject keyRes = callSuccess(http, baseUrl, token, seq, "beacon/input/keyboard", keyParams);
            assertEquals("tap", keyRes.get("action").getAsString(), "keyboard action");
        });

        runCheck("R2 autonomous virtual viewport resize (640x360 & 1440x810) + screenshot match", passed, failed, () -> {
            try {
                JsonObject setSmall = new JsonObject();
                setSmall.addProperty("mode", "virtual");
                setSmall.addProperty("width", 640);
                setSmall.addProperty("height", 360);
                setSmall.addProperty("guiScale", 2);
                JsonObject smallRes = callSuccess(http, baseUrl, token, seq, "beacon/viewport/set", setSmall);
                assertTrue(smallRes.get("virtualActive").getAsBoolean(), "expected virtualActive=true");
                assertEquals(640, smallRes.get("width").getAsInt(), "small viewport width");
                assertEquals(360, smallRes.get("height").getAsInt(), "small viewport height");

                JsonObject shotSmall = callSuccess(http, baseUrl, token, seq, "beacon/screenshot", new JsonObject());
                verifyPngBase64(shotSmall);
                assertEquals(640, shotSmall.get("width").getAsInt(), "small screenshot width");
                assertEquals(360, shotSmall.get("height").getAsInt(), "small screenshot height");

                JsonObject setLarge = new JsonObject();
                setLarge.addProperty("mode", "virtual");
                setLarge.addProperty("width", 1440);
                setLarge.addProperty("height", 810);
                callSuccess(http, baseUrl, token, seq, "beacon/viewport/set", setLarge);

                JsonObject shotLarge = callSuccess(http, baseUrl, token, seq, "beacon/screenshot", new JsonObject());
                verifyPngBase64(shotLarge);
                assertEquals(1440, shotLarge.get("width").getAsInt(), "large screenshot width");
                assertEquals(810, shotLarge.get("height").getAsInt(), "large screenshot height");
            } finally {
                callSuccess(http, baseUrl, token, seq, "beacon/viewport/reset", new JsonObject());
            }
        });

        runCheck("R2 autonomous move_relative, persistent held key & runtime isolation", passed, failed, () -> {
            try {
                JsonObject rtGet = callSuccess(http, baseUrl, token, seq, "beacon/runtime/get", null);
                assertTrue(rtGet.get("noHostMouseGrabActive").getAsBoolean(), "noHostMouseGrabActive");
                assertTrue(rtGet.get("runInBackgroundActive").getAsBoolean(), "runInBackgroundActive");

                JsonObject pBefore = callSuccess(http, baseUrl, token, seq, "beacon/player/get", null);
                float yawBefore = pBefore.get("yaw").getAsFloat();

                JsonObject moveRel = new JsonObject();
                moveRel.addProperty("action", "move_relative");
                moveRel.addProperty("dx", 120.0);
                moveRel.addProperty("dy", 15.0);
                JsonObject mrRes = callSuccess(http, baseUrl, token, seq, "beacon/input/mouse", moveRel);
                assertTrue(mrRes.get("mouseGrabbed").getAsBoolean(), "virtual mouseGrabbed after move_relative");
                assertTrue(mrRes.get("noHostMouseGrabActive").getAsBoolean(), "noHostMouseGrabActive during move_relative");

                JsonObject pAfter = callSuccess(http, baseUrl, token, seq, "beacon/player/get", null);
                float yawAfter = pAfter.get("yaw").getAsFloat();
                assertTrue(Math.abs(yawAfter - yawBefore) > 1.0f,
                        "expected yaw to change after move_relative (before=" + yawBefore + ", after=" + yawAfter + ")");

                // Persistent held key across separate mutating RPCs (must NOT be wiped by IDLE->ACTIVE_CONTROL)
                JsonObject pressW = new JsonObject();
                pressW.addProperty("action", "press");
                pressW.addProperty("key", "KEY_W");
                callSuccess(http, baseUrl, token, seq, "beacon/input/keyboard", pressW);

                JsonObject swing = new JsonObject();
                swing.addProperty("action", "swing_hand");
                callSuccess(http, baseUrl, token, seq, "beacon/player/control", swing);

                JsonObject rtHeld = callSuccess(http, baseUrl, token, seq, "beacon/runtime/get", null);
                assertTrue(rtHeld.getAsJsonArray("heldKeys").size() >= 1, "expected W to remain held across RPCs");
                runOnClientAndWait(client, () -> assertTrue(client.options.keyUp.isDown(),
                        "expected client.options.keyUp.isDown() to remain true across RPCs"));

                // Local block probe & chat read
                JsonObject blocksParams = new JsonObject();
                blocksParams.addProperty("radius", 1);
                JsonObject blocksRes = callSuccess(http, baseUrl, token, seq, "beacon/world/blocks", blocksParams);
                assertTrue(blocksRes.getAsJsonArray("blocks").size() > 0, "expected blocks array non-empty");

                JsonObject chatRead = callSuccess(http, baseUrl, token, seq, "beacon/chat/read", null);
                assertTrue(chatRead.has("messages") && chatRead.get("messages").isJsonArray(), "chat messages array");
            } finally {
                JsonObject rel = new JsonObject();
                rel.addProperty("releaseAllInputs", true);
                rel.addProperty("releaseHostGrabNow", true);
                callSuccess(http, baseUrl, token, seq, "beacon/runtime/set", rel);
            }
        });

        runCheck("R2 beacon/keybindings/list & protected abort key", passed, failed, () -> {
            JsonObject listParams = new JsonObject();
            listParams.addProperty("filter", "abort_ai");
            JsonObject listRes = callSuccess(http, baseUrl, token, seq, "beacon/keybindings/list", listParams);
            JsonArray mappings = listRes.getAsJsonArray("keyMappings");
            assertTrue(mappings.size() == 1, "expected key.beacon.abort_ai in list");
            assertTrue(mappings.get(0).getAsJsonObject().get("protected").getAsBoolean(),
                    "expected protected=true on abort key");

            JsonObject ctrlParams = new JsonObject();
            ctrlParams.addProperty("name", BeaconKeyMappings.ABORT_KEY_NAME);
            ctrlParams.addProperty("action", "click");
            JsonObject err = callError(http, baseUrl, token, seq, "beacon/keybindings/control", ctrlParams);
            assertEquals(RpcErrorCode.INVALID_PARAMS.name(), err.get("code").getAsString(),
                    "protected keybinding rejection");
        });

        // 3. R3 — Logs, Packets, Bytecode, Chat, Fabric Events, Mixin Audit, JVM, Options
        runCheck("R3 beacon/logs/read & beacon/logs/copy path validation", passed, failed, () -> {
            JsonObject readParams = new JsonObject();
            readParams.addProperty("source", "buffer");
            readParams.addProperty("lines", 50);
            JsonObject readRes = callSuccess(http, baseUrl, token, seq, "beacon/logs/read", readParams);
            assertTrue(readRes.getAsJsonArray("lines").size() > 0, "expected buffered log lines");

            JsonObject badCopy = new JsonObject();
            badCopy.addProperty("logFile", "../config/beacon.json");
            JsonObject err = callError(http, baseUrl, token, seq, "beacon/logs/copy", badCopy);
            assertEquals(RpcErrorCode.INVALID_PARAMS.name(), err.get("code").getAsString(),
                    "traversal rejection");

            Path logsDir = client.gameDirectory.toPath().resolve("logs");
            if (Files.isRegularFile(logsDir.resolve("latest.log"))) {
                JsonObject copyParams = new JsonObject();
                copyParams.addProperty("logFile", "latest.log");
                JsonObject copyRes = callSuccess(http, baseUrl, token, seq, "beacon/logs/copy", copyParams);
                assertTrue(copyRes.get("bytes").getAsInt() > 0, "expected non-empty latest.log");
            }
        });

        runCheck("R3 beacon/packets/capture", passed, failed, () -> {
            JsonObject start = new JsonObject();
            start.addProperty("action", "start");
            callSuccess(http, baseUrl, token, seq, "beacon/packets/capture", start);

            // Trigger an outbound packet so capture is guaranteed non-empty
            JsonObject swing = new JsonObject();
            swing.addProperty("action", "swing_hand");
            swing.addProperty("hand", "main");
            callSuccess(http, baseUrl, token, seq, "beacon/player/control", swing);
            Thread.sleep(100);

            JsonObject inspect = new JsonObject();
            inspect.addProperty("action", "inspect");
            inspect.addProperty("limit", 50);
            JsonObject res = callSuccess(http, baseUrl, token, seq, "beacon/packets/capture", inspect);
            assertTrue(res.getAsJsonArray("packets").size() > 0, "expected captured packets > 0");
        });

        runCheck("R3 beacon/bytecode/export & beacon/bytecode/patch", passed, failed, () -> {
            JsonObject exportParams = new JsonObject();
            exportParams.addProperty("className", "net.minecraft.client.Minecraft");
            exportParams.addProperty("format", "asm_text");
            JsonObject exportRes = callSuccess(http, baseUrl, token, seq, "beacon/bytecode/export", exportParams);
            assertTrue(exportRes.get("sizeBytes").getAsInt() > 1000, "expected Minecraft class bytes");
            assertTrue(exportRes.get("disassembly").getAsString().contains("class "),
                    "expected ASM disassembly");

            JsonObject capParams = new JsonObject();
            capParams.addProperty("action", "capabilities");
            JsonObject capRes = callSuccess(http, baseUrl, token, seq, "beacon/bytecode/patch", capParams);
            assertEquals(BeaconAgent.isAttached(), capRes.get("instrumentationAttached").getAsBoolean(),
                    "instrumentationAttached");

            if (!BeaconAgent.isAttached()) {
                JsonObject redefParams = new JsonObject();
                redefParams.addProperty("action", "redefine");
                redefParams.addProperty("className", "net.minecraft.client.Minecraft");
                redefParams.addProperty("classBytesBase64", "AAAA");
                JsonObject err = callError(http, baseUrl, token, seq, "beacon/bytecode/patch", redefParams);
                assertEquals(RpcErrorCode.BYTECODE_MODIFY_UNAVAILABLE.name(), err.get("code").getAsString(),
                        "expected BYTECODE_MODIFY_UNAVAILABLE without -javaagent");
            }
        });

        runCheck("R3 beacon/chat/send", passed, failed, () -> {
            JsonObject params = new JsonObject();
            params.addProperty("message", "/seed");
            params.addProperty("waitForFeedbackMs", 350);
            JsonObject res = callSuccess(http, baseUrl, token, seq, "beacon/chat/send", params);
            assertTrue(res.get("sent").getAsBoolean(), "expected sent=true");
            assertEquals("command", res.get("type").getAsString(), "expected command type");
        });

        runCheck("R3 beacon/commands/complete", passed, failed, () -> {
            JsonObject rootParams = new JsonObject();
            rootParams.addProperty("input", "/");
            rootParams.addProperty("limit", 200);
            JsonObject rootRes = callSuccess(http, baseUrl, token, seq, "beacon/commands/complete", rootParams);
            assertTrue(rootRes.get("total").getAsInt() > 0, "expected root command completions");
            assertEquals("client", rootRes.get("effectiveSource").getAsString(), "expected client source");

            JsonObject beaconParams = new JsonObject();
            beaconParams.addProperty("input", "/beacon ");
            beaconParams.addProperty("source", "client");
            JsonObject beaconRes = callSuccess(http, baseUrl, token, seq, "beacon/commands/complete", beaconParams);
            assertTrue(beaconRes.get("total").getAsInt() >= 5, "expected /beacon subcommands");
            boolean hasStatus = false;
            for (JsonElement el : beaconRes.getAsJsonArray("suggestions")) {
                if ("status".equals(el.getAsJsonObject().get("text").getAsString())) {
                    hasStatus = true;
                    assertEquals("/beacon status", el.getAsJsonObject().get("apply").getAsString(), "applied text");
                    break;
                }
            }
            assertTrue(hasStatus, "expected 'status' in /beacon completions");

            JsonObject gmParams = new JsonObject();
            gmParams.addProperty("input", "/gamemode cr");
            JsonObject gmRes = callSuccess(http, baseUrl, token, seq, "beacon/commands/complete", gmParams);
            assertTrue(gmRes.getAsJsonArray("suggestions").size() > 0, "expected /gamemode cr completion");
            assertEquals("creative", gmRes.getAsJsonArray("suggestions").get(0).getAsJsonObject().get("text").getAsString(),
                    "expected creative suggestion");

            JsonObject badCursor = new JsonObject();
            badCursor.addProperty("input", "/be");
            badCursor.addProperty("cursor", 99);
            JsonObject err = callError(http, baseUrl, token, seq, "beacon/commands/complete", badCursor);
            assertEquals(RpcErrorCode.INVALID_PARAMS.name(), err.get("code").getAsString(),
                    "expected INVALID_PARAMS for out-of-bounds cursor");
        });

        runCheck("R3 beacon/events/fabric", passed, failed, () -> {
            JsonObject list = new JsonObject();
            list.addProperty("action", "list");
            JsonObject listRes = callSuccess(http, baseUrl, token, seq, "beacon/events/fabric", list);
            assertTrue(listRes.get("trackedEvents").getAsInt() > 0, "expected tracked Fabric events");

            JsonObject enable = new JsonObject();
            enable.addProperty("action", "trace_enable");
            callSuccess(http, baseUrl, token, seq, "beacon/events/fabric", enable);
            Thread.sleep(150);

            JsonObject inspect = new JsonObject();
            inspect.addProperty("action", "inspect");
            inspect.addProperty("limit", 50);
            JsonObject inspectRes = callSuccess(http, baseUrl, token, seq, "beacon/events/fabric", inspect);
            assertTrue(inspectRes.getAsJsonArray("traces").size() > 0, "expected traced Fabric events");

            JsonObject disable = new JsonObject();
            disable.addProperty("action", "trace_disable");
            callSuccess(http, baseUrl, token, seq, "beacon/events/fabric", disable);
        });

        runCheck("R3 debug/mixins, debug/jvm & debug/options/get", passed, failed, () -> {
            JsonObject mixins = callSuccess(http, baseUrl, token, seq, "beacon/debug/mixins", null);
            assertTrue(mixins.get("available").getAsBoolean(), "MixinAudit available");
            assertTrue(mixins.get("configCount").getAsInt() > 0, "Mixin configs > 0");

            JsonObject jvmParams = new JsonObject();
            jvmParams.addProperty("action", "summary");
            JsonObject jvm = callSuccess(http, baseUrl, token, seq, "beacon/debug/jvm", jvmParams);
            assertTrue(jvm.has("memory") && jvm.getAsJsonObject("memory").has("heap") && jvm.has("threadCount"),
                    "JVM summary fields");

            JsonObject opts = callSuccess(http, baseUrl, token, seq, "beacon/debug/options/get", null);
            assertTrue(opts.has("fov") && opts.has("renderDistance"), "options fields");
        });

        // 3b. PTC Primitives — Single-tick Observe & Tick-driven WaitUntil
        runCheck("PTC beacon/observe & beacon/wait_until", passed, failed, () -> {
            JsonObject obsParams = new JsonObject();
            JsonArray include = new JsonArray();
            include.add("player");
            include.add("world");
            include.add("blocks");
            include.add("inventory");
            include.add("screen");
            include.add("chat");
            include.add("safety");
            obsParams.add("include", include);
            obsParams.addProperty("blockRadius", 1);
            obsParams.addProperty("excludeAir", true);
            JsonObject obs = callSuccess(http, baseUrl, token, seq, "beacon/observe", obsParams);
            assertTrue(obs.get("inWorld").getAsBoolean(), "expected observe.inWorld=true");
            assertTrue(obs.has("gameTime") && obs.has("latestChatSeq") && obs.has("latestPacketSeq"),
                    "expected observe metadata fields");
            assertTrue(obs.getAsJsonObject("player").has("health"), "expected observe.player.health");
            assertTrue(obs.getAsJsonObject("world").has("dimension"), "expected observe.world.dimension");
            assertTrue(obs.getAsJsonObject("inventory").getAsJsonArray("slots").size() >= 41,
                    "expected observe.inventory slots >= 41");
            assertTrue(obs.getAsJsonObject("blocks").has("blocks"), "expected observe.blocks.blocks");
            assertTrue(obs.getAsJsonObject("safety").has("state"), "expected observe.safety.state");

            // Immediate tick-0 match
            JsonObject immediate = new JsonObject();
            immediate.addProperty("expr", "player.health > 0 && inWorld");
            immediate.addProperty("timeoutMs", 2000);
            immediate.addProperty("includeSnapshot", false);
            JsonObject immRes = callSuccess(http, baseUrl, token, seq, "beacon/wait_until", immediate);
            assertTrue(immRes.get("matched").getAsBoolean(), "expected immediate wait_until match");
            assertEquals("MATCHED", immRes.get("reason").getAsString(), "immediate reason");

            // Multi-tick wait triggered asynchronously by look_at changing player.yaw
            float startYaw = obs.getAsJsonObject("player").get("yaw").getAsFloat();
            JsonObject waitChanged = new JsonObject();
            waitChanged.addProperty("expr", "changed('player.yaw')");
            waitChanged.addProperty("timeoutMs", 5000);
            waitChanged.addProperty("pollEveryTicks", 1);
            CompletableFuture<JsonObject> waitFut = CompletableFuture.supplyAsync(() -> {
                try {
                    return callSuccess(http, baseUrl, token, seq, "beacon/wait_until", waitChanged);
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            Thread.sleep(150);
            JsonObject lookParams = new JsonObject();
            lookParams.addProperty("action", "look_at");
            lookParams.addProperty("yaw", startYaw + 15.0f);
            lookParams.addProperty("pitch", 0.0f);
            callSuccess(http, baseUrl, token, seq, "beacon/player/control", lookParams);
            JsonObject changedRes = waitFut.get(5, TimeUnit.SECONDS);
            assertTrue(changedRes.get("matched").getAsBoolean(), "expected changed('player.yaw') match");
            assertEquals("MATCHED", changedRes.get("reason").getAsString(), "changed reason");

            // Invalid expression syntax rejected cleanly
            JsonObject badExpr = new JsonObject();
            badExpr.addProperty("expr", "exec('nope')");
            JsonObject badErr = callError(http, baseUrl, token, seq, "beacon/wait_until", badExpr);
            assertEquals(RpcErrorCode.INVALID_PARAMS.name(), badErr.get("code").getAsString(),
                    "invalid wait_until expression rejection");
        });

        // 4. R4 — Mods, Dynamic Mod Tools, Servers
        runCheck("R4 beacon/mods/list & beacon/mod_tools/list", passed, failed, () -> {
            JsonObject mods = callSuccess(http, baseUrl, token, seq, "beacon/mods/list", null);
            assertTrue(mods.get("count").getAsInt() > 0, "mods count > 0");
            assertTrue(mods.has("dynamicTools") && mods.get("dynamicTools").isJsonObject(),
                    "dynamicTools summary present");

            JsonObject listed = callSuccess(http, baseUrl, token, seq, "beacon/mod_tools/list", null);
            assertTrue(listed.has("tools") && listed.get("tools").isJsonArray(), "tools array present");
            assertTrue(listed.has("modIds") && listed.get("modIds").isJsonArray(), "modIds array present");
        });

        runCheck("R4 dynamic mod tool registration, read-only & missing handling", passed, failed, () -> {
            ModToolRegistry registry = ModToolRegistry.getInstance();
            ModToolDefinition probeDef = new ModToolDefinition(
                    "beacon",
                    "autovalidator_echo",
                    "Temporary AutoValidator dynamic mod tool",
                    ControlMode.READ_ONLY,
                    null
            );
            registry.registerSync(probeDef, ctx -> {
                JsonObject out = new JsonObject();
                out.addProperty("echo", ctx.optString("value", "ok"));
                return out;
            });
            try {
                JsonObject callParams = new JsonObject();
                callParams.addProperty("name", "beacon:autovalidator_echo");
                JsonObject toolArgs = new JsonObject();
                toolArgs.addProperty("value", "ping");
                callParams.add("args", toolArgs);
                JsonObject res = callSuccess(http, baseUrl, token, seq, "beacon/mod_tools/call", callParams);
                assertEquals("READ_ONLY", res.get("mode").getAsString(), "mode echoed");
                assertEquals("ping", res.getAsJsonObject("result").get("echo").getAsString(), "echo result");

                JsonObject missingParams = new JsonObject();
                missingParams.addProperty("name", "beacon:does_not_exist");
                JsonObject err = callError(http, baseUrl, token, seq, "beacon/mod_tools/call", missingParams);
                assertEquals(RpcErrorCode.METHOD_NOT_FOUND.name(), err.get("code").getAsString(),
                        "unknown dynamic tool METHOD_NOT_FOUND");
            } finally {
                registry.unregister(probeDef.fullName());
            }
        });

        runCheck("R4 beacon/servers/list & beacon/servers/connect validation", passed, failed, () -> {
            JsonObject servers = callSuccess(http, baseUrl, token, seq, "beacon/servers/list", null);
            assertTrue(servers.get("servers").isJsonArray(), "servers array");

            JsonObject invalidAddr = new JsonObject();
            invalidAddr.addProperty("action", "connect");
            invalidAddr.addProperty("address", "invalid:99999");
            JsonObject err1 = callError(http, baseUrl, token, seq, "beacon/servers/connect", invalidAddr);
            assertEquals(RpcErrorCode.INVALID_PARAMS.name(), err1.get("code").getAsString(),
                    "invalid server address rejection");

            JsonObject cancelParams = new JsonObject();
            cancelParams.addProperty("action", "cancel");
            JsonObject err2 = callError(http, baseUrl, token, seq, "beacon/servers/connect", cancelParams);
            assertEquals(RpcErrorCode.NO_ACTIVE_SCREEN.name(), err2.get("code").getAsString(),
                    "cancel without ConnectScreen");
        });

        // 5. R5 — Safety Session, Input Lock, Player Abort, Read-Only Bypass & Unlock
        runCheck("R5 safety session, abort blocking & human-only unlock", passed, failed, () -> {
            JsonObject begin = new JsonObject();
            begin.addProperty("action", "begin");
            begin.addProperty("label", "AutoValidator Session");
            begin.addProperty("ttlMs", 10000);
            JsonObject beginRes = callSuccess(http, baseUrl, token, seq, "beacon/safety/session", begin);
            assertTrue(beginRes.get("inputBlocked").getAsBoolean(), "expected inputBlocked=true in session");
            assertTrue(beginRes.get("sessionActive").getAsBoolean(), "expected sessionActive=true");
            String sessionId = beginRes.get("activeSessionId").getAsString();

            JsonObject status = callSuccess(http, baseUrl, token, seq, "beacon/safety/status", null);
            assertTrue(status.get("inputBlocked").getAsBoolean(), "status inputBlocked=true");

            JsonObject end = new JsonObject();
            end.addProperty("action", "end");
            end.addProperty("sessionId", sessionId);
            JsonObject endRes = callSuccess(http, baseUrl, token, seq, "beacon/safety/session", end);
            assertTrue(!endRes.get("sessionActive").getAsBoolean(), "expected sessionActive=false after end");

            JsonObject statusAfterEnd = callSuccess(http, baseUrl, token, seq, "beacon/safety/status", null);
            assertTrue(!statusAfterEnd.get("inputBlocked").getAsBoolean(), "expected inputBlocked=false after end");

            // Single MUTATING call enters sticky ACTIVE_CONTROL until explicit release
            JsonObject swingSticky = new JsonObject();
            swingSticky.addProperty("action", "swing_hand");
            callSuccess(http, baseUrl, token, seq, "beacon/player/control", swingSticky);
            JsonObject statusSticky = callSuccess(http, baseUrl, token, seq, "beacon/safety/status", null);
            assertTrue(statusSticky.get("inputBlocked").getAsBoolean(),
                    "expected single MUTATING call to keep sticky control active");

            JsonObject releaseParams = new JsonObject();
            releaseParams.addProperty("action", "release");
            JsonObject releaseRes = callSuccess(http, baseUrl, token, seq, "beacon/safety/session", releaseParams);
            assertTrue(!releaseRes.get("controlActive").getAsBoolean(), "expected controlActive=false after release");
            JsonObject statusAfterRelease = callSuccess(http, baseUrl, token, seq, "beacon/safety/status", null);
            assertTrue(!statusAfterRelease.get("inputBlocked").getAsBoolean(),
                    "expected inputBlocked=false after explicit release");

            // Trigger player abort -> MUTATING fails with AI_CONTROL_ABORTED, READ_ONLY succeeds
            safety.triggerAbort("validator");
            try {
                JsonObject swing = new JsonObject();
                swing.addProperty("action", "swing_hand");
                JsonObject abortErr = callError(http, baseUrl, token, seq, "beacon/player/control", swing);
                assertEquals(RpcErrorCode.AI_CONTROL_ABORTED.name(), abortErr.get("code").getAsString(),
                        "expected AI_CONTROL_ABORTED on MUTATING call");

                JsonObject roPlayer = callSuccess(http, baseUrl, token, seq, "beacon/player/get", null);
                assertNonBlank(roPlayer.get("name").getAsString(), "READ_ONLY succeeds while aborted");
            } finally {
                safety.clearAbort();
            }

            // Confirm normal MUTATING control restored after unlock
            JsonObject swingAfter = new JsonObject();
            swingAfter.addProperty("action", "swing_hand");
            callSuccess(http, baseUrl, token, seq, "beacon/player/control", swingAfter);
        });

        runCheck("R5 live Mixin input interception & F8 abort hotkey (in-world + PauseScreen)", passed, failed, () -> {
            safety.clearAbort();
            runOnClientAndWait(client, () -> {
                if (BeaconCompat.get().getScreen(client) != null) {
                    BeaconCompat.get().setScreen(client, null);
                }
            });

            JsonObject begin = new JsonObject();
            begin.addProperty("action", "begin");
            begin.addProperty("label", "Mixin Interception Check");
            begin.addProperty("ttlMs", 10000);
            JsonObject beginRes = callSuccess(http, baseUrl, token, seq, "beacon/safety/session", begin);
            String sessionId = beginRes.get("activeSessionId").getAsString();
            assertTrue(safety.isInputBlocked(), "expected inputBlocked=true during active session");

            try {
                // Non-synthetic KEY_ESCAPE & KEY_E & MouseButton must be cancelled by MixinKeyboard / MixinMouse
                InputService.ResolvedKey escKey = InputService.resolveKey("KEY_ESCAPE", "name");
                InputService.ResolvedKey invKey = InputService.resolveKey("KEY_E", "name");
                InputService.ResolvedKey f8Key = InputService.resolveKey("KEY_F8", "name");
                KeyEvent escEvent = BeaconCompat.get().createKeyEvent(escKey.scancode(), escKey.keycode(), 0, false);
                KeyEvent invEvent = BeaconCompat.get().createKeyEvent(invKey.scancode(), invKey.keycode(), 0, false);
                KeyEvent f8Event = BeaconCompat.get().createKeyEvent(f8Key.scancode(), f8Key.keycode(), 0, false);

                runOnClientAndWait(client, () -> {
                    long windowHandle = client.getWindow().handle();
                    BeaconCompat.get().dispatchKeyPress(client.keyboardHandler, windowHandle, InputConstants.PRESS, escEvent);
                    BeaconCompat.get().dispatchKeyPress(client.keyboardHandler, windowHandle, InputConstants.PRESS, invEvent);
                    BeaconCompat.get().dispatchMouseButton(
                            client.mouseHandler,
                            windowHandle,
                            new MouseButtonInfo(InputService.toNativeMouseButton(0), 0),
                            InputConstants.PRESS
                    );
                });

                runOnClientAndWait(client, () -> {
                    assertTrue(BeaconCompat.get().getScreen(client) == null,
                            "expected non-synthetic KEY_ESCAPE/KEY_E cancelled while inputBlocked=true");
                    assertTrue(!client.options.keyAttack.isDown(),
                            "expected non-synthetic mouse press cancelled while inputBlocked=true");
                });

                // Non-synthetic F8 in-world must pause/abort active session and set ABORTED
                runOnClientAndWait(client, () -> {
                    long windowHandle = client.getWindow().handle();
                    BeaconCompat.get().dispatchKeyPress(client.keyboardHandler, windowHandle, InputConstants.PRESS, f8Event);
                });
                assertTrue(safety.isAborted(), "expected non-synthetic F8 in-world to trigger ABORTED");
                assertTrue(!safety.isInputBlocked(), "expected inputBlocked=false once aborted");

                // Pressing F8 again MUST NOT unlock — only manual /beacon unlock (clearAbort) may unlock
                runOnClientAndWait(client, () -> {
                    long windowHandle = client.getWindow().handle();
                    BeaconCompat.get().dispatchKeyPress(client.keyboardHandler, windowHandle, InputConstants.PRESS, f8Event);
                });
                assertTrue(safety.isAborted(), "expected second non-synthetic F8 in-world NOT to clear ABORTED");

                // Manual unlock clears ABORTED
                assertTrue(safety.clearAbort(), "expected manual clearAbort to unlock");
                assertTrue(!safety.isAborted(), "expected ABORTED cleared after manual unlock");

                // Open PauseScreen and verify non-synthetic F8 triggers ABORTED even on PauseScreen, and stays locked on second F8
                runOnClientAndWait(client, () -> BeaconCompat.get().setScreen(client, new PauseScreen(true)));
                runOnClientAndWait(client, () -> {
                    long windowHandle = client.getWindow().handle();
                    BeaconCompat.get().dispatchKeyPress(client.keyboardHandler, windowHandle, InputConstants.PRESS, f8Event);
                });
                assertTrue(safety.isAborted(), "expected non-synthetic F8 on PauseScreen to trigger ABORTED");
                runOnClientAndWait(client, () -> assertTrue(BeaconCompat.get().getScreen(client) instanceof PauseScreen,
                        "expected PauseScreen to remain open after F8 intercept"));

                runOnClientAndWait(client, () -> {
                    long windowHandle = client.getWindow().handle();
                    BeaconCompat.get().dispatchKeyPress(client.keyboardHandler, windowHandle, InputConstants.PRESS, f8Event);
                });
                assertTrue(safety.isAborted(), "expected second non-synthetic F8 on PauseScreen NOT to clear ABORTED");
                assertTrue(safety.clearAbort(), "expected manual clearAbort to unlock on PauseScreen");
            } finally {
                safety.clearAbort();
                if (safety.getSnapshot().activeSessionId() != null) {
                    safety.endSession(sessionId);
                }
                runOnClientAndWait(client, () -> {
                    if (BeaconCompat.get().getScreen(client) != null) {
                        BeaconCompat.get().setScreen(client, null);
                    }
                });
            }
        });

        runCheck("R5 host mouse grab restore on AI release & click desync recovery", passed, failed, () -> {
            safety.clearAbort();
            runOnClientAndWait(client, () -> {
                if (BeaconCompat.get().getScreen(client) != null) {
                    BeaconCompat.get().setScreen(client, null);
                }
            });

            JsonObject moveRel = new JsonObject();
            moveRel.addProperty("action", "move_relative");
            moveRel.addProperty("dx", 8.0);
            moveRel.addProperty("dy", 0.0);
            callSuccess(http, baseUrl, token, seq, "beacon/input/mouse", moveRel);

            runOnClientAndWait(client, () -> {
                MouseHandlerAccessor acc = (MouseHandlerAccessor) client.mouseHandler;
                assertTrue(acc.beacon$isMouseGrabbed(), "expected virtual mouseGrabbed=true during AI move_relative");
                assertTrue(!BeaconCompat.get().isHostMouseGrabbed(client.getWindow()),
                        "expected OS mouse grab suppressed during AI control");
            });

            JsonObject releaseParams = new JsonObject();
            releaseParams.addProperty("action", "release");
            callSuccess(http, baseUrl, token, seq, "beacon/safety/session", releaseParams);

            runOnClientAndWait(client, () -> {
                MouseHandlerAccessor acc = (MouseHandlerAccessor) client.mouseHandler;
                boolean active = client.isWindowActive();
                boolean mcGrabbed = acc.beacon$isMouseGrabbed();
                boolean osGrabbed = BeaconCompat.get().isHostMouseGrabbed(client.getWindow());
                LOGGER.info("Post-release mouse state: windowActive={}, mcGrabbed={}, osGrabbed={}",
                        active, mcGrabbed, osGrabbed);
                if (active) {
                    assertTrue(mcGrabbed, "expected mcGrabbed=true after AI release in focused world");
                    assertTrue(osGrabbed, "expected OS host mouse grab restored after AI release in focused world");

                    // Simulate desync (mcGrabbed=true while OS cursor unlocked and flag already consumed)
                    BeaconCompat.get().releaseHostMouseGrab(client.getWindow());
                    assertTrue(!BeaconCompat.get().isHostMouseGrabbed(client.getWindow()),
                            "expected OS mouse unlocked after simulated desync");
                    BeaconCompat.get().dispatchMouseButton(
                            client.mouseHandler,
                            client.getWindow().handle(),
                            new MouseButtonInfo(InputService.toNativeMouseButton(0), 0),
                            InputConstants.PRESS
                    );
                    BeaconCompat.get().dispatchMouseButton(
                            client.mouseHandler,
                            client.getWindow().handle(),
                            new MouseButtonInfo(InputService.toNativeMouseButton(0), 0),
                            InputConstants.RELEASE
                    );
                    assertTrue(acc.beacon$isMouseGrabbed(), "expected mcGrabbed=true after human click recovery");
                    assertTrue(BeaconCompat.get().isHostMouseGrabbed(client.getWindow()),
                            "expected OS host mouse grab restored after human click recovery");
                } else {
                    assertTrue(!mcGrabbed, "expected mcGrabbed=false after AI release while unfocused");
                }
            });
        });

        return finishReport(passed, failed, feedback);
    }

    private static ValidationReport finishReport(
            List<String> passed,
            List<String> failed,
            @Nullable Consumer<Component> feedback
    ) {
        LOGGER.info("=== Beacon Automated Validation Results ===");
        for (String p : passed) {
            LOGGER.info("  [PASS] {}", p);
        }
        for (String f : failed) {
            LOGGER.error("  [FAIL] {}", f);
        }
        LOGGER.info("=== Summary: {} Passed, {} Failed ===", passed.size(), failed.size());

        if (feedback != null) {
            notify(feedback, Component.literal("=== Beacon R1-R5 Validation ===")
                    .withStyle(ChatFormatting.GOLD, ChatFormatting.BOLD));
            for (String p : passed) {
                notify(feedback, Component.literal("  ✔ " + p).withStyle(ChatFormatting.GREEN));
            }
            for (String f : failed) {
                notify(feedback, Component.literal("  ✖ " + f).withStyle(ChatFormatting.RED));
            }
            if (failed.isEmpty()) {
                notify(feedback, Component.literal("✔ All " + passed.size() + " checks passed!")
                        .withStyle(ChatFormatting.GREEN, ChatFormatting.BOLD));
            } else {
                notify(feedback, Component.literal("✖ " + passed.size() + " passed, " + failed.size() + " failed!")
                        .withStyle(ChatFormatting.RED, ChatFormatting.BOLD));
            }
        }
        return new ValidationReport(passed, failed);
    }

    private static void writeReportFile(Minecraft client, ValidationReport report) {
        try {
            Path gameDir = client.gameDirectory != null ? client.gameDirectory.toPath() : Path.of(".");
            Path out = gameDir.resolve("beacon-autotest-report.json");
            JsonObject obj = new JsonObject();
            obj.addProperty("success", report.isSuccess());
            obj.addProperty("passedCount", report.passed().size());
            obj.addProperty("failedCount", report.failed().size());
            JsonArray pArr = new JsonArray();
            report.passed().forEach(pArr::add);
            JsonArray fArr = new JsonArray();
            report.failed().forEach(fArr::add);
            obj.add("passed", pArr);
            obj.add("failed", fArr);
            Files.writeString(out, GSON.toJson(obj) + "\n", StandardCharsets.UTF_8);
            LOGGER.info("[Beacon AutoTest] Wrote report to {}", out.toAbsolutePath());
        } catch (Exception e) {
            LOGGER.warn("[Beacon AutoTest] Failed to write report file: {}", e.getMessage());
        }
    }

    @FunctionalInterface
    private interface CheckAction {
        void run() throws Exception;
    }

    private static void runCheck(
            String name,
            List<String> passed,
            List<String> failed,
            CheckAction action
    ) {
        try {
            action.run();
            passed.add(name);
        } catch (Throwable t) {
            String msg = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
            failed.add(name + ": " + msg);
            LOGGER.error("[Beacon AutoTest] Check '{}' failed", name, t);
        }
    }

    private static JsonObject callSuccess(
            HttpClient http,
            String baseUrl,
            @Nullable String token,
            AtomicInteger seq,
            String method,
            @Nullable JsonObject params
    ) throws Exception {
        JsonObject envelope = callRpc(http, baseUrl, token, seq, method, params);
        if (!envelope.get("ok").getAsBoolean()) {
            throw new AssertionError(method + " returned error: " + envelope.get("error"));
        }
        JsonElement res = envelope.get("result");
        if (res == null || !res.isJsonObject()) {
            throw new AssertionError(method + " result is not a JSON object");
        }
        return res.getAsJsonObject();
    }

    private static JsonObject callError(
            HttpClient http,
            String baseUrl,
            @Nullable String token,
            AtomicInteger seq,
            String method,
            @Nullable JsonObject params
    ) throws Exception {
        JsonObject envelope = callRpc(http, baseUrl, token, seq, method, params);
        if (envelope.get("ok").getAsBoolean()) {
            throw new AssertionError(method + " unexpectedly succeeded: " + envelope.get("result"));
        }
        return envelope.getAsJsonObject("error");
    }

    private static JsonObject callRpc(
            HttpClient http,
            String baseUrl,
            @Nullable String token,
            AtomicInteger seq,
            String method,
            @Nullable JsonObject params
    ) throws Exception {
        JsonObject req = new JsonObject();
        req.addProperty("id", "val-" + seq.getAndIncrement());
        req.addProperty("method", method);
        req.add("params", params != null ? params : new JsonObject());
        req.addProperty("timeoutMs", 15000);

        HttpResponse<String> resp = postRaw(http, baseUrl + "/rpc", req.toString(), token);
        assertTrue(resp.statusCode() == 200, method + " HTTP status " + resp.statusCode() + ": " + resp.body());
        return JsonParser.parseString(resp.body()).getAsJsonObject();
    }

    private static HttpResponse<String> get(HttpClient http, String url) throws IOException, InterruptedException {
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(10))
                .GET()
                .build();
        return http.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private static HttpResponse<String> postRaw(
            HttpClient http,
            String url,
            String jsonBody,
            @Nullable String token
    ) throws IOException, InterruptedException {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(20))
                .header("Content-Type", "application/json; charset=utf-8")
                .POST(HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8));
        if (token != null && !token.isBlank()) {
            builder.header("Authorization", "Bearer " + token);
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static void verifyPngBase64(JsonObject screenshotResult) {
        String b64 = screenshotResult.get("imageBase64").getAsString();
        assertNonBlank(b64, "imageBase64");
        byte[] bytes = Base64.getDecoder().decode(b64);
        assertTrue(bytes.length > 64, "PNG bytes too small: " + bytes.length);
        assertTrue(
                bytes[0] == (byte) 0x89 && bytes[1] == 0x50 && bytes[2] == 0x4E && bytes[3] == 0x47,
                "Invalid PNG magic header"
        );
        int expectedW = screenshotResult.get("width").getAsInt();
        int expectedH = screenshotResult.get("height").getAsInt();
        assertTrue(expectedW > 0, "screenshot width <= 0");
        assertTrue(expectedH > 0, "screenshot height <= 0");
        // Verify PNG IHDR chunk dimensions match reported metadata
        int ihdrW = ((bytes[16] & 0xFF) << 24) | ((bytes[17] & 0xFF) << 16)
                | ((bytes[18] & 0xFF) << 8) | (bytes[19] & 0xFF);
        int ihdrH = ((bytes[20] & 0xFF) << 24) | ((bytes[21] & 0xFF) << 16)
                | ((bytes[22] & 0xFF) << 8) | (bytes[23] & 0xFF);
        assertEquals(expectedW, ihdrW, "PNG IHDR width");
        assertEquals(expectedH, ihdrH, "PNG IHDR height");
    }

    private static void runOnClientAndWait(Minecraft client, Runnable task) throws Exception {
        CompletableFuture<Void> cf = new CompletableFuture<>();
        client.execute(() -> {
            try {
                task.run();
                cf.complete(null);
            } catch (Throwable t) {
                cf.completeExceptionally(t);
            }
        });
        cf.get(5, TimeUnit.SECONDS);
    }

    private static void deleteDirectoryQuietly(Path dir) {
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                }
            });
        } catch (IOException ignored) {
        }
    }

    private static void notify(@Nullable Consumer<Component> feedback, Component msg) {
        if (feedback != null) {
            feedback.accept(msg);
        }
    }

    private static void assertTrue(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    private static void assertEquals(Object expected, Object actual, String label) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError(label + " mismatch: expected=" + expected + ", actual=" + actual);
        }
    }

    private static void assertNonBlank(String val, String label) {
        if (val == null || val.isBlank()) {
            throw new AssertionError(label + " is blank");
        }
    }

    public record ValidationReport(List<String> passed, List<String> failed) {
        public boolean isSuccess() {
            return failed.isEmpty();
        }
    }
}
