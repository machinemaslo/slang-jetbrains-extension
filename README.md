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

## Navigate between shaders

With an active capture, click the producer or consumer count above a resource declaration. Other verified relationships use arrows in the editor gutter:

- ![Right arrow](src/main/resources/icons/shaderReaders.svg) **Go to Consumers**
- ![Left arrow](src/main/resources/icons/shaderWriters.svg) **Go to Producer**
- ![Both arrows](src/main/resources/icons/shaderBoth.svg) **Go to producer or consumers**

Hover over an arrow for a description. Click it, or use **Find Action → Navigate Between Shaders** with the caret on a linked resource. A single verified destination opens directly. For multiple destinations, the popup shows each declaration’s file, line and column. Press Enter to navigate, change the search scope, or open the results in Find Usages.

Connections come from supported Vulkan setup code, a matching `.slang-gpu.tsv` trace or a trusted RenderDoc capture. A matching binding number alone is insufficient. **Show probable connections** in GPU Analysis settings includes inferred routes for context. Only a verified route can open a destination or create a usage. Ctrl+Click and Find Usages still follow ordinary Slang references.

Right-click a linked resource or use **Alt+Enter** to navigate. **Inspect Texture** opens a read-only image tab. **Inspect Buffer** opens the record tree. Outputs show the result of the write and inputs show the data before the read. For read-modify-write accesses, select **Before** to inspect the input.

Selecting an event in the editor shows captured constants beside matching shader fields. Use **Clear Event Selection** to hide them, or turn off **Captured shader values** under **Settings → Editor → Inlay Hints**.

### Automatic RenderDoc capture

Install RenderDoc, open a trusted project and use **Find Action → Run with RenderDoc…**. Choose the application and its arguments. The plugin requests the next frame when RenderDoc connects, then imports it in the background. Only enable replay for applications you trust.

For repeated runs, create a **Slang RenderDoc** configuration under **Run → Edit Configurations**. Set the executable, arguments and working directory. Add your build under **Before launch** if needed. **Capture frame** defaults to `-1` (next frame after connection). Use a positive frame number to skip startup or `0` for application-controlled or manual capture. The Vulkan playground calls the capture API itself; use `0`, the playground build directory and the argument `extended`.

**No reflection export or build wrapper is required by the [Vulkan playground](dev/renderdoc/CMakeLists.txt).** The plugin reads RenderDoc's shader reflection and matches embedded source revisions against indexed project files.

Local captures use the recorded paths. For a capture built on another machine, set **Recorded shader source directory** and **Corresponding local directory** in GPU Analysis settings when the source tree has moved. The relative paths and source revisions must match. An identical file elsewhere does not establish its identity. The Gradle playground supplies this mapping for its copied example.

For stripped compute and fragment shaders, run **Compare Shader with Captured Binary** on the saved shader. The plugin looks for a unique indexed `.spv` matching the capture and a direct `slangc` command in indexed `compile_commands.json` or CMake `build.ninja` files. In trusted projects it compares one unambiguous single-file `-g0` build on request using the project's compiler in a temporary directory. It never runs a recorded shell command. A reproduced binary establishes equivalence only. It cannot establish the original file or line, so this comparison alone enables neither source jumps nor live replacement. Excluded build folders, imports, preprocessor directives and ambiguous outputs can prevent a match.

A verified resource link connects captured shader accesses to the same resource or a supported copy. It does not establish which pixels survived rasterization or supplied a sampled value. For supported compute-to-fragment dependencies, the binding popup at the read separately lists the byte ranges covered by the compiled accesses and synchronization evidence.

For other builds an optional [wrapper](dev/renderdoc/compile_shader.py) can record a `.slangbuild` manifest in an indexed project directory. The binary, stage and entry must match a unique build and every recorded input must match the workspace. Regenerate manifests after moving the checkout. Resource history includes accesses without source links.

For Vulkan, verification covers direct single-invocation compute stores to constant-index structured buffer fields followed by a recognized global or buffer-specific shader-write to fragment-read barrier. Supported ranges include nested structures, fixed arrays and vector components. A buffer barrier must cover the bytes read from that buffer. Queue ownership transfers, dynamic indices, conditional stores and incomplete copy histories do not establish exact field provenance. Disable **Show probable connections** for verified navigation only.

### Code Vision and live shader preview

With a matching capture, click the draw or dispatch count above an entry point. A single event is selected immediately. For repeated draws, choose the event by number or marker. Click the selected event again to inspect its bindings or pipeline, change events or clear the selection. Hover over the entry point for available dispatch dimensions.

Event and destination pickers show up to 64 entries per page. Use the draw or dispatch hint to select another invocation before opening live preview. Changing outputs while frozen loads the captured baseline for the new output.

**Partial binding data** means the capture summary could not include every binding or constant. Opening the binding popup requests more detail for that event. Large layouts have **Previous Bindings** and **Next Bindings** controls. Missing values remain unavailable. When inspecting a resource that the shader both reads and writes, select **Before** to see the value before that event.

Right-click an entry point or resource and choose **GPU Capture → Inspect Bindings**. Expand constants, textures or buffers. Press Enter or double-click a resource for its preview. **Show details** reveals descriptor information. These actions are also available through **Find Action**.

* **Buffers:** Select a record in the tree or enter its index. The editor shows the record once beside its type and the values beside verified fields. Use the IDE's inlay navigation gesture (Ctrl+Click or ⌘+Click) to reopen the inspection. For a writable binding, **Compare before and after** shows the values on either side of the event. **Changed fields only** filters the selected record. Padding bytes are ignored. The tree lists up to 64 nearby records from the current byte page. Use the index to jump to another record. Unsupported layouts show up to 256 bytes in hexadecimal.
* **Textures:** Hover over an unambiguous texture reference for a preview. **Inspect Texture** opens the read-only editor. For repeated draws, select the desired event first. Open the options beside the channel selector to change the mip, layer or sample where available. Click the image or enter X and Y and choose **Pick Pixel**. Values refer to the selected mip in the capture. **Pixel History** shows the modifications through the selected point in the frame. **Shader Entry Point** navigates only when a unique verified pixel shader is available.
* **Texture detail:** **Fit** uses a scaled preview. Use the wheel to zoom, drag to pan or right-click a pixel for its history. Zoom, individual channels and **Difference** use a region of up to 1,024 × 1,024 texels around the selected point on supported formats. To change regions, enter coordinates and choose **Pick Pixel**. Display colors are clamped to 0–1; use numeric values to check HDR and integer data. RenderDoc may read a whole mip, so raw regions are unavailable above 256 MiB. Picking an individual pixel can still work.
* **Pipeline and timing:** Open **Pipeline State** from the binding popup or editor context menu. Type to search recorded properties. **GPU Counters** lists available counters. Choose one and click **Measure on Replay** to sample it. Results show the median for the selected event on the replay device. The original application may run at a different speed.

Choose **GPU Capture → Resource History** to browse the resource's captured accesses in pages of 64 events. Choose an access to inspect that point in the frame. Producer and consumer popups group accesses by declaration. An access without a verified source has no navigation target. Manage these hints under **Settings → Editor → Inlay Hints → Code Vision → Slang GPU analysis**.

Click **Preview** above a verified entry point *before editing*. Choose an output, then edit the shader. The plugin compiles after 350 ms of inactivity, temporarily replaces the shader in RenderDoc and restores the original before the next replay request. Choose **Original**, **Modified**, **Difference** or **Split**. Image coordinates and RGB values refer to the displayed preview. Clear the live checkbox to freeze the last result. **Reset** returns to the capture and pauses updates. Neither action changes your source or the running application.

Preview uses the project's Slang compiler. The plugin recovers supported compiler settings from embedded Slang debug information or a matching build manifest. It compiles verified inputs, including unsaved includes, in a temporary directory. Captured `-I` directories are recreated inside this directory only when they contain verified project inputs. Supported builds target Vulkan SPIR-V with a single compute or fragment entry, a `spirv_1_*` profile, and supported optimization, debug, matrix layout and simple `-D` flags. For a downstream draw selected from a compute shader, the preview can apply edits to both shaders together. The worker checks the original binary and SPIR-V interface. For layout changes, rebuild and capture the new pipeline.

### Recapture after a successful reload

**Capture after the application reloads shaders** watches `.spv`, `.dxil`, `.dxbc` and `.cso` files beside the executable, in the working directory and directly inside their `shaders` or `Shaders` folders. After a 500 ms pause in writes the plugin requests a frame. The application must already support reloading. The new frame takes over only if it uses every binary in the batch. If the application loads them later, use **Capture Next Frame**.

The plugin also watches saves of verified debug sources from the active frame. After 1.5 seconds without another save, it requests a frame to check for in-memory recompilation. The affected shaders must appear in captured events with changed binaries, the expected source revisions, and matching entry points, stages and compiler settings. The plugin tries up to twice per accepted frame to limit capture overhead for applications without hot reload. Use **Capture Next Frame** if the application reloads later.

Linux x64 builds with the optional Vulkan observer can wait up to one additional second for a submission while a source or binary change is pending. Loading a new material alone does not request a capture. The plugin continues checking saves and binary writes if observation is unavailable or incomplete.

For stripped shaders compiled in memory, custom output directories or exact reload timing, the renderer can instead atomically replace the file named by `SLANG_RENDERDOC_RELOADED` after installing the new pipeline. Write one lowercase SHA-256 hex digest per line, computed over the installed shader binary bytes. Include only shaders that will execute in the next frame. On a failed build, leave the file alone. The signal takes precedence over file watching.

The plugin coalesces explicit signals for 250 ms, requests a frame, and checks the hashes against shaders used by captured events. A mismatch keeps the previous capture active. For automatic rotation, the renderer must supply increasing frame numbers. **Captures to keep per run** defaults to five, including the active capture. Older accepted captures are disabled and can be re-enabled in GPU Analysis settings. Beyond the limit the plugin removes disabled captures it owns in that run directory, provided their file revisions are unchanged. An open live preview follows a replacement only when its output can be matched uniquely. Editor selections expire with the previous capture.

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
`instance` as `capture` to get up to 100 events. A digest also works when it
identifies one mapping. For the next event page, pass the last event ID as `after`.
For dependencies, resource history and layouts, pass the returned `cursor` back
to the same query. Refresh the capture list after a remap. Access ordinals are
zero-based within their event. `limitedReadOrdinals` marks reads with more than
256 possible writers. They have no verified producer link. Impact follows current
mappings only; recorded edges also report whether their source mapping is current.

## Development

| Task | Command |
| --- | --- |
| Run IntelliJ IDEA | `./gradlew runPlugin` |
| Run CLion | `./gradlew runPluginCLion` |
| Run Rider (Windows) | `.\gradlew.bat runPluginRider` |
| Preview UI | `./gradlew previewUi` |
| Check shader algorithms, architecture and translations | `./gradlew fastCheck` |
| Test GPU features with IDE fixtures | `./gradlew gpuTest` |
| Run ordinary tests and plugin structure checks | `./gradlew check` |
| Run [live capture checks](dev/playground/README.md) | `./gradlew renderDocTest` |
| Measure GPU analysis performance | `./gradlew benchmarkGpu` |
| Build and verify compatibility with the pinned IDE | `./gradlew releaseCheck` |

`fastCheck` and `gpuTest` run without native tools or RenderDoc. Use `./gradlew fastTest --tests '*ResourceGraphTest'` to focus on source and trace relationships. Ordinary `test`, `check` and `releaseCheck` require a bootstrapped vcpkg checkout (`VCPKG_ROOT`), CMake, Ninja, and native build tools. On Windows, use `.\gradlew.bat` instead of `./gradlew`.

See [GPU test selection and CI](dev/validation.md) for conditional coverage, reports and task graph checks.

Maintainers: after merging a version bump, run **Release New Version** from IntelliJ on the
Linux GPU machine. It requests a GitHub release and Marketplace submission using the validated
ZIP. [Approve the release in GitHub Actions](dev/validation.md#releasing-the-plugin) to publish.

Requires JDK 25 or newer. Generated ZIP is in `build/distributions/`. 

## Feedback

Please submit bugs or feature requests under GitHub Issues tab.
