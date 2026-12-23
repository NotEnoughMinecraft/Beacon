package dev.akkariin.beacon.safety;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * AutoCloseable lease representing an active MUTATING RPC call inside {@link SafetyController}.
 */
public final class ControlGuard implements AutoCloseable {

    private final SafetyController controller;
    private final String action;
    private final AtomicBoolean released = new AtomicBoolean(false);

    ControlGuard(SafetyController controller, String action) {
        this.controller = controller;
        this.action = action;
    }

    public String getAction() {
        return action;
    }

    public boolean isReleased() {
        return released.get();
    }

    @Override
    public void close() {
        if (released.compareAndSet(false, true)) {
            controller.releaseControl(this);
        }
    }
}
