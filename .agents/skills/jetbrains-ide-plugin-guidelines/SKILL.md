---
name: jetbrains-ide-plugin-guidelines
description: Apply current JetBrains UI and plugin SDK guidance when designing, implementing, or reviewing IntelliJ Platform plugin interfaces, including custom editors, diagrams, tool windows, and actions.
---

# JetBrains IDE plugin guidelines

Start with the [UI Guidelines](https://plugins.jetbrains.com/docs/intellij/ui-guidelines-welcome.html).
Read the relevant pages below and use the [documentation index](https://plugins.jetbrains.com/docs/intellij/llms.txt)
for additional components. The index links to Markdown versions of the live documentation.

## Choose sources by task

- Visual hierarchy: [Typography](https://plugins.jetbrains.com/docs/intellij/typography.html),
  [Layout](https://plugins.jetbrains.com/docs/intellij/layout.html), and
  [Platform Theme Colors](https://plugins.jetbrains.com/docs/intellij/platform-theme-colors.html).
  Prefer built-in text styles, scaled dimensions, and theme keys matching the component's role.
- Artwork: [Icons](https://plugins.jetbrains.com/docs/intellij/icons-style.html) and the
  [IntelliJ icon library](https://intellij-icons.jetbrains.design/). Look for a platform icon
  with the right meaning before drawing one. Preserve theme variants and native scaling.
- Commands: [Toolbar](https://plugins.jetbrains.com/docs/intellij/toolbar.html),
  [Icon Button](https://plugins.jetbrains.com/docs/intellij/icon-button.html),
  [Toolbar Drop-Down List](https://plugins.jetbrains.com/docs/intellij/toolbar-drop-down.html),
  and the SDK [Action System](https://plugins.jetbrains.com/docs/intellij/action-system.html).
  Group related actions, handle overflow, and expose shortcuts and toggle states.
- Workspace behavior: [Tool Window](https://plugins.jetbrains.com/docs/intellij/tool-window.html)
  and [Tool Windows SDK](https://plugins.jetbrains.com/docs/intellij/tool-windows.html).
  Check availability, focus, empty states, and what happens after a user hides the window.
- UI copy: [Writing Short and Clear](https://plugins.jetbrains.com/docs/intellij/writing-short.html)
  and [Capitalization](https://plugins.jetbrains.com/docs/intellij/capitalization.html).
  Follow repository localization rules for all visible and accessible text.

## Apply and verify

1. Identify the main user task and the closest built-in IDE surface. For custom canvases,
   distinguish JetBrains requirements from design judgments about the visualization.
2. Follow relevant links into the [IntelliJ Platform SDK](https://plugins.jetbrains.com/docs/intellij/welcome.html).
   Verify API and icon availability against the project's target IDE, not only the latest docs.
3. Check light, dark, and high-contrast themes, UI scaling, narrow layouts, keyboard navigation,
   and accessible labels as applicable. For zoomable editors, check UI scale and content zoom
   independently, including alignment between painted controls and their hit targets.
4. Cite the pages used. State which checks actually ran, whether you saw a rendered UI,
   and any unavailable guidance. For reviews, prioritize findings by user impact and point
   to the relevant source or screenshot.
