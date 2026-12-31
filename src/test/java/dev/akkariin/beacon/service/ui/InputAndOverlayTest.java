/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.service.ui;

import com.google.gson.JsonObject;
import com.mojang.blaze3d.platform.InputConstants;
import dev.akkariin.beacon.compat.BeaconCompat;
import dev.akkariin.beacon.config.BeaconConfig;
import dev.akkariin.beacon.ipc.ClientThreadExecutor;
import dev.akkariin.beacon.ipc.RpcContext;
import dev.akkariin.beacon.ipc.RpcErrorCode;
import dev.akkariin.beacon.ipc.RpcException;
import dev.akkariin.beacon.ipc.RpcRequest;
import dev.akkariin.beacon.safety.SafetyController;
import dev.akkariin.beacon.safety.SafetyStateSnapshot;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonInfo;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class InputAndOverlayTest {

    @Test
    void resolvesKeyNamesAndAliasesToSdl3Scancodes() {
        InputService.ResolvedKey w = InputService.resolveKey("W", "name", BeaconCompat.InputBackend.SDL3);
        assertEquals(26, w.scancode());
        assertEquals('w', w.keycode());

        InputService.ResolvedKey keyW = InputService.resolveKey("key.keyboard.w", "name", BeaconCompat.InputBackend.SDL3);
        assertEquals(26, keyW.scancode());

        InputService.ResolvedKey ret = InputService.resolveKey("ENTER", "name", BeaconCompat.InputBackend.SDL3);
        assertEquals(40, ret.scancode());
        assertEquals(13, ret.keycode());

        InputService.ResolvedKey esc = InputService.resolveKey("KEY_ESCAPE", "name", BeaconCompat.InputBackend.SDL3);
        assertEquals(41, esc.scancode());
        assertEquals(27, esc.keycode());

        InputService.ResolvedKey f8 = InputService.resolveKey("F8", "name", BeaconCompat.InputBackend.SDL3);
        assertEquals(65, f8.scancode());

        InputService.ResolvedKey space = InputService.resolveKey("SPACE", "name", BeaconCompat.InputBackend.SDL3);
        assertEquals(44, space.scancode());
        assertEquals(32, space.keycode());
    }

    @Test
    void resolvesKeyNamesAndAliasesToGlfwKeyCodes() {
        InputService.ResolvedKey w = InputService.resolveKey("W", "name", BeaconCompat.InputBackend.GLFW);
        assertEquals(87, w.scancode());

        InputService.ResolvedKey ret = InputService.resolveKey("ENTER", "name", BeaconCompat.InputBackend.GLFW);
        assertEquals(257, ret.scancode());

        InputService.ResolvedKey esc = InputService.resolveKey("KEY_ESCAPE", "name", BeaconCompat.InputBackend.GLFW);
        assertEquals(256, esc.scancode());

        InputService.ResolvedKey f8 = InputService.resolveKey("F8", "name", BeaconCompat.InputBackend.GLFW);
        assertEquals(297, f8.scancode());

        InputService.ResolvedKey sdlToGlfw = InputService.resolveKey("26", "sdl_scancode", BeaconCompat.InputBackend.GLFW);
        assertEquals(87, sdlToGlfw.scancode());

        InputService.ResolvedKey glfwPassthrough = InputService.resolveKey("297", "glfw", BeaconCompat.InputBackend.GLFW);
        assertEquals(297, glfwPassthrough.scancode());
    }

    @Test
    void resolvesSdlScancodeAndGlfwMappings() {
        InputService.ResolvedKey sdl = InputService.resolveKey("26", "sdl_scancode", BeaconCompat.InputBackend.SDL3);
        assertEquals(26, sdl.scancode());
        assertEquals('w', sdl.keycode());

        // GLFW_KEY_W = 87 -> SDL_SCANCODE_W = 26
        InputService.ResolvedKey glfwW = InputService.resolveKey("87", "glfw", BeaconCompat.InputBackend.SDL3);
        assertEquals(26, glfwW.scancode());
        assertEquals('w', glfwW.keycode());

        // GLFW_KEY_ENTER = 257 -> SDL_SCANCODE_RETURN = 40
        InputService.ResolvedKey glfwEnter = InputService.resolveKey("257", "glfw", BeaconCompat.InputBackend.SDL3);
        assertEquals(40, glfwEnter.scancode());
        assertEquals(13, glfwEnter.keycode());

        // GLFW_KEY_F8 = 297 -> SDL_SCANCODE_F8 = 65
        InputService.ResolvedKey glfwF8 = InputService.resolveKey("297", "glfw", BeaconCompat.InputBackend.SDL3);
        assertEquals(65, glfwF8.scancode());
    }

    @Test
    void rejectsUnknownKeysAndEncodings() {
        RpcException badEncoding = assertThrows(
                RpcException.class,
                () -> InputService.resolveKey("W", "ps2")
        );
        assertEquals(RpcErrorCode.INVALID_PARAMS, badEncoding.getCode());

        RpcException badGlfw = assertThrows(
                RpcException.class,
                () -> InputService.resolveKey("99999", "glfw")
        );
        assertEquals(RpcErrorCode.INVALID_PARAMS, badGlfw.getCode());

        RpcException badSdl = assertThrows(
                RpcException.class,
                () -> InputService.resolveKey("not-a-number", "sdl_scancode")
        );
        assertEquals(RpcErrorCode.INVALID_PARAMS, badSdl.getCode());

        RpcException negativeSdl = assertThrows(
                RpcException.class,
                () -> InputService.resolveKey("-1", "sdl_scancode")
        );
        assertEquals(RpcErrorCode.INVALID_PARAMS, negativeSdl.getCode());
    }

    @Test
    void rejectsNonFiniteMouseCoordinatesAndScrolls() {
        InputService service = new InputService();
        ClientThreadExecutor exec = ClientThreadExecutor.directForTest();
        SafetyController safety = new SafetyController(BeaconConfig.createDefault());
        try {
            JsonObject nanMove = new JsonObject();
            nanMove.addProperty("action", "move");
            nanMove.addProperty("x", Double.NaN);
            nanMove.addProperty("y", 10.0);
            RpcContext nanCtx = new RpcContext(new RpcRequest("1", "beacon/input/mouse", nanMove, 1000L), exec, safety);
            RpcException nanEx = assertThrows(RpcException.class, () -> service.handleMouse(null, nanCtx));
            assertEquals(RpcErrorCode.INVALID_PARAMS, nanEx.getCode());

            JsonObject infDrag = new JsonObject();
            infDrag.addProperty("action", "drag");
            infDrag.addProperty("x", 0.0);
            infDrag.addProperty("y", 0.0);
            infDrag.addProperty("toX", Double.POSITIVE_INFINITY);
            infDrag.addProperty("toY", 50.0);
            RpcContext infCtx = new RpcContext(new RpcRequest("2", "beacon/input/mouse", infDrag, 1000L), exec, safety);
            RpcException infEx = assertThrows(RpcException.class, () -> service.handleMouse(null, infCtx));
            assertEquals(RpcErrorCode.INVALID_PARAMS, infEx.getCode());

            JsonObject infScroll = new JsonObject();
            infScroll.addProperty("action", "scroll");
            infScroll.addProperty("scrollY", Double.NEGATIVE_INFINITY);
            RpcContext scrollCtx = new RpcContext(new RpcRequest("3", "beacon/input/mouse", infScroll, 1000L), exec, safety);
            RpcException scrollEx = assertThrows(RpcException.class, () -> service.handleMouse(null, scrollCtx));
            assertEquals(RpcErrorCode.INVALID_PARAMS, scrollEx.getCode());

            RpcException scaleNan = assertThrows(
                    RpcException.class,
                    () -> InputService.scaleGuiToWindow(Double.NaN, 0.0, 1920, 1080, 960, 540)
            );
            assertEquals(RpcErrorCode.INVALID_PARAMS, scaleNan.getCode());
        } finally {
            safety.shutdown();
            exec.shutdown();
        }
    }

    @Test
    void scalesGuiCoordsToWindowPixels() {
        // 1920x1080 screen with GUI scale 2 -> 960x540 GUI space
        InputService.WindowCoords scaled = InputService.scaleGuiToWindow(100.0, 50.0, 1920, 1080, 960, 540);
        assertEquals(200.0, scaled.x(), 1e-6);
        assertEquals(100.0, scaled.y(), 1e-6);

        assertEquals(0, InputService.clampHoldMs(-10));
        assertEquals(InputService.MAX_HOLD_MS, InputService.clampHoldMs(20000));
        assertEquals(5000, InputService.clampHoldMs(5000));
        assertEquals(InputService.DEFAULT_DRAG_STEPS, InputService.clampSteps(0));
        assertEquals(InputService.MAX_DRAG_STEPS, InputService.clampSteps(500));
    }

    @Test
    void buildsSafetyOverlayModelAcrossAllStates() {
        long now = 100_000L;
        SafetyStateSnapshot idle = new SafetyStateSnapshot(
                SafetyController.State.IDLE, false, null, 0L, false, null, null, 0L, 0L, 0L, "F8"
        );
        SafetyOverlayRenderer.OverlayModel idleModel = SafetyOverlayRenderer.buildOverlayModel(idle, now);
        assertEquals(SafetyOverlayRenderer.OverlayMode.NONE, idleModel.mode());

        SafetyStateSnapshot active = new SafetyStateSnapshot(
                SafetyController.State.ACTIVE_CONTROL, false, null, 0L, true,
                "beacon/input/mouse (action=click)", null, 0L, now + 12_500L, now, "F8"
        );
        SafetyOverlayRenderer.OverlayModel activeModel = SafetyOverlayRenderer.buildOverlayModel(active, now);
        assertEquals(SafetyOverlayRenderer.OverlayMode.ACTIVE_CONTROL, activeModel.mode());
        assertFalse(activeModel.title().isBlank());
        assertFalse(activeModel.subtitle().isBlank());
        assertNotNull(activeModel.detail());
        assertTrue(activeModel.detail().contains("beacon/input/mouse"));
        assertTrue(activeModel.hint().contains("F8"));
        assertNotNull(activeModel.remainingBadge());
        assertTrue(activeModel.remainingBadge().contains("13"));

        SafetyStateSnapshot aborted = new SafetyStateSnapshot(
                SafetyController.State.ABORTED, true, "hotkey", 12345L, false, null, null, 0L, 0L, 0L, "F9"
        );
        SafetyOverlayRenderer.OverlayModel abortedModel = SafetyOverlayRenderer.buildOverlayModel(aborted, now);
        assertEquals(SafetyOverlayRenderer.OverlayMode.ABORTED, abortedModel.mode());
        assertTrue(abortedModel.title().contains("/beacon unlock"));
        assertFalse(abortedModel.title().contains("F9"), "Paused pill must instruct /beacon unlock rather than hotkey toggle");
        assertTrue(abortedModel.hint().contains("/beacon unlock"));
    }

    @Test
    void mapsLogicalMouseButtonsForGlfwAndSdl3() {
        assertEquals(0, InputService.toGlfwMouseButton(0)); // left
        assertEquals(1, InputService.toGlfwMouseButton(1)); // right
        assertEquals(2, InputService.toGlfwMouseButton(2)); // middle
        assertEquals(1, InputService.toSdlMouseButton(0)); // left
        assertEquals(3, InputService.toSdlMouseButton(1)); // right
        assertEquals(2, InputService.toSdlMouseButton(2)); // middle
        int expectedNativeLeft = BeaconCompat.get().inputBackend() == BeaconCompat.InputBackend.SDL3 ? 1 : 0;
        assertEquals(expectedNativeLeft, InputService.toNativeMouseButton(0));
        assertEquals(RpcErrorCode.INVALID_PARAMS,
                assertThrows(RpcException.class, () -> InputService.toSdlMouseButton(-1)).getCode());
        assertEquals(RpcErrorCode.INVALID_PARAMS,
                assertThrows(RpcException.class, () -> InputService.toSdlMouseButton(3)).getCode());
        assertEquals(RpcErrorCode.INVALID_PARAMS,
                assertThrows(RpcException.class, () -> InputService.toGlfwMouseButton(-1)).getCode());
    }

    @Test
    void matchesProtectedAbortKeyEventForDefaultF8() {
        assertTrue(BeaconKeyMappings.isProtectedMapping(BeaconKeyMappings.ABORT_AI));
        assertTrue(BeaconKeyMappings.matchesAbortKey(
                BeaconCompat.get().createKeyEvent(InputConstants.KEY_F8, 0, 0, false)));
        assertFalse(BeaconKeyMappings.matchesAbortKey(
                BeaconCompat.get().createKeyEvent(InputConstants.KEY_W, 0, 0, false)));
        assertFalse(BeaconKeyMappings.matchesAbortMouse(new MouseButtonInfo(99, 0)));
    }
}
