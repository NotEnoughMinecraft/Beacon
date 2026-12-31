/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.safety;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * AutoCloseable lease representing an active MUTATING RPC call inside {@link SafetyController}.
 */
public final class ControlGuard implements AutoCloseable {

    private final SafetyController controller;
    private final String action;
    private final boolean tracksActiveCount;
    private final AtomicBoolean released = new AtomicBoolean(false);

    ControlGuard(SafetyController controller, String action) {
        this(controller, action, true);
    }

    ControlGuard(SafetyController controller, String action, boolean tracksActiveCount) {
        this.controller = controller;
        this.action = action;
        this.tracksActiveCount = tracksActiveCount;
    }

    public String getAction() {
        return action;
    }

    public boolean isReleased() {
        return released.get();
    }

    @Override
    public void close() {
        if (released.compareAndSet(false, true) && tracksActiveCount) {
            controller.releaseControl(this);
        }
    }
}
