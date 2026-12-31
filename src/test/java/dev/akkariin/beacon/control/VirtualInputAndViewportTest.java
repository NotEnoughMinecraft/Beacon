/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.control;

import dev.akkariin.beacon.compat.BeaconCompat;
import dev.akkariin.beacon.config.BeaconConfig;
import dev.akkariin.beacon.ipc.RpcErrorCode;
import dev.akkariin.beacon.ipc.RpcException;
import dev.akkariin.beacon.safety.SafetyController;
import dev.akkariin.beacon.safety.SyntheticInputContext;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class VirtualInputAndViewportTest {

    @Test
    void validatesAndTracksVirtualViewportState() {
        ViewportController vp = new ViewportController();
        assertFalse(vp.isActive());

        vp.captureRealWindowSizeIfUnset(1280, 720);
        vp.captureRealFramebufferSizeIfUnset(1280, 720);
        vp.setVirtualViewport(1920, 1080, 2);

        assertTrue(vp.isActive());
        assertEquals(1920, vp.getVirtualWidth());
        assertEquals(1080, vp.getVirtualHeight());
        assertEquals(2, vp.getGuiScaleOverride());
        assertEquals(1280, vp.getRealWindowWidth(0));
        assertEquals(720, vp.getRealWindowHeight(0));

        // Later OS resize updates saved real size without clearing active virtual viewport
        vp.updateRealWindowSize(800, 600);
        vp.updateRealFramebufferSize(800, 600);
        assertEquals(1920, vp.getVirtualWidth());
        assertEquals(800, vp.getRealWindowWidth(0));

        vp.reset();
        assertFalse(vp.isActive());
        assertNull(vp.getGuiScaleOverride());
        assertEquals(800, vp.getRealFramebufferWidth(0));

        assertEquals(RpcErrorCode.INVALID_PARAMS,
                assertThrows(RpcException.class, () -> ViewportController.validateDimensions(100, 720)).getCode());
        assertEquals(RpcErrorCode.INVALID_PARAMS,
                assertThrows(RpcException.class, () -> ViewportController.validateDimensions(1280, 9999)).getCode());
        assertEquals(RpcErrorCode.INVALID_PARAMS,
                assertThrows(RpcException.class, () -> ViewportController.validateGuiScale(9)).getCode());
    }

    @Test
    void tracksVirtualInputsLeaseAndModifierIsolation() {
        BeaconConfig cfg = BeaconConfig.createDefault();
        SafetyController safety = new SafetyController(cfg);
        VirtualInputState vi = new VirtualInputState();
        try {
            // Before any AI activity, neither suppression nor background override triggers
            assertFalse(vi.shouldSuppressHostMouseGrab(cfg, safety, 1000L));
            assertFalse(vi.shouldRunInBackground(cfg, safety, 1000L));

            // Synthetic context immediately suppresses host mouse grab
            try (var ignored = SyntheticInputContext.enter()) {
                assertTrue(vi.shouldSuppressHostMouseGrab(cfg, safety, 1000L));
            }

            // Recent AI activity holds lease for DEFAULT_AI_LEASE_MS
            vi.recordAiActivity(10_000L);
            assertTrue(vi.shouldSuppressHostMouseGrab(cfg, safety, 15_000L));
            assertTrue(vi.shouldRunInBackground(cfg, safety, 15_000L));
            assertFalse(vi.shouldSuppressHostMouseGrab(cfg, safety, 10_000L + VirtualInputState.DEFAULT_AI_LEASE_MS + 1L));

            // Held virtual key keeps lease active indefinitely and drives virtual modifier flags
            vi.onKeyPress(225, "key.keyboard.left_shift");
            vi.onKeyPress(26, "key.keyboard.w");
            vi.onMouseButtonDown(0);
            assertTrue(vi.isKeyDown(225));
            assertTrue(vi.hasShiftDown(BeaconCompat.InputBackend.SDL3));
            assertFalse(vi.hasControlDown(BeaconCompat.InputBackend.SDL3));
            assertTrue(vi.shouldSuppressHostMouseGrab(cfg, safety, 999_999_999L));
            assertTrue(vi.getHeldNativeMouseButtons(BeaconCompat.InputBackend.SDL3).contains(1));
            assertTrue(vi.getHeldNativeMouseButtons(BeaconCompat.InputBackend.GLFW).contains(0));

            int sdlMask = vi.resolveModifierMask(BeaconCompat.InputBackend.SDL3, 0, false, true, false, false);
            assertEquals(0x0001 | 0x0040, sdlMask);
            int glfwMask = VirtualInputState.computeNativeModifierMask(BeaconCompat.InputBackend.GLFW, true, true, false, false);
            assertEquals(3, glfwMask);

            // Abort immediately disables host grab suppression and background auto-mode
            vi.markHostMouseGrabReleasedForAi();
            assertTrue(vi.isHostMouseGrabReleasedForAi());
            assertTrue(vi.consumeHostMouseGrabReleasedForAi());
            vi.recordMouseClick(320.0, 180.0, 0);
            assertTrue(vi.getLastMouseClickAtMs() > 0L);
            assertEquals(320.0, vi.getVirtualCursorX(), 1e-6);
            assertEquals(180.0, vi.getVirtualCursorY(), 1e-6);

            safety.triggerAbort("hotkey");
            assertFalse(vi.shouldSuppressHostMouseGrab(cfg, safety, 15_000L));
            assertFalse(vi.shouldRunInBackground(cfg, safety, 15_000L));
            vi.clearAll();
            assertFalse(vi.hasHeldInputs());
            assertFalse(vi.isVirtualMouseGrabbed());
            assertFalse(vi.isHostMouseGrabReleasedForAi());
            assertFalse(vi.shouldSuppressHostMouseGrab(cfg, safety, 15_000L));

            // Explicit overrides work as expected when not aborted
            safety.clearAbort();
            vi.setExplicitRunInBackground(true);
            vi.setExplicitNoHostMouseGrab(false);
            vi.setBackgroundFpsOverride(25);
            assertTrue(vi.shouldRunInBackground(cfg, safety, 999_999_999L));
            assertFalse(vi.shouldSuppressHostMouseGrab(cfg, safety, 10_000L));
            assertEquals(25, vi.getEffectiveBackgroundFps(cfg));
        } finally {
            safety.shutdown();
        }
    }
}
