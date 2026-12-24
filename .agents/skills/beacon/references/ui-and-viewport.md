# UI, Input & Viewport Pre-Checks

The agent decides which UI, input, viewport, or screenshot tools to use; complete the checks below before acting.

## Screen & Coordinate Checks

- Before interacting with a widget or slot, verify that an active `Screen` exists, check that the target widget is visible, enabled, and unobstructed, and account for nested container hierarchies.
- Distinguish **GUI scaled coordinates** from **framebuffer pixel coordinates**; check current viewport dimensions and `guiScale` before clicking, dragging, or cropping screenshots so coordinate systems are never mixed.
- When adjusting the viewport, be explicit about whether you are using the virtual viewport (which leaves the host physical window unchanged by default), and restore defaults after completing the task or regression test when appropriate.

## Input & Keybinding Checks

- Account for native input backend differences across Minecraft versions when working with key codes or mouse buttons (GLFW on `26.1`–`26.2`, SDL3 on `26.3`–`26.4`).
- Check modifier key state before sending key presses, holds, drags, or chords; after finishing or aborting, ensure all AI-held synthetic keyboard and mouse inputs are released so keys do not get stuck.
- `key.beacon.abort_ai` (default `F8`) is protected; never attempt to modify, rebind, or trigger it.

## Screenshot Checks

- Omit the safety control overlay by default to capture clean imagery; enable it only when explicitly verifying overlay rendering or debug indicators.
- For high resolutions or localized UI checks, constrain the crop region and downscale appropriately to avoid wasting context and bandwidth; if you temporarily change options such as hiding the HUD, restore them afterward.
