# Slang LSP (Unofficial)

A refined Slang plugin for JetBrains IDEs.

## Demo

https://github.com/user-attachments/assets/f1ee4a74-58b1-4589-bf29-3fdd20842cc7

## Setup

Requires IntelliJ IDEA 2026.2 or a compatible JetBrains IDE.

Open **Settings → Tools → Slang** to configure the language server:

- **External** - set your own Slang directory.
- **Bundled** - download and manage Slang automatically.
- **Find from PATH** - searches environment variables for Slang folder.
- **Vcpkg package** - searches for and uses `shader-slang`.

Prioritize slang sources by reordering them. 

## Features

- Syntax and semantic highlighting, completion, diagnostics, and documentation.
- Parameter info, configurable inlay hints, and smart typing.
- Go to Declaration, Find Usages, Go to Implementation, and Type Hierarchy.
- Rename, unused-symbol inspections, and quick fixes.
- Shader stage labels.

## Formatting

Choose a formatter under **Settings → Editor → Code Style → Slang**:

- **Slang formatter** (default): configurable IDE formatting with optional `.clang-format` import and export.
- **Clang-Format**: formatting with an external or IDE-bundled clang-format executable via slangd.

Configure spacing, indentation, wrapping, braces, and naming rules in the same settings.

## C++ navigation

Navigation between Slang and generated C++ is available in CLion with CMake, and in Rider on Windows with MSBuild (`.sln` or `.slnx`):

- **Find C++ Usages** — find the reflected struct in C++ and searches its usages.
- **Go to Generated C++** — find another generated c++ code for other symbols.
- Switch between **C++ View** and **Slang View** in supported usage popups.

It requires adding a header and wiring it to your reflection code. You will be prompted to add it when you try to use the function.

## Render target navigation

Use the gutter or Quick Documentation on a fragment output or a sampled texture declaration to follow
[render target connections](#reviewing-shader-changes). The plugin distinguishes probable Vulkan source matches
from connections verified in a RenderDoc capture or supplied GPU trace.

Open **View → Tool Windows → RenderDoc** or use **Tools → Slang → Show GPU Render Graph**.
In **Captures**, use **+** to import `.rdc` files. Type to search, then press Enter or
double-click an imported capture to open its graph. Activating a discovered capture imports it.
You can also select captures in the Project view, drop them into the editor, or trust a directory
for automatic replay. Capture analysis stays in the IDE system directory. No trace conversion
is needed. Quick Documentation shows capture-specific events and resource details. For structured
buffers with matching reflection, the packing inspection estimates savings over the observed range.

Manage captures, installation detection, replay limits and the cache in **Settings → Tools → Slang →
GPU Analysis**. The **Frame** tab follows the active graph.
At every zoom level, **Thumbnails** loads visible texture versions on demand. Select a pass,
resource or arrow to inspect it, or use **Inspector** in the graph toolbar to reopen
the sidebar. The toolbar’s **More Actions** menu opens the event tree, project
captures, and the **Connections and Findings** legend. Selecting a texture shows the contents after
the producing event, or before the consuming event for an external input or selected read
connection. Use the selector below the inspector title to switch views for the same
selection. **Connections** and **Event history** remain available without image replay.

### Reviewing shader changes

In **Shaders**, each variable sits beside its socket, with inputs on the left and
outputs on the right. Hover a variable to see the full declaration when available
and trace its connections. Click a verified variable or stage to open its source.
With a pass selected, use Alt+Up/Down to move between its ports and Enter to
open the corresponding declaration. Press F4 on a binding to open its source.

In the [dark graph](dev/renderdoc/screenshots/shaders-dark.png), look for blue
triangles for draws, violet grids for compute and pink rays for ray tracing.
High Contrast keeps the same icons and removes the header gradients.

Below 35% zoom, the [compact graph](dev/renderdoc/screenshots/compact-graph.png)
shows short names and event numbers. From 35%, the graph
adds operation details, buffer sizes and texture labels where space permits.
At 70%, shader stages, variables and sockets appear. Verified types use the
editor’s Slang syntax colors. Above 125%, cards show
field offsets, scalar types, entry signatures and full declarations where they fit.

Select a resource to highlight its writer and readers. Hover a particular read
to follow just that branch back to the writer. Moving away restores the selection.
Thicker lines and larger sockets mark direct connections; thinner lines show the
rest of the dependency chain. Texture previews and color swatches keep their colors.
Solid, dashed and dotted lines keep their meanings at every zoom. A shared
branch groups consumers of the same version with the same confidence.

![Resolve output and the shader that reads it](dev/renderdoc/screenshots/shader-declarations.png)

Texture cards show dimensions and format below the preview. Constant blocks
show up to three captured fields, with values beside the field names. Buffer
cards show the bound range and reflected fields until a sample is available.
For example, `tiles[0]` identifies the first sampled record. Click a verified
type to open the binding declaration. Sampler summaries show filtering and
addressing modes when recorded. A structured buffer’s record count
describes the bound range; the shader may have written only some of those records.
At 100% and above, **Thumbnails** also loads a sample when the view settles:
one reflected record or constant block (at most 64 KiB), or up to 16 raw bytes.
The graph reuses samples from the inspector for the same event, range and access.
When a clear or copy has a single shader reader, the card can use that reader’s
layout. **Before #…** identifies the event sampled for those values.

![Bindings beside the Fill compute shader](dev/renderdoc/screenshots/bindings.png)

Select a pass to review its **Overview**. For example, follow `settings.scale` and
`material.color` through `Fill` into `tiles[0]`, then select `Blend #24` under **Used by**.
Select the arrow into `Blend` to [trace that read back to `Fill`](dev/renderdoc/screenshots/traced-read.png).
The overview shows up to three fields per constant block or available buffer sample.
Select the resource to inspect the full data. For descriptor locations, choose **Bindings**.

When a capture includes shader source and the matching project file has changed,
select **Source differs** on the affected stage. If several stages changed, choose
one in the inspector. **Compare with Project** opens the IDE diff with the capture on the left and the indexed
project snapshot on the right, including unsaved edits. Check the file path in the diff:
the comparison can use a unique filename match even when the code no longer matches.
The recorded graph describes the captured build. Recapture to verify the edited shader.

![Changed fragment shader and its captured outputs](dev/renderdoc/screenshots/changed-shader.png)

Click a finding on the graph or press **F2** or **Shift+F2** to visit changed shaders,
repeated reads of the same texture view at different bindings, and outputs written
again before an observed read. The inspector explains the finding and links to the
other event when available. A pass can have several findings. The number in
parentheses counts the additional ones. Use **F2** to visit them individually.
**Connections and Findings** identifies the icons for correctness, shader changes,
potentially redundant work, resource usage and frame structure. Row markers identify
the affected bindings and stages. Rewrite markers link successive writes.

To compare output contents, run **Frame → Scan Textures** from the overview.
The scan marks both sides of each match on the graph. It compares SHA-256 hashes of the
complete default slice and sample for compatible formats and dimensions, even when statistics
are sampled. The inspector identifies the mip, layer and sample. Selecting a NaN/Inf
finding [pins the first invalid texel](dev/renderdoc/screenshots/invalid-pixel.png)
found in that scan. Matching bytes can be
intentional: check the consumers and other slices before removing a pass.

![Matching writes marked on the graph](dev/renderdoc/screenshots/matched-outputs.png)

### Inspecting textures and buffers

Use the **Writes** links on a resource card or press Alt+Left/Right to visit earlier
and later writes to the same resource. Each shader port keeps its own variable name.
For example, the same texture may be written as `directEmission` and read as `gDirectTexture`.

Select a clear to see its recorded API command. In the extended Vulkan capture,
event #43 clears the color and depth attachments on load. Event #44 changes a
64 × 32 rectangle. The dash-dot lines without arrowheads show where the pixels outside
the rectangle came from. Select #44 to outline the changed area in both previews.
Copy cards show the recorded extent and source and destination slices when available.
If the worker cannot establish the extent, the graph says **Extent unavailable**.

![A rectangular clear preserves the surrounding color and depth](dev/renderdoc/screenshots/clear-history.png)

Hover a texture to magnify its cached preview. Click to keep it in the inspector
or double-click to open the texture editor. Thumbnails use RenderDoc's display
mapping. Hover the inspected image for typed texel values, click to pin a pixel,
drag to pan and scroll to zoom. With the image focused, move the pixel selection
with the arrow keys and press Enter for history.

**Pixel History** queries only the selected target and texel. Select a modification
to compare **Before** and **After** and see failed tests. Press Enter or double-click
to locate the event in the open graph. Use **Open Shader Declaration** when verified
source is available.

**Open in Editor** pins the texture, event and subresource in a separate editor.
Channel, exposure, range, histogram and NaN/Inf controls use numeric data on supported
formats. The scope label distinguishes a full slice from a sampled tile.
**Before | After** and **Absolute difference** compare the same destination around
a write when prior contents are defined.

Click a buffer to reopen the inspector. Double-click the card or press Enter to
return to its data. Click the record heading to open the struct or a verified field
to open its declaration. **Browse Records** shows the [paged tree](dev/renderdoc/screenshots/buffer-tree.png).
**Connections** links to matched shader entry points. On a written buffer, enable
the before/after comparison to see changed values as `old → new`. Replay bytes can
include uninitialized records; a store does not establish that every record was written.

Select a pass and choose **Connections** to see reflected stage inputs such as
`SV_Position`, resource reads and Slang imports from matched source files.
The draw **Overview** shows shader links, inputs and render targets.
Where a prior write is known, **Compare Before and After** opens a texture editor
with a draggable divider. Replay checks whether the prior contents were defined.
When the inspector loads a compute pass, its card shows the recorded group counts.
Expand **Dispatch** in **Overview** for reflected group sizes and total threads
when available. In **Pipeline Details**, expand **Pipeline layout**
for Vulkan set layouts, push constant ranges or Direct3D 12 root signatures, **Bound descriptors** for resources
at that event, or **Constant values** for reflected fields and raw bytes. A layout slot
can exist without a bound resource, and binding alone does not establish a shader access.
The extended playground's compute pass uses `settings.scale` and `settings.weight`
as push constants and `material.color` as a 16-byte Vulkan inline uniform block.
In **Shader Inputs**, expand set 2 and hover over `material` at binding 3 to see its color. Select the nested
block to inspect all fields and byte offsets. Push constants keep their own amber card.
Click the inspector heading to open a matched Slang struct, or click a field
to navigate to its declaration. Debuggable stages link to available source.

The graph view selector controls how much pipeline information is visible:

- **Shaders** (default) shows variables and types and groups dense bindings.
- **Resource Flow** shows passes and resources directly.
- **Shader Inputs** groups Vulkan sets or D3D12 root parameters inside each pass.
  Inline uniform blocks appear inside their bindings. Push constants and root constants
  stay on separate value cards. Arrows enter the pass for reads
  and leave it for writes. Click a set heading to expand it, or select a pass,
  press Space to cycle through sets and Enter to toggle the focused set.
  Select a binding to inspect its row in the sidebar. Search or filter **Bindings** and double-click an observed
  resource to open it. Large external arrays stay in the paged inspector.
- **Full Pipeline** also shows declared sets with no observed access. These rows
  have no dependency arrow. **Set bound** refers to the set, not an individual
  descriptor read. Open **Pipeline Details** for detailed event state.

On D3D12, root parameter indices identify tables and direct descriptors. Registers retain
their class and space: `t0, space2` and `u0, space2` are different bindings. Static samplers
and direct heap indexing appear separately. A table binding does not prove a read.
When DXIL disassembly or SPIR-V cannot establish a single access direction, storage
accesses remain conservative. Graph summaries prioritize accessed bindings and are
bounded to 64 rows per event; the on-demand pipeline report also limits large descriptor
heaps. Native D3D12 replay requires Windows and has not been validated on this Linux host.

Reimport older captures to collect version 10 metadata, including constant buffer
layouts and sampler state.
In **Frame**, choose **Overview** for event counts and memory totals, **Events** for the
chronological tree or **Resources** to expand a resource into individual versions.
**Observed use** plots the first and last recorded uses. These ranges do not establish
allocation lifetimes or GPU residency. Under **Replay analysis**, **Scan Textures** checks
each version's default slice and sample. **List Counters** and **Measure** request
device-dependent replay measurements, with the median and range across three runs.
Switching views or hiding the tool window cancels an active scan.

Offscreen views from the Vulkan playground at sidebar widths of 260 and 320 logical pixels:

![Draw inputs and render targets](dev/renderdoc/screenshots/draw-inspector.png)
![Compute dispatch and resources](dev/renderdoc/screenshots/compute-inspector.png)
![Connection between Resolve and Tonemap](dev/renderdoc/screenshots/connection.png)
![Texture and related writes](dev/renderdoc/screenshots/texture-inspector.png)
![Structured buffer fields](dev/renderdoc/screenshots/buffer-fields.png)
![Push constant fields](dev/renderdoc/screenshots/push-constants.png)
![Pixel history and selected event values](dev/renderdoc/screenshots/texture-history.png)

The Frame overview provides the scan action alongside the capture totals.

![Frame overview](dev/renderdoc/screenshots/frame-overview.png)

The [inspection profile](dev/renderdoc/inspection-profile.md)
includes fixture setup, performance measurements and tested replay capabilities.

Optional **Run with RenderDoc** launches a selected executable without changing its run configuration.

## MCP

Enable **MCP Server** in IDE settings to expose Slang tools:

- `slang_lookup` — search official Slang documentation.
- `slang_check_files` — check Slang files for compiler diagnostics.
- `slang_symbol` — look up symbols and references.
- `slang_gpu_render_graph` — list cached captures or page through recorded events.
- `slang_gpu_producers`, `slang_gpu_consumers`, `slang_gpu_impact` — follow captured dependencies.
- `slang_gpu_resource_info`, `slang_gpu_pipeline`, `slang_gpu_layout` — inspect captured resources and bindings.

GPU queries use the IDE's existing analysis and never start a replay. Call
`slang_gpu_render_graph` without arguments to list captures. Pass a returned
`capture` digest to get up to 100 events. If `truncated` is true, use the last
event ID as `after` for the next page. Use the same digest with an `event` ID
for dependencies or pipeline state, or a `resource` ID for resource and layout queries.

## Development

| Task | Command |
| --- | --- |
| Run IntelliJ IDEA | `./gradlew runPlugin` |
| Run CLion | `./gradlew runPluginCLion` |
| Run Rider (Windows) | `.\gradlew.bat runPluginRider` |
| Preview UI | `./gradlew previewUi` |
| Run tests | `./gradlew test` |

Tests require a bootstrapped vcpkg checkout (`VCPKG_ROOT`), CMake, Ninja, and native build tools. On Windows, use `.\gradlew.bat` instead of `./gradlew`.

Requires JDK 25 or newer. Generated ZIP is in `build/distributions/`. 

## Feedback

Please submit bugs or feature requests under GitHub Issues tab.
