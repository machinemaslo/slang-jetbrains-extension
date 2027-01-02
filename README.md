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
- Shader stage labels and project-wide entry point navigation.

## Explore a shader project

- Press **Shift** twice for **Search Everywhere** and type an entry point, stage, module, or filename. Results show the stage and source location. Try `previewFragment` in the [playground](dev/playground/README.md).
- Shader results appear via **Symbols** in **All**. If your IDE shows the **Shaders** tab, open it to browse all entries and modules, or combine terms such as `fragment main.slang`.
- Enable **Project → ⋮ → Appearance → Members** to expand shader files and open their entry points. **File Structure** (Ctrl+F12 in the default Windows/Linux keymap) works independently and also lists functions, types, methods, and shader resources.
- Click **Dependent Files** above the first line of code in a shared module or header. One reference opens directly. Multiple references open in **Find** with the matching imports and includes. The count is per direct dependent file, even when it contains several references.

These features work without a capture or a running `slangd`. During indexing, shader search is limited to open and unsaved files, and dependency hints resume when indexing finishes.

Search and the project tree show source declarations, including alternatives under unresolved conditions. Dependency hints use literal paths, project search paths, and simple preprocessor conditions. Ambiguous workspace matches and compiler-only expressions can leave dependencies out. A file dependency alone does not establish which entry points call a particular function.

### See which shaders a change can affect

Click **Shaders Using This File** on a shared header or module to browse entry points in files that depend on it directly or transitively. Choose an entry to open its declaration. If the list includes dependencies known only from the compiler, the hint reads **Shader Compilation Dependencies** and marks those entries. To find direct references to a particular declaration, use **Find Usages** with `slangd` running.

## Compile and validate shaders

In a trusted project, click the **Compile** gutter icon beside a `[shader]` entry point. Choose **Compile** to use the active variant or **Compile With Configuration…** for a one-off build. From a shared module or header, use **Build → Compile Affected Shaders** or search for that action in **Find Action**. The **Build** window groups diagnostics and output paths by entry point and stage. Click a diagnostic to jump to its source. Stop the build from the progress indicator or Build window.

- **Build → Shader Build Settings…** opens **Settings → Tools → Slang → Shader Builds**. Create named variants with a target, profile, optimization, debug information, matrix layout, macros and include paths. Switch between variants in the status bar while editing Slang. With project inheritance enabled, variant macros override same-named project macros and variant include paths come first. Relative paths start at the project directory.
- **Compile Current Shader** builds the current file. **Validate All Shader Variants** checks affected entries independently in each configured variant and leaves your selection unchanged. Use the gutter action to narrow validation to one entry. Check **Build** for failures, skipped checks and missing tools. Confirmed errors in an inactive conditional branch can appear on its directive, with actions to jump to the error or switch configurations.
- In trusted projects the plugin recognizes direct `slangc` invocations in `compile_commands.json` and supported literal Ninja commands. An unambiguous `-entry` and `-stage` can identify a shader without a `[shader]` attribute. The default build can use a matching recipe when there are no project macro or include overrides. This applies to the matching entry only. Import settings to use them across the editor.
- **Build → Import Shader Build Settings…** copies supported fields from indexed `compile_commands.json`, literal CMake `build.ninja` commands, or verified RenderDoc builds. Review the new variant before selecting it. Import leaves the active variant unchanged and never runs recorded commands. RenderDoc live preview continues to use the captured recipe.
- **Run → Edit Configurations… → Slang Shader** saves a source path, entry name and optional variant for repeated builds. Leave **Active configuration** selected to follow the project setting.
- **Automatic Validation** defaults to **On save** in trusted projects. **On save (all configured variants)** checks the active variant first and shows other variants’ diagnostics in **Problems**. Eight entry/variant checks share each save batch. The active variant can use all eight. Use **Validate All Shader Variants** for full coverage. **After typing** checks up to two active targets after 200–10,000 ms. **Off** disables automatic validation.
- In trusted projects, source diagnostics run after a typing pause (250 ms by default). Adjust **Source diagnostics delay** separately from shader validation. Source checks use the editor’s project settings and never generate artifacts.
- Each project can have two builds in progress. Their SDK steps run one at a time, with interactive requests first. Compatible validation requests share one compilation. Edits cancel affected automatic checks while unrelated builds can finish. Across batches, up to 32 automatic checks can be queued or running; excess checks are marked skipped. Compiler dependency records for saved files can survive a restart, including macro-generated includes.

Compilation runs in an isolated, persistent worker using the Slang SDK library beside the selected `slangd` or in the installation’s `lib` directory. No `slangc` executable is required. SPIR-V is the default. **Compiler default** omits the profile argument. Choose an output supported by your shader stage and toolchain:

| Output | Requirements |
|---|---|
| `spirv`, `spirv-asm` | Assembly requires Slang’s SPIR-V disassembler. |
| `dxil`, `dxil-asm` | Compatible DXC library. |
| `dxbc`, `dxbc-asm` | `sm_5_0` on Windows with FXC (`d3dcompiler_47.dll`). |
| `hlsl`, `glsl`, `metal`, `wgsl`, `cpp`, `cuda` | Source generation. C++ and CUDA output can reference the installed Slang preludes. |
| `hpp`, `cuh` | C++ and CUDA headers for exported declarations. Clang or NVCC can check them with the corresponding SDK prelude. |
| `metallib`, `metallib-asm` | Xcode Metal toolchain on macOS. |
| `ptx` | NVIDIA NVRTC library. |
| `llvm-shader-ir` | Slang distribution with compatible LLVM support. |
| `slangvm` | Checks the version 100 container header and kernel length. No execution or bytecode verification. |

All 33 Slang 2026.22 targets support source checks. For targets outside the table, the plugin runs the selected target’s Slang frontend with `-no-codegen`. This checks source and capabilities without producing a file. Validation can also fall back to this mode if Slang reports a missing backend. A manual request for an artifact still reports the missing backend.

Manual builds, **Validate All Shader Variants** and automatic checks validate generated files before saving or discarding them. For example, `spirv-val` can catch overlapping field offsets even when `slangc` succeeds. The plugin also warns when a SPIR-V module exceeds the requested profile. **Build** reports skipped checks separately, including missing tools on the IDE’s `PATH`. The status bar tooltip distinguishes independent checks, compilation alone and source checks alone. Explicit validation shows inactive variants’ warnings in **Problems**.

Shader validation needs no plugin configuration files. The plugin uses the current build settings and available [output validators](dev/target-validation.md#wave-11-check-generated-outputs). It never assumes the local GPU is the deployment device.

Manual builds keep outputs under `slang/build` in the IDE system directory for at least seven days. When available, the Build log shows SPIR-V capabilities and extensions, WGSL directives, the Metal library function name, the PTX target or the LLVM target triple. Compilation does not run generated programs or prove device compatibility. Validation discards its output files. Unsaved buffers are staged in a temporary directory; save a modified header if an absolute include bypasses this copy.

### Check linked shaders together

In a trusted project, open the compile gutter menu on a vertex entry and select **Use as Vertex Stage for Comparison**. Select **Use as Fragment Stage for Comparison** on the fragment entry. Each selection starts a build. One pair is kept for the project session. Clear either check mark to stop comparing. The plugin needs no host code and compares current, compatible builds of the active variant. Editing a shader clears derived warnings until both results are current.

For GLSL and HLSL the plugin reuses the temporary binaries from successful glslang and DXC checks. These comparisons describe the validator’s compilation environment. The temporary binaries never supply emitted buffer layouts.

After a SPIR-V build, hover over a supported structured buffer, structure or field to inspect its emitted layout. The occupied extent ends at the last byte used by a field. The element stride includes any remaining padding before the next element. Manual DXIL and generated C++ builds can also supply layouts through DXC and Clang.

Buffer hover compares strides at the same binding across selected stages. For equivalent builds of the same entry on different targets, it shows stride differences and up to eight differing field offsets per target. These differences are informational. The plugin omits ambiguous results.

Vulkan checks cover 16- and 32-bit stage values, supported matrices and fixed arrays, descriptor types including fixed descriptor arrays, and conflicting named push constants. Buffer comparisons support 32-bit scalar/vector fields, fixed arrays of up to 64 elements, nested records and explicitly laid out float matrices up to 4×4. Use SPIR-V 1.4 or newer for resource checks and retain names for buffer comparisons.

For DXIL and DXBC, the plugin checks used pixel inputs against vertex outputs by semantic, index, type and component mask when it can identify the compiler and read both signatures. It also reports when a checked vertex or pixel shader uses a higher shader model than the selected profile. Stage selection alone leaves register visibility unspecified.

Without configuration, an imported Vulkan capture can supply the relationships. Under **Settings → Editor → Inspections → Slang**, the capture checks cover vertex and fragment interfaces, conflicting texture and buffer reads in one draw, and synchronized structured-buffer accesses. Both endpoints must match current sources. Intentional reinterpretation can trigger a weak warning.

## Check suspicious code

Under **Settings → Editor → Inspections → Slang**, configure checks for integer division assigned to a floating-point value, normalization of zero, impossible `saturate` comparisons, overwritten locals, negative texture loads, duplicate built-in stage outputs and divergent group barriers. These checks cover simple, locally resolvable cases. Complex control flow, macros, aliases and unsupported types can prevent a finding.

**Shader execution safety** checks simple, self-contained compute entry points for fixed-array bounds, zero integer divisors, invalid shifts, divergent barriers and conflicting shared accesses. It also flags derivatives in simple position-dependent fragment branches. The inspection follows local invocations through supported branches and early returns without running the shader.

The plugin checks supported compute operations in SPIR-V and DXIL, including products from glslang, DXC and Naga. WGSL findings describe Naga’s SPIR-V translation and stay in the build log. Other findings require an exact source location or a unique matching source diagnostic for highlighting. A macro warning can point to its definition.

In **Shader Builds**, choose a device profile or enter custom limits per variant. Presets describe API limits; the plugin does not query a GPU. Leave unknown limits blank. PTX requires an explicit `.reqntid` launch shape. Shared-memory checks cover a single supported fixed array. A clean result does not establish runtime safety.

To compare a structured buffer with existing C++ assertions, put an explicit link immediately before the record and buffer:

```slang
// @host-layout app::Vertex -> particles header=../include/vertex.hpp
struct Particle { float age; float3 position; };
StructuredBuffer<Particle, Std430DataLayout> particles;
```

For example, `static_assert(offsetof(app::Vertex, position) == 4);` conflicts with the shader's std430 offset of 16. The inspection links to the assertion. It reads unconditional file-scope `sizeof` and `offsetof` assertions in a project-local header, without running a C++ compiler. Use explicit `Std430DataLayout`, `Std140DataLayout` or `ScalarDataLayout` with plain 32-bit `float`, `int` or `uint` fields and vectors.

## Navigate between shaders

Follow verified resource connections using the same gutter arrows for source analysis, traces and captured frames:

- ![Right arrow](src/main/resources/icons/shaderReaders.svg) **Go to Consumers**
- ![Left arrow](src/main/resources/icons/shaderWriters.svg) **Go to Producer**
- ![Both arrows](src/main/resources/icons/shaderBoth.svg) **Go to producer or consumers**

Hover over an arrow for a description. Click it, or use **Find Action → Navigate Between Shaders** with the caret on a linked resource. A single verified destination opens directly. For multiple destinations, the popup shows each declaration’s file, line and column. Press Enter to navigate, change the search scope, or open the results in Find Usages.

Connections come from supported Vulkan setup code, a matching `.slang-gpu.tsv` trace or a trusted RenderDoc capture. A matching binding number alone is insufficient. **Show probable connections** in GPU Analysis settings includes inferred routes for context. Only a verified route can open a destination or create a usage. Ctrl+Click and Find Usages still follow ordinary Slang references.

Use **Alt+Enter** on a linked resource to navigate. A trusted capture can also supply dimensions and formats for textures, and sizes, element counts and strides for buffers. Hover over a texture with one matching access for a thumbnail and a link to its verified producer when available.

Capture folder discovery is off by default. Import a capture explicitly, run with RenderDoc, or configure trusted directories in **Settings → Tools → Slang → GPU Analysis**.

### Automatic RenderDoc capture

Install RenderDoc, open a trusted project and use **Find Action → Run with RenderDoc…**. Choose the application and its arguments. The plugin requests the next frame when RenderDoc connects, then imports it in the background. Only enable replay for applications you trust.

On Linux, replay workers use private RenderDoc profiles. The plugin uses Bubblewrap when installed, otherwise the system’s util-linux tools. Linux must allow private namespaces. If profile isolation fails, the plugin stops replay and reports the problem. The IDE’s GPU cache controls also cover its saved Vulkan shader caches. A failed worker gets one fresh attempt for eligible read-only requests. Use **Retry** or **Reanalyze RenderDoc Capture** after correcting a persistent problem.

For repeated runs, create a **Slang RenderDoc** configuration under **Run → Edit Configurations**. Set the executable, arguments and working directory. Add your build under **Before launch** if needed. **Capture frame** defaults to `-1` (next frame after connection). Use a positive frame number to skip startup or `0` for application-controlled or manual capture. The Vulkan playground calls the capture API itself; use `0`, the playground build directory and the argument `extended`.

**No reflection export or build wrapper is required by the [Vulkan playground](dev/renderdoc/CMakeLists.txt).** The plugin reads RenderDoc's shader reflection and matches embedded source revisions against indexed project files.

Local captures use the recorded paths. For a capture built on another machine, set **Recorded shader source directory** and **Corresponding local directory** in GPU Analysis settings when the source tree has moved. The relative paths and source revisions must match. An identical file elsewhere does not establish its identity. The Gradle playground supplies this mapping for its copied example.

For stripped compute and fragment shaders, run **Compare Shader with Captured Binary** on the saved shader. The plugin looks for a unique indexed `.spv` matching the capture and a direct `slangc` command in indexed `compile_commands.json` or CMake `build.ninja` files. In trusted projects it compares one unambiguous single-file `-g0` build on request using the project's compiler in a temporary directory. It never runs a recorded shell command. A reproduced binary establishes equivalence only. It cannot establish the original file or line, so this comparison alone enables neither source jumps nor live replacement. Excluded build folders, imports, preprocessor directives and ambiguous outputs can prevent a match.

A verified resource link connects captured shader accesses to the same resource or a supported copy. It does not establish which pixels survived rasterization or supplied a sampled value. The analysis tracks supported byte ranges and synchronization evidence internally.

For other builds an optional [wrapper](dev/renderdoc/compile_shader.py) can record a `.slangbuild` manifest in an indexed project directory. The binary, stage and entry must match a unique build and every recorded input must match the workspace. Regenerate manifests after moving the checkout. Resource history includes accesses without source links.

For Vulkan, verification covers direct single-invocation compute stores to constant-index structured buffer fields followed by a recognized global or buffer-specific shader-write to fragment-read barrier. Supported ranges include nested structures, fixed arrays and vector components. A buffer barrier must cover the bytes read from that buffer. Queue ownership transfers, dynamic indices, conditional stores and incomplete copy histories do not establish exact field provenance. Disable **Show probable connections** for verified navigation only.

### Code Vision and live shader preview

Configure the **Preview** action under **Settings → Editor → Inlay Hints → Code Vision → Slang GPU analysis**.

Code Vision shows **1 Usage** or **2 Usages** and higher to the right of referenced non-local declarations, including variables, fields, functions and types. Unreferenced declarations have no count. The plugin uses language-server references when available, resolves current-file references with older servers, and uses a local estimate while offline. **10+ Usages** indicates a limited search. Click a count to open **Show Usages**. The IDE’s **Code Vision → Usages** setting controls placement. Try the [playground examples](dev/playground/README.md#try-code-vision-and-inspections) without a capture.

Quick Documentation shows a declaration and its source information. When the layout is known, a struct shows size, alignment and wasted padding. A field shows size, trailing padding, alignment and offset. For a searchable list of fields and padding, place the caret on the struct name and choose **Alt+Enter → Show Memory Layout**.

Hover headings use lowercase and describe the declaration, for example `global variable`, `parameter` or `field`. The signature preserves source spelling. A separate **Storage** row distinguishes a push constant from a uniform buffer. For plain `uniform` entry-point parameters, the plugin labels the SPIR-V default when it can establish the type and target. Hovering the annotation itself shows `attribute` and explains its effect. Other details include binding numbers, shader stage and layout.

GPU inspections check attachment types, descriptor kinds, unbound descriptors and buffer layout conflicts. Press **Alt+Enter → Show Details** for the evidence behind a warning. Two additional inspections for overwritten and unconsumed outputs are opt-in under **Editor → Inspections → GPU Analysis**. A later frame or an external consumer may still use those outputs.

Click **Preview** above a verified entry point *before editing*. Choose a texture output, then edit the shader. The plugin compiles after 350 ms of inactivity, temporarily replaces the shader in RenderDoc and restores the original before the next replay request. Choose **Original**, **Modified**, **Difference** or **Split**. Image coordinates and RGB values refer to the displayed preview. Clear the live checkbox to freeze the last result. **Reset** returns to the capture and pauses updates. Neither action changes your source or the running application.

Preview uses the project's Slang compiler. The plugin recovers supported compiler settings from embedded Slang debug information or a matching build manifest. It compiles verified inputs, including unsaved includes, in a temporary directory. Captured `-I` directories are recreated inside this directory only when they contain verified project inputs. Supported builds target Vulkan SPIR-V with a single compute or fragment entry, a `spirv_1_*` profile, and supported optimization, debug, matrix layout and simple `-D` flags. For a downstream draw selected from a compute shader, the preview can apply edits to both shaders together. The worker checks the original binary and SPIR-V interface. For layout changes, rebuild and capture the new pipeline.

### Recapture after a successful reload

**Capture after the application reloads shaders** watches `.spv`, `.dxil`, `.dxbc` and `.cso` files beside the executable, in the working directory and directly inside their `shaders` or `Shaders` folders. After a 500 ms pause in writes the plugin requests a frame. The application must already support reloading. The new frame takes over only if it uses every binary in the batch. If the application loads them later, use **Capture Next Frame**.

The plugin also watches saves of verified debug sources from the active frame. After 1.5 seconds without another save, it requests a frame to check for in-memory recompilation. The affected shaders must appear in captured events with changed binaries, the expected source revisions, and matching entry points, stages and compiler settings. The plugin tries up to twice per accepted frame to limit capture overhead for applications without hot reload. Use **Capture Next Frame** if the application reloads later.

Linux x64 builds with the optional Vulkan observer can wait up to one additional second for a submission while a source or binary change is pending. Loading a new material alone does not request a capture. The plugin continues checking saves and binary writes if observation is unavailable or incomplete.

For stripped shaders compiled in memory, custom output directories or exact reload timing, the renderer can instead atomically replace the file named by `SLANG_RENDERDOC_RELOADED` after installing the new pipeline. Write one lowercase SHA-256 hex digest per line, computed over the installed shader binary bytes. Include only shaders that will execute in the next frame. On a failed build, leave the file alone. The signal takes precedence over file watching.

The plugin coalesces explicit signals for 250 ms, requests a frame, and checks the hashes against shaders used by captured events. A mismatch keeps the previous capture active. For automatic rotation, the renderer must supply increasing frame numbers. **Captures to keep per run** defaults to five, including the active capture. Older accepted captures are disabled and can be re-enabled in GPU Analysis settings. Beyond the limit the plugin removes disabled captures it owns in that run directory, provided their file revisions are unchanged. An open live preview follows a replacement only when its output can be matched uniquely.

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

Run `python3 -m dev.verification plan` (Python 3.12+) to inspect your platform's
requirements, then `python3 -m dev.verification run`. Use `run --target cuda`
on Linux to check generated CUDA and PTX without a GPU. The
[contributor guide](dev/validation.md#contributor-verification) covers setup,
cached compilers and reproducing the required CI checks.

See the [target validation guide](dev/target-validation.md) for backend coverage, local fixture replay and the backend review checklist.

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

Maintainers: after merging a version bump, follow the [release checklist](dev/validation.md#releasing-the-plugin).
The **Release** workflow defaults to a dry run. **Release New Version** in IntelliJ requests
publication of the verified ZIP to GitHub and Marketplace after protected approval.

Requires JDK 25 or newer. Generated ZIP is in `build/distributions/`. 

## Feedback

Please submit bugs or feature requests under GitHub Issues tab.
