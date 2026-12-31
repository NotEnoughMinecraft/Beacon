/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.ipc;

/**
 * Classifies whether an RPC method interferes with game/UI/input/config/bytecode/connection state.
 */
public enum ControlMode {
    /**
     * Non-interfering observation/read call. Does not activate the R5 anti-interference overlay
     * and remains allowed when AI control is aborted.
     */
    READ_ONLY,

    /**
     * Interferes with game/UI/input/config/bytecode/connection state. Must pass through
     * SafetyController.beginControl(...) and is rejected with AI_CONTROL_ABORTED when aborted.
     */
    MUTATING
}
