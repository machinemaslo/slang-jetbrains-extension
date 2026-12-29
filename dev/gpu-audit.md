# Slang GPU debugging audit and implementation plan

Scope: the GPU workflow in this checkout, from application launch and capture discovery through Python replay, the Kotlin frame model, source evidence, history, editor features and MCP. This is a review of implementation and feature coverage. It includes targeted local replay probes. It does not certify every branch, platform or serializable field as exercised.

## What works on the installed replay backend

I used `qrenderdoc --python` with an isolated RenderDoc cache on Linux, RenderDoc 1.47, and the existing Vulkan `frame.rdc` and `extended.rdc`. I selected each action with `SetFrameEvent`, used the bound stage reflection and pipeline, and requested the default SPIR-V disassembly. For pixels I used the viewport center and default `DebugPixelInputs`; for compute I used group and local thread `(0,0,0)`. I called `ContinueDebug` once per trace and `FreeTrace` in cleanup.

| Capture and event | Source debug info | Disassembly characters | States in first batch | Variable changes |
|---|---:|---:|---:|---:|
| Basic and extended, draw 8, pixel | yes | 3,519 | 45 each | 91 each |
| Extended, dispatch 19, compute | yes | 1,902 | 17 | 24 |
| Extended, draw 39, stripped pixel | no | 1,430 | 20 | 35 |

These are direct API results. They establish that an IDE implementation is feasible for these cases. A change record can describe a temporary register. This probe did not verify variable names, value reconstruction, line mappings, other drivers, or full trace completion. The controller exposed `DebugVertex` as well; vertex replay was not exercised. The host advertised pixel history and shader debugging. Only its default disassembly target was exercised.

## Findings in priority order

Paths below are relative to `src/main/kotlin/slanglsp/` for Kotlin and `src/main/resources/renderdoc/` for Python. Line numbers refer to this checkout.

### 1. Capture import and completeness

| Evidence | Consequence | Target and acceptance check |
|---|---|---|
| `analysis.py:151–157` sums the sizes of the action and usage maps before iterating their union. | An event present in both counts twice. 100,001 events with both records already exceed the 200,000 check. A million-event in-memory history fixture bypasses this check. | First count unique IDs and report the precise limiting resource. Then stream an ordered union into bounded pages, with resource, shader and event budgets. Test overlapping and disjoint IDs at the boundary through the real worker protocol. |
| `worker.py:AnalysisPages`, `renderdoc/RenderDocProtocol.kt:218–252`, `renderdoc/CaptureStore.kt:22–24,138–180` | Paged transport still has a 128 MiB aggregate budget, an 8 MiB row ceiling and a 512-page reader limit. The reader builds JSON trees per page and accumulates the entire frame. Disk storage recompresses a whole capture and has separate compressed and expanded limits. | Keep hard bounds. Separate the catalog from independently validated frame chunks; intern recurring reflection, layout and descriptor data; decode into compact builders. Publish a complete manifest atomically. Verify cold import, reopen, cancellation, corrupted chunks, oversized rows and eviction, including a real external capture. |
| `graph_inputs.py:44–49,131–151,183–192,272–275` | A frame-wide 1 MiB budget, 64 slots per event, 8 constant blocks and 32 fields per block can silently remove data. Later events can lose both descriptors and push values. Layout extraction exceptions also disappear. `CaptureVision.kt:90–96` can present a retained subset as the total, or hide the binding action. | Preserve counts and explicit reasons per section: complete, partial, unavailable or failed. Keep access evidence independent of the summary. On explicit selection fetch missing details with a cursor. Test the last event after exhaustion and 65+ slots, including an event with no summary. |
| `gpu/runtime/CaptureHistory.kt:414–424` | Reads with over 256 contributing writes have no published links. Suppression avoids a false destination but looks like zero producers. | Keep the conservative navigation rule. Carry an overflow reason into history, Code Vision and MCP. Use a bounded contributor query on demand. Test 256, 257 and partial overlapping writes. |
| `analysis.py:49–96,169–184`, `gpu/runtime/CaptureHistory.kt:401–456` | Byte-visibility proof is specialized to a direct one-group dispatch, an adjacent compatible barrier and a subsequent fragment read. It is not a general synchronization validator. | Preserve the narrow proof. Extend one case at a time using command order, queue ownership, stages, access masks and intersected ranges. Negative fixtures must cover unrelated barriers, queue transfers and intervening writes. |

### 2. Selection and evidence disagree across surfaces

* **D3D12 direct heap bindings:** `graph_inputs.py:165–178` emits `slot = -1` with a valid synthetic group and port. `editor/navigation/gpu/ResourceInspection.kt:104–115` rejects negative raw slots before using the synthetic port. The fallback can append the selected access but cannot join the other heap rows. Validate the effective display address separately from the shader register. Also match root constants by their emitted display address. Test repeated heap entries and register classes on Windows.
* **Before/after inspection:** `BindingPopup.kt:121–139` creates a before-modification choice for reads of a modified resource but passes the original site and record to `SelectedEvent.inspect`. `CapturedValues.kt` has no phase in its selection. A before value or thumbnail can look like an after value. Carry the phase in the selected sample and label it; do not change shader identity. Test toggling while a readback is in flight.
* **Merged capture routes:** `RuntimeIndex.kt:166–181` combines routes across captures. `CaptureVision.kt:130–157` chooses a direction from one access and lists event IDs without the route's capture name. `RouteGroup` retains the capture but no direction. Show capture, direction and selected scope consistently. Count distinct `(capture,event)` separately from destinations and accesses. Test two captures with identical event IDs, repeated readers, and read/write uses of one declaration.
* **Preview availability:** `RuntimeFragment.kt:309–313` (entry projection) and `CaptureVision.kt:98–101` use a per-offset preview flag. `LivePreview.kt:155–175` may find no eligible output for the selected invocation and silently return. Expose an explicit reason for a non-previewable selected invocation. Do not silently switch a selected event to another capture.
* **MCP identity and paging:** `mcp/GpuToolset.kt:85–103,108–162` selects the first fragment with a digest, even when identical bytes were associated with different project configurations. Only the event list has an input cursor. Edges omit original access ordinals; resource history, layout and impact can truncate with no continuation. Return a project-local capture instance ID alongside the digest, reject ambiguous mapping-dependent requests, include both ordinals and support stable revision-bound cursors for every collection. Preserve digest-only use when unique. Test duplicate digest, different configuration and 101+ results.
* **MCP impact:** `GpuQuery.downstream` resolves the whole connection list before taking a page. `edges` can report probable non-current edges while `downstream` skips non-current edges. Document the difference between recorded reachability and current mapped reachability. Traverse the existing consumer index from the selected event, propagate improved confidence, bound work, check cancellation and expire cursors on remap. Compare results against the current forward sweep on converging paths.

### 3. Retained data and repeated work

| Classification | Evidence and recommendation |
|---|---|
| Embedded source text | `shader_reflection.py:214–221` sends up to 65,536 characters **per file per module** alongside the digest. `renderdoc/FrameAnalysis.kt:61` retains `DebugSource.text`; the mapping path uses path and digest and editor review uses verified local text. `GpuPreferences.retain` defaults to true. The frame cache can therefore also store embedded source. Remove the text from routine extraction, retain source indices, paths and hashes, and request an explicit read-only excerpt only when needed. Version the analysis/cache and check migration because the module key hashes serialized reflection. |
| Unconsumed editor data | `RuntimeFragment.kt:61,118–132,438` scans tokens to build a runtime imports map with no production reader found. `RuntimeSnapshot.shaders` is a lazy reverse index with no production lookup found. `RuntimeSnapshot.affected` has a benchmark caller. Remove the import work; move benchmark-only projections into tests and keep the real dependency probes in `ShaderIdentity.kt`. An unused lazy property costs less than an eagerly populated map. |
| Index keys | `ShaderBuild.kt:25–32` indexes `input:` and `binding:` keys. The production `shaderBuildIndex` lookup in `SourceInventory.kt:224–226` queries binary hashes. Remove unused keys with an index version bump, or implement a measured use for them. Preserve manifest inputs and ambiguity semantics; `usedBindings` also participates in data-class equality. |
| Test-only or dormant features | `declaredAddress` has test callers; buffer comparison, pipeline properties, texels, picking, pixel history and counters have working worker/decoder paths and test coverage. The production editor constructs `ReplayQuery` for `BUFFER` only. Keep these and expose the useful operations below. Raw frame fields such as render pass, clear value and resource metadata may be serialized by MCP even without a direct Kotlin getter. Do not delete them based on a reference count. |
| Potential retention by copied links | `ConnectionProjection.kt:24–31` passes `::accessAt` into `RecordedTransfers`. That bound callback retains `CaptureReferences` and its history. `ResourceLinks.kt:43–52,144–147` caches links strongly even though the file reference is weak. A copied representative can keep a retired frame alive until eviction. Use immutable transfer evidence detached from history or explicitly drop entries on retirement. Add an ownership/eviction regression; retained heap size was not measured. |
| Repeated per-detail work | `detail.py:execute` builds and sorts actions, all event IDs and a predecessor dictionary on each buffer, texture or pipeline request. Keep plain IDs and predecessor data for the active controller revision in `worker.py:Session`; discard on close or revision change. Never retain native pipeline objects across seeks. Test repeated record changes and controller replacement. |
| Repeated remapping work | `ResourceVersions.kt:32–37,56–74`, `RuntimeFragment.kt:226–252` and `RuntimeIndex.kt:53–86` still walk shaders, revisions and reverse indexes on edits. Shared revision paths can reproject independent shader groups. Maintain per-input subscribers including unsuccessful probes and candidate sets, and separate file contributors from compilation dependencies. Compare cold and incremental results after rename, include shadowing, undo, ambiguity and cache eviction. |
| Preview work and limits | `PreviewSession.kt:130–166` rereads and hashes every input of each recipe before cache lookup; shared inputs may be read twice. The cache key includes a compiler path but no executable/library revision. `PreviewCompiler.kt` allows up to 4 MiB per shader; two base64-encoded replacements can exceed the worker's 8 MiB envelope. Share input snapshots per refresh, key by compiler revision, and use bounded binary sidecars with validated lengths and digests. Test compiler replacement in place, shared headers and two near-limit shaders. |

## Implementation order and acceptance criteria

### A. Make evidence and coverage explicit

Fix the import and identity issues above before relying on more editor projections. Keep immutable capture history, source mappings and lazy projections. Share one capture/event/access selector across Code Vision, popups, inspection, preview and MCP. Keep capture revision, event, ordinal, phase, resource subrange and mapping revision distinct. Shader debugging additionally needs the stage, shader identity and invocation coordinates.

Record capability and failure reasons separately for capture support, shader debugging, source debug info, verified local source and safe replacement. A read-only replay operation may be available without a local source match. Only a verified mapping permits a source jump or replacement. Keep automatic discovery separate from authorization to replay. Standard builds omit the optional Linux observer; keep it optional.

### B. Expose the existing inspector backend

Use `TexturePreviews.authorized`, `RenderDocOperation.Detail`, `ReplayQuery` and the existing event/binding popup. Add pipeline state and dispatch dimensions, raw texel picking, pixel history, buffer before/after changes and changed-field summaries. Performance counters belong behind an explicit action: `detail.py` collects three full sets of samples. The live preview's scaled RGB display is unsuitable for selecting raw texture coordinates. Account for mip, layer, sample, scaling and padding. Distinguish resource access history from modifications to a selected pixel.

Acceptance: run `CaptureEvidenceTest` plus editor-level tests for each action, selection changes during replay, unsupported formats, failed readback and trust revocation. No replay during highlighting or action availability checks. Reuse standard platform actions, tables and read-only editors; preserve localization and keyboard access.

### C. Disassembly and invocation debugging

1. Add a typed, bounded disassembly request to the existing worker. Resolve the selected event, stage, bound pipeline and shader on the worker, confirm binary identity, enumerate supported targets and open the default result in a read-only editor. Key by capture revision, pipeline, shader, backend and target. Keep vendor targets optional.
2. Add **Debug Compute Thread** first. Validate group and local coordinates against the actual dispatch and reflected group dimensions. Then add **Debug Pixel** from pixel history or an unambiguous draw, with primitive/sample selection when needed. Later add vertex invocation selection with instance, index and view. Never infer which draw contributed to a sampled pixel from a resource edge.
3. Implement a worker-owned trace session. Start with `DebugThread` or `DebugPixel`, obtain bounded batches with `ContinueDebug`, and always `FreeTrace` on completion, cancellation, timeout, revision change, replacement, controller close and project disposal. The current worker can switch controllers between requests. Pin the trace to a session generation and reject late commands. Never retry a state-changing trace command as a normal `Detail` read after worker exit.
4. Keep instruction indices, state deltas, flags, call stacks and sparse checkpoints. Use `instInfo` and variable mappings for supported source locations. Reconstruct prior state locally for reverse stepping within retained history. Mark optimized-away values unavailable. Show instruction-only stepping when source is absent or ambiguous. Use a separate trace selection so event-level inlays remain valid.

Acceptance: verify events 8, 19 and 39 above through the plugin protocol; assert values against known shader expressions, correct boundary conditions, source edit invalidation and trace cleanup. Test empty traces, unsupported devices, long loops, cancellation, recovery and competing previews. Breakpoints here stop a captured invocation during replay; they do not pause the running application.

### D. Static data flow and interface diagnostics

* `gpu/connections/ShaderFacts.kt:13–46` handles one explicit fragment entry, rejects directives and duplicate addresses, and recognizes a narrow texture subset. `ShaderDeclarations.kt` and `RuntimeSource.endpoint` require unique declarations. Preserve the cheap fast path. Add per-entry compiler-backed summaries for verified compile configurations using existing reflection and resolved references. Track direct read/write sites, helper calls, parameters, return values, fields, aliases and conservative unknown effects. Cache by entry, configuration and transitive inputs. Recompute changed call groups. Keep possible static flow distinct from observed access and pixel impact.
* **Binding collisions:** retain all declarations for a contested address instead of discarding the evidence. Evaluate Vulkan set/binding, descriptor compatibility, array ranges and stage visibility; for D3D distinguish register class, space, range and root visibility. Compatible shared bindings are legal. Report only conflicts within the same active pipeline or verified specialization. Keep ambiguous destinations non-navigable.
* **Stage interfaces:** use `ShaderModule.inputs/outputs` for adjacent active stages, collect masks, interpolation, built-ins and patch/per-primitive information where available. Match Vulkan locations/components and D3D semantic/index under their respective rules. Missing metadata yields an inconclusive result. Extend `CaptureFindings.kt` and existing inspection registrations. Offer event-level evidence when a source span is unavailable. Test optimized-out inputs, dual-source output, system values, legal sharing and deliberate mismatches.

### E. Stripped shaders and hot reload

Prioritize capture-native debug information, verified project build manifests, existing compiler/build metadata and available matching debug sidecars. Resolve only authorized project inputs. `CompilationDatabase.kt:160–202` supports an explicit single-file SPIR-V comparison; extend it to verified dependency closures and safe argument subsets. Keep comparison opt-in and never execute recorded shell commands. A matching binary proves equivalence, even when several sources produce the same bytes. It cannot uniquely identify the original source. Use instruction debugging, reflection and resource inspection in that case.

Keep the current `CaptureSession` single owner, bounded probes, accepted-frame checks, and disabled-file retention policy. Add regression cases for overlapping saves, failed probes, same-path compiler updates, identical entry names and preview selection across frame rotation. Do not add a required engine hook, tracing format or observer installation.

## Verification boundary

This review included a source/reference inventory of 77 Kotlin files under the GPU and RenderDoc packages and direct integration files, Python replay code, plugin registrations, tests, build wiring, documentation and observer packaging. It used targeted source reads and the direct replay checks above. No production code was changed for the audit. No rendered IDE was inspected. Keyboard navigation, themes, scaling, actual external engine captures, sustained sessions, Windows/D3D12, macOS and native observer behavior were not exercised during this review. Existing suite results predate this report. Keep those evidence gaps visible in `dev/validation.md` and the validation runner.

For UI implementation use the [JetBrains UI Guidelines](https://plugins.jetbrains.com/docs/intellij/ui-guidelines-welcome.html). For replay use the installed binding signatures and test the supported version range; the controller reporting a capability is insufficient evidence of success for every shader.

## Phase 1 implementation notes

The findings above describe the pre-change code. Analysis version 17 omits embedded debug text and records per-event binding and constant coverage. Old analyses must be regenerated from the original capture. Recorded paths and digests still participate in source verification. A capture instance identifies one published mapping and expires on remap. A digest may identify more than one instance.

The paged importer allows up to 1,000,000 distinct events, 8,000,000 accesses, 1,000,000 resources and 100,000 shader modules. The 512 MiB total wire budget, 8 MiB individual row limit, shader budget and 1,024-page limit apply independently. These are rejection thresholds, not tested capacity promises. The IDE still holds the decoded history in memory. The disk cache has a separate 128 MiB compressed budget. Large event lists use checksummed chunks of up to 4,096 events, with repeated descriptor layouts referencing earlier events. A frame that cannot be persisted remains eligible for in-memory use.

The default summary retains up to 64 descriptors, eight constant blocks and 32 fields per block. The frame-wide constant budget is 4 MiB. On demand, replay can return larger summaries, with up to 1,024 descriptors per page and 32 blocks of up to 256 fields. Underlying API and extraction limits still apply. An incomplete response stays visibly partial. An overflow of possible writers suppresses source navigation and exposes a bounded sample in inspection. It does not establish that any specific writer supplied the value.

## Linux replay isolation

RenderDoc 1.47 [resolves the Linux profile through `getpwuid`](https://github.com/baldurk/renderdoc/blob/v1.47/renderdoc/os/posix/linux/linux_stringio.cpp).
Changing `HOME` and the XDG variables alone left the desktop Vulkan cache in use. An
existing `vkshaders.cache` reproduced a crash in `libvulkan_intel.so` when opening the
extended playground capture. The same capture opened with an empty profile and with a
regenerated cache. This isolates the trigger; it does not establish why the driver crashed.

The worker launcher checks that the native profile and its private directory point to
the same inode before starting RenderDoc. A session gets a private copy of a compatible
`vkshaders.cache`. A clean exit publishes it atomically. Only four snapshots of up to
16 MiB each are retained. Missing driver identity, ambiguous Vulkan adapters or disabled
retention cause a cold start. Configuration and per-request files stay in the worker's
temporary directory. A crash evicts the snapshot; eligible operations can retry once.
Repeated import crashes block that capture revision and installation until manual
retry, a change of revision or environment, or a runtime reset.

Windows [resolves roaming application data through `SHGetKnownFolderPath`](https://github.com/baldurk/renderdoc/blob/v1.47/renderdoc/os/win32/win32_stringio.cpp).
The [native checks](validation.md#windows-replay) cover replay and worker restarts.
Native Windows profile redirection remains open.

## Phase 2 implementation

Analysis version 18 records dispatch dimensions and reflected compute group sizes. Older cached analyses are rebuilt from their captures. A project-local detail cache retains up to 256 results under a 48 MiB estimated byte budget. Every lookup checks capture authorization and revision. Measurements and shader replacements bypass this cache. Texture previews still use the existing preview store.

Code Vision shows entry-point counts, explicit timing and live preview. Entry-point counts open the binding inspector. Usages opens the IDE's source reference search for the variable or field. Limited reads link to resource history. Gutter navigation always uses the shared verified resource links. The GPU Capture submenu exposes registered actions for Find Action and keymap customization.

Inspect Bindings groups constants, textures and buffers. Selecting a row does not request replay. Opening it shows a focused preview. Structured reads are aligned to whole records within 64 KiB pages. The selected record appears once beside the type. Inline field actions carry the mapping, event, access, record and phase, and reject stale selections. The read-only texture editor closes on remapping. It separates GPU-scaled previews, single-pixel queries and bounded raw regions. Pixel history navigation targets the verified pixel shader entry point, without attributing a modification to a source expression.

The tree displays before/after values together. Filtering covers the selected record only. The texture tab owns pixel history; pipeline state owns counters. No automatic profiling runs. A successful read of previous bytes alone cannot prove the application initialized them. Raw detail is limited to formats supported by the replay decoder. Headless renders exercise production components with Vulkan data. The palette tests retain the headless Swing look and feel; native toolbar icons, keyboard behavior, theme switching and UI scaling need a live IDE review.

## Original Phase 2 UI proposal

Start with the existing draw or dispatch hint and binding popup. Preserve the selected capture, event, binding, view, phase and subresource across actions. Keep the event picker at the top, the bindings table in the middle and the selected resource below. Use a resizable splitter so the resource can take most of the space. Keep the current keyboard selection and scroll position when a result arrives. Show the capture name alongside the event number when there is more than one capture, using the path for duplicate names.

* **Event:** Keep a short Code Vision label. A **Pipeline** action in the inspector opens the event's recorded stages, bindings and targets. For compute, show dispatch group counts separately from threads per group. Label unknown dimensions explicitly. Offer source navigation only for a verified mapping.
* **Buffer:** A record picker selects one element of the bound range. **Compare** shows `Field | Before | After` and a **Changed only** filter. Keep offsets and raw bytes available for unreflected data. Show a changed count for the requested range only. If the previous contents are undefined or unavailable, show that state and omit the difference.
* **Texture:** Default to the bound mip and layer. Show sample and aspect controls only where applicable. Convert a click through the displayed image bounds, excluding padding, then read the exact texel from the capture. Also accept keyboard coordinates. Show typed channels and coordinates separately from the scaled RGB preview. **Pixel History** lists modifications, failed tests and pre/post values at that location. **Resource History** continues to list all recorded accesses. Selecting a modification opens its event; Back restores the original selection.
* **Counters:** Put **Measure GPU Counters…** in the event's overflow menu. Show the device, units, sample count and scope. Start sampling only on explicit request. Keep progress and cancellation local to the inspector.

Use cached facts for highlighting and action availability. Request detail on selection, cancel superseded work and discard late results after a mapping, capture or trust change. Keep recorded facts usable when replay fails. A retry should repeat only the failed request. Use localized labels, text in addition to color for changes, keyboard-accessible controls and standard IDE tables. On narrow layouts move secondary actions into overflow.

Design references: JetBrains [Layout](https://plugins.jetbrains.com/docs/intellij/layout.html) and [Toolbar](https://plugins.jetbrains.com/docs/intellij/toolbar.html). Validate the rendered UI at multiple scales and widths, with keyboard-only input and light, dark and high-contrast themes before treating this proposal as implemented.
