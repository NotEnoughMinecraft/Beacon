/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.integration;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import dev.akkariin.beacon.ipc.ControlMode;

import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Immutable metadata descriptor for a dynamic tool registered by a Fabric mod.
 */
public final class ModToolDefinition {

    private static final Pattern MOD_ID_PATTERN = Pattern.compile("^[a-z0-9][a-z0-9_.-]*$");
    private static final Pattern TOOL_NAME_PATTERN = Pattern.compile("^[a-zA-Z0-9][a-zA-Z0-9_.-]*$");

    private final String modId;
    private final String toolName;
    private final String description;
    private final ControlMode mode;
    private final JsonObject inputSchema;

    public ModToolDefinition(
            String modId,
            String toolName,
            String description,
            ControlMode mode,
            JsonObject inputSchema
    ) {
        String normalizedModId = requirePattern(modId, "modId", MOD_ID_PATTERN);
        String normalizedToolName = requirePattern(toolName, "toolName", TOOL_NAME_PATTERN);
        this.modId = normalizedModId;
        this.toolName = normalizedToolName;
        this.description = description != null ? description.trim() : "";
        this.mode = Objects.requireNonNull(mode, "mode");
        this.inputSchema = normalizeSchema(inputSchema);
    }

    public String modId() {
        return modId;
    }

    public String toolName() {
        return toolName;
    }

    public String fullName() {
        return modId + ":" + toolName;
    }

    public String description() {
        return description;
    }

    public ControlMode mode() {
        return mode;
    }

    public boolean readOnly() {
        return mode == ControlMode.READ_ONLY;
    }

    public JsonObject inputSchema() {
        return inputSchema.deepCopy();
    }

    public JsonObject toJson(boolean includeSchema) {
        JsonObject obj = new JsonObject();
        obj.addProperty("name", fullName());
        obj.addProperty("modId", modId);
        obj.addProperty("toolName", toolName);
        obj.addProperty("description", description);
        obj.addProperty("mode", mode.name());
        obj.addProperty("readOnly", readOnly());
        if (includeSchema) {
            obj.add("inputSchema", inputSchema.deepCopy());
        }
        return obj;
    }

    private static String requirePattern(String raw, String field, Pattern pattern) {
        if (raw == null) {
            throw new IllegalArgumentException("Parameter '" + field + "' must not be null");
        }
        String trimmed = raw.trim();
        if (!pattern.matcher(trimmed).matches()) {
            throw new IllegalArgumentException(
                    "Invalid " + field + " '" + raw + "': must match " + pattern.pattern()
            );
        }
        return trimmed;
    }

    private static JsonObject normalizeSchema(JsonObject raw) {
        if (raw == null) {
            JsonObject fallback = new JsonObject();
            fallback.addProperty("type", "object");
            fallback.add("properties", new JsonObject());
            return fallback;
        }
        JsonObject copy = raw.deepCopy();
        if (copy.has("type")) {
            JsonElement typeEl = copy.get("type");
            if (!typeEl.isJsonPrimitive() || !"object".equals(typeEl.getAsString())) {
                throw new IllegalArgumentException("inputSchema.type must be 'object'");
            }
        } else {
            copy.addProperty("type", "object");
        }
        if (!copy.has("properties")) {
            copy.add("properties", new JsonObject());
        }
        return copy;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof ModToolDefinition that)) return false;
        return modId.equals(that.modId)
                && toolName.equals(that.toolName)
                && description.equals(that.description)
                && mode == that.mode
                && inputSchema.equals(that.inputSchema);
    }

    @Override
    public int hashCode() {
        return Objects.hash(modId, toolName, description, mode, inputSchema);
    }

    @Override
    public String toString() {
        return fullName() + "[" + mode + "]";
    }
}
