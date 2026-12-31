/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.ipc;

/**
 * Canonical IPC & MCP Bridge error codes defined in SPEC.md.
 */
public enum RpcErrorCode {
    UNAUTHORIZED,
    METHOD_NOT_FOUND,
    INVALID_PARAMS,
    AI_CONTROL_ABORTED,
    NOT_IN_WORLD,
    NO_ACTIVE_SCREEN,
    WIDGET_NOT_FOUND,
    BYTECODE_MODIFY_UNAVAILABLE,
    BYTECODE_PATCH_FAILED,
    MOD_NOT_AVAILABLE,
    CLIENT_THREAD_TIMEOUT,
    EXECUTION_ERROR,
    BRIDGE_MOD_UNREACHABLE,
    BRIDGE_TIMEOUT
}
