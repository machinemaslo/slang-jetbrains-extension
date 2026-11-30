# Playground

1. Run `./gradlew runPluginCLion`.
2. Build `playground` or `reflection_preview` in **Playground Debug** or **Playground Release**. This generates
   `bindings.hpp` in `<build-dir>/generated/<configuration>/<target>/`. Ctrl-click
   (Cmd-click on macOS) `#include "bindings.hpp"` in a C++ source file to open that target's header.
3. In `reflection.slang`, try **Find C++ Usages**, **C++ View**, or **Rename** on `PlaygroundMaterial`.

Needs Slang SDK 2026.22+. Logs: `./gradlew playgroundLogCLion`.

Run `runPluginCLion` again to quit the running sandbox, stage the updated plugin, and reopen CLion.
