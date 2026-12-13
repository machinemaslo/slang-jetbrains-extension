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

## Import RenderDoc captures

In a trusted project, choose **Tools → Slang → Import RenderDoc Captures…**, right-click one or more
local `.rdc` files in the Project view, or drop captures into the editor. Mixed drops go to
the IDE's usual handlers. Import runs in the background. Cancel from the progress indicator
to stop pending work; already imported captures stay associated with the project.
The notification reports draw and dispatch counts for one capture or the batch result.

The original files stay in place. The IDE stores canonical paths and SHA-256 digests in
workspace state. Projects share a checksummed metadata cache under the IDE system directory
(`slang/renderdoc/v1.cache`, internal schema 2). It keeps up to 128 paths and 32 MiB of serialized data, evicting
the oldest imports first. A missing or corrupt cache is rebuilt on demand. Reopen alone
never starts RenderDoc. Reimport a changed capture to update its association.

An unchanged path, file key, size and modification time give an expected O(1) warm lookup
without reading capture contents. These attributes are a revision heuristic, not a byte-level
guarantee. For new revisions the reader samples up to 4 KiB at each end. A sample match
requires a full SHA-256 comparison before sharing metadata across revisions. Exact hashing
is Θ(file size); any byte could differ. A cold import uses one inspection, including preflight.
Concurrent imports of the same revision share a job until its last subscriber cancels.

### Automatic discovery

The project watches `captures`, `renderdoc`, `build/captures`, `build/renderdoc`, previously
imported locations, directories in `SLANG_RENDERDOC_CAPTURE_DIRS` (system path separator),
and the save, temporary and last capture file directories in qrenderdoc's `UI.config`.
Discovery is nonrecursive. Untrusted directories only populate **Import Discovered Capture…**.
Importing one file never grants permission to replay other files from its directory.

Choose **Tools → Slang → Trust Directory for Automatic RenderDoc Replay…** to include a
specific directory and analyze existing and new `.rdc` files. For the playground, trust the
repository's `build/renderdoc` directory and run `python3 dev/renderdoc/run.py` again.
Changes use filesystem events and a stable-revision delay. Symbolic links are excluded from
automatic import. **Stop Automatic Replay in Directory…** revokes that project's permission.
**Remove Capture from Project…** excludes the path until explicitly imported again and keeps
the original file. **Reanalyze RenderDoc Capture…** bypasses the metadata cache.

### Settings and capture management

Open **Settings → Tools → Slang → GPU Analysis**. The installation path, replay timeout
(10–600 seconds, default 120), cache capacity (1–128 captures) and retention apply to all
projects. Leave the path blank to use environment overrides and automatic detection. **Validate**
probes the entered installation without replaying a capture. Disabling retention removes the
disk archive and keeps a bounded session cache. **Clear Cache** removes shared analysis,
leaving captures on disk and associations in workspace state. Reimport to rebuild missing data.

Discovery, automatic analysis, trusted directories and probable links are project settings.
Disabling discovery stops scanning for unrelated captures; known paths are still monitored for
changes. Disable automatic analysis separately to stop importing new files in trusted directories.
Select a row to enable, disable, remove or reanalyze it. Capture actions take effect immediately.
Disabling excludes a capture from navigation, inspections and MCP. A dash means information is
unavailable. The verified count is for connections in the current graph, not distinct declarations.

### Graph, inspections and optional launch

Choose **Tools → Slang → Show GPU Render Graph…** and select an indexed capture.
Expand events to see shader stages, entries, resource access modes, views and first–last
observed event IDs. Double-click an arrow to follow a dependency, or a matched shader to
open its source. Lifetimes are observed use intervals, not allocator lifetimes.

In **Settings → Editor → Inspections → GPU Analysis**, configure numeric attachment mismatches,
descriptor kind mismatches, accessed null descriptors, overwrites, outputs with no subsequent
observed use, and reflected layout conflicts individually. Overwrite and unconsumed observations
are off by default. Even a final presentation output may have no reader in the recorded interval.
These inspections do not offer removal fixes. Reanalyze older captures for new reflection fields.

**Run with RenderDoc…** in **Tools → Slang** asks for a local executable and arguments, runs
`renderdoccmd capture` from the executable's directory and labels captures with the currently
selected run configuration (or executable name). It does not run build steps or inherit that
configuration's custom environment. **Capture Next Frame** requests one frame from the last
launched live target via RenderDoc local target control. The application must present a frame.
Look in the notified IDE system directory under `slang/renderdoc/runs`; new files are offered for
import. **Open Capture in RenderDoc…** opens a selected file in `qrenderdoc`.

### Cached MCP queries

Start with `slang_gpu_render_graph()` to list enabled capture digests. Pass `capture` (the digest)
and optionally `after` (exclusive event ID) to page through events. `slang_gpu_pipeline`,
`slang_gpu_producers`, `slang_gpu_consumers` and `slang_gpu_impact` take `capture` and `event`.
`slang_gpu_resource_info` and `slang_gpu_layout` take `capture` and `resource` (for example
`ResourceId::93`). Lists report truncation after 100 results. Impact follows current event
dependencies, carrying the weakest confidence along each path. It cannot prove changes to pixels.
Results omit embedded shader text and compiler arguments.

### Shader identities and dependency evidence

Each import records the RenderDoc and analysis versions, binary hashes, entry points, stages,
reflection, debug mappings, compiler flags, resources and ordered execution evidence.
Embedded text up to 64 KiB per source is retained with its digest. Larger sources keep
their digest. Modules are shared across captures. Legacy metadata-only records are upgraded
on the next authorized import. The helper limits replies to 8 MiB.

The project runtime index joins cached evidence to a source snapshot in the background without replay.
It checks unsaved documents, embedded source dependencies, plugin compiler settings and
common build inputs (`slangconfig.json`, `compile_commands.json`, `CMakeLists.txt`,
`CMakePresets.json`). It does not evaluate arbitrary build scripts or reconstruct external
build environments. Exact binary identity verifies the artifact, not a similarly named source.
Unambiguous source digest and entry matches can verify source identity. Reflection-only
matches are at most probable. Missing inputs or changed source revisions prevent current
verification. The query requires a bounded workspace snapshot (16 MiB per file, 128 MiB total).

`ResourceVersions` tracks writes by resource ID and range, with separate mip/layer and
buffer intervals. Barriers preserve content. Shader reads require usage history and an
accessed descriptor. Storage accesses with unknown direction, unresolved allocation
overlap, partial writes and copies with incomplete range evidence cannot establish a
verified link. Each connection retains the capture, events, bindings, versions, shader
identities and source revisions.

### Using runtime evidence in the editor

No TSV export is needed. Use **Go to Declaration** on a texture declaration to find verified
producers, or **Find Usages** / **Show Usages** on an output field to include verified consumers.
The gutter can show multiple destinations, including probable suggestions. Follow the input and
output declarations of intermediate passes to continue along a chain. Quick Documentation lists
each capture separately, with its digest prefix, resource version, format and dimensions or
buffer size, bindings and write → copy → read event IDs where available. Repeated observations
of one target share a navigation destination.

An edit invalidates affected links immediately. Historical observations do not verify the edited
source. Current verified uses across captures can suppress unused-symbol warnings and block stale
removal actions. Neither an unaccessed binding nor absence from a capture proves a symbol unused.

For an accessed structured buffer with unambiguous source and reflection, Quick Documentation
shows the consuming entry and binding, compiled offsets, stride and byte range. The element count
is the capacity of an integral range, not a count of individual GPU loads. Packing warnings estimate
savings only when offsets and stride agree with the source layout and the saving is unambiguous.
The estimate applies to that range only. It does not authorize a fix or update host-side layouts.
Reanalyze older captures to collect missing layout metadata.

### RenderDoc capture reader

`slanglsp.renderdoc.RenderDocRuntime` is a lazy application service. `installation()` probes
the local Python replay API and the companion CLI. `header(path)` opens only the capture container
and reports the graphics API, recording platform and local replay support. `inspect(path)` checks
support, opens a local replay, inventories actions and shader modules, closes replay, and streams
the capture through SHA-256. It rejects a capture that changes during inspection. Pass only a
user-selected or trusted file.

The worker uses a standalone Python interpreter in isolated mode when bindings are available,
otherwise `qrenderdoc --python`. Each request runs in a separate temporary directory. Probing and
header reads have a 15-second process timeout; full inspection defaults to a 120-second timeout.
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
python3 dev/renderdoc/run.py --extended
SLANG_RENDERDOC_CAPTURE="$PWD/build/renderdoc/frame.rdc" \
SLANG_RENDERDOC_EXTENDED="$PWD/build/renderdoc/extended.rdc" \
SLANG_RENDERDOC_FIXTURE="$PWD/dev/playground/renderdoc" \
  ./gradlew test --tests '*RenderDocRuntimeTest' --tests '*CaptureImport*Test' \
  --tests '*CaptureDiscoveryTest' --tests '*ResourceVersionsTest' --rerun-tasks
```

The test copies just the `.rdc` into an unrelated directory, exercises discovery, header and
metadata extraction, checks the digest and tests malformed input. The Python lifecycle test
uses a stub module for the unsupported-device case.

The extended run also generates `build/renderdoc/extended.rdc` with a compute dispatch,
five draws, repeated consumers and overwrites, a storage buffer, a copy into mip 1/layer 1,
two views of that slice, and a stripped optimized shader variant. The packaged worker checks
the resource history and reflected `Tile` stride (48 bytes). The original capture independently
checks the final pixel. Deterministic tests cover disjoint mips and layers, ambiguous duplicate
names, missing debug information, stale sources, partial writes and shared allocations.

On Windows set `SLANG_RENDERDOC_WINDOWS_FRAMES` to a directory of native `Vulkan.rdc`,
`D3D11.rdc` and `D3D12.rdc` frames and run `RenderDocRuntimeTest`. On macOS the same suite
checks unavailable replay alongside static shader indexing. Linux results do not cover those hosts.

On a Linux desktop, `SLANG_RENDERDOC_VKCUBE=/usr/bin/vkcube ./gradlew test --tests
'*CaptureImportActionTest.launchesAndRequestsOneFrame'` launches a short-lived Vulkan cube
through the IDE service. It requests a frame, checks the run label and Vulkan header, and
verifies that discovery alone did not authorize replay. The test needs a working display.

## Performance and limits

Runtime snapshots index captures by source dependency and shader, events by resource within
each capture, and links by file and declaration offset. Adding a capture reuses unchanged
fragments. Background updates can enumerate workspace inputs and rebuild merged indexes;
revision-keyed caches reuse unchanged shader text, tokens and hashes. The editor reads the
published snapshot without opening capture files, invoking a compiler or waiting for replay.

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

For the direct RenderDoc benchmark, first generate `build/renderdoc/frame.rdc` with
`python3 dev/renderdoc/run.py`, then run:

```sh
SLANG_GPU_BENCH=1 SLANG_RENDERDOC_CAPTURE="$PWD/build/renderdoc/frame.rdc" \
  SLANG_RENDERDOC_FIXTURE="$PWD/dev/playground/renderdoc" \
  ./gradlew test --tests '*CaptureDiscoveryTest' --rerun-tasks
```

The fixture times 101 batches of 1,000 lookups on one verified connection after import.
It also checks reuse after adding a second capture and invalidation on an unsaved edit.
These timings exclude replay, indexing, target PSI resolution and UI rendering.

### Example Linux run

Intel Core Ultra X7 358H, OpenJDK 27.0.1.1, IntelliJ 2026.2 test fixture:

| Work | Median | p95 |
|---|---:|---:|
| Parse and join 36 Slang and 99 C++ module files (362,752 bytes) | 5.37 ms | 6.70 ms |
| Join indexed facts for 10,000 synthetic edges | 10.80 ms | 17.99 ms |
| Cached IDE service query, two shaders and a trace | 2.42 µs | 4.28 µs |
| Graph lookup, 10,000 edges | 22 ns | 23 ns |
| Single-map reference, 10,000 keys | 11 ns | 12 ns |
| Runtime snapshot lookup, Vulkan two-pass capture | 31 ns | 292 ns |
| Cached IDE service query, same capture | 1.228 µs | 1.670 µs |

The reference removes the offset lookup and all index checks. It is a comparison point, not
a physical speed limit. These measurements do not establish that no faster implementation exists.

### Replay, cache and scaling measurements

After generating the playground captures, run:

```sh
python3 dev/renderdoc/measure.py
SLANG_GPU_BENCH=1 SLANG_GPU_SCALE=1 \
  SLANG_RENDERDOC_CAPTURE="$PWD/build/renderdoc/frame.rdc" \
  SLANG_RENDERDOC_FIXTURE="$PWD/dev/playground/renderdoc" \
  ./gradlew test --tests '*GpuScaleTest' --tests '*CaptureDiscoveryTest' --rerun-tasks
```

The following Linux Vulkan measurements used RenderDoc 1.46 with embedded Python on an
Intel Arc B390. Native timings are inside the worker, excluding interpreter startup, hashing
and reply encoding. Opening includes the container, support check and replay controller.
Shader time covers reflection and conversion; the remaining extraction time includes resource
inventory, usage history, moving to frame events and descriptor processing. A header request
through the full isolated process boundary took 424 ms median, including process startup.

| Operation | Median | p95 | p99 | Minimal reference (median) |
|---|---:|---:|---:|---|
| Open for replay | 32.25 ms | 244.88 ms | 453.11 ms | Reused process, controller only: 24.34 ms |
| Extract shaders | 0.677 ms | 0.873 ms | 1.101 ms | Enumerate shader IDs: 0.081 ms |
| Extract resources and events | 13.02 ms | 35.42 ms | 85.76 ms | List textures and buffers: 0.004 ms |
| Serialize and replace archive | 258 µs | 419 µs | 1,458 µs | Raw byte write: 4.92 µs |
| Restore and verify archive | 503 µs | 699 µs | 992 µs | Raw byte read: 3.68 µs |
| Select affected files for one edited dependency | 79 ns | 162 ns | 280 ns | Reverse lookup alone: 36 ns |
| Snapshot adjacency | 31 ns | 292 ns | 323 ns | File map alone: 40 ns |
| Cached IDE query | 1,228 ns | 1,670 ns | 1,725 ns | Snapshot adjacency: 31 ns |

Reference operations omit work and are timed separately. At nanosecond scale, JVM warmup
and scheduling noise can invert short timings. The invalidation measurement includes the
reverse lookup and collecting two affected files, not the subsequent asynchronous rebuild.
There were 21 native samples and 101 cache samples. At 21 samples p99 is the maximum.

The scaling fixture feeds `ResourceVersions` one exact writer followed by *n* reads of the
same range. Its reference materializes just the already-known writer/reader ID pairs in a
primitive array. The fixture measures graph construction, not capture replay or PSI generation.
There are three warmups and 101 measured builds through 10,000 edges, then 21 per size.

| Connections | Median | p95 | p99 | Pairs median | Allocated bytes/build | Heap pool peaks (MB) |
|---:|---:|---:|---:|---:|---:|---:|
| 10 | 48 µs | 64 µs | 79 µs | 0.90 µs | 3,244 | 338 |
| 100 | 59 µs | 160 µs | 170 µs | 1.10 µs | 22,524 | 340 |
| 1,000 | 359 µs | 381 µs | 394 µs | 9.77 µs | 216,125 | 365 |
| 10,000 | 718 µs | 1,297 µs | 1,608 µs | 95.54 µs | 1,139,611 | 503 |
| 100,000 | 4.04 ms | 4.18 ms | 4.33 ms | 0.25 ms | 10,881,789 | 472 |
| 1,000,000 | 48.98 ms | 124.79 ms | 141.31 ms | 2.32 ms | 110,587,205 | 1,937 |

`ThreadMXBean` reports current-thread allocation volume, not object counts. Each build
materializes exactly *n* connection records and *n* consumer observations, plus indexing
and temporary objects. The million-edge pair array allocated 16,000,037 bytes including
measurement overhead. The heap column sums reset JVM pool high-water marks across the
sample series, including inputs, test infrastructure and uncollected builds; it is not the
retained size of a graph. Serialization/restoration allocated 109,411/280,957 bytes per
operation. The editor fixture measured 0/352 bytes per snapshot/IDE query (rounded down)
and 248 bytes per affected-file selection. A separate `tracemalloc` run retained 381 Python
blocks (43,748 bytes), peaking at 53,503 traced bytes during extraction. The full reference
worker peaked at 167,892 KiB RSS, including native replay. GPU memory is not measured.

**Bounds.** Reading a header costs at least the bytes required by the container; replay
initialization also depends on driver and recorded state. Extracting *s* bytes of shader
evidence or *r* resources and *a* access records costs Ω(*s*) or Ω(*r + a*) just to emit
them. A checksummed archive of *b* bytes requires Ω(*b*) serialization and restoration.
The store rewrites its bounded archive, not just the new entry. Hashing a module costs
Θ(module bytes); deduplication by prehashed ID is expected O(1). A materialized event or
connection index must visit the inputs and emit the edges, Ω(*n + e*). The exact-range
fixture meets that bound in expectation. Partial writes can require backwards scans and
range splitting, and shared heaps can fan out to many aliases, so this is not a universal
linear bound. Enumerating *k* indexed events or edges costs expected Θ(1 + *k*).
Invalidation must visit the affected set; broader configuration or root changes can require
all fragments. End-to-end rebuilds also pay to enumerate workspace inputs and merge indexes.
