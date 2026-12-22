I reviewed the graph rendering, layout, resource tracking, inspector, and the actual Vulkan capture. There are several inconsistencies beyond the ones you mentioned.

The biggest underlying problem is that **the graph has separate presentation rules for different kinds of GPU data**, even when developers interact with them in essentially the same way.

I would address these before implementing the remaining phases of the guide.

## 1. Unify all binding cards

Here is the current graph at 100% zoom:

![Current binding presentation](build/renderdoc/graph-samples/light-100.png)

The three bindings around `Fill` demonstrate the problem particularly well.

| Property | Push constants | Inline uniform | Structured buffer |
|---|---|---|---|
| Header | `FillSettings` | `Material` | `tiles` |
| Variable | Body | Body | Header |
| Type | Header | Header | Body |
| Size | Beside variable | Beside variable | Separate line |
| Syntax highlighting | No | No | No |
| Captured values | Hidden | Hidden | Hidden |
| Card dimensions | 260 × 68 | 260 × 68 | 252 × 92 |

Meanwhile, the declarations inside the `Fill` operation are syntax-highlighted correctly.

The implementation explicitly separates these rendering paths in [GraphStyle.kt](src/main/kotlin/slanglsp/editor/rendergraph/GraphStyle.kt#L352), and their dimensions are independently hardcoded in [LayeredLayout.kt](src/main/kotlin/slanglsp/gpu/graph/LayeredLayout.kt#L29).

### Proposed design

Use a common visual structure for all bindings, preserving their different GPU semantics.

```text
┌─────────────────────────────────────┐
│ ◇ settings           Push constants │
├─────────────────────────────────────┤
│ ConstantBuffer<FillSettings>        │
│                                     │
│ scale    = 0.25                     │
│ weight   = 0.5                      │
├─────────────────────────────────────┤
│ 8 B                             #19 │
└─────────────────────────────────────┘

┌─────────────────────────────────────┐
│ ◇ material           Inline uniform │
├─────────────────────────────────────┤
│ ConstantBuffer<Material>            │
│                                     │
│ color    = ■ (1, 0, 0, 1)           │
├─────────────────────────────────────┤
│ 16 B                Set 2 · Bind 3 │
└─────────────────────────────────────┘

┌─────────────────────────────────────┐
│ ▤ tiles           Structured buffer │
├─────────────────────────────────────┤
│ RWStructuredBuffer<Tile>            │
│                                     │
│ 10 records × 48 B                   │
├─────────────────────────────────────┤
│ 480 B                        v1 #19 │
└─────────────────────────────────────┘
```

All three should have:

- Variable name as the primary title.
- Binding category in the upper-right corner.
- Actual syntax-highlighted Slang type.
- Captured values or structural information in the body.
- Size consistently positioned in the bottom-left corner.
- Binding location, event or version in the bottom-right corner.
- Identical padding, typography, separators and minimum width.

Push constants would retain their distinct identity because they have no descriptor binding. The same applies to D3D12 root constants.

**The existing `CodeLine` syntax renderer can already support much of this.** It currently gets used for operation ports and entry signatures, while resource cards use ordinary text.

## 2. Show captured data directly on the graph

The capture already contains:

```slang
float scale  = 0.25;
float weight = 0.5;
float4 color = float4(1, 0, 0, 1);
```

Yet the graph displays only `settings · 8 B` and `material · 16 B`.

This is a missed opportunity. These values explain what the compute shader actually received.

I'd introduce the following rules:

| Resource | Graph preview |
|---|---|
| Push constants | Captured fields and values |
| Inline uniform block | Captured fields and color swatches |
| Constant buffer | Available fields and values |
| Structured buffer | Record count, stride, cached sample record |
| Raw buffer | Size and available byte preview |
| Texture | Image, dimensions and format |
| Sampler | Filtering and addressing modes when known |

For large structures, show the first few fields and an understated `+5 fields` indication.

Small captured constants are already available in memory. Buffer previews should reuse cached inspection data or load lazily, preserving the existing replay performance guarantees.

## 3. Clear operations are missing essential context

This is more substantial than a visual inconsistency.

![Current clear operations](build/renderdoc/graph-samples/light-25.png)

The two clear operations at the bottom appear completely disconnected. They look like independent operations that happen to produce similar textures.

I inspected the actual `extended.rdc` capture through RenderDoc and confirmed the following:

| | Event #43 | Event #44 |
|---|---|---|
| API command | `vkCmdBeginRendering` | `vkCmdClearAttachments` |
| Origin | Attachment load operation | Explicit clear command |
| Area | 256 × 256 | 64 × 32 |
| Offset | (0, 0) | (32, 48) |
| Color value | (-2, 4, 0.5, 1) | (NaN, Inf, 8, 1) |
| Depth value | 0.75 | 0.25 |

**Both operations modify the same two textures.**

The second clear only replaces 2,048 of 65,536 pixels. The rest retain the previous contents.

The graph currently loses that relationship.

### Why this happens

- [analysis.py](src/main/resources/renderdoc/analysis.py#L514) records clears as `INVALIDATE` without extracting clear values, rectangles or attachment context.
- [ResourceVersions.kt](src/main/kotlin/slanglsp/gpu/ResourceVersions.kt#L174) creates an uncertain version without a shader writer.
- [FrameGraphBuilder.kt](src/main/kotlin/slanglsp/gpu/graph/FrameGraphBuilder.kt#L97) produces new output cards without connecting the previous contents to a partial clear.
- Multi-target clears lose even the destination information shown by single-target transfers.

### Proposed design

```text
┌──────────────────────────────┐
│ Clear attachments        #43 │
│ Begin rendering              │
│ Full area · 256 × 256        │
│                              │
│ Color 0   (-2, 4, 0.5, 1)   ├───► HDR Color
│ Depth     0.75               ├───► Depth
└──────────────────────────────┘
                                      │
                                      ▼
                           ┌──────────────────────────────┐
                           │ Clear rectangle          #44 │
                           │ 64 × 32 at (32, 48)          │
                           │ 3.125% of attachment         │
                           │                              │
                           │ Color 0   (NaN, Inf, 8, 1)  ├──► HDR Color
                           │ Depth     0.25               ├──► Depth
                           └──────────────────────────────┘
```

The texture preview should outline the affected rectangle when the clear is selected.

Distinguish:

- Render-pass load clears.
- Explicit full-resource clears.
- Partial attachment clears.
- Discards.
- Initialization from outside the captured interval.

A full clear starts a new content history. A partial clear inherits untouched contents from an earlier version. Show that relationship separately from a shader-read dependency.

When the capture provides an API command or debug marker, show it. Source navigation should remain available only when an actual source mapping exists.

## 4. Copy operations have misleading dimensions

Another concrete inconsistency exists in the same capture.

Event #27 copies a **256 × 256** image into mip 1, layer 1 of a **512 × 512** texture.

The operation currently shows:

```text
Copy #27
512 × 512
RGBA8 UNORM
```

The resulting texture correctly shows `256 × 256`.

This makes it look as though the copy performed a resize.

The graph is displaying the destination allocation dimensions instead of the copied region.

I verified that RenderDoc exposes the actual copy extent in the capture.

It should display:

```text
Copy                         #27
256 × 256 · RGBA8 UNORM

Mip 0 · Layer 0
       ↓
Mip 1 · Layer 1
```

Apply the same principle to resolves, blits, buffer copies and partial writes. Always distinguish resource capacity from the region involved in the operation.

## 5. Resource names are inconsistent and sometimes meaningless

The graph currently mixes:

- Shader variable names.
- Structure names.
- Debug resource names.
- Generic labels.
- Output semantics.

For example:

```text
directEmission
sky
tiles
FillSettings
Material
Color output 0
Texture
Texture
```

The last two represent completely different resources: an HDR color attachment and a depth attachment.

### Proposed naming hierarchy

1. Meaningful captured debug name.
2. Verified shader variable name.
3. Reflected variable name.
4. Semantic resource role.
5. Resource type and short identifying suffix.

Examples:

| Current | Improved |
|---|---|
| `FillSettings` | `settings` |
| `Material` | `material` |
| `Texture` | `HDR Color 0` |
| `Texture` | `Depth` |
| `Color output 0` | `Color 0` with its producing pass |
| `Draw` | `Draw #39` with recorded stage information |

Preserve the distinction between the resource's identity and the names different shaders use for it. A texture can be written as `directEmission` and sampled as `light`; both names are useful.

## 6. Resource versions should be visually connected

Currently, successive versions of the same texture are scattered across the graph.

![Current resource versions](dev/renderdoc/screenshots/matched-outputs.png)

Here, multiple `Color output 0` cards represent successive writes to the same underlying resource:

```text
#14 → #24 → #33 → #39
```

Their relationship becomes partially visible when selecting one, through dashed outlines and inspector links.

I would make this discoverable directly on the graph:

- Consistent identity across versions.
- Subtle version-history connections.
- Previous and next write indicators on selection.
- Clear differentiation between preserved, overwritten and discarded contents.
- Matching-output indicators connecting the relevant versions.
- Optional highlighting of the complete resource lifetime.

The distinction between **data dependency** and **resource history** is important. A later write does not necessarily consume an earlier write.

## 7. The graph layout wastes substantial space

At 50% zoom the problem becomes especially noticeable:

![Graph layout at 50 percent](build/renderdoc/graph-samples/light-50.png)

`FillSettings` is positioned alongside `Resolve`, despite being exclusively consumed by `Fill`.

This creates a long vertical connection that crosses the much shorter `Material` connection.

The layout currently assigns shared rows across entire connected components. Row heights are determined by the tallest card occupying each row, frequently a texture preview.

### Improvements

- Position private bindings immediately beside their consuming shader.
- Stack `settings` and `material` directly beside `Fill`.
- Vertically align each binding with its corresponding declaration.
- Allow small cards to occupy unused space beside larger textures.
- Reserve long routes for genuine cross-pass dependencies.
- Keep successive versions of the same resource near each other.

The result should resemble:

```text
settings ─────► ┌────────────────────────────┐
                │ Fill                   #19 │
material ─────► │                            │
                │ ConstantBuffer<...>        │
                │ ConstantBuffer<...>        │
                │ RWStructuredBuffer<Tile>   ├──► tiles
                └────────────────────────────┘
```

The largest readability improvement here would come from **local positioning of bindings**, especially for compute shaders.

## 8. Connections lose their meaning when zooming out

Currently:

- Solid line means verified.
- Dashed line means probable.
- Dotted line means recorded access.

Below 35% zoom, [GraphCanvas.kt](src/main/kotlin/slanglsp/editor/rendergraph/GraphCanvas.kt#L631) draws all connections as solid lines.

Below 70%, direction chevrons disappear.

Consequently, a probable connection can become visually indistinguishable from a verified connection simply by zooming out.

I would preserve:

- Direction at every readable zoom.
- Confidence through line patterns.
- Highlighted producer and consumer paths.
- Separate visual treatment for version-history relationships.

For resources with many consumers, use a shared outgoing trunk that branches towards each consumer. The `tiles` card currently has several extremely closely spaced output sockets.

## 9. Semantic zoom needs refinement

The current zoom behavior removes too much information abruptly.

| Zoom | Current problem | Proposed behavior |
|---|---|---|
| 25% | Several bindings become anonymous icons | Preserve short names where possible |
| 50% | Binding category and size disappear | Show name and compact size |
| 75% | Long labels become truncated | Use short category labels |
| 100% | Captured binding values remain hidden | Show representative values |
| 150%+ | Cards mostly become larger | Reveal fields, layouts and additional context |

At 75%, for example, `Inline Uniform Block` is already truncated to `Inline Uniform Bl...`.

At 25%, push constants and inline uniforms become identical amber diamonds.

Zoom should progressively reveal more useful information. Enlarging the same sparse card wastes the additional screen space.

## 10. The inspector should share the graph's presentation

Compare the existing buffer and push constant inspectors:

| Structured buffer | Push constants |
|---|---|
| ![Buffer](dev/renderdoc/screenshots/buffer-fields.png) | ![Push constants](build/renderdoc/graph-samples/push-constants.png) |

There are already some shared field-rendering components, but several inconsistencies remain:

- Field declarations are entirely blue links instead of syntax-highlighted code.
- The buffer type appears multiple times.
- `Tile` becomes `Tile_std430` without explaining the reflected layout name.
- Byte sizes, ranges and stride use different presentation conventions.
- Padding occupies individual rows with the same prominence as actual fields.
- The buffer inspector dedicates significant space to secondary controls.
- A color swatch appears as a tall vertical strip instead of a compact square beside its value.

I would use a shared declaration renderer across both graph and inspector:

```slang
struct Tile
{
    float  scale;     // 0.25
    float4 tint;      // (1, 0, 0, 1)
    float  weight;    // 0.5
};
```

Offsets should be aligned in a separate gutter, padding should be visually subdued, and source navigation should be indicated on hover.

Use the configured editor typeface for technical content and native JetBrains typography for explanatory text, following the [JetBrains typography](https://plugins.jetbrains.com/docs/intellij/typography.html) and [layout guidelines](https://plugins.jetbrains.com/docs/intellij/layout.html).

## 11. Findings need stronger visual differentiation

Currently, almost every observation uses the same blue `i` marker:

- Matching outputs.
- Repeated bindings.
- Overwritten outputs.
- Unconsumed outputs.
- Changed shaders.
- Resolution changes.

These observations represent very different debugging tasks.

I would create distinct visual categories:

| Category | Examples |
|---|---|
| Correctness | NaN, infinity, incompatible resource, unbound descriptor |
| Redundant work | Matching output, unnecessary-looking rewrite |
| Resource usage | Repeated binding, unconsumed output |
| Shader changes | Changed project source |
| Structural information | Resolution change, copy chain, partial clear |

Use a small category-specific icon alongside a concise explanation. Keep color supplementary.

Findings should also attach as precisely as possible:

- Repeated binding → affected declaration rows.
- Invalid texels → affected texture and pixel location.
- Overwrite → connection between resource versions.
- Shader change → affected shader stage.
- Layout mismatch → affected buffer field.

Currently, many findings are attached to the whole pass, requiring the developer to work out which declaration is responsible.

## 12. Some graph interactions are inconsistent

| Interaction | Current behavior | Recommendation |
|---|---|---|
| Click texture | Opens inspector | Keep |
| Click buffer | Selects it, without necessarily reopening inspector | Open inspector |
| Click constants | Selects them | Open inspector |
| Click shader declaration | Opens source | Keep |
| Double-click texture | Opens texture editor | Keep |
| Double-click buffer | Can open source or a chooser | Open structured buffer inspection consistently |
| Hover shader declaration | Shows available values or image | Extend to corresponding resource card |
| Hover constant card | Mostly metadata | Show captured fields |
| Select clear | Generic connections | Show clear command, targets, values and coverage |

The same category of object should behave predictably wherever it appears.

---

## Recommended implementation order

I would introduce a dedicated consistency and readability phase before shader change impact visualization.

| Priority | Work | Impact |
|---|---|---|
| **1** | Shared binding card and syntax renderer | Very high |
| **2** | Clear provenance, partial updates and copy regions | Very high |
| **3** | Resource naming and version relationships | Very high |
| **4** | Compact layout and binding alignment | Very high |
| **5** | Captured values directly on cards | High |
| **6** | Semantic zoom and connection readability | High |
| **7** | Shared inspector presentation | High |
| **8** | Finding categories and precise attachment | High |
| **9** | Consistent mouse and keyboard interactions | Medium |

The architectural change I recommend is introducing a shared presentation model between the capture analysis and the UI. Currently, `GraphLabels`, `GraphStyle`, `GraphCode`, `GraphInspector`, `BufferPanel` and `DescriptorPanel` independently decide how to describe substantially similar information. This is the main reason these inconsistencies keep appearing.

The graph should ultimately let a developer understand **what data entered a shader, what values it contained, what the shader produced, and exactly how that data changed afterward**, with minimal interaction.

I reviewed the implementation, existing offscreen renders, and actual RenderDoc structured command data. No repository files were changed during this analysis.