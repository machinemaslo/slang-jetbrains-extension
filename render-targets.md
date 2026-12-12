# Render target connections

The gutter navigates between a fragment output field and a texture declaration in another pass.
Quick Documentation shows the output location, resource, set, binding and other endpoint.

**Probable** is automatic. The index looks for Vulkan subpass color references, framebuffer image
views, sampled-image writes and bound descriptor sets in C/C++ source. It recognizes designated
initializers, simple arrays, direct image-info references, and a subset of indexed descriptor loops
with constant offsets and conditional splits. Pipeline helpers such as
`createGraphicsPipeline(device, pass, shaders::Lighting, 2)` associate a qualified shader symbol with
a file stem such as `lighting.frag.slang`. This is a source heuristic: it cannot prove the identity
of C++ objects, actual command order, active build configuration, or runtime branches. A shared
number or shader field name alone is insufficient. Probable matches are suggestions only.

**Verified in trace** means a supplied capture records a store and a later sample of the same
resource version and both shader endpoints match the recorded paths, entry points, SHA-256 digests
and slots. Go to Declaration on the texture declaration can jump to the output, and Find Usages
on the output includes the texture declaration. The plugin checks the trace against the sources;
it does not authenticate the trace or record live GPU commands. The result describes that capture,
not every frame or a new build. Neither confidence level supplies rename edits or removal decisions.

## Supplying a trace

Have the renderer or a capture adapter write a UTF-8 `*.slang-gpu.tsv` file under project content,
above the shader files. Use `slang-gpu-v1` as the first line. Each subsequent row contains seven
tab-separated columns. Example with placeholders for the hashes:

```text
slang-gpu-v1
store	frame8/image3/mip0/layer0/v1	shaders/lighting.slang	draw	<lighting-sha256>	-1	1
sample	frame8/image3/mip0/layer0/v1	shaders/post.slang	post	<post-sha256>	2	1
```

1. Emit events in dependency order. Use the same ID only for the same underlying image,
   subresource and write generation, even when views differ. Assign a new ID after a write,
   clear or resource reuse. Multiple stores with the same ID invalidate that ID.
2. Record paths relative to the trace directory using `/`, the exact entry point and the lowercase
   SHA-256 of the entry file's UTF-8 text with LF line endings, without a BOM. Hash the source used
   for that capture. The digest does not cover imports, compiler options or host code.
3. `store` takes `-1` and the shader's color output location, **before** attachment remapping.
   `sample` takes descriptor set then binding. Slang spells those in reverse: `[[vk::binding(1, 2)]]`.

The supported shader subset is a single explicit `[shader("fragment")]` entry per file, an
`SV_TargetN` return-struct field and an explicitly bound `Texture2D` read directly in the entry
body (such as `.Load`, `.Sample` or indexing). Conditional files, explicit location overrides,
indirect reads through helper functions, and dynamic or unresolved host expressions may give no
result. Files over two million characters are skipped. No compiler or renderer runs during lookup.

## RenderDoc capture reader (developer integration)

`slanglsp.renderdoc.RenderDocRuntime` is a lazy application service. `installation()` probes
the local Python replay API and the companion CLI. `header(path)` opens only the capture container
and reports the graphics API, recording platform and local replay support. `inspect(path)` checks
support, opens a local replay, inventories actions and shader modules, closes replay, and streams
the capture through SHA-256. It rejects a capture that changes during inspection. Pass only a
user-selected or trusted file. The editor still uses the trace above for resource connections;
the reader does not automatically open `.rdc` files found in a project.

The worker uses a standalone Python interpreter in isolated mode when bindings are available,
otherwise `qrenderdoc --python`. Each request runs in a separate temporary directory. Probing and
header reads have a 15-second process timeout; full inspection has a 120-second timeout.
Successful discovery is cached for five minutes. Missing installations or unavailable Python
bindings are cached for 30 seconds. Settings changes or `refresh = true` bypass both caches.
Cancellation, process failures and capture errors do not populate the discovery cache.
Optional machine-local environment overrides, all absolute paths:

| Variable | Value |
|---|---|
| `SLANG_RENDERDOC_HOME` | RenderDoc installation directory or executable |
| `SLANG_RENDERDOC_PYTHON` | Python interpreter matching the standalone bindings |
| `SLANG_RENDERDOC_MODULES` | Directory containing the native `renderdoc` Python module |

Compiled API support and APIs reported by available replay GPUs are distinct. Recorded device
identity and raw driver version are read from Vulkan initialization chunks when present;
the replay driver describes the current machine. Unknown frame numbers and timestamps are
absent. Shader stages and debug source availability describe the module inventory, not proof
that a particular draw used a shader or read a resource.

To reproduce the Linux integration test from the repository root:

```sh
python3 dev/renderdoc/run.py
SLANG_RENDERDOC_CAPTURE="$PWD/build/renderdoc/frame.rdc" \
  ./gradlew test --tests '*RenderDocRuntimeTest' --rerun-tasks
```

The test copies just the `.rdc` into an unrelated directory, exercises discovery, header and
metadata extraction, checks the digest and tests malformed input. The Python lifecycle test
uses a stub module for the unsupported-device case.

## Performance and limits

IntelliJ indexes candidate files individually. A changed index, project roots or VFS structure
invalidates the project graph. The next background lookup joins the indexed facts again, without
reparsing unchanged source files. A cached lookup checks freshness and selects a file's adjacency
map. Lookup does not traverse the project, call `slangd` or spawn a compiler.

For already hashed file keys and ordinary hash distributions, lookup by file and declaration
offset takes expected **O(1)** and enumerating `k` edges takes **O(k)**. Returning `k` distinct
results requires at least `k` outputs and even a miss requires a query, hence **Ω(1 + k)**.
The adjacency lookup meets this asymptotic lower bound. This is not a CPU-cycle lower bound,
a worst-case guarantee for hashing, or a bound on IntelliJ index refresh, rendering or PSI loading.
The initial scan must inspect the input in the worst case; the implementation also pays to store
facts and materialize both directions of each edge.

Run the opt-in benchmark on Linux with the project's configured JDK and native test dependencies:

```sh
SLANG_GPU_BENCH=1 SLANG_GPU_SOURCE=/absolute/path/to/src \
  ./gradlew test --tests '*ResourceGraphTest' --rerun-tasks
```

`SLANG_GPU_SOURCE` is optional. It reads `.slang`, `.ccm`, `.cpp` and `.hpp` files and reports
connections and parse-plus-join times with file I/O excluded. Use a source directory without
build products. The synthetic benchmark builds graphs of 10 to 10,000 independent edges and
compares lookup with a single-map baseline that already knows the offset. It measures 41 batches
after five warmups, with 10,000 queries per lookup batch. The IDE fixture separately times 101
batches of 100 cached service queries, including freshness checks under a read action.
Reported lookup percentiles are across batch averages, not individual UI interaction latencies.

### Example Linux run

Intel Core Ultra X7 358H, OpenJDK 27.0.1.1, IntelliJ 2026.2 test fixture:

| Work | Median | p95 |
|---|---:|---:|
| Parse and join 36 Slang and 99 C++ module files (362,752 bytes) | 5.37 ms | 6.70 ms |
| Join indexed facts for 10,000 synthetic edges | 10.80 ms | 17.99 ms |
| Cached IDE service query, two shaders and a trace | 2.42 µs | 4.28 µs |
| Graph lookup, 10,000 edges | 22 ns | 23 ns |
| Single-map reference, 10,000 keys | 11 ns | 12 ns |

The reference removes the offset lookup and all index checks. It is a comparison point, not
a physical speed limit. These measurements do not establish that no faster implementation exists.
