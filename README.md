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
[render target connections](render-targets.md). The plugin distinguishes probable Vulkan source matches
from connections verified in a RenderDoc capture or supplied GPU trace.

Use **Tools → Slang → Import RenderDoc Captures…** to [analyze `.rdc` files](render-targets.md#import-renderdoc-captures).
You can also select captures in the Project view, drop them into the editor, or trust a directory
for automatic replay. Capture analysis stays in the IDE system directory. No trace conversion
is needed. Quick Documentation shows capture-specific events and resource details. For structured
buffers with matching reflection, the packing inspection estimates savings over the observed range.

Manage captures, installation detection, replay limits and the cache in **Settings → Tools → Slang →
GPU Analysis**. Use **Tools → Slang → Show GPU Render Graph** to follow event dependencies.
Optional **Run with RenderDoc** launches a selected executable without changing its run configuration.

## MCP

Enable **MCP Server** in IDE settings to expose Slang tools:

- `slang_lookup` — search official Slang documentation.
- `slang_check_files` — check Slang files for compiler diagnostics.
- `slang_symbol` — look up symbols and references.
- `slang_gpu_render_graph` — list cached captures or page through recorded events.
- `slang_gpu_producers`, `slang_gpu_consumers`, `slang_gpu_impact` — follow captured dependencies.
- `slang_gpu_resource_info`, `slang_gpu_pipeline`, `slang_gpu_layout` — inspect captured resources and bindings.

GPU queries use the IDE's existing analysis. They never start a replay. See the
[capture query guide](render-targets.md#cached-mcp-queries) for arguments and limits.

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
