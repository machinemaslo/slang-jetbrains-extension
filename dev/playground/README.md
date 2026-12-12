# Welcome to the playground

## You can see how the plugin works here

### RenderDoc (Linux)

From the plugin repository root, run `python3 dev/renderdoc/run.py` and then `./gradlew runPlugin`.
The first command builds the Vulkan example, captures one offscreen frame, replays both draws
and writes `renderdoc/frame.slang-gpu.tsv` beside the shaders in the project template.
`runPlugin` copies them into the IDE playground. Use `runPluginCLion` for CLion.

In `renderdoc/tonemap.frag.slang`, use Go to Declaration on the **declaration** of `gDirectTexture`.
It should jump to `directEmission` in `resolve.frag.slang`. Hover or use the gutter for the reverse
link. `sky` is intentionally unconsumed.

Open `build/renderdoc/frame.rdc` in RenderDoc to inspect the two draws. Compare the first draw's
second color attachment with the second draw's fragment texture at set 2, binding 1. To launch
the compiled program manually, open `build/renderdoc/playground.cap` and click **Launch**.
It captures automatically and exits. Only the Python runner also exports the plugin trace.

Requirements: a Vulkan 1.3 GPU, Vulkan headers (including Vulkan-Hpp), loader and validation layers,
RenderDoc with `qrenderdoc`, `renderdoccmd` and `renderdoc_app.h`, CMake, Ninja, a C++20 compiler,
Python 3 and `slangc` on PATH or in the repository's Linux vcpkg installation.
Run the integration test after capture with:

```sh
SLANG_RENDERDOC_FIXTURE="$PWD/dev/playground/renderdoc" ./gradlew test --tests '*ResourceGraphTest.navigateCapturedPlayground'
```
