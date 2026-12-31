# Commands & Building Pre-Checks

The agent decides which tools to use for queries, commands, or building; complete the checks below before acting.

## Before Running Commands

- Confirm the client is currently in a world or connected to a server, and check player permissions, game mode, and current dimension.
- Before executing any command, query its **suggested completions and argument usage** first instead of guessing argument order, namespaced IDs, or syntax differences across Minecraft versions and mods.
- When distinguishing client commands from server commands, pay attention to the completion source; do not interfere with a chat input box the player currently has open when querying completions.
- When referencing uncertain item, block, entity, biome, enchantment, or status effect IDs, query the registry first to confirm the exact identifier.

## Before Building & Bulk Edits

- Before constructing buildings or making large terrain edits, check the loaded mod list and any dynamically registered mod tools for building helpers, then decide whether to use dynamic mod tools, mod commands, vanilla commands, or block-by-block actions.
- Before bulk placement or clearing, verify player position, facing direction, target coordinate bounds, whether relevant chunks are loaded, and existing blocks in the area to avoid overwriting existing structures or operating on unloaded chunks.
- Commands and block updates may apply asynchronously; inspect chat feedback or actual block state in the target area after execution to confirm the result before moving to the next step.
