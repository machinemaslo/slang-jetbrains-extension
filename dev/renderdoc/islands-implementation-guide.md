# RenderDoc graph: Islands implementation guide

Start from the current graph, which already implements priorities 1–5 of the [original audit](../../revised-implementation-guide.md). This guide revises the card and selection treatments and incorporates the remaining inspector, spacing and documentation work. The numbers below are the new implementation order.

## Design decision

Give each node one continuous surface. Remove the inset colored header and the resting tint on compact passes. Use the icon and label to identify the operation. Reserve a whole-card tint for selection. Let captured textures, values, shader code and findings carry most of the color.

Ship neutral headers by default. Compare a subtle gradient against that baseline in step 3. Keep the IDE's project gradient in the main window header.

Keep the native graph toolbar, More Actions menu, Tools → Slang grouping, Captures / Inspector / Frame tabs and regular node titles. Retain the configured editor typeface for technical content and open source in the normal IDE editor. This work requires no capture schema, replay, authorization or cache changes.

## 1. Establish an accurate visual baseline

Start in `src/test/kotlin/slanglsp/renderdoc/GraphRendering.kt`. The offscreen tests override the panel colors and switch `JBColor` brightness. This does not load an Islands look and feel.

- Keep fast headless tests. Add explicit Islands Light, Dark and High Contrast palette fixtures for the custom graph painter. Record the IDE build used for the fixtures. Keep production colors theme-driven.
- Render the same viewport and capture before and after each visual change. Include `Fill #19`, its constants and `tiles`, a draw with multiple stages, clear events #43/#44 and a selected resource with an unrelated texture still visible.
- Include idle, hover, selection and keyboard focus. Save the original renders separately so later runs cannot overwrite the comparison.

## 2. Establish color roles and contrast

Production file names below are relative to [`src/main/kotlin/slanglsp/editor/rendergraph/`](../../src/main/kotlin/slanglsp/editor/rendergraph/). Centralize the graph colors used by `GraphStyle.kt`, `GraphCanvas.kt`, `GraphCode.kt` and `InspectorControls.kt`. Resolve theme changes at paint time or invalidate cached colors when the look and feel changes.

These are visual targets from the reviewed Islands palettes. Use semantically appropriate IntelliJ colors and theme-aware fallbacks. Treat palette names in theme JSON separately from public UI defaults.

| Role | Light | Dark | Use |
|---|---|---|---|
| Canvas | `#F7F8F9` | `#191A1C` | Workspace behind the graph |
| Card | `#FFFFFF` | `#26282C` | All ordinary nodes, including headers |
| Inspector | `#FFFFFF` | `#191A1C` | Native tool window background |
| Primary text | `#000000` | `#D1D3D9` | Titles, names and captured values |
| Muted text | `#5F6269` | `#9FA2A8` | Stages, formats, offsets, bindings and event IDs |
| Link | `#2F5EB9` | `#71A1FE` | Source and history navigation |
| Muted selection | `#E3EBFE` | `#233558` | Selected card |
| Focus | `#3871E1` | `#3871E1` | Keyboard focus indicator |
| Separator | `#E9EAEE` | `#33353B` | Boundaries between distinct groups |

Use separate roles for active paths, selected outlines, hover, preserved contents and findings. Keep the native list selection foreground and background paired. Provide graph-specific `JBColor.namedColor` keys where platform roles do not match.

Target 4.5:1 for ordinary readable text and 3:1 for essential icons, paths and focus indicators against their actual backgrounds. Check composited colors in every state. The current `#73767C` info color models at about 2.9:1 on the selected dark card. In `CodeLine.paint`, preserve editor scheme colors where readable; otherwise adjust toward the foreground until the target is met. Recheck the result. Never apply contrast correction to captured RGB.

## 3. Remove the nested header

In `Card.paint` in `GraphStyle.kt`, remove the inset `fillRoundRect` and compact pass tint. Retain the outer shape, 32-unit header allocation, 12-unit content inset, regular title, left icon and right-aligned secondary metadata. Keep port positions, finding anchors and hit regions unchanged.

- Use spacing between a resource title and its preview. Retain dividers where they separate shader stages from bindings or write history from image metadata.
- For a single compute stage, omit the repeated “Compute” prefix when the header already names it. Preserve the filename or signature, click target and accessible stage name. Keep stage labels for multi-stage passes.
- Compare the neutral design with one temporary variant: a 6–8% operation accent at the upper-left, fading smoothly to transparent within roughly 120 × 48 graph units, clipped to the outer card. Limit it to detailed draw, compute and ray-tracing passes. Exclude selected cards, high contrast, resources, transfer operations and previews.

Keep the gradient only if it helps identify passes at 75% and 100% in both themes without resembling a control or competing with findings. Otherwise retain neutral surfaces and remove the experiment. No new user preference is needed.

## 4. Separate operation icons from findings

Update `CardIcon.kt`, `ReviewCategory.kt` and the legend in `GraphToolbar.kt` together.

| Meaning | Treatment |
|---|---|
| Draw / compute / ray tracing | Blue / violet / muted magenta icons |
| Copy / resolve / clear | Neutral icons with distinct silhouettes |
| Texture / buffer / constant | Teal / muted cyan / amber icons |
| Correctness / possible redundancy | Platform error / warning colors and distinct badges |
| Shader change | Modified-content color and code glyph |
| Usage / structure | Neutral informational icons with different shapes |

Replace the reused Copy glyph for redundancy. Give preserved-content paths a dedicated color and retain their dash pattern in the graph and legend. Equalize the visual weight of the filled compute grid and outlined draw icon. Verify recognition in grayscale.

## 5. Preserve captured colors and refine interaction states

In `GraphCanvas.kt`, `GraphStyle.kt` and `CompactCard.kt`, replace the 28% composite applied to an entire unrelated card. Paint the card, content, previews and overlays with independent graphics state.

- Idle: neutral surface. Hover: subtle neutral change. Selection: muted fill plus a two-logical-pixel outline. Give keyboard focus a distinct indicator and preserve selection when focus moves to the inspector.
- Keep connected nodes fully legible. Start unrelated card decoration at 60% emphasis and unrelated edges at 30%. Keep names readable and inactive paths traceable. Raise contrast as needed, especially in high contrast. Preserve confidence line styles, direction, sockets and finding badges.
- Draw thumbnails and RGB swatches with their normal composite in every state. Place row highlights behind text and swatches. Keep intentional diagnostic overlays, pinned pixels, display transforms and partial-clear outlines.

**Acceptance:** at identical scale and position, compare interior pixels before and after selecting an unrelated node. The same displayed texel must remain `#00FF80` in the fixture, and the red `tint` swatch must remain red. Sample outside interpolation boundaries and intentional overlays. Check compact and detailed previews, hover exit, pan, zoom and relayout.

## 6. Consolidate inspector navigation

In `InspectorControls.kt` and `GraphInspector.kt`, replace localized string identities with typed view IDs and separate localized labels. Use one native view selector below the persistent selection title and summary. Hide it when only one destination is available.

| Selection | Default | Other available views |
|---|---|---|
| Draw or compute with replay | Overview | Bindings, Connections, Event History |
| Texture | Image | Connections, Event History |
| Buffer | Data | Connections, Event History |
| Push or inline constants | Fields | Connections |
| Descriptor group or slot | Bindings | Pass overview when available |
| Other selections | Connections | Overview or Event History when supported |

Offer only supported destinations. Keep Connections available without replay. Honor explicit navigation to a slot, buffer or finding before restoring a compatible previous view. Keep state local to each graph editor.

Remove duplicate footer destinations and the generic Back to Selection link. Use chevrons solely for reversible inline expansion, including Pipeline Details in `PassPanel.kt`. Keep Pixel History within Image with Back to Image. Event History remains a separate selection-wide view. Preserve lazy panel creation, cancellation when hidden and keyboard focus restoration. Update callers and tests that identify views by translated text.

## 7. Normalize inspector spacing and compact layouts

Use scaled inspector dimensions: 12 px side margins, 6–8 px icon gaps, 2–4 px between related lines, 6 px after headings and 12–16 px between sections. Keep default-size semibold for the selection and major groups. Omit a standalone Shaders heading for one self-explanatory source link. Align related values and allow long labels to stack at narrow widths.

Keep the existing zoom thresholds: below 35% prioritize glyph and identity; 35–70% show a regular title and secondary metadata where space permits; from 70% show ports and declarations; above 125% show expanded technical details. In `CompactCard.kt`, test a 24 px cap for operation glyphs in logical screen coordinates. Prefer a short event ID to an oversized icon when space is tight. Keep preview sizing independent of glyph sizing.

## 8. Verify and document

- Extend `GraphRendering.kt` and `CaptureDiscoveryTest.kt` with palette, contrast, pixel stability, view switching, keyboard navigation and independent-editor checks. Assert semantic roles and rendered results; avoid tests tied to a specific purple pixel range.
- Review light and dark captures at 25%, 50%, 75%, 100% and 150% zoom. Check just below and above the 35%, 70% and 125% boundaries. Test 260 and 320 px inspectors at 100%, 150% and 200% UI scale. Vary UI scale independently of graph zoom.
- Verify live Islands Light, Dark and High Contrast, theme switching, focus transfer, narrow toolbar overflow and long translated labels. Check English, Russian and Simplified Chinese. Record any unavailable checks explicitly.
- Run both Vulkan fixtures, then the full platform-appropriate suite. Verify `tiles[0].scale = 0.25`, red `tint`, `weight = 0.5`, the first invalid texel at `(32,48)` in event #44, source navigation, replay cancellation and cache reuse. Inspect changed Kotlin and XML in IntelliJ and run `git diff --check`.
- Refresh [README](../../README.md) navigation instructions and the [screenshots](screenshots/) after visual approval. Record the accepted design rules in the [plugin UI skill](../../.agents/skills/jetbrains-ide-plugin-guidelines/SKILL.md).

## JetBrains references

[Islands surfaces and selection](https://plugins.jetbrains.com/docs/intellij/supporting-islands-theme.html) · [Project gradient](https://www.jetbrains.com/help/idea/2026.2/customize-actions-menus-and-toolbars.html#configure-the-toolbar-color) · [Theme colors](https://plugins.jetbrains.com/docs/intellij/platform-theme-colors.html) · [Icons](https://plugins.jetbrains.com/docs/intellij/icons-style.html) · [Typography](https://plugins.jetbrains.com/docs/intellij/typography.html) · [Layout](https://plugins.jetbrains.com/docs/intellij/layout.html) · [Group headers](https://plugins.jetbrains.com/docs/intellij/group-header.html)
