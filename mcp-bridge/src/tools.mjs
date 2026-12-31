/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

import fs from "node:fs/promises";
import path from "node:path";
import crypto from "node:crypto";
import { fileURLToPath } from "node:url";
import { IpcRpcError } from "./ipc-client.mjs";
import { createPtcRuntime } from "./ptc-runtime.mjs";

const MODULE_DIR = path.dirname(fileURLToPath(import.meta.url));
const DEFAULT_SKILLS_DIR = path.resolve(MODULE_DIR, "../../.agents/skills/beacon");
const MAX_SKILL_BYTES = 512 * 1024;

const CONTROL_MODES = {
  READ_ONLY: "READ_ONLY",
  MUTATING: "MUTATING"
};

const INSTANCE_ID_SCHEMA = {
  type: "string",
  description: "Target Beacon instance ID. Leave empty when only one instance is registered; required when multiple instances are registered."
};

const IMAGE_PARAM_KEYS = ["includeOverlay", "scale", "maxWidth", "maxHeight", "crop"];

const IMAGE_TRANSFORM_SCHEMA_PROPERTIES = {
  includeOverlay: {
    type: "boolean",
    default: false,
    description: "Whether to include the Beacon R5 safety overlay in the captured frame (defaults to false so screenshots are clean)."
  },
  scale: {
    type: "number",
    exclusiveMinimum: 0,
    maximum: 1,
    description: "Optional downscale factor in (0, 1] applied after any crop (preserves aspect ratio)."
  },
  maxWidth: {
    type: "integer",
    minimum: 1,
    maximum: 7680,
    description: "Optional maximum output width in pixels (only downscales, preserves aspect ratio)."
  },
  maxHeight: {
    type: "integer",
    minimum: 1,
    maximum: 4320,
    description: "Optional maximum output height in pixels (only downscales, preserves aspect ratio)."
  },
  crop: {
    type: "object",
    additionalProperties: false,
    required: ["x", "y", "width", "height"],
    description: "Optional crop rectangle applied before downscaling. Partially out-of-bounds right/bottom edges are clamped and reported in metadata.",
    properties: {
      x: { type: "number", minimum: 0, description: "Left coordinate (>= 0)." },
      y: { type: "number", minimum: 0, description: "Top coordinate (>= 0)." },
      width: { type: "number", exclusiveMinimum: 0, description: "Crop width (> 0)." },
      height: { type: "number", exclusiveMinimum: 0, description: "Crop height (> 0)." },
      coordMode: {
        type: "string",
        enum: ["pixel", "gui"],
        default: "pixel",
        description: "Coordinate space for x/y/width/height: 'pixel' (framebuffer pixels, default) or 'gui' (Minecraft GUI-scaled units matching beacon_screen_inspect widgets)."
      }
    }
  }
};

export function createToolRegistry(options = {}) {
  const workspaceDir = path.resolve(
    options.workspaceDir || process.env.BEACON_MCP_WORKSPACE_DIR || process.cwd()
  );
  const defaultLogDir = path.resolve(
    options.logDir || process.env.BEACON_MCP_LOG_DIR || path.join(workspaceDir, "beacon-logs")
  );
  const logBaseDir = path.resolve(
    options.logDir || process.env.BEACON_MCP_LOG_DIR || workspaceDir
  );
  const defaultBytecodeDir = path.resolve(
    options.bytecodeDir || process.env.BEACON_MCP_BYTECODE_DIR || path.join(workspaceDir, "beacon-bytecode")
  );
  const bytecodeBaseDir = path.resolve(
    options.bytecodeDir || process.env.BEACON_MCP_BYTECODE_DIR || workspaceDir
  );

  const remote = options.remote === true;
  const isPtcAllowed = () => (typeof options.allowPtc === "function" ? options.allowPtc() !== false : options.allowPtc !== false);
  const resolveSkillsDir = () => {
    const raw = typeof options.skillsDir === "function" ? options.skillsDir() : options.skillsDir;
    return path.resolve(raw || process.env.BEACON_SKILLS_DIR || DEFAULT_SKILLS_DIR);
  };

  const ptcRuntime = createPtcRuntime();
  const toolDefs = buildToolDefinitions();
  const toolMap = new Map(toolDefs.map((t) => [t.name, t]));

  const registry = {
    listTools,
    callTool,
    getToolNames: () => toolDefs.map((t) => t.name)
  };

  function listTools() {
    const allowPtc = isPtcAllowed();
    return toolDefs
      .filter((t) => allowPtc || (t.name !== "beacon_eval" && t.name !== "beacon_run"))
      .map(({ name, description, inputSchema, annotations, requiresInstance }) => ({
        name,
        description,
        inputSchema: requiresInstance === false ? inputSchema : withInstanceIdSchema(inputSchema),
        annotations
      }));
  }

  async function callTool(name, rawArgs, ipcClientOrManager, callCtx = {}) {
    if (!isPtcAllowed() && (name === "beacon_eval" || name === "beacon_run")) {
      throw new IpcRpcError("INVALID_PARAMS", `${name} is disabled on this relay server`);
    }
    const tool = toolMap.get(name);
    if (!tool) {
      throw new IpcRpcError("METHOD_NOT_FOUND", `Unknown MCP tool: ${name}`, { tool: name });
    }

    const rawNormalized = normalizeArgs(rawArgs);
    const insidePtc = callCtx?.insidePtc === true;
    const toolRequiresInstance = tool.requiresInstance !== false;

    if (insidePtc) {
      if (Object.prototype.hasOwnProperty.call(rawNormalized, "instanceId")) {
        throw new IpcRpcError(
          "INVALID_PARAMS",
          "Tools called inside PTC cannot accept 'instanceId'; pass 'instanceId' to beacon_eval or beacon_run instead",
          { tool: name, forbiddenField: "instanceId" }
        );
      }
      if (!toolRequiresInstance && name !== "beacon_read_skill") {
        throw new IpcRpcError("INVALID_PARAMS", `Tool '${name}' is not allowed inside PTC sandbox`, { tool: name });
      }
    }

    let rawWithoutInstance = rawNormalized;
    let rawInstanceId;
    if (!insidePtc && toolRequiresInstance) {
      rawInstanceId = rawNormalized.instanceId;
      if (rawInstanceId !== undefined && rawInstanceId !== null && typeof rawInstanceId !== "string") {
        throw new IpcRpcError("INVALID_PARAMS", `Invalid type for 'instanceId' in tool '${name}': expected string`, {
          tool: name,
          field: "instanceId",
          expectedType: "string",
          actualType: describeValueType(rawInstanceId)
        });
      }
      if (Object.prototype.hasOwnProperty.call(rawNormalized, "instanceId")) {
        rawWithoutInstance = { ...rawNormalized };
        delete rawWithoutInstance.instanceId;
      }
    }

    const args = stripOptionalNulls(
      tool.inputSchema,
      rawWithoutInstance,
      new Set(tool.requiredFields ?? tool.inputSchema?.required ?? [])
    );
    validateRequiredAndTypes(tool, args);

    const isManager = typeof ipcClientOrManager?.resolveInstanceFresh === "function";
    let instanceManager = isManager ? ipcClientOrManager : null;
    let resolvedTarget = null;
    let targetIpcClient = null;

    if (!toolRequiresInstance) {
      targetIpcClient = isManager ? null : ipcClientOrManager;
    } else if (isManager) {
      resolvedTarget = await ipcClientOrManager.resolveInstanceFresh(rawInstanceId);
      targetIpcClient = resolvedTarget.ipcClient;
    } else {
      targetIpcClient = ipcClientOrManager;
      resolvedTarget = {
        instanceId: callCtx?.instanceId ?? "default",
        displayName: callCtx?.displayName ?? null,
        ipcClient: ipcClientOrManager,
        recordHealth: null,
        getConnectionMetadata: (t) => ipcClientOrManager.getConnectionMetadata(t)
      };
    }

    const execCtx = {
      workspaceDir,
      defaultLogDir,
      logBaseDir,
      defaultBytecodeDir,
      bytecodeBaseDir,
      remote,
      getSkillsDir: resolveSkillsDir,
      toolRegistry: registry,
      ptcRuntime,
      readOnlyOnly: callCtx?.readOnlyOnly === true,
      instanceManager,
      instanceId: resolvedTarget?.instanceId ?? null,
      get displayName() {
        return resolvedTarget?.displayName ?? null;
      },
      recordHealth: resolvedTarget?.recordHealth ?? null,
      getConnectionMetadata: resolvedTarget?.getConnectionMetadata ?? null
    };

    try {
      if (tool.execute) {
        return await tool.execute(args, targetIpcClient, execCtx);
      }

      const rpcMethod = typeof tool.resolveRpcMethod === "function"
        ? tool.resolveRpcMethod(args)
        : tool.rpcMethod;

      const rpcParams = typeof tool.buildParams === "function"
        ? tool.buildParams(args)
        : args;

      const callOptions = typeof tool.resolveCallOptions === "function"
        ? tool.resolveCallOptions(args)
        : tool.callOptions;

      const result = await targetIpcClient.callRpc(rpcMethod, rpcParams, callOptions);
      return textJsonResult(result);
    } catch (err) {
      if (
        err instanceof IpcRpcError &&
        instanceManager?.hasMultiple?.() &&
        resolvedTarget &&
        err.code !== "INSTANCE_REQUIRED" &&
        err.code !== "INSTANCE_NOT_FOUND"
      ) {
        if (err.details === undefined) {
          err.details = {
            instanceId: resolvedTarget.instanceId,
            displayName: resolvedTarget.displayName
          };
        } else if (err.details && typeof err.details === "object" && !Array.isArray(err.details)) {
          err.details = {
            instanceId: resolvedTarget.instanceId,
            displayName: resolvedTarget.displayName,
            ...err.details
          };
        }
      }
      throw err;
    }
  }

  return registry;
}

function buildToolDefinitions() {
  return [
    // =========================================================================
    // Multi-Instance Discovery
    // =========================================================================
    {
      name: "beacon_list_instances",
      description: "List all registered Beacon Minecraft instances with their display names, instance IDs, online status, version, in-world state, and safety summaries. Use each instance's displayName when asking the user which instance to target.",
      annotations: { readOnlyHint: true, mode: CONTROL_MODES.READ_ONLY },
      requiresInstance: false,
      inputSchema: {
        type: "object",
        additionalProperties: false,
        properties: {
          refresh: {
            type: "boolean",
            default: true,
            description: "If true, probe all registered instances before returning their status and display names."
          }
        }
      },
      async execute(args, _ipcClient, ctx) {
        const refresh = args.refresh !== false;
        const instances = ctx.instanceManager
          ? await ctx.instanceManager.listInstances({ refresh })
          : [];
        return textJsonResult({
          count: instances.length,
          multipleRegistered: instances.length > 1,
          instances
        });
      }
    },

    // =========================================================================
    // R1 — Observation, State Queries & Core Control
    // =========================================================================
    {
      name: "beacon_health",
      description: "Check Beacon Minecraft mod IPC health, version, active screen, safety abort state, and bridge connection metadata.",
      annotations: { readOnlyHint: true, mode: CONTROL_MODES.READ_ONLY },
      inputSchema: {
        type: "object",
        additionalProperties: false,
        properties: {
          viaRpc: {
            type: "boolean",
            description: "If true, query POST /rpc beacon/health instead of GET /health."
          }
        }
      },
      async execute(args, ipcClient, ctx) {
        if (args.viaRpc === true) {
          const startedAt = Date.now();
          const result = await ipcClient.callRpc("beacon/health", {});
          const target = await ipcClient.resolveTarget();
          const latencyMs = Date.now() - startedAt;
          const baseMeta = ipcClient.getConnectionMetadata(target);
          ctx.recordHealth?.(result, { ...baseMeta, latencyMs });
          const bridgeMeta = ctx.getConnectionMetadata ? ctx.getConnectionMetadata(target) : baseMeta;
          return textJsonResult({
            ...result,
            bridge: {
              ...bridgeMeta,
              latencyMs
            }
          });
        }
        const { health, meta } = await ipcClient.getHealth();
        ctx.recordHealth?.(health, meta);
        const bridgeMeta = ctx.getConnectionMetadata ? ctx.getConnectionMetadata() : meta;
        return textJsonResult({
          ...health,
          bridge: {
            ...meta,
            ...bridgeMeta,
            latencyMs: meta.latencyMs
          }
        });
      }
    },
    {
      name: "beacon_get_player",
      description: "Get local Minecraft player state: position, velocity, rotation, health, food, XP, gameMode, dimension, movement flags, hands, and active effects.",
      rpcMethod: "beacon/player/get",
      annotations: { readOnlyHint: true, mode: CONTROL_MODES.READ_ONLY },
      inputSchema: {
        type: "object",
        additionalProperties: false,
        properties: {}
      }
    },
    {
      name: "beacon_get_world",
      description: "Get current world state: dimension, time, weather, loaded chunks, crosshair hitResult, and nearby entities.",
      rpcMethod: "beacon/world/get",
      annotations: { readOnlyHint: true, mode: CONTROL_MODES.READ_ONLY },
      inputSchema: {
        type: "object",
        additionalProperties: false,
        properties: {
          entityRadius: { type: "number", minimum: 1, maximum: 128, default: 32 },
          entityLimit: { type: "integer", minimum: 1, maximum: 500, default: 50 },
          entityType: { type: "string", description: "Optional entity type id or substring filter." }
        }
      }
    },
    {
      name: "beacon_get_blocks",
      description: "Inspect loaded client-side blocks at a single (x, y, z) coordinate, a bounding box (from/to, max volume 4096), or a cube around the player/center (radius 0..8). Read-only observation helper.",
      rpcMethod: "beacon/world/blocks",
      annotations: { readOnlyHint: true, mode: CONTROL_MODES.READ_ONLY },
      inputSchema: {
        type: "object",
        additionalProperties: false,
        properties: {
          x: { type: "integer" },
          y: { type: "integer" },
          z: { type: "integer" },
          from: {
            type: "object",
            additionalProperties: false,
            required: ["x", "y", "z"],
            properties: { x: { type: "integer" }, y: { type: "integer" }, z: { type: "integer" } }
          },
          to: {
            type: "object",
            additionalProperties: false,
            required: ["x", "y", "z"],
            properties: { x: { type: "integer" }, y: { type: "integer" }, z: { type: "integer" } }
          },
          center: {
            type: "object",
            additionalProperties: false,
            required: ["x", "y", "z"],
            properties: { x: { type: "integer" }, y: { type: "integer" }, z: { type: "integer" } }
          },
          radius: { type: "integer", minimum: 0, maximum: 8, default: 3 },
          excludeAir: { type: "boolean", default: false },
          filter: { type: "string", description: "Optional substring filter on block ID." },
          limit: { type: "integer", minimum: 1, maximum: 512, default: 256 }
        }
      }
    },
    {
      name: "beacon_get_inventory",
      description: "Get player inventory slots (0..40), armor, offhand, selected hotbar slot, and any open container menu slots.",
      rpcMethod: "beacon/inventory/get",
      annotations: { readOnlyHint: true, mode: CONTROL_MODES.READ_ONLY },
      inputSchema: {
        type: "object",
        additionalProperties: false,
        properties: {}
      }
    },
    {
      name: "beacon_get_performance",
      description: "Get client FPS, frame time, integrated server MSPT/TPS (if singleplayer), JVM heap/non-heap memory, and thread count.",
      rpcMethod: "beacon/performance/get",
      annotations: { readOnlyHint: true, mode: CONTROL_MODES.READ_ONLY },
      inputSchema: {
        type: "object",
        additionalProperties: false,
        properties: {}
      }
    },
    {
      name: "beacon_get_mods",
      description: "List all loaded Fabric mods (id, name, version, authors, environment) and soft-integration status.",
      rpcMethod: "beacon/mods/list",
      annotations: { readOnlyHint: true, mode: CONTROL_MODES.READ_ONLY },
      inputSchema: {
        type: "object",
        additionalProperties: false,
        properties: {}
      }
    },
    {
      name: "beacon_get_registries",
      description: "Query Minecraft built-in registries (block, item, entity_type, biome, mob_effect, enchantment, data_component_type) with pagination and filter.",
      rpcMethod: "beacon/registries/query",
      annotations: { readOnlyHint: true, mode: CONTROL_MODES.READ_ONLY },
      requiredFields: ["registry"],
      inputSchema: {
        type: "object",
        additionalProperties: false,
        required: ["registry"],
        properties: {
          registry: {
            type: "string",
            enum: ["block", "item", "entity_type", "biome", "mob_effect", "enchantment", "data_component_type"]
          },
          filter: { type: "string" },
          offset: { type: "integer", minimum: 0, default: 0 },
          limit: { type: "integer", minimum: 1, maximum: 500, default: 100 }
        }
      }
    },
    {
      name: "beacon_player_control",
      description: "Perform direct player actions (set_hotbar_slot, look_at, attack_entity, interact_entity, swing_hand, disconnect). Guarded by R5 safety lock.",
      rpcMethod: "beacon/player/control",
      annotations: { readOnlyHint: false, mode: CONTROL_MODES.MUTATING },
      requiredFields: ["action"],
      inputSchema: {
        type: "object",
        additionalProperties: false,
        required: ["action"],
        properties: {
          action: {
            type: "string",
            enum: ["set_hotbar_slot", "look_at", "attack_entity", "interact_entity", "swing_hand", "disconnect"]
          },
          slot: { type: "integer", minimum: 0, maximum: 8 },
          x: { type: "number" },
          y: { type: "number" },
          z: { type: "number" },
          yaw: { type: "number" },
          pitch: { type: "number" },
          entityId: { type: "integer" },
          uuid: { type: "string" },
          hand: { type: "string", enum: ["main", "off"] },
          reason: { type: "string" }
        }
      }
    },

    // =========================================================================
    // R2 — Screenshot, Screen Object Inspection/Control, Computer-Use Input & KeyMappings
    // =========================================================================
    {
      name: "beacon_screenshot",
      description: "Capture the Minecraft client framebuffer as a PNG image and return an MCP image content block plus screen/resolution metadata. Supports optional cropping (pixel or GUI coords), downscaling (scale/maxWidth/maxHeight, aspect-ratio preserving), and writing the resulting PNG to savePath inside the MCP workspace.",
      annotations: { readOnlyHint: true, mode: CONTROL_MODES.READ_ONLY },
      inputSchema: {
        type: "object",
        additionalProperties: false,
        properties: {
          savePath: {
            type: "string",
            description: "Optional relative path within the MCP workspace where the PNG should also be saved."
          },
          ...IMAGE_TRANSFORM_SCHEMA_PROPERTIES
        }
      },
      async execute(args, ipcClient, ctx) {
        let resolvedSavePath = null;
        if (args.savePath !== undefined) {
          if (ctx.remote) {
            throw new IpcRpcError("INVALID_PARAMS", "savePath is disabled in remote relay mode");
          }
          if (typeof args.savePath !== "string" || args.savePath.trim().length === 0) {
            throw new IpcRpcError("INVALID_PARAMS", "savePath must be a non-empty string");
          }
          resolvedSavePath = await resolveSafePath(args.savePath, ctx.workspaceDir, "savePath");
        }

        const rpcParams = {
          includeOverlay: args.includeOverlay !== undefined ? args.includeOverlay : false
        };
        copyImageTransformParams(args, rpcParams);
        if (resolvedSavePath !== null) {
          rpcParams.savePath = args.savePath;
        }

        const result = await ipcClient.callRpc("beacon/screenshot", rpcParams, { rpcTimeoutMs: 15000 });
        const imageBase64 = result.imageBase64;
        if (typeof imageBase64 !== "string" || imageBase64.length === 0) {
          throw new IpcRpcError("EXECUTION_ERROR", "Mod screenshot response missing imageBase64");
        }
        const mimeType = result.mimeType || "image/png";

        if (resolvedSavePath !== null) {
          const pngBytes = Buffer.from(imageBase64, "base64");
          await fs.mkdir(path.dirname(resolvedSavePath), { recursive: true });
          await fs.writeFile(resolvedSavePath, pngBytes);
        }

        const metadata = extractScreenshotMetadata(result, mimeType);
        if (resolvedSavePath !== null) {
          metadata.savedPath = resolvedSavePath;
        } else if (result.savedPath) {
          metadata.savedPath = result.savedPath;
        }

        return {
          content: [
            {
              type: "image",
              data: imageBase64,
              mimeType
            },
            {
              type: "text",
              text: JSON.stringify(metadata, null, 2)
            }
          ],
          isError: false
        };
      }
    },
    {
      name: "beacon_screen_inspect",
      description: "Inspect the currently open Minecraft Screen object, including widgets (buttons, text boxes, sliders) and container slots. Set includeScreenshot=true to also capture a frame-synchronized PNG screenshot (with optional crop and downscale parameters) in the same response.",
      annotations: { readOnlyHint: true, mode: CONTROL_MODES.READ_ONLY },
      inputSchema: {
        type: "object",
        additionalProperties: false,
        properties: {
          includeScreenshot: {
            type: "boolean",
            default: false,
            description: "If true, also capture a frame-synchronized PNG image alongside the screen metadata (required when passing includeOverlay, scale, maxWidth, maxHeight, or crop)."
          },
          ...IMAGE_TRANSFORM_SCHEMA_PROPERTIES
        }
      },
      async execute(args, ipcClient) {
        const includeScreenshot = args.includeScreenshot === true;
        if (!includeScreenshot) {
          if (IMAGE_PARAM_KEYS.some((key) => args[key] !== undefined)) {
            throw new IpcRpcError(
              "INVALID_PARAMS",
              "Parameters 'includeOverlay', 'scale', 'maxWidth', 'maxHeight', and 'crop' require 'includeScreenshot=true'"
            );
          }
          const result = await ipcClient.callRpc("beacon/screen/inspect", {});
          return textJsonResult(result);
        }

        const rpcParams = {
          includeScreenshot: true,
          includeOverlay: args.includeOverlay !== undefined ? args.includeOverlay : false
        };
        copyImageTransformParams(args, rpcParams);

        const result = await ipcClient.callRpc("beacon/screen/inspect", rpcParams, { rpcTimeoutMs: 15000 });
        const screenshot = result?.screenshot;
        const imageBase64 = screenshot?.imageBase64;
        if (typeof imageBase64 !== "string" || imageBase64.length === 0) {
          throw new IpcRpcError("EXECUTION_ERROR", "Mod screen/inspect response missing screenshot.imageBase64");
        }
        const mimeType = screenshot.mimeType || "image/png";
        const payload = {
          ...result,
          screenshot: extractScreenshotMetadata(screenshot, mimeType)
        };

        return {
          content: [
            {
              type: "image",
              data: imageBase64,
              mimeType
            },
            {
              type: "text",
              text: JSON.stringify(payload, null, 2)
            }
          ],
          isError: false
        };
      }
    },
    {
      name: "beacon_screen_action",
      description: "Interact with the open Minecraft Screen object (click_widget, set_text, focus_widget, click_slot, close). Guarded by R5 safety lock.",
      rpcMethod: "beacon/screen/action",
      annotations: { readOnlyHint: false, mode: CONTROL_MODES.MUTATING },
      requiredFields: ["action"],
      inputSchema: {
        type: "object",
        additionalProperties: false,
        required: ["action"],
        properties: {
          action: {
            type: "string",
            enum: ["click_widget", "set_text", "focus_widget", "click_slot", "close"]
          },
          index: { type: "integer", minimum: 0 },
          textMatch: { type: "string" },
          focused: { type: "boolean" },
          text: { type: "string" },
          slotIndex: { type: "integer", minimum: 0 },
          button: { type: "integer", minimum: 0, maximum: 2 },
          inputType: {
            type: "string",
            enum: ["PICKUP", "QUICK_MOVE", "THROW", "SWAP"]
          }
        }
      }
    },
    {
      name: "beacon_input_mouse",
      description: "Send synthetic mouse input (move, move_relative, click, down, up, scroll, drag, release_all) without grabbing/warping the host OS cursor. Works unfocused/minimized and in-world (move_relative turns the camera via MC sensitivity). Guarded by R5 safety lock.",
      rpcMethod: "beacon/input/mouse",
      annotations: { readOnlyHint: false, mode: CONTROL_MODES.MUTATING },
      requiredFields: ["action"],
      resolveCallOptions(args) {
        if (typeof args.holdMs === "number" && Number.isFinite(args.holdMs) && args.holdMs > 0) {
          return { rpcTimeoutMs: Math.max(15000, Math.min(15000, args.holdMs) + 10000) };
        }
        return undefined;
      },
      inputSchema: {
        type: "object",
        additionalProperties: false,
        required: ["action"],
        properties: {
          action: {
            type: "string",
            enum: ["move", "move_relative", "click", "down", "up", "scroll", "drag", "release_all"]
          },
          coordMode: {
            type: "string",
            enum: ["gui", "window"],
            default: "gui"
          },
          x: { type: "number" },
          y: { type: "number" },
          dx: { type: "number", description: "Relative horizontal delta for move_relative (turns camera in-world)." },
          dy: { type: "number", description: "Relative vertical delta for move_relative (turns camera in-world)." },
          toX: { type: "number" },
          toY: { type: "number" },
          button: {
            type: "integer",
            minimum: 0,
            maximum: 2,
            default: 0,
            description: "Mouse button index: 0=left, 1=right, 2=middle (auto-mapped to GLFW 0/1/2 on MC 26.1-26.2 or SDL3 1/3/2 on MC 26.3-26.4)."
          },
          modifiers: { type: "integer", default: 0 },
          shift: { type: "boolean", default: false },
          ctrl: { type: "boolean", default: false },
          alt: { type: "boolean", default: false },
          super: { type: "boolean", default: false },
          holdMs: { type: "integer", minimum: 0, maximum: 15000, default: 40 },
          scrollX: { type: "number", default: 0 },
          scrollY: { type: "number", default: 0 },
          steps: { type: "integer", minimum: 1, maximum: 100, default: 10 }
        }
      }
    },
    {
      name: "beacon_input_keyboard",
      description: "Send synthetic keyboard input (press, release, tap, type_text, release_all) using InputConstants key names, SDL scancodes, or GLFW key codes. Isolated from host OS keyboard polling and works unfocused/minimized. Guarded by R5 safety lock.",
      rpcMethod: "beacon/input/keyboard",
      annotations: { readOnlyHint: false, mode: CONTROL_MODES.MUTATING },
      requiredFields: ["action"],
      resolveCallOptions(args) {
        if (typeof args.holdMs === "number" && Number.isFinite(args.holdMs) && args.holdMs > 0) {
          return { rpcTimeoutMs: Math.max(15000, Math.min(15000, args.holdMs) + 10000) };
        }
        return undefined;
      },
      inputSchema: {
        type: "object",
        additionalProperties: false,
        required: ["action"],
        properties: {
          action: {
            type: "string",
            enum: ["press", "release", "tap", "type_text", "release_all"]
          },
          key: { type: ["string", "integer"] },
          keyEncoding: {
            type: "string",
            enum: ["name", "sdl_scancode", "glfw"],
            default: "name"
          },
          modifiers: { type: "integer", default: 0 },
          shift: { type: "boolean", default: false },
          ctrl: { type: "boolean", default: false },
          alt: { type: "boolean", default: false },
          super: { type: "boolean", default: false },
          holdMs: { type: "integer", minimum: 0, maximum: 15000, default: 40 },
          text: { type: "string" },
          submit: { type: "boolean", default: false, description: "If true with type_text, also presses Enter afterwards." }
        }
      }
    },
    {
      name: "beacon_viewport",
      description: "Get, set, or reset Beacon's browser-like viewport dimensions (width, height, optional guiScale). Defaults to mode='virtual' so Minecraft renders at the exact requested size even when minimized or larger than the OS/Xvfb display, without moving or resizing the host window. Routes 'get' as READ_ONLY and 'set'/'reset' as MUTATING.",
      annotations: { readOnlyHint: false },
      requiredFields: ["action"],
      inputSchema: {
        type: "object",
        additionalProperties: false,
        required: ["action"],
        properties: {
          action: {
            type: "string",
            enum: ["get", "set", "reset"]
          },
          mode: {
            type: "string",
            enum: ["virtual", "window"],
            default: "virtual"
          },
          width: { type: "integer", minimum: 320, maximum: 3840 },
          height: { type: "integer", minimum: 240, maximum: 2160 },
          guiScale: { type: "integer", minimum: 0, maximum: 8, description: "Optional runtime GUI scale override (0=auto, 1..8)." }
        }
      },
      resolveRpcMethod(args) {
        if (args.action === "get") return "beacon/viewport/get";
        if (args.action === "set") return "beacon/viewport/set";
        if (args.action === "reset") return "beacon/viewport/reset";
        throw new IpcRpcError("INVALID_PARAMS", `Invalid viewport action '${args.action}'. Expected 'get', 'set', or 'reset'.`);
      },
      buildParams(args) {
        if (args.action === "get" || args.action === "reset") {
          return {};
        }
        if (args.width === undefined || args.height === undefined) {
          throw new IpcRpcError("INVALID_PARAMS", "viewport 'set' requires 'width' and 'height'");
        }
        const params = {
          mode: args.mode ?? "virtual",
          width: args.width,
          height: args.height
        };
        if (args.guiScale !== undefined) {
          params.guiScale = args.guiScale;
        }
        return params;
      }
    },
    {
      name: "beacon_runtime_control",
      description: "Get or configure autonomous background/no-host-grab runtime controls (noHostMouseGrab, runInBackground, backgroundFps, releaseHostGrabNow, releaseAllInputs) or release all AI-held inputs. Routes 'get' as READ_ONLY and 'set'/'release_all' as MUTATING.",
      annotations: { readOnlyHint: false },
      requiredFields: ["action"],
      inputSchema: {
        type: "object",
        additionalProperties: false,
        required: ["action"],
        properties: {
          action: {
            type: "string",
            enum: ["get", "set", "release_all"]
          },
          noHostMouseGrab: { type: ["boolean", "null"], description: "Override host OS mouse grab suppression (null=auto based on config & AI lease)." },
          runInBackground: { type: ["boolean", "null"], description: "Override running while minimized/unfocused (null=auto based on config & AI lease)." },
          backgroundFps: { type: ["integer", "null"], minimum: 0, maximum: 260, description: "Optional FPS cap while unfocused/minimized (0 or null=follow maxFps, else 10..260)." },
          releaseHostGrabNow: { type: "boolean" },
          releaseAllInputs: { type: "boolean" }
        }
      },
      resolveRpcMethod(args) {
        if (args.action === "get") return "beacon/runtime/get";
        if (args.action === "set" || args.action === "release_all") return "beacon/runtime/set";
        throw new IpcRpcError("INVALID_PARAMS", `Invalid runtime action '${args.action}'. Expected 'get', 'set', or 'release_all'.`);
      },
      buildParams(args) {
        if (args.action === "get") return {};
        if (args.action === "release_all") return { releaseAllInputs: true, releaseHostGrabNow: true };
        const params = {};
        for (const k of ["noHostMouseGrab", "runInBackground", "backgroundFps", "releaseHostGrabNow", "releaseAllInputs"]) {
          if (args[k] !== undefined) params[k] = args[k];
        }
        return params;
      }
    },
    {
      name: "beacon_keybindings_list",
      description: "List registered Minecraft KeyMappings with bound keys, default keys, down state, and protection status.",
      rpcMethod: "beacon/keybindings/list",
      annotations: { readOnlyHint: true, mode: CONTROL_MODES.READ_ONLY },
      inputSchema: {
        type: "object",
        additionalProperties: false,
        properties: {
          filter: { type: "string" },
          onlyModified: { type: "boolean", default: false }
        }
      }
    },
    {
      name: "beacon_keybinding_control",
      description: "Trigger or rebind a Minecraft KeyMapping (set_down, click, rebind). Self-protected: refuses to modify or trigger key.beacon.abort_ai.",
      rpcMethod: "beacon/keybindings/control",
      annotations: { readOnlyHint: false, mode: CONTROL_MODES.MUTATING },
      requiredFields: ["name", "action"],
      inputSchema: {
        type: "object",
        additionalProperties: false,
        required: ["name", "action"],
        properties: {
          name: { type: "string" },
          action: {
            type: "string",
            enum: ["set_down", "click", "rebind"]
          },
          down: { type: "boolean" },
          count: { type: "integer", minimum: 1, maximum: 20, default: 1 },
          key: { type: "string" }
        }
      }
    },

    // =========================================================================
    // R3 — Logs, Packet Capture, Bytecode, Chat/Commands, Fabric Events & Debug
    // =========================================================================
    {
      name: "beacon_logs_read",
      description: "Read recent Minecraft log lines from the in-memory Log4j2 ring buffer or logs/latest.log.",
      rpcMethod: "beacon/logs/read",
      annotations: { readOnlyHint: true, mode: CONTROL_MODES.READ_ONLY },
      inputSchema: {
        type: "object",
        additionalProperties: false,
        properties: {
          source: { type: "string", enum: ["buffer", "file"], default: "buffer" },
          lines: { type: "integer", minimum: 1, maximum: 2000, default: 200 },
          level: { type: "string", enum: ["TRACE", "DEBUG", "INFO", "WARN", "ERROR", "FATAL"] },
          filter: { type: "string" }
        }
      }
    },
    {
      name: "beacon_logs_copy",
      description: "Copy a Minecraft log file (default latest.log) into the MCP workspace log directory with path traversal validation and SHA-256 checksum.",
      annotations: { readOnlyHint: true, mode: CONTROL_MODES.READ_ONLY },
      inputSchema: {
        type: "object",
        additionalProperties: false,
        properties: {
          logFile: { type: "string", default: "latest.log" },
          destDir: { type: "string", description: "Target directory inside MCP log/workspace directory (defaults to BEACON_MCP_LOG_DIR or ./beacon-logs/)." },
          maxBytes: { type: "integer", minimum: 1, maximum: 104857600, default: 10485760 }
        }
      },
      async execute(args, ipcClient, ctx) {
        if (ctx.remote) {
          throw new IpcRpcError("INVALID_PARAMS", "beacon_logs_copy is disabled in remote relay mode; use beacon_logs_read instead");
        }
        const logFile = args.logFile ?? "latest.log";
        if (typeof logFile !== "string" || logFile.trim().length === 0) {
          throw new IpcRpcError("INVALID_PARAMS", "logFile must be a non-empty string");
        }
        assertSafeRelativeLogName(logFile);

        const resolvedDestDir = args.destDir !== undefined
          ? await resolveSafePath(args.destDir, ctx.logBaseDir, "destDir")
          : await resolveSafePath(ctx.defaultLogDir, ctx.logBaseDir, "destDir");

        const rpcParams = { logFile };
        if (args.maxBytes !== undefined) {
          rpcParams.maxBytes = args.maxBytes;
        }

        const result = await ipcClient.callRpc("beacon/logs/copy", rpcParams);
        const rawFileName = result.fileName || path.basename(logFile);
        const safeFileName = assertSafeBasename(rawFileName);

        if (typeof result.contentBase64 !== "string") {
          throw new IpcRpcError("EXECUTION_ERROR", "Mod logs/copy response missing contentBase64");
        }

        const buffer = Buffer.from(result.contentBase64, "base64");
        await fs.mkdir(resolvedDestDir, { recursive: true });
        const destPath = await resolveSafePath(safeFileName, resolvedDestDir, "fileName");
        await fs.writeFile(destPath, buffer);

        const computedSha256 = crypto.createHash("sha256").update(buffer).digest("hex");

        return textJsonResult({
          destPath,
          fileName: safeFileName,
          bytes: result.bytes ?? buffer.length,
          sha256: result.sha256 ?? computedSha256,
          truncated: Boolean(result.truncated)
        });
      }
    },
    {
      name: "beacon_packet_capture",
      description: "Control and inspect Minecraft Netty packet capture (start, stop, status, inspect, clear).",
      rpcMethod: "beacon/packets/capture",
      annotations: { readOnlyHint: true, mode: CONTROL_MODES.READ_ONLY },
      requiredFields: ["action"],
      inputSchema: {
        type: "object",
        additionalProperties: false,
        required: ["action"],
        properties: {
          action: {
            type: "string",
            enum: ["start", "stop", "status", "inspect", "clear"]
          },
          direction: {
            type: "string",
            enum: ["ALL", "INBOUND", "OUTBOUND"],
            default: "ALL"
          },
          filter: { type: "string" },
          limit: { type: "integer", minimum: 1, maximum: 1000, default: 100 },
          sinceSeq: { type: "integer", minimum: 0, default: 0 }
        }
      }
    },
    {
      name: "beacon_bytecode_export",
      description: "Export JVM/Mixin/ClassLoader bytecode and ASM disassembly for a loaded class. Optionally writes .class / .asm.txt files into the MCP workspace.",
      annotations: { readOnlyHint: true, mode: CONTROL_MODES.READ_ONLY },
      requiredFields: ["className"],
      inputSchema: {
        type: "object",
        additionalProperties: false,
        required: ["className"],
        properties: {
          className: { type: "string" },
          format: {
            type: "string",
            enum: ["asm_text", "base64", "both"],
            default: "asm_text"
          },
          source: {
            type: "string",
            enum: ["auto", "live", "mixin", "classloader"],
            default: "auto"
          },
          saveToMcpDir: { type: "boolean", default: false }
        }
      },
      async execute(args, ipcClient, ctx) {
        if (typeof args.className !== "string" || args.className.trim().length === 0) {
          throw new IpcRpcError("INVALID_PARAMS", "className must be a non-empty string");
        }
        if (args.className.includes("..") || args.className.includes("/") || args.className.includes("\\") || args.className.includes("\0")) {
          throw new IpcRpcError("INVALID_PARAMS", "className contains illegal path characters");
        }

        const saveToMcpDir = args.saveToMcpDir === true;
        if (saveToMcpDir && ctx.remote) {
          throw new IpcRpcError("INVALID_PARAMS", "saveToMcpDir is disabled in remote relay mode");
        }
        const requestedFormat = args.format ?? (saveToMcpDir ? "both" : "asm_text");

        const result = await ipcClient.callRpc("beacon/bytecode/export", {
          className: args.className,
          format: requestedFormat,
          source: args.source ?? "auto",
          saveToMcpDir
        });

        const output = { ...result };
        if (saveToMcpDir) {
          const safeStem = args.className.replace(/[^a-zA-Z0-9._$-]/g, "_");
          const safeBytecodeDir = await resolveSafePath(ctx.defaultBytecodeDir, ctx.bytecodeBaseDir, "bytecodeDir");
          await fs.mkdir(safeBytecodeDir, { recursive: true });

          if (typeof result.base64 === "string" && result.base64.length > 0) {
            const classPath = await resolveSafePath(`${safeStem}.class`, safeBytecodeDir, "classFile");
            await fs.writeFile(classPath, Buffer.from(result.base64, "base64"));
            output.savedPath = classPath;
          }
          if (typeof result.disassembly === "string" && result.disassembly.length > 0) {
            const asmPath = await resolveSafePath(`${safeStem}.asm.txt`, safeBytecodeDir, "asmFile");
            await fs.writeFile(asmPath, result.disassembly, "utf8");
            output.savedAsmPath = asmPath;
            if (!output.savedPath) {
              output.savedPath = asmPath;
            }
          }
        }

        return textJsonResult(output);
      }
    },
    {
      name: "beacon_bytecode_patch",
      description: "Query live JVM Instrumentation capabilities or redefine/restore loaded class bytecode within JVM Instrumentation limits. Guarded by R5 safety lock.",
      rpcMethod: "beacon/bytecode/patch",
      annotations: { readOnlyHint: false, mode: CONTROL_MODES.MUTATING },
      requiredFields: ["action"],
      inputSchema: {
        type: "object",
        additionalProperties: false,
        required: ["action"],
        properties: {
          action: {
            type: "string",
            enum: ["capabilities", "redefine", "restore"]
          },
          className: { type: "string" },
          classBytesBase64: { type: "string" }
        }
      }
    },
    {
      name: "beacon_chat_send",
      description: "Send a Minecraft chat message or execute a slash command and capture feedback messages within waitForFeedbackMs. Guarded by R5 safety lock.",
      rpcMethod: "beacon/chat/send",
      annotations: { readOnlyHint: false, mode: CONTROL_MODES.MUTATING },
      requiredFields: ["message"],
      inputSchema: {
        type: "object",
        additionalProperties: false,
        required: ["message"],
        properties: {
          message: { type: "string" },
          waitForFeedbackMs: { type: "integer", minimum: 0, maximum: 3000, default: 200 }
        }
      }
    },
    {
      name: "beacon_chat_read",
      description: "Read recent chat and system messages captured by Beacon's incoming message ring buffer.",
      rpcMethod: "beacon/chat/read",
      annotations: { readOnlyHint: true, mode: CONTROL_MODES.READ_ONLY },
      inputSchema: {
        type: "object",
        additionalProperties: false,
        properties: {
          sinceSeq: { type: "integer", minimum: 0, default: 0 },
          limit: { type: "integer", minimum: 1, maximum: 500, default: 50 }
        }
      }
    },
    {
      name: "beacon_command_complete",
      description: "Query Minecraft command completions, applied text, tooltips, and smart usage hints for a partial or empty command (leading '/' optional). Supports source='auto' (client Brigadier tree including Fabric client commands + isolated ASK_SERVER queries), 'client' (local only, zero packets), and 'server' (direct ServerboundCommandSuggestionPacket query). Does not interfere with the player's open chat suggestions.",
      rpcMethod: "beacon/commands/complete",
      annotations: { readOnlyHint: true, mode: CONTROL_MODES.READ_ONLY },
      allowEmptyRequiredFields: ["input"],
      resolveCallOptions(args) {
        const waitMs = typeof args.timeoutMs === "number" && Number.isFinite(args.timeoutMs) ? args.timeoutMs : 2000;
        return { rpcTimeoutMs: Math.max(10000, Math.min(10000, waitMs) + 5000) };
      },
      inputSchema: {
        type: "object",
        additionalProperties: false,
        required: ["input"],
        properties: {
          input: {
            type: "string",
            description: "Command text to complete (leading '/' optional; use '/' or '' to list root commands)."
          },
          cursor: {
            type: "integer",
            minimum: 0,
            description: "Optional cursor index within input (defaults to input.length)."
          },
          source: {
            type: "string",
            enum: ["auto", "client", "server"],
            default: "auto",
            description: "Completion source: 'auto' (client tree + isolated ASK_SERVER), 'client' (local only), or 'server' (direct server suggestion packet)."
          },
          includeUsage: { type: "boolean", default: true },
          includeTooltips: { type: "boolean", default: true },
          limit: { type: "integer", minimum: 1, maximum: 500, default: 100 },
          timeoutMs: { type: "integer", minimum: 100, maximum: 10000, default: 2000 }
        }
      }
    },
    {
      name: "beacon_fabric_events",
      description: "Inspect registered Fabric API ArrayBackedEvents, handlers, phases, and live invocation trace records.",
      rpcMethod: "beacon/events/fabric",
      annotations: { readOnlyHint: true, mode: CONTROL_MODES.READ_ONLY },
      requiredFields: ["action"],
      inputSchema: {
        type: "object",
        additionalProperties: false,
        required: ["action"],
        properties: {
          action: {
            type: "string",
            enum: ["list", "inspect", "trace_enable", "trace_disable", "clear_trace"]
          },
          filter: { type: "string" },
          limit: { type: "integer", minimum: 1, maximum: 1000, default: 100 }
        }
      }
    },
    {
      name: "beacon_mixin_audit",
      description: "Audit active SpongePowered Mixin environment, phase, configs, and target classes.",
      rpcMethod: "beacon/debug/mixins",
      annotations: { readOnlyHint: true, mode: CONTROL_MODES.READ_ONLY },
      inputSchema: {
        type: "object",
        additionalProperties: false,
        properties: {}
      }
    },
    {
      name: "beacon_jvm_inspect",
      description: "Inspect JVM memory pools, threads/stack tops, or GC summary (with sensitive properties redacted).",
      rpcMethod: "beacon/debug/jvm",
      annotations: { readOnlyHint: true, mode: CONTROL_MODES.READ_ONLY },
      requiredFields: ["action"],
      inputSchema: {
        type: "object",
        additionalProperties: false,
        required: ["action"],
        properties: {
          action: {
            type: "string",
            enum: ["summary", "threads", "gc"]
          }
        }
      }
    },
    {
      name: "beacon_options_control",
      description: "Get or set safe Minecraft testing options (pauseOnLostFocus, fov, renderDistance, guiScale, gamma, maxFps, hideGui, masterVolume, musicVolume, muteAudio). Routes 'get' as READ_ONLY and 'set' as MUTATING.",
      annotations: { readOnlyHint: false },
      requiredFields: ["action"],
      inputSchema: {
        type: "object",
        additionalProperties: false,
        required: ["action"],
        properties: {
          action: {
            type: "string",
            enum: ["get", "set"]
          },
          options: {
            type: "object",
            additionalProperties: true,
            description: "Key-value map of options to set when action is 'set'."
          }
        }
      },
      resolveRpcMethod(args) {
        if (args.action === "get") {
          return "beacon/debug/options/get";
        }
        if (args.action === "set") {
          return "beacon/debug/options/set";
        }
        throw new IpcRpcError("INVALID_PARAMS", `Invalid options action '${args.action}'. Expected 'get' or 'set'.`);
      },
      buildParams(args) {
        if (args.action === "get") {
          return {};
        }
        if (!args.options || typeof args.options !== "object" || Array.isArray(args.options)) {
          throw new IpcRpcError("INVALID_PARAMS", "options object is required when action is 'set'");
        }
        return { options: args.options };
      }
    },

    // =========================================================================
    // R4 — Server List, Server Connection & Dynamic Mod Tools
    // =========================================================================
    {
      name: "beacon_servers_list",
      description: "List saved Minecraft multiplayer servers from servers.dat.",
      rpcMethod: "beacon/servers/list",
      annotations: { readOnlyHint: true, mode: CONTROL_MODES.READ_ONLY },
      inputSchema: {
        type: "object",
        additionalProperties: false,
        properties: {}
      }
    },
    {
      name: "beacon_server_connect",
      description: "Connect to a multiplayer server by address or serverIndex, cancel connecting, or disconnect. Guarded by R5 safety lock.",
      rpcMethod: "beacon/servers/connect",
      annotations: { readOnlyHint: false, mode: CONTROL_MODES.MUTATING },
      requiredFields: ["action"],
      inputSchema: {
        type: "object",
        additionalProperties: false,
        required: ["action"],
        properties: {
          action: {
            type: "string",
            enum: ["connect", "disconnect", "cancel"]
          },
          address: { type: "string" },
          serverIndex: { type: "integer", minimum: 0 },
          name: { type: "string" }
        }
      }
    },
    {
      name: "beacon_mod_tool",
      description: "Discover, inspect, and invoke dynamic tools registered at runtime by loaded Fabric mods. Use action='list' to enumerate registered tools (optionally filtered by modId or substring filter), action='describe' to fetch a tool's full inputSchema and control mode, or action='call' to invoke it (each tool's declared READ_ONLY/MUTATING mode is enforced atomically by Beacon's R5 safety lock).",
      annotations: { readOnlyHint: false },
      requiredFields: ["action"],
      inputSchema: {
        type: "object",
        additionalProperties: false,
        required: ["action"],
        properties: {
          action: {
            type: "string",
            enum: ["list", "describe", "call"]
          },
          name: {
            type: "string",
            description: "Canonical tool name '<modId>:<toolName>' (or unique bare '<toolName>'), required for 'describe' and 'call'."
          },
          modId: {
            type: "string",
            description: "Optional mod ID filter (for 'list') or disambiguator (for 'describe'/'call')."
          },
          filter: {
            type: "string",
            description: "Optional case-insensitive substring filter on tool name, modId, or description (for 'list')."
          },
          includeSchema: {
            type: "boolean",
            default: false,
            description: "If true with action='list', include each tool's full inputSchema."
          },
          args: {
            type: "object",
            additionalProperties: true,
            description: "Arguments object forwarded to the mod tool handler when action='call'."
          }
        }
      },
      async execute(args, ipcClient, ctx) {
        if (args.action === "list") {
          const rpcParams = {
            includeSchema: args.includeSchema === true
          };
          if (args.modId !== undefined) rpcParams.modId = args.modId;
          if (args.filter !== undefined) rpcParams.filter = args.filter;
          const result = await ipcClient.callRpc("beacon/mod_tools/list", rpcParams);
          return textJsonResult(result);
        }

        if (typeof args.name !== "string" || args.name.trim().length === 0) {
          throw new IpcRpcError("INVALID_PARAMS", `beacon_mod_tool '${args.action}' requires a non-empty 'name' string`);
        }

        if (args.action === "describe") {
          const rpcParams = {
            name: args.name.trim(),
            includeSchema: true
          };
          if (args.modId !== undefined) rpcParams.modId = args.modId;
          const result = await ipcClient.callRpc("beacon/mod_tools/list", rpcParams);
          return textJsonResult(result);
        }

        if (args.action === "call") {
          const rpcParams = {
            name: args.name.trim(),
            args: args.args ?? {}
          };
          if (args.modId !== undefined) rpcParams.modId = args.modId;
          if (ctx.readOnlyOnly === true) rpcParams.readOnlyOnly = true;
          const result = await ipcClient.callRpc("beacon/mod_tools/call", rpcParams);
          return textJsonResult(result);
        }

        throw new IpcRpcError("INVALID_PARAMS", `Invalid beacon_mod_tool action '${args.action}'. Expected 'list', 'describe', or 'call'.`);
      }
    },

    // =========================================================================
    // R5 — Player Anti-Interference Safety & Control Sessions
    // =========================================================================
    {
      name: "beacon_safety_status",
      description: "Get current R5 safety state: whether AI control is aborted, inputBlocked status, active action/session, and abort keybinding.",
      rpcMethod: "beacon/safety/status",
      annotations: { readOnlyHint: true, mode: CONTROL_MODES.READ_ONLY },
      inputSchema: {
        type: "object",
        additionalProperties: false,
        properties: {}
      }
    },
    {
      name: "beacon_control_session",
      description: "Manage AI control state (begin, heartbeat, end, release). Any controlling tool automatically activates a rolling control lease until timeout; call action='end' or 'release' to explicitly declare you are done controlling and return control to the player immediately.",
      rpcMethod: "beacon/safety/session",
      annotations: { readOnlyHint: false, mode: CONTROL_MODES.MUTATING },
      requiredFields: ["action"],
      inputSchema: {
        type: "object",
        additionalProperties: false,
        required: ["action"],
        properties: {
          action: {
            type: "string",
            enum: ["begin", "end", "release", "heartbeat"]
          },
          label: { type: "string" },
          ttlMs: { type: "integer", minimum: 1000, maximum: 30000, default: 15000 },
          sessionId: { type: "string" }
        }
      }
    },

    // =========================================================================
    // PTC & Expressions — Single-tick Observe, Tick Wait, Isolated Eval & Run
    // =========================================================================
    {
      name: "beacon_observe",
      description: "Capture a single-tick consistent snapshot combining requested read-only sections (player, world, blocks, inventory, screen, chat, packets, performance, safety). Gracefully returns null for in-world sections when on menu screens.",
      rpcMethod: "beacon/observe",
      annotations: { readOnlyHint: true, mode: CONTROL_MODES.READ_ONLY },
      inputSchema: {
        type: "object",
        additionalProperties: false,
        properties: {
          include: {
            type: "array",
            items: {
              type: "string",
              enum: ["player", "world", "blocks", "inventory", "screen", "chat", "packets", "performance", "safety"]
            },
            description: "Sections to include (defaults to ['player', 'world', 'screen', 'safety'])."
          },
          entityRadius: { type: "number", minimum: 1, maximum: 128, default: 32 },
          entityLimit: { type: "integer", minimum: 1, maximum: 500, default: 50 },
          entityType: { type: "string" },
          blockRadius: { type: "integer", minimum: 0, maximum: 8, default: 3 },
          blockCenter: {
            type: "object",
            additionalProperties: false,
            required: ["x", "y", "z"],
            properties: { x: { type: "integer" }, y: { type: "integer" }, z: { type: "integer" } }
          },
          blockFrom: {
            type: "object",
            additionalProperties: false,
            required: ["x", "y", "z"],
            properties: { x: { type: "integer" }, y: { type: "integer" }, z: { type: "integer" } }
          },
          blockTo: {
            type: "object",
            additionalProperties: false,
            required: ["x", "y", "z"],
            properties: { x: { type: "integer" }, y: { type: "integer" }, z: { type: "integer" } }
          },
          excludeAir: { type: "boolean", default: false },
          blockFilter: { type: "string" },
          blockLimit: { type: "integer", minimum: 1, maximum: 512, default: 256 },
          chatSinceSeq: { type: "integer", minimum: 0, default: 0 },
          chatLimit: { type: "integer", minimum: 1, maximum: 500, default: 20 },
          packetSinceSeq: { type: "integer", minimum: 0, default: 0 },
          packetLimit: { type: "integer", minimum: 1, maximum: 1000, default: 50 },
          packetDirection: { type: "string", enum: ["ALL", "INBOUND", "OUTBOUND"], default: "ALL" },
          packetFilter: { type: "string" }
        }
      }
    },
    {
      name: "beacon_wait_until",
      description: "Wait on Minecraft's client tick thread until a safe read-only expression evaluates truthy, player abort triggers (if stopOnAbort=true), or timeoutMs expires. Supports null-safe paths (player.health < 15, screen.active, world.hitResult.blockId) and helpers (dist, distXZ, contains, countItem, hasItem, hasEffect, hasBlock, hasEntity, hasChat, hasPacket, changed, delta).",
      rpcMethod: "beacon/wait_until",
      annotations: { readOnlyHint: true, mode: CONTROL_MODES.READ_ONLY },
      requiredFields: ["expr"],
      resolveCallOptions(args) {
        const waitMs = typeof args.timeoutMs === "number" && Number.isFinite(args.timeoutMs) ? args.timeoutMs : 10000;
        return { rpcTimeoutMs: Math.max(10000, Math.min(60000, waitMs) + 5000) };
      },
      inputSchema: {
        type: "object",
        additionalProperties: false,
        required: ["expr"],
        properties: {
          expr: { type: "string", description: "Read-only predicate expression evaluated on each polled client tick." },
          timeoutMs: { type: "integer", minimum: 1, maximum: 60000, default: 10000 },
          pollEveryTicks: { type: "integer", minimum: 1, maximum: 200, default: 1 },
          stopOnAbort: { type: "boolean", default: true },
          includeSnapshot: { type: "boolean", default: true },
          entityRadius: { type: "number", minimum: 1, maximum: 128, default: 32 },
          entityLimit: { type: "integer", minimum: 1, maximum: 500, default: 50 },
          blockRadius: { type: "integer", minimum: 0, maximum: 8, default: 3 },
          blockFilter: { type: "string" },
          excludeAir: { type: "boolean", default: true },
          packetDirection: { type: "string", enum: ["ALL", "INBOUND", "OUTBOUND"], default: "ALL" },
          packetFilter: { type: "string" }
        }
      }
    },
    {
      name: "beacon_eval",
      description: "Evaluate a read-only JavaScript expression inside an isolated zero-env Node --permission sandbox (no fs/child_process/worker/eval). Optional 'sources' pre-fetches a single-tick beacon_observe snapshot into top-level vars (player, world, blocks, inventory, screen, chat, packets, performance, safety, data). Pass instanceId on beacon_eval itself; tools inside the script do not accept instanceId and all run against that pinned instance. Still available after F8 abort.",
      annotations: { readOnlyHint: true, mode: CONTROL_MODES.READ_ONLY },
      requiredFields: ["expr"],
      inputSchema: {
        type: "object",
        additionalProperties: false,
        required: ["expr"],
        properties: {
          expr: { type: "string", description: "JavaScript expression to evaluate (await supported; result is implicitly returned)." },
          sources: {
            type: "array",
            items: {
              type: "string",
              enum: ["player", "world", "blocks", "inventory", "screen", "chat", "packets", "performance", "safety"]
            },
            description: "Optional beacon_observe sections to pre-fetch before evaluation."
          },
          observeParams: {
            type: "object",
            additionalProperties: true,
            description: "Optional extra parameters forwarded to beacon/observe when sources is set."
          },
          timeoutMs: { type: "integer", minimum: 100, maximum: 15000, default: 5000 },
          maxToolCalls: { type: "integer", minimum: 1, maximum: 64, default: 16 },
          maxOutputChars: { type: "integer", minimum: 500, maximum: 64000, default: 16000 }
        }
      },
      async execute(args, ipcClient, ctx) {
        return await ctx.ptcRuntime.execute({
          mode: "eval",
          code: args.expr,
          sources: args.sources,
          observeParams: args.observeParams,
          timeoutMs: args.timeoutMs,
          maxToolCalls: args.maxToolCalls,
          maxOutputChars: args.maxOutputChars,
          persistState: false,
          instanceId: ctx.instanceId,
          displayName: ctx.displayName,
          toolRegistry: ctx.toolRegistry,
          ipcClient
        });
      }
    },
    {
      name: "beacon_run",
      description: "Run an async JavaScript Programmatic Tool Calling (PTC) script inside an isolated zero-env Node --permission sandbox with beacon.* helpers, persistent per-instance 'state' across calls, sleep/waitFor/dist/anglesTo/diff utilities, console log capture, automatic R5 session lease + heartbeat on first mutating call, immediate F8 abort termination, and automatic releaseAllInputs cleanup. Pass instanceId on beacon_run itself; tools inside the script do not accept instanceId and all run against that pinned instance. Intermediate tool outputs stay out of LLM context.",
      annotations: { readOnlyHint: false, mode: CONTROL_MODES.MUTATING },
      requiredFields: ["code"],
      inputSchema: {
        type: "object",
        additionalProperties: false,
        required: ["code"],
        properties: {
          code: { type: "string", description: "Async JavaScript body (supports await, loops, console.log, state, beacon.*, and return)." },
          sources: {
            type: "array",
            items: {
              type: "string",
              enum: ["player", "world", "blocks", "inventory", "screen", "chat", "packets", "performance", "safety"]
            },
            description: "Optional beacon_observe sections to pre-fetch before running."
          },
          observeParams: {
            type: "object",
            additionalProperties: true
          },
          timeoutMs: { type: "integer", minimum: 100, maximum: 60000, default: 10000 },
          maxToolCalls: { type: "integer", minimum: 1, maximum: 256, default: 64 },
          maxOutputChars: { type: "integer", minimum: 500, maximum: 64000, default: 16000 },
          maxLogEntries: { type: "integer", minimum: 0, maximum: 200, default: 50 },
          resetState: { type: "boolean", default: false },
          persistState: { type: "boolean", default: true },
          autoReleaseInputs: { type: "boolean", default: true, description: "Release all AI-held inputs on completion/error/timeout (skipped if already F8-aborted)." },
          manageSession: { type: "boolean", default: true, description: "Automatically begin and heartbeat a safety control session upon the first mutating call." }
        }
      },
      async execute(args, ipcClient, ctx) {
        return await ctx.ptcRuntime.execute({
          mode: "run",
          code: args.code,
          sources: args.sources,
          observeParams: args.observeParams,
          timeoutMs: args.timeoutMs,
          maxToolCalls: args.maxToolCalls,
          maxOutputChars: args.maxOutputChars,
          maxLogEntries: args.maxLogEntries,
          resetState: args.resetState === true,
          persistState: args.persistState !== false,
          autoReleaseInputs: args.autoReleaseInputs !== false,
          manageSession: args.manageSession !== false,
          instanceId: ctx.instanceId,
          displayName: ctx.displayName,
          toolRegistry: ctx.toolRegistry,
          ipcClient
        });
      }
    },

    // =========================================================================
    // Skill Documentation Reader (local & remote relay)
    // =========================================================================
    {
      name: "beacon_read_skill",
      description: "Read Beacon agent skill markdown files (SKILL.md or references/*.md) and list all available skill files.",
      annotations: { readOnlyHint: true, mode: CONTROL_MODES.READ_ONLY },
      requiresInstance: false,
      inputSchema: {
        type: "object",
        additionalProperties: false,
        properties: {
          file: {
            type: "string",
            default: "SKILL.md",
            description: "Relative markdown file path inside the Beacon skill directory (e.g. 'SKILL.md' or 'references/ui-and-viewport.md')."
          }
        }
      },
      async execute(args, _ipcClient, ctx) {
        const skillsDir = ctx.getSkillsDir();
        const requested = args.file ?? "SKILL.md";
        if (typeof requested !== "string" || requested.trim().length === 0) {
          throw new IpcRpcError("INVALID_PARAMS", "file must be a non-empty relative markdown path");
        }
        const normalizedReq = requested.trim().replaceAll("\\", "/");
        if (path.isAbsolute(normalizedReq) || normalizedReq.startsWith("/") || !normalizedReq.endsWith(".md")) {
          throw new IpcRpcError("INVALID_PARAMS", "file must be a relative .md path inside the skill directory");
        }

        let dirStat;
        try {
          dirStat = await fs.stat(skillsDir);
        } catch {
          throw new IpcRpcError("EXECUTION_ERROR", "Beacon skill directory not found");
        }
        if (!dirStat.isDirectory()) {
          throw new IpcRpcError("EXECUTION_ERROR", "Beacon skill directory is invalid");
        }

        const targetPath = await resolveSafePath(normalizedReq, skillsDir, "file");
        let stat;
        try {
          stat = await fs.stat(targetPath);
        } catch {
          const availableFiles = await listSkillMarkdownFiles(skillsDir);
          throw new IpcRpcError("INVALID_PARAMS", `Skill file not found: ${normalizedReq}`, { availableFiles });
        }
        if (!stat.isFile()) {
          throw new IpcRpcError("INVALID_PARAMS", `Skill path is not a regular file: ${normalizedReq}`);
        }
        if (stat.size > MAX_SKILL_BYTES) {
          throw new IpcRpcError("INVALID_PARAMS", `Skill file exceeds maximum size of ${MAX_SKILL_BYTES} bytes`);
        }

        const [content, availableFiles] = await Promise.all([
          fs.readFile(targetPath, "utf8"),
          listSkillMarkdownFiles(skillsDir)
        ]);
        return textJsonResult({
          file: path.relative(await fs.realpath(skillsDir), targetPath).split(path.sep).join("/"),
          content,
          availableFiles
        });
      }
    }
  ];
}

function withInstanceIdSchema(inputSchema) {
  if (!inputSchema || typeof inputSchema !== "object") {
    return inputSchema;
  }
  return {
    ...inputSchema,
    properties: {
      ...(inputSchema.properties ?? {}),
      instanceId: INSTANCE_ID_SCHEMA
    }
  };
}

function normalizeArgs(rawArgs) {
  if (rawArgs === undefined || rawArgs === null) {
    return {};
  }
  if (typeof rawArgs !== "object" || Array.isArray(rawArgs)) {
    throw new IpcRpcError("INVALID_PARAMS", "Tool arguments must be a JSON object");
  }
  return rawArgs;
}

function schemaAllowsNull(propSchema) {
  if (!propSchema || propSchema.type === undefined) {
    return true;
  }
  return Array.isArray(propSchema.type)
    ? propSchema.type.includes("null")
    : propSchema.type === "null";
}

function stripOptionalNulls(schema, obj, requiredSet) {
  if (!schema || typeof obj !== "object" || obj === null || Array.isArray(obj)) {
    return obj;
  }
  const props = schema.properties ?? {};
  const cleaned = {};
  for (const [key, value] of Object.entries(obj)) {
    const propSchema = props[key];
    if (value === null && propSchema && !requiredSet.has(key) && !schemaAllowsNull(propSchema)) {
      continue;
    }
    if (
      value !== null &&
      typeof value === "object" &&
      !Array.isArray(value) &&
      propSchema?.type === "object"
    ) {
      const nestedRequired = new Set(Array.isArray(propSchema.required) ? propSchema.required : []);
      cleaned[key] = stripOptionalNulls(propSchema, value, nestedRequired);
    } else {
      cleaned[key] = value;
    }
  }
  return cleaned;
}

function validateRequiredAndTypes(tool, args) {
  const required = tool.requiredFields ?? tool.inputSchema?.required ?? [];
  const allowEmpty = new Set(tool.allowEmptyRequiredFields ?? []);
  for (const field of required) {
    if (args[field] === undefined || args[field] === null || (!allowEmpty.has(field) && args[field] === "")) {
      throw new IpcRpcError("INVALID_PARAMS", `Missing required parameter '${field}' for tool '${tool.name}'`, {
        tool: tool.name,
        missingField: field
      });
    }
  }

  validateObjectProperties(tool.name, "", tool.inputSchema, args, true);
}

function validateObjectProperties(toolName, prefix, schema, obj, skipTopRequired = false) {
  if (!schema || typeof obj !== "object" || obj === null || Array.isArray(obj)) {
    return;
  }
  if (!skipTopRequired && Array.isArray(schema.required)) {
    for (const field of schema.required) {
      if (obj[field] === undefined || obj[field] === null || obj[field] === "") {
        const fieldPath = prefix ? `${prefix}.${field}` : field;
        throw new IpcRpcError("INVALID_PARAMS", `Missing required parameter '${fieldPath}' for tool '${toolName}'`, {
          tool: toolName,
          missingField: fieldPath
        });
      }
    }
  }

  const props = schema.properties ?? {};
  for (const [key, value] of Object.entries(obj)) {
    if (value === undefined) {
      continue;
    }
    const fieldPath = prefix ? `${prefix}.${key}` : key;
    const propSchema = props[key];
    if (!propSchema && schema.additionalProperties === false) {
      throw new IpcRpcError("INVALID_PARAMS", `Unknown parameter '${fieldPath}' for tool '${toolName}'`, {
        tool: toolName,
        unknownField: fieldPath
      });
    }
    if (!propSchema) {
      continue;
    }

    if (propSchema.type !== undefined) {
      const allowedTypes = Array.isArray(propSchema.type) ? propSchema.type : [propSchema.type];
      const matchesType = allowedTypes.some((expectedType) => matchesJsonSchemaType(value, expectedType));
      if (!matchesType) {
        throw new IpcRpcError(
          "INVALID_PARAMS",
          `Invalid type for '${fieldPath}' in tool '${toolName}': expected ${allowedTypes.join(" | ")}`,
          { tool: toolName, field: fieldPath, expectedType: propSchema.type, actualType: describeValueType(value) }
        );
      }
    }

    if (propSchema.enum && !propSchema.enum.includes(value)) {
      throw new IpcRpcError(
        "INVALID_PARAMS",
        `Invalid value for '${fieldPath}' in tool '${toolName}': expected one of [${propSchema.enum.join(", ")}]`,
        { tool: toolName, field: fieldPath, value, allowed: propSchema.enum }
      );
    }

    if (typeof value === "number") {
      if (typeof propSchema.minimum === "number" && value < propSchema.minimum) {
        throw new IpcRpcError(
          "INVALID_PARAMS",
          `Value for '${fieldPath}' in tool '${toolName}' (${value}) is below minimum ${propSchema.minimum}`,
          { tool: toolName, field: fieldPath, value, minimum: propSchema.minimum }
        );
      }
      if (typeof propSchema.exclusiveMinimum === "number" && value <= propSchema.exclusiveMinimum) {
        throw new IpcRpcError(
          "INVALID_PARAMS",
          `Value for '${fieldPath}' in tool '${toolName}' (${value}) must be greater than ${propSchema.exclusiveMinimum}`,
          { tool: toolName, field: fieldPath, value, exclusiveMinimum: propSchema.exclusiveMinimum }
        );
      }
      if (typeof propSchema.maximum === "number" && value > propSchema.maximum) {
        throw new IpcRpcError(
          "INVALID_PARAMS",
          `Value for '${fieldPath}' in tool '${toolName}' (${value}) exceeds maximum ${propSchema.maximum}`,
          { tool: toolName, field: fieldPath, value, maximum: propSchema.maximum }
        );
      }
    }

    if (propSchema.type === "object" && value !== null && typeof value === "object" && !Array.isArray(value)) {
      validateObjectProperties(toolName, fieldPath, propSchema, value, false);
    }
  }
}

function copyImageTransformParams(args, target) {
  for (const key of ["scale", "maxWidth", "maxHeight", "crop"]) {
    if (args[key] !== undefined) {
      target[key] = args[key];
    }
  }
}

function extractScreenshotMetadata(result, mimeType) {
  const metadata = {
    mimeType,
    width: result.width,
    height: result.height,
    guiScaledWidth: result.guiScaledWidth,
    guiScaledHeight: result.guiScaledHeight,
    guiScale: result.guiScale,
    screenClass: result.screenClass ?? null
  };
  for (const key of ["originalWidth", "originalHeight", "scaled", "scaleFactor", "cropped", "crop", "viewport"]) {
    if (result[key] !== undefined) {
      metadata[key] = result[key];
    }
  }
  return metadata;
}

function matchesJsonSchemaType(value, expectedType) {
  switch (expectedType) {
    case "string":
      return typeof value === "string";
    case "boolean":
      return typeof value === "boolean";
    case "number":
      return typeof value === "number" && Number.isFinite(value);
    case "integer":
      return typeof value === "number" && Number.isInteger(value);
    case "object":
      return value !== null && typeof value === "object" && !Array.isArray(value);
    case "array":
      return Array.isArray(value);
    case "null":
      return value === null;
    default:
      return true;
  }
}

function describeValueType(value) {
  if (value === null) return "null";
  if (Array.isArray(value)) return "array";
  return typeof value;
}

async function canonicalizePathWithMissing(targetPath, depth = 0) {
  if (depth > 16) {
    throw new IpcRpcError("INVALID_PARAMS", `Too many symlink levels resolving '${targetPath}'`);
  }

  let probe = path.resolve(targetPath);
  const trailing = [];

  while (true) {
    try {
      const stat = await fs.lstat(probe);
      if (stat.isSymbolicLink()) {
        try {
          const real = await fs.realpath(probe);
          return path.resolve(real, ...trailing.reverse());
        } catch (err) {
          if (err?.code === "ENOENT") {
            const linkTarget = await fs.readlink(probe);
            const resolvedLink = path.resolve(path.dirname(probe), linkTarget);
            const canonicalLink = await canonicalizePathWithMissing(resolvedLink, depth + 1);
            return path.resolve(canonicalLink, ...trailing.reverse());
          }
          throw err;
        }
      }
      const real = await fs.realpath(probe);
      return path.resolve(real, ...trailing.reverse());
    } catch (err) {
      if (err?.code !== "ENOENT" && err?.code !== "ENOTDIR") {
        throw err;
      }
      const parent = path.dirname(probe);
      if (parent === probe) {
        return path.resolve(probe, ...trailing.reverse());
      }
      trailing.push(path.basename(probe));
      probe = parent;
    }
  }
}

export async function resolveSafePath(userPath, baseDir, fieldName = "path") {
  if (typeof userPath !== "string" || userPath.trim().length === 0) {
    throw new IpcRpcError("INVALID_PARAMS", `${fieldName} must be a non-empty string`);
  }
  if (userPath.includes("\0")) {
    throw new IpcRpcError("INVALID_PARAMS", `${fieldName} contains null byte`);
  }

  const segments = userPath.split(/[\\/]+/);
  if (segments.includes("..")) {
    throw new IpcRpcError("INVALID_PARAMS", `${fieldName} must not contain '..' path traversal segments`, {
      field: fieldName,
      path: userPath
    });
  }

  const resolvedBase = path.resolve(baseDir);
  const resolvedTarget = path.resolve(resolvedBase, userPath);
  const rel = path.relative(resolvedBase, resolvedTarget);

  if (rel === ".." || rel.startsWith(`..${path.sep}`) || path.isAbsolute(rel)) {
    throw new IpcRpcError(
      "INVALID_PARAMS",
      `${fieldName} resolves outside allowed directory '${resolvedBase}'`,
      { field: fieldName, path: userPath, allowedBase: resolvedBase }
    );
  }

  const canonicalBase = await canonicalizePathWithMissing(resolvedBase);
  const canonicalTarget = await canonicalizePathWithMissing(resolvedTarget);
  const canonicalRel = path.relative(canonicalBase, canonicalTarget);

  if (canonicalRel === ".." || canonicalRel.startsWith(`..${path.sep}`) || path.isAbsolute(canonicalRel)) {
    throw new IpcRpcError(
      "INVALID_PARAMS",
      `${fieldName} resolves via symlink outside allowed directory '${canonicalBase}'`,
      { field: fieldName, path: userPath, allowedBase: canonicalBase }
    );
  }

  return canonicalTarget;
}

function assertSafeRelativeLogName(logFile) {
  if (logFile.includes("\0") || logFile.includes("..") || path.isAbsolute(logFile) || logFile.startsWith("/") || logFile.startsWith("\\")) {
    throw new IpcRpcError("INVALID_PARAMS", `Invalid logFile '${logFile}': must be a relative path inside logs directory`, {
      field: "logFile",
      logFile
    });
  }
}

function assertSafeBasename(fileName) {
  if (typeof fileName !== "string" || fileName.length === 0) {
    throw new IpcRpcError("EXECUTION_ERROR", "Invalid fileName returned by mod");
  }
  const base = path.basename(fileName);
  if (base !== fileName || base === "." || base === ".." || fileName.includes("/") || fileName.includes("\\") || fileName.includes("\0")) {
    throw new IpcRpcError("INVALID_PARAMS", `Unsafe fileName '${fileName}' returned by mod`);
  }
  return base;
}

function textJsonResult(data) {
  return {
    content: [
      {
        type: "text",
        text: JSON.stringify(data, null, 2)
      }
    ],
    isError: false
  };
}

async function listSkillMarkdownFiles(skillsDir) {
  const realRoot = await fs.realpath(skillsDir);
  const results = [];

  async function walk(dir) {
    const entries = await fs.readdir(dir, { withFileTypes: true });
    for (const entry of entries) {
      const full = path.join(dir, entry.name);
      let real;
      try {
        real = await fs.realpath(full);
      } catch {
        continue;
      }
      const rel = path.relative(realRoot, real);
      if (!rel || rel === ".." || rel.startsWith(`..${path.sep}`) || path.isAbsolute(rel)) {
        continue;
      }
      if (entry.isDirectory()) {
        await walk(full);
      } else if (entry.isFile() && entry.name.endsWith(".md")) {
        results.push(rel.split(path.sep).join("/"));
      }
    }
  }

  await walk(realRoot);
  return results.sort();
}
