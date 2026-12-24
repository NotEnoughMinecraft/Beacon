---
name: beacon-ui-and-viewport
description: >-
  Use when inspecting or interacting with Minecraft screens, widgets, container slots,
  keybindings, virtual viewport dimensions, synthetic input, or screenshots via Beacon.
---

# 界面、输入与视口操作前检查

由 Agent 自行决定使用哪些界面、输入、视口或截图工具；操作前需完成以下检查。

## 界面与坐标检查

- 操作控件或槽位前，先确认当前存在活动的 `Screen`，并检查目标控件是否可见、未被禁用或遮挡，以及嵌套容器层级关系。
- 区分 **GUI 缩放坐标** 与 **帧缓冲像素坐标**；点击、拖拽或裁剪截图前先核对当前视口宽高与 `guiScale`，不要混用坐标系。
- 调整视口时明确是否使用虚拟视口（默认不影响宿主物理窗口），完成任务或回归测试后按需恢复默认视口。

## 输入与按键检查

- 涉及键码或鼠标按钮时，注意当前 Minecraft 版本的原生输入后端差异（26.1–26.2 为 GLFW，26.3–26.4 为 SDL3）。
- 发送按键、长按、拖拽或组合键前留意修饰键状态；操作完毕或异常中断后确保释放所有 AI 持有的虚拟键鼠输入，避免按键卡死。
- `key.beacon.abort_ai`（默认 `F8`）受保护，禁止试图修改、重绑或触发。

## 截图检查

- 默认不叠加安全控制遮罩以获得纯净画面；仅在专门验证遮罩样式或调试提示时开启。
- 大分辨率或只需核对局部界面时，优先限定区域并适当缩放，避免无谓消耗上下文与带宽；若同时调整了隐藏 HUD 等选项，任务结束后恢复原状。
