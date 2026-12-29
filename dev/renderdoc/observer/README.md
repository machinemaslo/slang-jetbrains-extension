# Vulkan submission observer (Linux prototype)

Build with a C++20 compiler and Vulkan SDK headers. The optional submission test also needs Slang and OpenSSL development files.

```sh
cmake -S dev/renderdoc/observer -B build/observer -DCMAKE_BUILD_TYPE=Release
cmake --build build/observer
```

For a Linux x64 test distribution, run `./gradlew -PvulkanObserverDir=build/observer buildPlugin`. This packages the library and its manifest. Users of that distribution need no environment configuration. The observer loads SHA-256 from `libcrypto.so.3` or `libcrypto.so.4` at runtime. If neither is available, it forwards Vulkan calls without collecting submissions. Standard builds omit this experimental library.

For local development, `SLANG_VULKAN_OBSERVER` can point at an absolute, trusted observer build directory instead. The plugin adds the directory to `VK_ADD_IMPLICIT_LAYER_PATH` and enables the layer only for RenderDoc launches with reload enabled. No system layer registration is needed.

Check `VK_LOADER_DEBUG=layer` for the order application → observer → RenderDoc. Loading the observer as an explicit layer below RenderDoc can report the overlay's shader hashes. `CaptureImportActionTest` compares submitted hashes against captured `vkcube` shaders when the observer is configured.

The layer records pipelines at supported draw and dispatch commands, including work in secondary command buffers. After a successful queue submission it compares the set of used hashes with the previous nonempty submission on that queue. A → B → A produces three entries. Bind-only command buffers produce none. A submission is a timing hint; it cannot establish execution or pixel coverage.

The launch directory holds one preallocated `shader-submitted.<pid>` journal per observed process. The little-endian v1 header records the protocol, process ID, latest sequence and incomplete flag. Its 64 slots each hold a sequence, queue ID and up to 512 digests. Readers check the sequence on both sides of each read. A gap, invalid record or incomplete flag discards the batch and leaves ordinary capture probes available. The IDE reads only the target PID's journal while a source save or binary change is pending. It does not request captures for unknown hashes alone.

Shader objects, pipeline libraries, inline modules, mesh and ray tracing commands, descriptor changes and synchronization are outside the supported observation scope. Validate loader ordering, frame times, memory growth and application compatibility before enabling it for release.

## In-memory submission check

The optional test compiles A → B → A with the Slang API, destroys each module after pipeline creation, and checks the journal before and after `vkQueueSubmit2`, including bind-only and overwritten binds. It also times 50,000 repeated binds per revision. This measures a hot dispatch path only.

CTest also runs `submission_test --wrap` to check 129 alternating in-memory revisions in one process, crossing the 64-slot journal boundary twice. This case uses fewer binds per revision and is for correctness only.

```sh
sdk="$PWD/vcpkg_installed/x64-linux"
cmake -S dev/renderdoc/observer -B build/observer -DCMAKE_BUILD_TYPE=Release \
    -DTEST_SUBMISSION=ON -DCMAKE_PREFIX_PATH="$sdk"
cmake --build build/observer
export LD_LIBRARY_PATH="$sdk/tools/shader-slang${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}"
build/observer/submission_test
ctest --test-dir build/observer --output-on-failure
VK_ADD_IMPLICIT_LAYER_PATH="$PWD/build/observer" SLANG_OBSERVE_VULKAN=1 \
    SLANG_RENDERDOC_SUBMITTED="$(mktemp -d)/submitted" \
    renderdoccmd capture -w "$PWD/build/observer/submission_test"
```
