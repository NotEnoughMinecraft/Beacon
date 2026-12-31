/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.safety;

/**
 * Marks synthetic input dispatched by Beacon on the client thread so input-blocking
 * mixins allow AI-originated input through while blocking local human input.
 */
public final class SyntheticInputContext {

    private static final ThreadLocal<Integer> DEPTH = ThreadLocal.withInitial(() -> 0);

    private SyntheticInputContext() {
    }

    public static Guard enter() {
        DEPTH.set(DEPTH.get() + 1);
        return new Guard();
    }

    public static boolean isSynthetic() {
        return DEPTH.get() > 0;
    }

    public static int depth() {
        return DEPTH.get();
    }

    public static final class Guard implements AutoCloseable {
        private boolean closed = false;

        private Guard() {
        }

        @Override
        public void close() {
            if (!closed) {
                closed = true;
                int next = DEPTH.get() - 1;
                if (next <= 0) {
                    DEPTH.remove();
                } else {
                    DEPTH.set(next);
                }
            }
        }
    }
}
