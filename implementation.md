
# RenderDoc integration — implementation plan

**Goal:** Automatically understand GPU resource dependencies, expose them through existing IDE features, and provide reliable runtime-aware shader intelligence without requiring modifications to users' rendering projects.

The existing Vulkan playground will serve as the reference implementation and regression fixture.

## Phase 1 — RenderDoc infrastructure

### Step 1. Installation discovery

Automatically locate RenderDoc through:

- System PATH.
- Standard installation directories.
- Windows installation registry entries.
- User-configured installation paths.

Detect and validate:

- RenderDoc version.
- `qrenderdoc`.
- `renderdoccmd`.
- Python replay API availability.
- Supported graphics APIs.

Cache discovery results and invalidate them when installation settings change.

**Acceptance criteria:** Detect your existing RenderDoc 1.46 installation automatically. The plugin functions normally without RenderDoc installed.

### Step 2. Isolated replay helper

Generalize the existing playground replay script into a production helper.

- Package the helper with the plugin.
- Support standalone RenderDoc Python bindings where available.
- Support `qrenderdoc --python` as a fallback.
- Use a versioned communication protocol.
- Implement cancellation, timeouts and process cleanup.
- Isolate temporary files and configuration.
- Handle missing drivers, incompatible captures and replay failures.
- Prevent helper failures from affecting the IDE.

**Acceptance criteria:** Analyze the playground capture independently of the playground executable, build directory and source paths.

### Step 3. Capture metadata extraction

Extract capture-independent metadata before performing expensive analysis:

- Capture identifier.
- Graphics API.
- Application identification, where available.
- GPU and driver information.
- Frame information.
- Draw and dispatch counts.
- Available shader stages.
- Debug information availability.

**Acceptance criteria:** Identify whether a capture is relevant and replayable before performing full analysis.

---

## Phase 2 — Capture discovery and management

### Step 4. Manual capture import

Implement:

- **Tools → Slang → Import RenderDoc Capture…**
- `.rdc` file context-menu action.
- Drag-and-drop import.
- Multiple capture selection.
- Background progress and cancellation.
- Actionable failure messages.

Do not copy capture files into the project.

### Step 5. Automatic capture discovery

Discover captures through:

- Configured RenderDoc capture locations.
- Project capture directories.
- User-selected directories.
- Previously imported capture locations.

Use filesystem events rather than continuous polling.

Handle:

- Files still being written.
- Temporary files.
- Renames and moves.
- Duplicate captures.
- Deleted captures.
- Simultaneous capture generation.

Automatically replay only captures from trusted locations.

**Acceptance criteria:** Generating a new playground capture triggers analysis without restarting the IDE.

### Step 6. Persistent capture registry

Store metadata in the IDE system directory.

Each capture record should contain:

```text
Capture
├── Identity and fingerprint
├── Original file location
├── RenderDoc version
├── Graphics API
├── Analysis version
├── Analysis status
├── Shader identities
└── Extracted dependency data
```

Implement:

- Persistent caching.
- Incremental invalidation.
- Deduplication.
- Storage limits.
- Cache schema migration.
- Manual removal and reanalysis.

**Acceptance criteria:** Reopening a project with an unchanged capture requires zero replay operations, provided its cache remains available.

---

## Phase 3 — Shader identity resolution

This is the most important correctness phase. Everything downstream depends on reliable shader identification.

### Step 7. Extract compiled shader identities

Extract:

- SPIR-V, DXIL and DXBC identities where available.
- Entry-point names.
- Shader stages.
- Embedded source files.
- Debug source mappings.
- Reflection signatures.
- Resource bindings.
- Compilation information where available.

Deduplicate identical shader modules across pipelines and captures.

### Step 8. Associate runtime shaders with project sources

Implement a hierarchical matching strategy.

| Evidence | Confidence |
|---|---|
| Exact compiled binary correspondence | Verified |
| Exact embedded source, entry point and unambiguous source mapping | Verified for that source |
| Matching debug paths and reflection | Probable |
| Matching source structure and binding signatures | Probable |
| Filename alone | Insufficient |

Support:

- Relative and absolute source paths.
- Different developer machines.
- Remote build paths.
- Generated shaders.
- Multiple shader permutations.
- Imported modules.
- Multiple projects containing identical filenames.

Do not execute build scripts automatically to establish identity.

### Step 9. Source revision invalidation

Track dependencies affecting shader identity:

- Shader source edits.
- Unsaved document changes.
- Imported modules.
- Included files.
- Preprocessor definitions.
- Compiler options.
- Target configuration.

Distinguish historical observations from current-source verification.

**Acceptance criteria:** Editing a relevant shader cannot leave stale runtime information presented as currently verified.

---

## Phase 4 — GPU resource dependency graph

### Step 10. Resource inventory

Extract resource identities and descriptions:

- Buffers.
- Images and textures.
- Image views.
- Buffer views.
- Descriptor sets.
- Render targets.
- Depth and stencil attachments.
- Storage resources.
- Underlying allocations where available.

Track resource identity separately from variable names and descriptor locations.

### Step 11. Execution reconstruction

Traverse captured execution events:

- Graphics draws.
- Compute dispatches.
- Indirect execution.
- Render passes.
- Dynamic rendering.
- Subpasses.
- Resource copies.
- Clears.
- Resolves.
- Resource transitions.

Use RenderDoc's resource usage information to identify relevant events before requesting detailed pipeline state.

### Step 12. Resource version tracking

Implement a versioned resource model.

```text
Image #93
├── Version 1
│   ├── Written by Resolve
│   └── Read by Tonemap
│
└── Version 2
    └── Overwritten by another pass
```

Track:

- Write generations.
- Mip levels.
- Array layers.
- Buffer byte ranges.
- Partial writes.
- Aliased resources.
- Intermediate copies.
- Read-modify-write operations.

A layout transition must not incorrectly create a new content version.

### Step 13. Producer–consumer resolution

Connect shader endpoints through resource identity.

```text
Shader output
    ↓
Pipeline output location
    ↓
Attachment
    ↓
Resource version
    ↓
Descriptor
    ↓
Shader resource declaration
    ↓
Shader read
```

Support initially:

- Fragment output → sampled texture.
- Compute storage image → sampled texture.
- Compute buffer write → buffer read.
- Render target → subsequent compute pass.
- Intermediate resource copies.

Expand to more complex operations after these are proven correct.

### Step 14. Confidence engine

Use three primary confidence levels:

| Level | Meaning |
|---|---|
| **Verified** | Sufficient runtime and source evidence establishes the connection |
| **Probable** | Consistent partial evidence establishes a plausible connection |
| **Unknown** | Insufficient or conflicting evidence |

Additionally track whether an observation is current or historical.

Every connection should retain its evidence:

```text
Connection
├── Producer
├── Consumer
├── Resource identity
├── Subresource range
├── Capture identity
├── Execution events
├── Shader identities
├── Confidence
└── Source revision
```

A bound descriptor alone must never establish verified consumption.

---

## Phase 5 — Incremental indexing and performance

### Step 15. Replace the intermediate TSV architecture

Retain TSV import for interoperability and testing, but remove it from the normal RenderDoc workflow.

```text
RenderDoc helper
        ↓
Versioned analysis result
        ↓
Persistent metadata cache
        ↓
Project resource graph
        ↓
Editor queries
```

The production plugin should not generate files in users' source directories.

### Step 16. Incremental graph updates

Implement:

- Per-capture graph fragments.
- Reverse dependency indexes.
- Shader-to-capture indexes.
- Resource-to-event indexes.
- Immutable graph snapshots.
- Atomic snapshot publication.
- Selective invalidation.
- Shared shader metadata.

Adding one capture should not require replaying or rebuilding every previous capture.

### Step 17. Background execution

Enforce:

- No replay on the EDT.
- No capture parsing during highlighting.
- No compiler invocation during ordinary graph lookup.
- Bounded concurrent replay operations.
- Cancellation of obsolete work.
- No long-running IDE read locks.
- Project disposal cleanup.

### Performance targets

These are proposed acceptance targets, not measured results.

| Operation | Target |
|---|---:|
| Cached graph lookup | < 100 ns median |
| Cached IDE service lookup | < 5 µs median |
| Cached IDE service lookup | < 20 µs p95 |
| Unrelated shader edit | Zero capture replays |
| Unchanged project reopening | Zero capture replays |
| Editor-triggered disk reads for cached graph lookup | Zero |
| RenderDoc work on EDT | Zero |
| Duplicate module reflection | Once per unique module and relevant configuration |

Capture analysis time will be benchmarked separately because it depends on frame complexity and GPU replay performance.

---

## Phase 6 — IDE integration

### Step 18. Navigation

Extend existing navigation rather than introduce a separate navigation system.

- Go to Declaration.
- Find Usages.
- Show Usages.
- Gutter navigation.
- Navigation between producers and consumers.
- Multiple-target selection.
- Navigation through intermediate passes.

Preserve conventional source-language navigation.

### Step 19. Quick Documentation

Display runtime information alongside existing shader documentation.

Example:

```text
Texture2D<float4> gDirectTexture

Descriptor set: 2
Binding: 1

Runtime information
  Format:       R8G8B8A8_UNORM
  Dimensions:   256 × 256
  Producer:     ResolveOutput.directEmission
  Write event:  8
  Read event:   14

  ✓ Verified in capture
```

Support multiple observed configurations without presenting one capture's values as universal.

### Step 20. Unused-symbol integration

Integrate runtime evidence into existing inspections.

- Recognize verified implicit consumers.
- Preserve shader interface protection.
- Prevent unsafe removal suggestions.
- Distinguish externally consumed resources.
- Account for runtime evidence across multiple captures.

**Absence from a capture must never establish that a declaration is unused.**

### Step 21. Struct packing integration

Combine existing packing analysis with runtime buffer information.

Where sufficient evidence exists, display:

- Compiled member offsets.
- Compiled array stride.
- Observed buffer ranges.
- Element counts.
- Estimated memory savings.
- Affected consumers.

Example:

```text
PageGridGPU

Observed stride:      96 bytes
Optimized stride:     80 bytes
Observed elements:    1,048,576
Potential savings:    16 MiB
```

Retain existing shader-only quick-fix safety restrictions.

---

## Phase 7 — Settings and user experience

### Step 22. RenderDoc settings

Add a GPU Analysis section under Slang settings.

```text
GPU Analysis

RenderDoc installation
  [ Automatically detected ▼ ]

[x] Discover project captures
[x] Analyze new captures from trusted directories
[x] Retain analysis between sessions
[x] Show probable connections

Capture directories
  ┌─────────────────────────────────────┐
  │                                     │
  └─────────────────────────────────────┘
  +  −

[Import Capture…]  [Reanalyze]  [Clear Cache]
```

Include:

- Installation validation.
- Capture status.
- Analysis errors.
- Cache size.
- Configurable resource limits.

Use standard JetBrains components and all supported plugin translations.

### Step 23. Capture management

Provide a lightweight capture list containing:

- Capture name.
- Application.
- Capture date.
- Graphics API.
- Matched shaders.
- Verified connections.
- Analysis status.

Allow users to enable, disable, remove or reanalyze individual captures.

---

## Phase 8 — Advanced runtime intelligence

These features follow the core integration.

### Step 24. Render graph visualization

Provide a navigable dependency graph showing:

- Rendering passes.
- Compute passes.
- Inputs and outputs.
- Intermediate resources.
- Resource lifetimes.
- Cross-pass dependencies.

### Step 25. Runtime-aware inspections

Introduce independently configurable inspections for:

- Attachment incompatibilities.
- Descriptor type mismatches.
- Observed unbound resources.
- Suspicious resource overwrites.
- Unconsumed outputs within captured execution.
- Reflected layout inconsistencies.

Separate definitive errors from capture-specific observations.

### Step 26. MCP integration

Expose the same indexed information to AI agents:

```text
slang_gpu_producers
slang_gpu_consumers
slang_gpu_resource_info
slang_gpu_render_graph
slang_gpu_pipeline
slang_gpu_layout
slang_gpu_impact
```

MCP queries should use cached analysis instead of initiating GPU replay automatically.

### Step 27. Optional IDE capture launch

Only after passive integration is stable:

- Run with RenderDoc.
- Capture next frame.
- Open capture in RenderDoc.
- Associate captures with run configurations.

Keep this optional and independent of existing project build systems.

---

## Phase 9 — Testing and performance proof

### Step 28. Expand the playground

The current playground already establishes:

| Test | Status |
|---|---|
| Vulkan application compilation | ✅ |
| Slang → SPIR-V compilation | ✅ |
| Automatic RenderDoc capture | ✅ |
| Actual GPU replay | ✅ |
| Producer–consumer association | ✅ |
| Pixel correctness verification | ✅ |
| Plugin navigation from captured data | ✅ |

Add fixtures for:

- Multiple render targets.
- Multiple consumers.
- Unused attachments.
- Compute-to-graphics dependencies.
- Buffer dependencies.
- Intermediate copies.
- Resource overwrites.
- Aliased views.
- Mip-level separation.
- Array-layer separation.
- Duplicate shader names.
- Shader permutations.
- Missing debug information.
- Stale shader sources.
- Corrupted captures.

### Step 29. Cross-platform verification

| Platform | Required coverage |
|---|---|
| Linux | Vulkan capture and replay |
| Windows | Vulkan, DX11 and DX12 |
| macOS | Graceful unavailability and unaffected static analysis |

Run real GPU tests on appropriate hardware. Keep deterministic graph tests independent of RenderDoc installation.

### Step 30. Performance and lower-bound analysis

Measure independently:

- Capture opening.
- Shader extraction.
- Resource extraction.
- Graph construction.
- Cache serialization.
- Cache restoration.
- Incremental invalidation.
- Editor queries.
- Memory consumption.

Benchmark graph sizes from 10 to 1,000,000 connections.

For each operation, establish its theoretical lower bound and compare the implementation against a minimal reference.

| Operation | Desired complexity |
|---|---|
| Exact connection lookup | Expected O(1) |
| Return `k` connections | Expected O(1 + k) |
| Enumerate resource events | O(k) after indexing |
| Index extracted facts | Expected O(n + e) |
| Invalidate affected dependencies | Proportional to affected data |
| Deduplicate shader identities | Expected O(1) per prehashed identity |

Report median, p95, p99, allocation counts and peak memory.

This establishes algorithmic optimality where provable and quantifies the remaining implementation overhead.

---

## Implementation milestones

| Milestone | Steps | Deliverable |
|---|---:|---|
| **M1 — Replay infrastructure** | 1–3 | General-purpose isolated capture reader |
| **M2 — Passive discovery** | 4–6 | Automatic capture import and persistence |
| **M3 — Shader identity** | 7–9 | Reliable runtime-to-source matching |
| **M4 — Dependency engine** | 10–14 | Verified and Probable runtime graph |
| **M5 — Performance** | 15–17 | Incremental, cached production architecture |
| **M6 — Editor integration** | 18–21 | Navigation, documentation and inspections |
| **M7 — User experience** | 22–23 | Settings and capture management |
| **M8 — Advanced features** | 24–27 | Visualization, diagnostics, MCP and launch |
| **M9 — Validation** | 28–30 | Correctness and performance evidence |

Testing and benchmarking should accompany every milestone, with M9 consolidating the final evidence.

## Non-negotiable architectural requirements

- No mandatory RenderDoc dependency.
- No changes required to users' rendering projects.
- No project-specific shader names or renderer conventions.
- No automatic modification of application launch configurations.
- No generated analysis files inside user projects.
- No runtime replay during ordinary editing.
- No speculative connections presented as verified.
- No destructive quick fixes based solely on capture observations.
- No deprecated or internal IntelliJ APIs.
- Preserve IntelliJ 2026.2 compatibility.

**I recommend targeting M1–M7 as the first production release**, with the relevant M9 validation completed before release. That delivers the primary value without making graph visualization, profiling or IDE-managed capture a prerequisite.