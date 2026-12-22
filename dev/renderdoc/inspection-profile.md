# Render Graph inspection profile

## Reproduce on Linux

The original reference workload below predates the playground's push constant update and
storage access direction analysis. New runs can have different event IDs,
graph sizes and visible requests. Use the same capture for timing and call counts.

Use the repository's test dependencies and a Vulkan GPU, `slangc`, CMake, Ninja,
Vulkan headers, `renderdoc_app.h`, `renderdoccmd` and `qrenderdoc`. Run from the
repository root. The generator updates the development playground's trace and
replaces the captures under `build/renderdoc`. Keep the same capture until the
call audit finishes: the audit checks its SHA-256 against the test log.

```bash
python3 dev/renderdoc/run.py --extended
export SLANG_RENDERDOC_CAPTURE="$PWD/build/renderdoc/frame.rdc"
export SLANG_RENDERDOC_EXTENDED="$PWD/build/renderdoc/extended.rdc"
export SLANG_RENDERDOC_FIXTURE="$PWD/dev/playground/renderdoc"
SLANG_GRAPH_PROFILE=1 ./gradlew --no-configuration-cache test --rerun --offline -x installTestDependencies \
  --tests '*CaptureDiscoveryTest.extendedGraph*' > build/renderdoc/profile.log 2>&1
grep 'GraphProfile ' build/renderdoc/profile.log
python3 dev/renderdoc/preview_counts.py build/renderdoc/profile.log
```

`--rerun` forces the test task to run when only the capture or environment
changed. Omit `--offline -x installTestDependencies` for a fresh checkout.
Regeneration may change the hash or resource IDs. The profiler uses actual
visible graph requests, not a list of hard-coded event IDs.

For the release checks, leave the three capture variables exported and run:

```bash
SLANG_GPU_BENCH=1 ./gradlew test --offline -x installTestDependencies \
  --tests 'slanglsp.renderdoc.*' --tests 'slanglsp.editor.rendergraph.*' \
  --tests 'slanglsp.gpu.*' --tests 'slanglsp.editor.navigation.*' \
  --tests 'slanglsp.editor.inspections.*' --tests 'slanglsp.SlangBundleTest' \
  verifyPlugin --continue
```

`PreviewStoreTest` and `InspectionTest` also run without RenderDoc. The former
uses synthetic preview payloads; the latter checks coordinates, typed decoding,
display transforms, layout rejection and allocation identities. The capture
tests additionally check that authorization rejects disabled and replaced files
even after a cache hit, and compare the fixture's file tree before and after
inspection. The timeout and process-tree cleanup checks use local Linux child
processes, not a deliberately hung GPU.

Reference release run: **204 passed, 9 skipped, 0 failed**. Skips covered
platform-specific or opt-in compiler, benchmark, workspace and launch checks.
Plugin Verifier reported **Compatible** against `IU-262.8665.258`, with
38 experimental API usages. All 127 graph message keys and placeholder sets
matched across English, Russian and Simplified Chinese.

On the basic capture, indexed runtime lookup measured 41 ns median / 48 ns
p95 with zero allocated bytes per lookup. IDE target lookup measured 528 ns
median / 1,285 ns p95 and 304 allocated bytes per lookup. These are batch
averages over 101 groups of 1,000 lookups, not individual keystroke latencies.

## Shader graph and contextual inspector (phases 1–3)

The Linux regression run covered both Vulkan fixtures, graph and GPU tests,
GPU navigation, inspections and localization: **161 passed, 10 skipped**.
The skips were platform-specific or opt-in. Plugin Verifier reported compatibility
with `IU-262.8665.258` and 38 experimental API usages. All 222 `graph.*` keys
and placeholders matched across English, Russian and Simplified Chinese.

Using the same RenderDoc 1.47 capture, GPU, viewport and zoom as the
[persistent worker measurements](#before-and-after-renderdoc-147), the graph
had 23 cards and 22 connections. The native audit counted one controller open,
eight seeks and 1,483,152 bytes of thumbnail data for 11 visible images, with
zero full-mip reads. **Scan Textures** runs separately and reads full slices
for fingerprints even when it samples numeric values.

| Operation | Rounds | Median (ms) | p95 (ms) |
|---|---:|---:|---:|
| First scheduled paint, fresh process | 11 | 619.06 | 766.73 |
| Uncached scheduled paint, live worker | 11 | 187.05 | 252.22 |
| Cached scheduled paint | 11 | 31.39 | 40.20 |
| Pan and offscreen paint | 201 | 7.00 | 7.46 |

The first scheduled paint took 111 ms longer at the median than the previous
worker run. The two profiles were taken separately, so they do not isolate the
cost of the UI changes. Live IDE rendering and other platforms remain unmeasured.

## Persistent interactive replay

The application serializes interactive requests in one worker. A project or
installation change replaces the process. Switching captures closes the old
controller and file before opening the next one. Imports run separately because
the metadata cache coalesces them across projects. Probes, header reads and
capture control also stay short-lived.

Each request has a numbered directory under the private worker directory.
The sender publishes JSON by atomic rename after writing the payload. The IDE
removes the request directory after decoding the response. This works with
`qrenderdoc --python`, which owns the host streams. The IDE drains combined
stdout and stderr, keeping the last 4,096 characters for diagnostics.

The runtime checks authorization and file revision before and after each job,
every 200 ms during a wait and once per second while idle. After 60 seconds
idle it requests shutdown, allowing one second for native teardown. Cancellation,
timeout and failed requests discard the process. The script also exits after
75 seconds waiting for a request if the IDE disappears.

### Before and after (RenderDoc 1.47)

Linux, `/usr/bin/qrenderdoc`, Intel Arc B390, driver 26.3.2, IU-262.8665.258.
Both runs used the same Vulkan capture (SHA-256
`764a7edc3d0d352429a9ac2a41e673830c7fc390c648f818bcce93565ae50c77`),
11 visible images at eight positions and a 2560×1800 viewport at 80% zoom.
Times are milliseconds over 11 rounds. The preview cache was cleared for
uncached viewport tests. A fresh worker starts after import and graph layout.

| Operation | Original median | New median | New p95 |
|---|---:|---:|---:|
| First scheduled paint, fresh process | 595.58 | 507.60 | 571.72 |
| Uncached scheduled paint, live worker | — | 176.55 | 186.70 |
| Cached scheduled paint | 28.07 | 28.30 | 32.77 |
| Uncached batch, fresh process | 434.93 | 343.72 | 383.97 |
| Uncached batch, live worker | — | 18.25 | 20.95 |
| Uncached selected image, after batch | 435.18 | 5.65 | 6.10 |
| Eleven serial requests, after batch | 4739.73 | 53.33 | 65.61 |
| Cancellation and cleanup during startup | 8.71 | 8.48 | 11.14 |

The original worker exited after every request. Fresh-process measurements
now end at response decode and leave the worker running. In a separate paired
comparison using the new code, pipeline inspection took 430.90 ms with a
one-shot worker and 29.79 ms with a live worker. Rows matched in every round.

Median fresh batch phases: launch to script entry 256.70 ms (wall clocks),
binding initialization 1.09 ms, file open 0.05 ms, controller open 27.94 ms,
seeks 21.50 ms and thumbnail readback 5.29 ms. Embedded host initialization
before script entry counts toward launch. Reused batches skipped launch and
both opens, spending 8.04 ms seeking and 4.17 ms reading back. These phases
exclude protocol overhead and decoding. The scheduler adds a viewport delay.

### First inspector request

The paired pipeline test above loads `detail.py` for the first time after
the image batch in each round. In 11 fresh embedded hosts, timing `import
detail` after importing `metadata` and `previews` gave a median of 12.26 ms.
Moving the statistics imports into counter measurement reduced this to
0.77 ms. The first counter measurement now pays that import cost.

On the same capture the median first pipeline request with a live worker
fell from 29.79 to 11.17 ms (p95 30.67 to 13.09 ms). These are end-to-end
measurements, including scheduling and file exchange. Later requests already
reuse the imported module. The 11-image batch remained around 18 ms.

### Inspector and Frame release check (2026-12-21)

The Linux rerun used the same `764a7edc…` capture, hardware, driver, RenderDoc
1.47 and IDE build as the 1.47 baseline. The viewport still contained 11 images
at eight positions. The native call audit measured one controller open, eight
seeks, 1,483,152 readback bytes and zero full-mip bytes for the batch.
The one-shot and persistent workers returned identical pipeline properties,
dispatch dimensions and reflected thread-group dimensions in all 11 rounds.

| Operation (ms) | Prior median | Rerun median | Rerun p95 |
|---|---:|---:|---:|
| First scheduled paint, fresh process | 507.60 | 593.62 | 796.97 |
| Uncached scheduled paint, live worker | 176.55 | 184.12 | 197.38 |
| Cached scheduled paint | 28.30 | 30.28 | 37.22 |
| Uncached batch, live worker | 18.25 | 25.81 | 33.52 |
| Uncached selected image | 5.65 | 6.56 | 11.31 |
| First pipeline request, live worker | 11.17 | 16.71 | 24.80 |
| Cancellation and cleanup during startup | 8.48 | 25.23 | 39.47 |

These timings were slower, including host startup (325.24 ms versus 256.70 ms).
The comparison does not isolate a cause. The live pipeline median was still
well below the same run's one-shot median of 657.72 ms.

## Original reference workload

- Linux x86-64, Intel Core Ultra X7 358H, Arc B390 (PTL), driver 26.3.2,
  Vulkan, RenderDoc 1.46 embedded Python (`/usr/bin/qrenderdoc`).
- IntelliJ IDEA Ultimate 2026.2 `IU-262.8665.258`, runtime `25.0.3+9-b508.16`.
- Extended capture: 20,197 bytes, SHA-256
  `9cdc67093e807900e95b18596f58ed540efc7db31c56064a502f6690ebdf4255`.
  31 analyzed events, 24 inventory entries, 25 graph cards, 24 edges,
  2986 × 2168 layout. Offscreen Swing RGB viewport 2560 × 1800 at 80%,
  11 visible texture cards at eight positions.
- The fixture covers five draws, a dispatch writing a 480-byte buffer of ten
  `Tile` records, a copy to mip 1/layer 1 and two views of that subresource.
  The repeated destination changes, remains identical, then discards its prior
  contents. Two further clears set RGBA32F to (−2, 4, 0.5, 1) and D32 to
  0.75, then write NaN/+Inf and depth 0.25 only in `[32,96) × [48,80)`.
  The replay test checks the entire rectangle and its exterior. An invalid mip
  must fail independently of valid images in the same batch.

## Measurement boundaries

The clock starts with an imported, authorized capture, built scene and detected
installation. Cold means the capture's thumbnail files and in-memory previews
were cleared. It does not mean a cold OS page cache or freshly booted GPU.
In the original run each native request used a fresh isolated process. The direct serial and batch
cases alternate order, include worker startup, seek, readback, decode and
cleanup, and bypass the preview cache. Scheduled latency includes the editor's
viewport settling delay, a 2 ms readiness check and a synchronous EDT paint.
Selected latency measures the authorized large preview request through decode,
excluding the selection debounce and Swing presentation.

Percentiles use nearest rank. Eleven cold samples make p95 the slowest sample;
these tails are descriptive, not service guarantees. Warm service calls use
110 samples. Paint uses 40 warmups then 201 alternating four-pixel drags and
full repaints into a reused RGB surface. Pan measures event dispatch; combined
latency is measured per pair. This excludes OS compositing, monitor refresh
and native gesture delivery. Cancellation starts when the child process appears
and ends when the coroutine joins, including process teardown and workspace
cleanup. It does not measure a driver blocked inside a long GPU command.

## Results

Times are milliseconds. Scheduled time is from a ready graph, not initial capture
import. Warm scheduled time includes a new viewport subscription and repaint;
the service-only rows below exclude scheduling and painting.

| Operation | n | p50 | p95 |
|---|---:|---:|---:|
| Cold viewport → first useful paint | 11 | 782.34 | 1,067.87 |
| Warm viewport → first useful paint | 11 | 28.35 | 92.93 |
| Cold load + paint without viewport scheduling | 11 | 625.42 | 808.13 |
| Cold selected image | 11 | 467.08 | 900.93 |
| Batched native previews | 11 | 617.74 | 901.28 |
| Serial native previews | 11 | 7,029.04 | 7,978.79 |
| Warm batch, authorized service | 110 | 0.119 | 0.249 |
| Warm selected image, authorized service | 110 | 0.104 | 0.212 |
| Worker cancellation and cleanup | 11 | 11.81 | 15.56 |
| Raw payload file reads | 101 | 0.285 | 0.410 |
| Validated reads + RGB decode | 101 | 0.839 | 0.993 |
| Pan event | 201 | 0.058 | 0.093 |
| Paint | 201 | 6.54 | 10.42 |
| Pan + paint | 201 | 6.60 | 10.49 |

The first scheduled cold sample took 1,068 ms. Batching was **11.38× faster**
by median elapsed time. The ratio varies with process startup and driver load;
the work counts below explain why it helps. At 494,384 pixels, validated
file read and conversion took 1.70 ns/pixel versus 0.58 ns/pixel for a raw
read on the same bytes. This is an empirical reference, not a theoretical
time bound. Decoding must read at least `3P` bytes and write `4P` bytes for
the current representations. Most cold latency is outside that conversion.

Before the grid change, identical viewport and capture, paint p50/p95 were
10.96/12.37 ms and the EDT allocated 979,578 bytes per drag + paint. Blending
the grid color once and snapping small dots to pixels reduced measured
allocation to 79,293 bytes per pair (−92%) and median paint by 40%. The final
10.42 ms paint p95 is under the 16 ms target. This target applies to painting,
not the time to load new content. The viewport now coalesces changes for 16 ms
and defers only cache misses for the rest of the 140 ms settling window.
The 35 ms selected-image delay also applies only to misses.

## Native work and lower bounds

The audit wraps the packaged preview helper's replay controller and output in
a separate run. It counts actual opens, `SetFrameEvent`, `DrawThumbnail`
readback and `GetTextureData`, independent of the timing harness.

| Case | Opens | Seeks | Images | Native readback | Binary payload |
|---|---:|---:|---:|---:|---:|
| One worker per thumbnail | 11 | 11 | 11 | 1,483,152 B | 1,483,284 B |
| One ordered batch | 1 | 8 | 11 | 1,483,152 B | 1,483,284 B |
| One selected image | 1 | 1 | 1 | 196,608 B | 196,620 B |
| Warm memory hit | 0 | 0 | 11 | 0 B | 0 B |

For these 11 distinct requests, the batch meets the one-controller lower bound
and visits each required position once: 8, 14, 23, 26, 32, 38, 42, 43.
The batch limit is 12; across multiple batches the same position can recur.
The cache test fails if the warm path calls the replay callback.

The 11 images contain `11 × 212 × 212 = 494,384` pixels. Packed RGB requires
`3P` bytes plus twelve header bytes per image. The IDE reads exactly that
binary payload, then stores `4P = 1,977,536` bytes of pixel arrays. The selected
256 × 256 image uses 262,144 decoded bytes. These counts exclude control JSON,
object overhead and internal driver traffic. There was **no full-mip fallback**
in thumbnail or selected-preview replay. Explicit numeric inspection is
different: `GetTextureData` reads the whole mip before returning a bounded tile;
this is 1 MiB for the fixture's RGBA32F image and 256 KiB for D32.

One instrumented batch peaked at 165,928 KiB process RSS; individual thumbnail
workers peaked at 163,276–167,180 KiB each. These sequential peaks are not
additive, and include the GUI runtime and driver. They do not measure VRAM.
The offscreen destination itself takes 18,432,000 bytes. Cache budgets are
64 MiB in memory and 128 MiB on disk; large images never persist.

## Capability matrix

| Environment or behavior | Result |
|---|---|
| Linux Vulkan, embedded RenderDoc 1.46 | Real capture, color/HDR/D32 previews, typed values, partial writes, subresources, comparison, structured buffer, graphics/compute state, pixel history and three-run GPU duration |
| Unsupported view or missing backend | Invalid mip isolated; missing installation and bindings exercised separately; static shader facts remain available |
| Ordinary editing and graph lookup | Replay stays behind explicit/trusted capture access. Paint consumes completed images; authorization, file reads and decoding run on IO workers. Source navigation uses the current indexed snapshot. |
| Windows Vulkan, D3D11, D3D12; macOS | Not verified here |
| Standalone Python bindings | Protocol/preflight doubles only; real bindings not verified |
| Packed depth/stencil, MSAA, volume slices, ray tracing | Not verified on hardware |
| Shader debugging | Source handoff only; no stepping or trace validation |
| Native pinch, high DPI and theme variants | Offscreen test does not establish native UI behavior |

The benchmark covers a small deterministic capture. It establishes neither a
large-frame performance guarantee nor original game timings. Replay counters
belong to the replay device; elapsed times here describe plugin operations.

### Additional binding checks (analysis schema 6)

`python3 dev/renderdoc/run.py --extended` requires Vulkan 1.3 inline uniform block support.
It checks reflected push constants alongside an inline uniform block and exercises the
D3D12 adapter with constructed RenderDoc root parameters, overlapping register classes,
stage visibility, a static sampler and an unbounded table range. The latter checks do
not replay a D3D12 capture.

Run `DXC=/path/to/dxc python3 dev/renderdoc/check_bindings.py` to compile the Shader
Model 6.0 and 6.6 fixtures and check plain, mixed and atomic UAV access classification.
On Windows, set `SLANG_RENDERDOC_WINDOWS_FRAMES` to a directory containing `Vulkan.rdc`,
`D3D11.rdc` and `D3D12.rdc` and run `RenderDocRuntimeTest.nativeWindowsFrames` to
exercise capture import and the D3D12 pipeline report on the native replay backend.
