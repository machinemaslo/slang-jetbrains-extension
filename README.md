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
| Check shader algorithms, architecture and translations | `./gradlew fastCheck` |
| Test GPU features with IDE fixtures | `./gradlew gpuTest` |
| Run ordinary tests and plugin structure checks | `./gradlew check` |
| Run [live capture checks](dev/playground/README.md) | `./gradlew renderDocTest` |
| Measure GPU analysis and graph performance | `./gradlew benchmarkGpu` |
| Build and verify compatibility with the pinned IDE | `./gradlew releaseCheck` |

`fastCheck` and `gpuTest` run without native tools or RenderDoc. Use `./gradlew fastTest --tests '*ResourceGraphTest'` to focus on source and trace relationships. Ordinary `test`, `check` and `releaseCheck` require a bootstrapped vcpkg checkout (`VCPKG_ROOT`), CMake, Ninja, and native build tools. On Windows, use `.\gradlew.bat` instead of `./gradlew`.

See [GPU test selection and CI](dev/validation.md) for conditional coverage, reports and task graph checks.

Maintainers: after merging a version bump, run **Release New Version** from IntelliJ on the
Linux GPU machine. It requests a GitHub release and Marketplace submission using the validated
ZIP. [Approve the release in GitHub Actions](dev/validation.md#releasing-the-plugin) to publish.

Requires JDK 25 or newer. Generated ZIP is in `build/distributions/`. 

## Feedback

Please submit bugs or feature requests under GitHub Issues tab.
