package dev.akkariin.beacon.control;

import com.mojang.blaze3d.platform.Window;
import dev.akkariin.beacon.client.BeaconClient;
import dev.akkariin.beacon.compat.BeaconCompat;
import dev.akkariin.beacon.config.BeaconConfig;
import dev.akkariin.beacon.mixin.render.MouseHandlerAccessor;
import dev.akkariin.beacon.safety.SafetyController;
import dev.akkariin.beacon.service.ui.InputService;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;

/**
 * Lightweight static bridge exposing Beacon's active {@link VirtualInputState} and
 * {@link ViewportController} to Mixins cleanly across MC 26.1–26.4.
 */
public final class BeaconRuntime {

    private static volatile VirtualInputState virtualInput = new VirtualInputState();
    private static volatile ViewportController viewport = new ViewportController();

    private BeaconRuntime() {
    }

    public static VirtualInputState virtualInput() {
        return virtualInput;
    }

    public static ViewportController viewport() {
        return viewport;
    }

    public static void resetForTests() {
        virtualInput = new VirtualInputState();
        viewport = new ViewportController();
    }

    public static void install(VirtualInputState inputState, ViewportController viewportController) {
        if (inputState != null) {
            virtualInput = inputState;
        }
        if (viewportController != null) {
            viewport = viewportController;
        }
    }

    private static BeaconConfig activeConfig() {
        return BeaconClient.isInitialized() ? BeaconClient.getInstance().getConfig() : null;
    }

    private static SafetyController activeSafety() {
        return BeaconClient.isInitialized() ? BeaconClient.getInstance().getSafetyController() : null;
    }

    public static boolean shouldSuppressHostMouseGrab() {
        if (!BeaconClient.isInitialized()) {
            return false;
        }
        return virtualInput.shouldSuppressHostMouseGrab(activeConfig(), activeSafety());
    }

    public static boolean shouldRunInBackground() {
        if (!BeaconClient.isInitialized()) {
            return false;
        }
        return virtualInput.shouldRunInBackground(activeConfig(), activeSafety());
    }

    public static boolean isVirtualInputIsolating() {
        if (!BeaconClient.isInitialized()) {
            return false;
        }
        return virtualInput.isVirtualInputIsolating(activeConfig(), activeSafety());
    }

    public static boolean isVirtualKeyDown(int nativeKeyCode) {
        return virtualInput.isKeyDown(nativeKeyCode);
    }

    public static Integer getBackgroundFpsOverride() {
        if (!BeaconClient.isInitialized()) {
            return null;
        }
        return virtualInput.getEffectiveBackgroundFps(activeConfig());
    }

    public static boolean isVirtualViewportActive() {
        return viewport.isActive();
    }

    public static Integer getGuiScaleOverride() {
        return viewport.getGuiScaleOverride();
    }

    public static boolean hasShiftDown() {
        return virtualInput.hasShiftDown(BeaconCompat.get().inputBackend());
    }

    public static boolean hasControlDown() {
        return virtualInput.hasControlDown(BeaconCompat.get().inputBackend());
    }

    public static boolean hasAltDown() {
        return virtualInput.hasAltDown(BeaconCompat.get().inputBackend());
    }

    /**
     * Releases any native OS mouse lock/relative mode on the Minecraft window without warping the host cursor.
     */
    public static void ensureHostMouseReleased(Minecraft client) {
        if (client == null) {
            return;
        }
        Runnable releaseTask = () -> {
            Window window = client.getWindow();
            if (window != null) {
                BeaconCompat.get().releaseHostMouseGrab(window);
            }
            if (client.mouseHandler instanceof MouseHandlerAccessor acc && acc.beacon$isMouseGrabbed()) {
                virtualInput.setVirtualMouseGrabbed(true);
                virtualInput.markHostMouseGrabReleasedForAi();
            }
        };
        if (client.isSameThread()) {
            releaseTask.run();
        } else {
            client.execute(releaseTask);
        }
    }

    public static void markAiActivityAndReleaseHostGrab(Minecraft client) {
        virtualInput.recordAiActivity();
        if (shouldSuppressHostMouseGrab()) {
            ensureHostMouseReleased(client);
        }
    }

    /**
     * Cleanly hands input and OS mouse-grab state back to the human player when AI control ends
     * (by explicit release, lease timeout, or player pause/abort).
     */
    public static void onAiControlEnded(Minecraft client, boolean aborted) {
        boolean hadSuppressedGrab = virtualInput.consumeHostMouseGrabReleasedForAi();
        virtualInput.clearAiLease();
        if (client == null) {
            virtualInput.clearAll();
            return;
        }
        Runnable restoreTask = () -> {
            InputService.releaseAllVirtualInputs(client);
            virtualInput.clearAll();
            if (aborted) {
                KeyMapping.releaseAll();
            }
            if (hadSuppressedGrab && client.mouseHandler instanceof MouseHandlerAccessor acc && acc.beacon$isMouseGrabbed()) {
                // Clear the unsynced virtual grab so Minecraft's mouseGrabbed matches OS cursor state.
                acc.beacon$setMouseGrabbed(false);
                if (client.isWindowActive()
                        && client.level != null
                        && BeaconCompat.get().getScreen(client) == null) {
                    // Window is actively focused in-world: restore native OS relative mouse lock immediately.
                    client.mouseHandler.grabMouse();
                }
            }
        };
        if (client.isSameThread()) {
            restoreTask.run();
        } else {
            client.execute(restoreTask);
        }
    }
}
