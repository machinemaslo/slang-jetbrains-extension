# Playground

1. Run `./gradlew runPluginCLion`. This puts the bundled helper beside `reflection/GenerateBindings.cpp`.
2. Build `playground` in the **Playground** profile. This generates `generated/bindings.hpp`
   inside the CMake build directory. Ctrl-click (Cmd-click on macOS) `#include <bindings.hpp>` in a C++ source file to open it.
3. In `reflection.slang`, try **Find C++ Usages**, **C++ View**, or **Rename** on `PlaygroundMaterial`.

Needs CMake 3.23+ and Slang SDK 2026.22+. Logs: `./gradlew playgroundLogCLion`.

Run `runPluginCLion` again to quit the sandbox, refresh the playground sources and IDE settings, and reopen CLion with the
updated plugin. The active CMake build directory is preserved, including `bindings.hpp`. If the shared profile changes its
build directory, the previous directory is removed.
