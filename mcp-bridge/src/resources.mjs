/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

import { IpcRpcError } from "./ipc-client.mjs";

export function createResourceRegistry() {
  const resources = [
    {
      uri: "beacon://instances",
      name: "Registered Beacon Instances",
      description: "All registered Beacon Minecraft instances with their display names, instance IDs, online status, and safety summaries.",
      mimeType: "application/json",
      requiresInstance: false,
      async read(instanceManager) {
        const instances = typeof instanceManager.listInstances === "function"
          ? await instanceManager.listInstances({ refresh: true })
          : [];
        return { count: instances.length, instances };
      }
    },
    {
      uri: "beacon://status",
      name: "Beacon Mod & Safety Status",
      description: "Live Minecraft mod /health status, active screen, safety abort/inputBlocked state, and bridge connection metadata.",
      mimeType: "application/json",
      async read(ipcClient, targetMeta) {
        const { health, meta } = await ipcClient.getHealth();
        if (targetMeta?.recordHealth) {
          targetMeta.recordHealth(health, meta);
        }
        return {
          ...health,
          bridge: targetMeta?.getConnectionMetadata
            ? { ...targetMeta.getConnectionMetadata(), latencyMs: meta.latencyMs }
            : meta
        };
      }
    },
    {
      uri: "beacon://logs/latest",
      name: "Latest Minecraft Logs",
      description: "Latest 200 log lines from Beacon's in-memory Log4j2 ring buffer.",
      mimeType: "application/json",
      async read(ipcClient) {
        return await ipcClient.callRpc("beacon/logs/read", {
          source: "buffer",
          lines: 200
        });
      }
    },
    {
      uri: "beacon://packets/recent",
      name: "Recent Captured Packets",
      description: "Latest 100 captured Netty packets from Beacon's packet capture ring buffer.",
      mimeType: "application/json",
      async read(ipcClient) {
        return await ipcClient.callRpc("beacon/packets/capture", {
          action: "inspect",
          limit: 100
        });
      }
    },
    {
      uri: "beacon://events/recent",
      name: "Recent Fabric Events",
      description: "Latest 100 traced Fabric API ArrayBackedEvent invocations.",
      mimeType: "application/json",
      async read(ipcClient) {
        return await ipcClient.callRpc("beacon/events/fabric", {
          action: "inspect",
          limit: 100
        });
      }
    },
    {
      uri: "beacon://mods",
      name: "Loaded Fabric Mods",
      description: "All loaded Fabric mods and dynamic mod tool registry summary.",
      mimeType: "application/json",
      async read(ipcClient) {
        return await ipcClient.callRpc("beacon/mods/list", {});
      }
    },
    {
      uri: "beacon://servers",
      name: "Saved Multiplayer Servers",
      description: "Minecraft servers.dat server list entries.",
      mimeType: "application/json",
      async read(ipcClient) {
        return await ipcClient.callRpc("beacon/servers/list", {});
      }
    },
    {
      uri: "beacon://viewport",
      name: "Viewport & Runtime State",
      description: "Current Beacon virtual viewport dimensions, GUI scale, focus/minimized state, and no-host-grab/background runtime state.",
      mimeType: "application/json",
      async read(ipcClient) {
        return await ipcClient.callRpc("beacon/viewport/get", {});
      }
    }
  ];

  const resourceMap = new Map(resources.map((r) => [r.uri, r]));

  function listResources() {
    return resources.map(({ uri, name, description, mimeType }) => ({
      uri,
      name,
      description,
      mimeType
    }));
  }

  async function readResource(uri, ipcClientOrManager) {
    if (typeof uri !== "string" || uri.length === 0) {
      throw new IpcRpcError("INVALID_PARAMS", "Missing required resource uri");
    }
    const resource = resourceMap.get(uri);
    if (!resource) {
      throw new IpcRpcError("METHOD_NOT_FOUND", `Unknown MCP resource URI: ${uri}`, { uri });
    }
    let data;
    if (resource.requiresInstance === false) {
      data = await resource.read(ipcClientOrManager);
    } else if (typeof ipcClientOrManager?.resolveInstanceFresh === "function") {
      const target = await ipcClientOrManager.resolveInstanceFresh(undefined);
      data = await resource.read(target.ipcClient, target);
    } else {
      data = await resource.read(ipcClientOrManager, null);
    }
    return {
      contents: [
        {
          uri: resource.uri,
          mimeType: resource.mimeType,
          text: JSON.stringify(data, null, 2)
        }
      ]
    };
  }

  return {
    listResources,
    readResource
  };
}
