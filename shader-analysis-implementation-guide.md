# Shader analysis and editor implementation guide

**Goal:** Open a project and answer three questions from the shader editor: *What does this resource do? Where does it come from? What does it affect?* Source analysis works without running the application, invoking a compiler, installing RenderDoc, or providing a trace. Existing compiler results and trusted captures add evidence to those same answers.

This is an implementation plan for the Slang IntelliJ plugin. The commands in Part 1 are the **target build interface**. The baseline section identifies what works today. Paths to existing files describe the starting tree; the package table in Part 2 defines their final ownership.

## Delivery order

Complete each row in order. Each part includes its production changes, consumers, migration, tests and removal of superseded paths. Close a part only when its exit checks pass. Later parts add capabilities to running features. Never ship a disabled placeholder, a second implementation waiting for migration, or a button whose destination does not exist.

| Part | Finished result | Requires | Primary checks |
|---|---|---|---|
| [1. Validation](#1-validation) | Fast local checks and a separate compatibility gate | Current tree | Task graphs, suite coverage, CI |
| [2. Architecture](#2-architecture) | One resource model, one query path, incremental updates, migrated consumers | 1 | `fastCheck`, `gpuTest`, `check`, benchmarks, replay |
| [3. Shader analysis](#3-shader-analysis) | Entry-specific declarations, accesses, local dependencies and layout facts | 2 | `fastCheck`, `gpuTest`, benchmarks |
| [4. Connections](#4-connections) | Source-only Vulkan connections, trace support and capture enrichment | 3 | `fastCheck`, `gpuTest`, `renderDocTest` |
| [5. Editor](#5-editor) | Directional gutter, chooser, documentation, hints and exact resource navigation | 4 | `gpuTest`, replay, live IDE |
| [6. Inspections](#6-inspections) | Source and capture diagnostics with working investigation actions | 5 | `fastCheck`, `gpuTest`, `check`, replay |
| [7. Shader graph](#7-shader-graph) | Source graph with bidirectional editor navigation and recorded-frame handoff | 5–6 | Graph tests, benchmarks, live IDE |
| [8. Execution inspection](#8-execution-inspection) | Explicit pixel and compute debugging with safe fallbacks | 5–7 | Protocol tests, replay, live IDE |
| [9. Release](#9-release) | Documented, measured and verified delivery | 1–8 | Full candidate matrix |

Part 8 is a separate, optional product feature. Parts 1–7 form a complete release without it. If shipping that scope, omit all debug commands and registrations and run Part 9 for Parts 1–7. Keep this decision independent of whether an individual user's GPU supports debugging.

## Baseline and acceptance project

- [Gradle](build.gradle.kts) targets IntelliJ IDEA 2026.2, build `262.8665.258`, Java 25. `check` explicitly depends on `verifyPlugin`. A dry run includes `buildPlugin` and searchable options. `:test` avoids the verifier but includes `installTestDependencies` and `prepareTestSandbox`. Today, `./gradlew :test --tests '*ResourceGraphTest'` is the focused integration command with native prerequisites.
- [ResourceFacts](src/main/kotlin/slanglsp/gpu/ResourceFacts.kt) recognizes a small single-entry fragment subset. [ResourceIndex](src/main/kotlin/slanglsp/gpu/ResourceIndex.kt) stores facts under one key. [ResourceLinks](src/main/kotlin/slanglsp/gpu/ResourceLinks.kt) can rebuild the project graph during a lookup. [RuntimeIndex](src/main/kotlin/slanglsp/gpu/RuntimeIndex.kt) already publishes background snapshots.
- [ResourceMarkers](src/main/kotlin/slanglsp/editor/navigation/gpu/ResourceMarkers.kt) resolves destination PSI during highlighting and deduplicates by declaration. A single probable relationship changes the entire icon to `?`. [CaptureInspection](src/main/kotlin/slanglsp/editor/inspections/CaptureInspection.kt) keeps only the first matching observation in its message.

Use **one reproducible project** at four evidence levels. Build it in a temporary test content root. Start with the five `.slang` files from [dev/playground/renderdoc](dev/playground/renderdoc). In the second case add [dev/renderdoc/main.cpp](dev/renderdoc/main.cpp) under the same content root, preserving the repository's relative layout. Exclude generated binaries and automatic capture discovery from the first three cases. Never delete or rewrite the checked-in trace for a source-only test.

| Inputs | Required result |
|---|---|
| Shaders only | Tonemap reads `gDirectTexture` on line 7; its RGB contributes to the return on line 8. Producer unknown. Fill writes three `tiles[0]` fields. |
| Add C++ | Infer `Resolve.directEmission → Tonemap.gDirectTexture` and the supported Blend and Fill paths. Show the host evidence. No event numbers or recorded values. |
| Add `frame.slang-gpu.tsv` beside its shaders | Verify the matching direct trace link in both directions. Editing a hashed source drops verification immediately. Keep any independently valid inference. |
| Add matching `extended.rdc` through the trusted capture path | Retain four observed routes to two declarations. Removing the capture restores the remaining evidence. A RenderDoc installation alone adds no runtime facts. |

## 1. Validation

### 1.1 Separate the tasks

1. Inventory the current JUnit test IDs, conditional tests and Gradle inputs by OS. Split [ResourceGraphTest](src/test/kotlin/slanglsp/gpu/ResourceGraphTest.kt) into source/trace cases, project navigation and benchmarks. Split the timing blocks out of `CaptureWorkspaceTest` and `CaptureEvidenceTest` so selecting an ordinary test cannot accidentally run a benchmark. Preserve the assertions in the ordinary tests.
2. Use JUnit 5 tags for **cost** (`fast`, `platform`, `renderdoc`, `benchmark`) and a separate `gpu` feature tag. Tag methods where a class mixes environments. Keep untagged existing tests in `test`. Give each new test one cost tag; a benchmark using a real capture also needs an explicit capture prerequisite. Keep platform conditions on the corresponding methods.
3. Register a plain `Test` task in [build.gradle.kts](build.gradle.kts) using the existing test output. This avoids a new Gradle module and keeps Kotlin `internal` access. Use the following wiring as the starting point:

   ```kotlin
   val testSources = sourceSets.named("test")

   val fastTest = tasks.register<Test>("fastTest") {
       group = "verification"
       testClassesDirs = testSources.get().output.classesDirs
       classpath = testSources.get().runtimeClasspath + testSources.get().compileClasspath
       useJUnitPlatform {
           excludeEngines("junit-vintage")
           includeTags("fast")
       }
   }
   ```

   A temporary task with that classpath ran `requiresExactTraceIdentityAndAnActualRead` against the pinned SDK. Runtime classpath alone failed discovery. Expect compilation, SDK classes, `patchPluginXml` and possibly `jar`; exclude IDE application startup, sandbox preparation, native tools, distribution packaging and the verifier. Measure the complete tagged suite separately.
4. Put the architecture and bundle parity tests in `fast` so `fastCheck` depends only on `fastTest`. Start with existing boundaries (GPU algorithms cannot import editor UI) and extend them in Part 2. Compare the English, Russian and Simplified Chinese key sets and message argument indices, including escaping and plural forms. Keep `SlangBundleTest`'s formatting checks. Declare any source, bundle or fixture directories read directly as Gradle inputs with relative path sensitivity.
5. Register `gpuTest`, `renderDocTest` and `benchmarkGpu` through `intellijPlatformTesting.testIde.register` for suites needing IntelliJ fixtures. Configure their `task` providers to select the existing test output with the tags below. Share only necessary sandbox, test logging, JUnit and JVM configuration. Give suites independent reports and isolated sandbox paths. Keep vcpkg installation and mandatory executable inputs on ordinary native `test` only. Remove native dependencies from fixture setup for GPU-only tests. Use test doubles for process and replay boundaries in `gpuTest`.
6. Remove `check { dependsOn(verifyPlugin) }`. Wire `check` to ordinary `test`, `verifyPluginProjectConfiguration` and `verifyPluginStructure`. The structure task prepares a plugin sandbox. Keep it out of `fastCheck`. Add `releaseCheck` depending on `check`, `buildPlugin` and `verifyPlugin`. Preserve all existing verifier failure levels, the pinned baseline and local development overrides. Release jobs use the pinned SDK.

| Command after Part 1 | Test selection and contract |
|---|---|
| `./gradlew fastCheck` | All `fast` tests. Warm small-edit target: 2–5 s. |
| `./gradlew fastTest --tests '*ResourceGraphTest'` | Focus within `fast`; unmatched filters fail. |
| `./gradlew gpuTest` | `gpu & (fast \| platform)` including index, editor, graph, synthetic captures and fake workers. Warm target: 5–20 s. |
| `./gradlew check` | Ordinary tests including fast and platform once; exclude `renderdoc` and `benchmark`. Preserve native, language-server and compiler coverage. |
| `./gradlew renderDocTest` | Explicit real-capture tests. Fail with missing prerequisites listed if the required suite cannot run. |
| `./gradlew benchmarkGpu` | Dedicated benchmarks; enable `SLANG_GPU_BENCH=1` and `SLANG_GPU_SCALE=1`. Keep real-frame profiling conditional and report its status. |
| `./gradlew releaseCheck` | Ordinary checks, distribution and strict compatibility verification. Real hardware and other OS jobs remain separate release gates. |

Use one JUnit tag expression for the intersection in `gpuTest` (the vertical bar is the OR operator). Do not make `check` depend on the overlapping subset tasks. Preserve `-PmcpSmokeTest=true`, MSBuild and reflection contract selectors. Keep configuration and build caches enabled. Disable up-to-date and build-cache reuse for benchmarks and live replay. Track fixture contents, helper versions, settings and environment inputs including `SLANG_GPU_SOURCE` wherever consumed. Keep secrets and local paths out of published fixtures.

### 1.2 Fixtures and real replay

1. Under `src/test/resources/gpu/`, keep small examples by feature with Kotlin assertions for facts, relationships and expected omissions. Under `src/test/resources/renderdoc/`, keep sanitized, versioned analysis samples for copies, partial writes, stripped sources, ambiguous views and structured buffers. Decode through the production reader. Include malformed and stale samples. Keep raw `.rdc` files outside Git.
2. Make `renderDocTest` validate both `SLANG_RENDERDOC_CAPTURE` and `SLANG_RENDERDOC_EXTENDED`, plus `SLANG_RENDERDOC_FIXTURE` for the Linux Vulkan suite. Check installed bindings, replay support and readable fixtures before scheduling tests. Run Python syntax checks and the embedded replay checks for attachment remapping, root bindings and exported trace compatibility. Assert the required basic and extended tests ran. Report optional `SLANG_RENDERDOC_VKCUBE` and native `SLANG_RENDERDOC_WINDOWS_FRAMES` coverage separately.
3. For fresh Linux fixtures, use CMake, Ninja, Vulkan, the RenderDoc headers/tools and `slangc` per [CMakeLists.txt](dev/renderdoc/CMakeLists.txt). [run.py](dev/renderdoc/run.py) currently replaces the tracked TSV. Add a validation mode that writes under `build/renderdoc`, compares the export to the checked-in file and fails on differences. Keep intentional regeneration a separate developer action. Run the existing generator only in an isolated checkout until that change lands.
4. With prepared captures, the Linux command is:

   ```bash
   SLANG_RENDERDOC_CAPTURE="$PWD/build/renderdoc/frame.rdc" \
   SLANG_RENDERDOC_EXTENDED="$PWD/build/renderdoc/extended.rdc" \
   SLANG_RENDERDOC_FIXTURE="$PWD/dev/playground/renderdoc" \
   ./gradlew renderDocTest
   ```

### 1.3 CI and proof of separation

Update [build.yml](.github/workflows/build.yml) and [Qodana](.github/workflows/qodana_code_quality.yml). Keep the existing JDK, Gradle/vcpkg caches, test reports, MCP smoke, Windows MSBuild checks and OS-specific artifacts. Add `merge_group` to every required merge-queue workflow and include the candidate SHA in reports. Configure branch protection **before** reducing PR coverage.

| Trigger | Required work |
|---|---|
| PR update | Fast feedback, Linux ordinary checks, changed-file Qodana. Run early verifier on descriptors, build/dependency/SDK changes and platform API integrations. Cancel superseded PR runs. |
| Merge queue | Full Linux, Windows and macOS matrix, `:buildSrc:test`, packaging, integration checks, full Qodana and a single strict verifier job on the merge candidate. |
| `main`, scheduled, release | Full matrix and strict verification. Schedule benchmarks and trusted hardware replay; require recorded replay results for a release containing GPU changes. |

Use the existing separate `verifyPlugin` job when the matrix already ran `check` and `buildPlugin`. Avoid repeating `releaseCheck` on every runner. Use one required status that checks the appropriate jobs for the event and rejects missing candidate jobs. Test it on a PR and a merge group before switching required statuses. If a merge queue is unavailable, retain required full checks on every mergeable head with an up-to-date base. A label, path filter or stale “ready” run cannot guarantee candidate compatibility. Never run untrusted PR code on a privileged GPU runner.

**Exit checks**

- Run `./gradlew --dry-run` separately for `fastCheck`, `gpuTest`, `check`, `build`, `renderDocTest` and `releaseCheck`. Assert exact task names: `:verifyPlugin` only in `releaseCheck` among these; no `:installTestDependencies` or `:prepareTestSandbox` in `fastCheck`; no native installation in `gpuTest`. Check alternate sandbox task names too.
- Execute the fast and GPU suites without vcpkg, RenderDoc or captures. Repeat with the configuration cache warm and a small source edit. Record actual timings. Check a deliberate failed assertion, unmatched filter and missing replay input all fail the appropriate job.
- Compare executed test IDs to the inventory. Account for every move and OS skip. Verify ordinary tests run once per `check`, a fresh replay runs on demand, and the verifier report belongs to the candidate revision. Run `releaseCheck` once when changing this wiring.

## 2. Architecture

Finish this migration with the current features working end to end. Preserve the single Gradle project, Kotlin `internal` visibility and existing IntelliJ service lifetimes. Organize by feature; keep small platform adapters in their registered editor packages.

### 2.1 Final ownership

All packages are relative to `src/main/kotlin/slanglsp`. Mirror feature packages under `src/test/kotlin/slanglsp`. Create a package with its first real implementation.

| Owner | Final responsibility |
|---|---|
| `gpu/model` | Kotlin/JDK value types for identities, addresses, access, evidence and locations. Move shared `Confidence` and `SourceLocation` here. |
| `gpu/connections` | Split `ResourceFacts` into shader, host and trace extraction. `ResourceGraph` joins facts and indexes both directions. No project services, UI, replay or capture DTOs. |
| `gpu/connections/index` | `ResourceIndex`, serialization and static snapshot updates. Own IntelliJ file, index and document access here. |
| `gpu/connections/query` | `ResourceLinks` project service. Combines static, compiler and capture evidence and applies preferences. |
| `gpu/dependencies`, `gpu/bindings`, `gpu/buffers`, `gpu/interfaces` | Local expression dependencies, address rules, layout/field usage and stage contracts respectively. Each owns its algorithms, results and tests. |
| `gpu/runtime` | Move `CaptureGraph`, `RuntimeIndex`, `RuntimeFragment`, `ShaderIdentity`, `ShaderResolution`, `ResourceVersions`, `CaptureFindings` and `CaptureStartup` here. Translate capture structures into shared observations. |
| `renderdoc` and `src/main/resources/renderdoc` | Discovery, registry, cache, wire types, replay worker, Python extraction and details. Keep `ShaderConfiguration`, `FrameAnalysis` and API-specific formats here. |
| `gpu/graph` | Capture graph construction plus shared layout/routing primitives. Source projection belongs in `gpu/graph/source`; it consumes source relationships. |
| `editor/navigation/gpu` | Connection presentation, chooser, gutter and navigation actions. Share row formatting and action availability with documentation and inspections. |
| `editor/documentation`, `editor/inlay`, `editor/inspections`, `editor/rendergraph` | Platform providers, hints, problems, native editors and inspectors. Retain `GraphModel` as the owner of capture-wide presentation state. |

Dependency direction is explicit: static algorithms consume `gpu/model` and language utilities. Index adapters call those algorithms. Runtime adapters consume capture data and source facts. The query service reads published results. UI code requests rows or invokes actions. Neither publisher calls the query service. Keep PSI, Swing, `VirtualFile`, worker processes and serialized capture classes out of the shared model. Put compiler-dependent conversion at the query boundary. No new service per resource type.

### 2.2 Identity and evidence contracts

1. Replace the overloaded `Fact` fields and `Link.verified` as the sole certainty flag. Use distinct shader, host and trace records. A declaration key includes project-relative identity within the content root, module/file, entry, stage, scope and symbol or output semantic. Disambiguate repeated names by enclosing declaration and occurrence. Track the current UTF-16 range and source revision separately. Never join on bare offset, label, file stem or binding number.
2. Represent Vulkan `(set, binding, array element)`, HLSL `(register class, space, index, element)`, color output `(location, dual-source index)` and push constants distinctly. Distinguish an unknown index from index zero. Carry read/write/read-write mode on the **use**, independently of the declared resource capability.
3. A logical connection relates a producer, a consumer and the relevant host resource/view or route when known. Require at least one supporting record for a visible connection. Keep origin (declaration, source inference, compiler, trace, capture), confidence (`UNKNOWN`, `PROBABLE`, `VERIFIED`), reason and revision validity separate. An observed descriptor can have an uncertain source match. Compiler reflection can confirm layout; it cannot establish a cross-pass binding by itself.
4. Capture references carry path, digest and refresh revision, writer, ordered copy events, consumer, resource/version, shader stage, binding/element, view and subresource or byte range. Include the event-local access identity to distinguish otherwise identical accesses. Resolve heavy data from the matching fragment on demand. Preserve the producer and consumer sides of a copy separately.
5. Group by endpoint for display. Deduplicate identical evidence keys only. Attach corroborating static evidence beneath the same route when identity is known. Keep conflicting evidence with its scope; never promote a probable event because a sibling is verified. Apply **Show probable connections** per relationship before counts and grouping. Unknown relationships provide local facts only. Verified navigation deduplicates destinations after filtering current verified rows.

### 2.3 Migrate and publish

1. Move shared types and split extraction. Move the digest helper to `analysis/SourceDigest.kt`, preserving the existing trace byte contract and separate capture BOM/line-ending normalization. Keep `shaderConfiguration()` with its watcher in `renderdoc` and use the shared digest helper there. Move `CaptureStartup` out of `CaptureWatcher.kt` into `gpu/runtime` with its trust checks. Remove all `renderdoc → gpu` imports. Update [plugin.xml](src/main/resources/META-INF/plugin.xml), optional descriptors, imports, service lookups and tests in the same migration. Keep existing service state names, inspection IDs, action IDs and index ID.
2. Update the index externalizer and increment `ResourceIndex.getVersion()` from 2. Use stable tags and bounded lengths. Round-trip every fact and invalidate on later extraction or encoding changes. A file indexer reads only its supplied content. Keep target settings, project joins, compiler access and capture data outside it.
3. Build the first static snapshot in a cancellable background smart read. Copy compact indexed values, release the read lock, then join. Maintain per-file facts, reverse membership by shader/host/trace key, and both endpoint directions. Keep one published immutable snapshot per project. Reuse `LocalSourceChanges`, root/settings listeners and VFS changes. Register lazily on the first analysis request and refresh affected open editors when data arrives.
4. On change, immediately hide stale ranges and incident evidence in both directions. Coalesce affected paths, overlay unsaved documents, compare old and new semantic facts and update the union of affected keys. Include old **and** new candidate sets so adding a duplicate invalidates a previously unique match. Recheck exact trace/capture identity even for whitespace edits. Reuse `RuntimeIndex`'s revision checks and the existing conservative protection for unused-symbol fixes.
5. Fix the separate runtime scan in [CaptureGraph.snapshot](src/main/kotlin/slanglsp/gpu/CaptureGraph.kt#L69). Its input cache avoids some parsing but still enumerates project sources and binaries. Retain a bounded inventory by path, digest, entry and relevant extension after cold discovery. Update membership on file, binary and configuration changes. Recheck the affected capture candidates and dependencies, including new competing matches. Only rediscover the full inventory on cold start or a structural reset. Preserve existing input limits and fail closed on incomplete identity.
6. Capture input revisions before work and recheck them at publication. Cancel obsolete jobs, drop stale results and clear caches on disposal. Keep listeners short. Use suspending read actions for PSI/VFS, background computation for joins, IO for blocking operations and EDT for UI publication. During indexing expose only still-current cached information and retry in smart mode.
7. Make `ResourceLinks` the single entry for per-file relationships, declaration/use lookup and evidence rows. Return cached immutable results on a hot lookup. Keep `RuntimeIndex` authoritative for matched frames and `RenderDocRuntime` for replay capabilities. Populate the capture references in §2.2 for all existing links, buffer observations and findings now. Migrate markers, documentation, verified navigation, inspections, packing, graph and MCP consumers to their appropriate shared results. Preserve existing MCP schemas. Remove legacy joins, duplicate endpoint parsing, aliases and obsolete registrations.

| Change | Work permitted |
|---|---|
| Whitespace, comments, arithmetic | Refresh local ranges, digest and local dependency facts; revalidate affected runtime/trace rows. No unrelated static joins. |
| Access, binding, entry, host setup or trace edit | Re-extract the changed file and update affected joins and reverse links. |
| Rename, delete, move, added duplicate | Remove old membership, recompute path-relative references and affected ambiguity. |
| Configuration, roots, index rebuild, unidentified bulk change | Invalidate affected configurations; permit a cancellable background rebuild when scope is unknown. |
| Capture replaced, disabled, stale or untrusted | Drop its observations, pending actions and previews; retain source facts. |

**Exit checks:** Extend the fast dependency test for `gpu/model`, static feature algorithms and `renderdoc` using package/import checks including fully qualified uses. Exempt the named index, query and runtime adapters from the static rules. Permit existing lexer/token utilities and cancellation checks in analysis. Verify saved/unsaved changes, undo, rename, delete, duplicate creation, root changes, lost trust, indexing and project disposal. Count file extractions, joins, compiler starts, destination PSI resolutions and replay requests in tests. No project scan on ordinary typing or cached lookup, with or without a capture. Run all previous navigation, capture, graph and MCP tests, check extension loading and remove every superseded code path before closing Part 2.

**How to add a feature after migration:** For `RWTexture2D`, add a read/write fixture, teach shader extraction to classify the operations, feed the existing address and dependency rules, then check the resulting writer and reader rows. Add a capture translation test and one editor test using those rows. Change the worker only if a required fact is genuinely absent from capture metadata. Follow the same sequence for each additional resource family.

## 3. Shader analysis

1. Reuse [SourceDeclarations](src/main/kotlin/slanglsp/language/SourceDeclarations.kt), directive-aware tokens and existing scope utilities. Recognize multiple entry points, both `func` and C-style signatures, direct return semantics, output structs and parameters. Include stage, explicit `vk::location` and `vk::index`, and compute `numthreads`. Exclude inactive regions with offsets preserved. When macro conditions are unknown, retain independent declarations and mark dependent results incomplete. Resolve settings-dependent branches outside the file index.
2. Record declarations even when unused. Collect reads and writes per entry, respecting nested scopes, shadowing, parameter names and array elements. A declaration or descriptor binding alone does not imply a read. Bound malformed input, nested scopes and loop work; preserve cancellation. Retain the existing two-million-character index guard and cheap candidate checks.
3. Add the supported operations below. Keep compact declaration and access summaries in the index. Cache detailed expression ranges and locals only for active files by revision. Reuse extraction results across documentation, navigation and inspections.

   | Resource | Facts to expose |
   |---|---|
   | Textures including 2D, 3D, cube and array variants | `Load`, sampling variants, gather, indexing, associated sampler, explicit channels and constant mip/layer where the overload establishes them |
   | RW textures and structured buffers | Record/member reads, assignment writes, compound operations and atomics; distinguish ordinary stores from read-modify-write |
   | Byte-address buffers | Load/store width, known byte offsets and read/write operations |
   | Constant buffers, push constants and shared memory | Referenced members, declared types, known target-specific offsets and sizes; omit unresolved totals |

4. Build a local dependency map per function. Track distinct definitions through simple assignments, constructors, swizzles, named fields and returns. Replace earlier definitions on unconditional reassignment. For branches merge possible dependencies conservatively; mark unresolved calls, loops, aliases and dynamic indexing incomplete. Bound traversal by visited definitions and a work limit. Traverse forward or backward on request. Do not equate every read in an entry with every output.
5. Reuse existing compiler/LSP information only when source, includes, target, entry, macros and configuration match. Record provenance for resolved types, specializations, layout, matrix order and register mapping. Reuse packing calculations from [StructPackingInspection](src/main/kotlin/slanglsp/editor/inspections/packing/StructPackingInspection.kt); share the calculation below the inspection layer. Keep target-dependent estimates labeled. `CompilerBindingProbe` runs a compiler for navigation; never call it from background indexing or ordinary highlighting.
6. Publish facts through the Part 2 query and existing documentation hook. Replace punctuation-based declaration detection in `possibleEndpoint` and `verifiedTargets` with indexed roles and ranges, including registers, multiple entries, arrays, direct returns and read/write declarations. A user with one shader can already see its declared binding, actual source references, dependencies and unknowns. Keep unconnected declarations useful.

**Exit checks:** Test both playground fragment syntaxes, direct `SV_Target` as location 0, two outputs with different dependencies, shadowing, preprocessor branches, duplicate slots, overload ambiguity, reassignment, unresolved input, Unicode offsets and very large files. Verify Tonemap's `Load` uses RGB and mip 0; Fill has a `1 × 1 × 1` group and writes `scale`, `tint`, `weight` from `settings` and `material`. No execution counts or bound values appear from source alone. Update earlier tests that used “empty fact list” to mean “no consumer” to assert the exact absence of a use or link.

## 4. Connections

### 4.1 Infer a supported Vulkan path

1. Extend `hostFacts` with a cheap candidate filter for Vulkan C and Vulkan-Hpp. Retain existing subpass remapping, direct writes and bounded descriptor loops. Skip comments, directives and arbitrary strings. Recognize a literal shader file only at a supported shader-module or pipeline argument; the current normalizer discards all strings.
2. Scope handles by file, function, command buffer, bind point and pipeline/layout. Resolve unique shader file, stage and entry associations. Support simple wrapper summaries for a returned attachment view, a pipeline factory, and local draw/consume lambdas with direct argument substitution. Prove the operations in the wrapper body; never assign meaning to a helper's name alone. Bound summary depth and constant array expansion. Stop at recursion, unresolved mutation, unknown aliases or conflicting paths.
3. Follow dynamic rendering attachment order or explicit remapping through the selected output location. Honor unused attachments. Track `DescriptorImageInfo`, `DescriptorBufferInfo`, positional and designated writes, fixed arrays and `firstSet`. Apply writes and rebinds in command context. Separate descriptor set array indices from descriptor array elements. Track straightforward image copies, mip/layer slices and overlapping buffer ranges. Unresolved order or incomplete coverage cannot prove a last writer.
4. Check the real chain in [main.cpp](dev/renderdoc/main.cpp#L168): `resolve.frag.spv` has two outputs; the second attachment uses `emission.view`; `views[0]` populates `sets[0]` binding 1; graphics binds that set at 2 before Tonemap. Resolve `consume(0, *blend)` directly and `consume(1, *blend)` via the copy. Track compute Fill writing the shared `tiles` range consumed by Blend. Preserve the `extended` condition. Never infer the source of `stripped.spv` from binding similarity alone.
5. Record a short evidence chain with source anchors for attachment, write, bind and use. Link only when the complete supported path agrees. A matching name, slot, register or file stem alone cannot join passes. Retain same-function dependencies if no host path can be established.

### 4.2 Enrich without changing the source contract

1. Preserve strict `slang-gpu-v1` validation: exact relative path, entry, digest, valid store/sample order, address, actual read and unambiguous writer. Reject malformed or incomplete traces. A verified TSV supplies no replay handle.
2. Continue automatic discovery through `CaptureWatcher` and `CaptureRegistry`. Only analyze selected or trusted, enabled captures in trusted projects. Resolve current sources through `ShaderIdentity`, `ShaderResolution` and `RuntimeFragment`. Match against project-owned files only. Never open a filesystem path supplied by a capture or treat a matching binary name as proof of source identity. Keep register classes, stage-specific usage, unknown array bounds and configuration changes explicit. Derive confidence reasons where evidence is evaluated, before details are lost.
3. Preserve bounded version history. A direct color binding can verify a sole relationship while pixel coverage remains uncertain. Retain possible earlier writers after overlapping draws. Discards bound history. Keep copied, ambiguous, aliased or incompletely mapped accesses conservative. Preserve `color_location()` agreement between graph and pipeline reports.
4. Use the Part 2 references for the additional resource families, including the original consumer access. Keep the current probability filter reversible. Recheck revision and trust on every action. Use cached metadata during highlighting. Background capture ingestion may use replay under the existing trust rules; editor detail requests require explicit user intent.

**Exit checks:** Run all four acceptance inputs. Add negative fixtures for two renderers sharing handle names, rebinding, unknown indices, inactive code, swapped attachments, different spaces/classes, overlapping writes, missing views and malformed traces. Test two captures sharing event numbers. Assert both directions have the same route evidence. Reuse [CaptureEvidenceTest](src/test/kotlin/slanglsp/renderdoc/CaptureEvidenceTest.kt#L35) for the four-event case. Bench filtered host extraction on an ordinary C++ tree and a dense renderer.

## 5. Editor

### 5.1 Directional navigation

1. Create a shared `ConnectionPresentation` in `editor/navigation/gpu`. Produce immutable rows with direction, entry, variable, stage, file/line, address, origin, confidence, reason, route and allowed actions. Keep labels localized at rendering time. Sort deterministically by direction, destination, capture and event. Count destinations and observations separately.
2. Keep `ResourceMarkers` registered as a line marker provider. Attach one marker to the smallest declaration leaf; use the semantic token for an unnamed return. Use outgoing, incoming and bidirectional icons for readers, writers and read/write resources. Omit a cross-pass marker when no visible relationship remains. Local actions and documentation still work. Supply accessible names and a short tooltip, for example “2 readers · 4 recorded reads · 2 probable”. Include up to four route summaries, then a remaining count.
3. Replace eager `.setTargets(...distinct())` with `RelatedItemLineMarkerInfo` and a `GutterIconNavigationHandler`. Build markers from cached rows. Keep related-item resolution lazy. Resolve and validate only the chosen source in a cancellable read action, then navigate on EDT. Check file validity, document commitment, revision, range and symbol. If the target changed, refresh or explain why navigation is unavailable.
4. Use `JBPopupFactory.createListPopup` with `BaseListPopupStep`, speed search and separators by destination. One selectable row per distinct route; show a standalone inferred route when no observed one covers it. Enter opens the source for an unambiguous destination. Right Arrow or the substep affordance exposes actions for that exact row. For an uncertain source, offer **Open Candidate Source** explicitly. Escape backs out. Supply the same chooser via a keyboard-accessible editor action.

   ```text
   Readers of directEmission · SV_Target1
   extended.rdc · Resolve #8 · 2 declarations · 4 reads

   Tonemap · gDirectTexture · tonemap.frag.slang:2
     #8 → #14        Set 2, binding 1 · Verified
   Blend · light · blend.frag.slang:12
     #8 → #24        Set 2, binding 1 · Verified
     #8 → #27 → #33  Copy · Probable
     #8 → #27 → #39  Copy · Stripped shader, candidate source
   ```

   In source-only mode show **Inferred from Vulkan** and the relevant host locations. On `gDirectTexture` the title is **Writers of gDirectTexture**. For mixed captures put the capture label on each group. Never present #39 as a verified Blend invocation.
5. Keep [Go to Declaration](src/main/kotlin/slanglsp/editor/navigation/SymbolDeclarationHandler.kt) and [Find Usages](src/main/kotlin/slanglsp/editor/navigation/IndexedFindUsagesHandlerFactory.kt) restricted to current verified cross-pass links. Preserve ordinary language navigation. Probable destinations remain explicit chooser choices.

### 5.2 Exact graph and resource actions

1. Extend [GraphEditors](src/main/kotlin/slanglsp/editor/rendergraph/GraphEditors.kt) and [GraphCoordinator](src/main/kotlin/slanglsp/editor/rendergraph/GraphCoordinator.kt) beyond `open(path)` and `locate(event)`. Carry one pending selection per editor keyed by capture revision and request ID. Reuse or open the correct tab. Consume the latest request once when the matching scene and inspector are attached. Cancel on closure, replacement, manual selection or superseding request.
2. Match the exact version and access in the full `GraphModel.graph`. Resolve the original `FrameEdge`, including consumer event, binding, element and range. For grouped or hidden resources expand the group or reveal the owning pass and select the original edge in the inspector. Preserve selection across reprojection. If no unique match exists, expose the ambiguity; never silently open the first matching resource.
3. Route **Show in Render Graph**, **Inspect Texture**, **Inspect Buffer**, **Inspect Binding**, **Resource History** and **Compare Captured Source** through existing inspector, `TextureRequests`, `TextureEditor`, `BufferPanel` and review code. Offer pixel history only with a supported texture, subresource and pixel. Preserve consumer-side mip, layer, sample, view, offset, stride and layout. Expose measured timing only when available; request new measurements explicitly.

| Selected evidence | Enable | Withhold |
|---|---|---|
| Local use or host inference | Source, use sites, dependency chain and host evidence where present | Verified cross-pass navigation and captured data |
| Verified TSV alone | Source, verified navigation and trace details | Frame, preview and replay actions |
| Current capture, cached analysis only | Matched frame, stored metadata and available source comparisons | Uncached replay requests |
| Current, authorized and replayable capture | Exact supported resource, history and pipeline actions | Unsupported operations and values without an exact match |
| Stale or revoked evidence | Independent current source actions | All actions tied to the obsolete reference |

### 5.3 Documentation, hints and actions

1. Extend [NativeDocumentationTargetProvider](src/main/kotlin/slanglsp/editor/documentation/NativeDocumentationTargetProvider.kt) at both declarations and resolved uses. Reuse the same evidence rows across immediate and asynchronous pages. Preserve language documentation, escape user text and reject stale links. Show type, binding, operation counts, known channels/mips, writer/reader summaries and output dependencies. Describe partial analysis explicitly.
2. For compute, include group dimensions, thread count and known shared memory. For buffers show target layout, offsets and used members. Add matching capture format, dimensions, event, range, stride, count and cached thumbnail or bounded records. For the extended fixture verify 480 bytes / 48-byte stride = 10 records. Label cached data with capture and event. Keep uncached content behind an inspection action.
3. Add context actions through `Alt+Enter`: **Show Writers**, **Show Readers**, **Find Reads**, **Show What Affects This Output**, **Show Affected Outputs**, **Inspect Buffer Layout** and applicable capture actions. Offer them on declarations and relevant sampling/member expressions. Resolve local use sites without an external tool. Add source graph and debugger actions only with Parts 7 and 8.
4. Add optional entry summaries via `DaemonBoundCodeVisionProvider` with settings and a Slang preview. Show static counts, then matching draw/dispatch counts and pipeline actions. Isolate this experimental API in `editor/inlay`. Add optional declarative value hints with `codeInsight.declarativeInlayProvider` and a preview. Both features default off. Require a selected current event, exact binding and compatible layout for a value. Hide hints on source/configuration changes, ambiguous contexts or lost trust. Never write hints into source.
5. Update [plugin.xml](src/main/resources/META-INF/plugin.xml), GPU settings and [all locale bundles](src/main/resources/messages) in the same change. Reuse platform icons with matching semantics where available; provide theme-aware SVG variants otherwise. Use platform colors, scaled spacing, accessible text and keyboard focus. Keep the existing **Show probable connections** preference and remove the old `?` explanation from [README](README.md) when the new marker ships.

**Exit checks:** Exercise the acceptance project from declaration and usage. With the TSV alone, verify navigation works and no replay action is offered. With **Show probable connections** enabled and `extended.rdc` loaded, show four recorded rows; with probable links hidden, show #14 and #24 only. Open #33 and verify the consumer's mip 1/layer 1 after copy #27. Test identical destinations, missing source, 80 readers, speed search, keyboard-only actions, loading, tab reuse, cancellation, delayed replay and stale clicks. Assert no destination file opens during marker collection and no new compiler or replay starts from a hover. Complete the live UI matrix in Part 9 for these surfaces.

## 6. Inspections

1. Give each rule a pure evaluator over existing facts, a narrow editor adapter, a localized description, stable short name, suppression support and positive/negative fixtures. Preserve current capture inspection IDs and defaults. Skip duplicate compiler diagnostics. Treat missing evidence as incomplete analysis.
2. Use the following minimum evidence and defaults:

   | Inspection or observation | Report when | Default |
   |---|---|---|
   | Binding collision | A known active target/entry layout has incompatible overlapping slots or ranges; respect spaces, register classes, aliasing and variants | Warning |
   | Stage interface | A known pipeline pair violates the target's semantic/location, required input, component or interpolation rules | Warning |
   | Missing output initialization | A reachable return definitely lacks a required field, with no unresolved writes or equivalent compiler issue | Warning |
   | Member usage | No reads in the analyzed scope; name the scope and preserve external ABI fields | Documentation only |
   | Repeated sampling | Equivalent pure arguments, sampler, derivatives and control context, with no intervening mutation | Optional information |
   | Attachment, descriptor, unbound, layout | Current capture demonstrates the existing mismatch; include supported numeric classes and proven range/stride errors | Preserve enabled rules |
   | Overwrite, unconsumed output | Evidence satisfies conservative coverage/history rules within that capture | Preserve disabled defaults |
   | Repeated views, NaN/Inf, suspicious ranges | Already available, scoped binding or texel evidence; distinguish sampled data from complete statistics | Information in inspection details |

3. In `CaptureInspection.checkFile`, group by declaration and kind. Register one problem with count and deterministic summary. Retain all matching evidence for a chooser. Attach investigation actions from Part 5, including event binding, graph, source comparison and layout. Exact pixel history starts from pixel selection. Never remove an ABI field, rewrite a binding or claim performance savings automatically.
4. Test editor, batch and suppression behavior. Cover mutually exclusive macros, legal shared bindings, different register classes, target-compatible stage differences, conditional returns, masked writes, stripped shaders and stale captures. Verify no problem for a mere absence of captures or reads in one frame.

**Exit checks:** Every warning has a reproducible fixture and a counterexample. Two observations at one declaration yield one problem with both selectable events. Removing runtime evidence leaves static diagnostics intact. Confirm quick actions are unavailable in invalid contexts and the inspection profile retains user settings.

## 7. Shader graph

1. Build a source projection from explicit entry, resource and access identities. Show inferred and declared edges distinctly with text and line styles. Keep disconnected resources visible in the selected scope. Label conditional or incomplete links. Show no invented event, execution order, texture contents or resource version.
2. [FrameGraph](src/main/kotlin/slanglsp/gpu/graph/FrameGraph.kt) and [GraphScene](src/main/kotlin/slanglsp/editor/rendergraph/GraphScene.kt) currently require capture data. Extract only the measured node/port geometry, routing, spatial lookup, viewport and selection behavior needed by both projections. Keep frame `NodeId`, `FrameEdge`, history, inspector and `GraphModel` capture-specific. Use independent source IDs. Handle cycles by grouping strongly connected components for layout and routing feedback edges separately. Preserve self-reads and original directions.
3. Add a source graph file and native editor through [GraphEditorProvider](src/main/kotlin/slanglsp/editor/rendergraph/GraphEditorProvider.kt). Wire **Show in Shader Graph** into the chooser, entry summaries and editor actions. Open around the selected declaration, allow upstream/downstream traversal, search, fit, zoom, keyboard selection and return to source. Explain empty or incomplete scopes. Keep capture-only controls out of source mode.
4. Prepare layout and hit-test geometry off EDT only while the graph is open. Reuse unchanged geometry and retain selection/viewport by stable key. Cancel old jobs on edits and disposal. Add **Show Recorded Frame** for matched routes using the Part 5 selector. Return from the frame to the same source relationship. Let a user choose among captures.

**Exit checks:** Open a graph with just shader files, then with the host file and with a capture. Confirm the Resolve → emission → Tonemap/Blend and Fill → tiles → Blend paths, cycles, conditional edges and ambiguity. Check keyboard traversal, source jumps, filters, preserved viewport and stale selections. Re-run existing frame layout, grouping, routing, preview and inspector tests and compare rendered samples at independent UI scale and graph zoom.

## 8. Execution inspection

This feature requires an explicit request. A standalone RenderDoc 1.47 Vulkan probe mapped pixel `(128,128)` at #14 to Tonemap lines 5, 7, 8 and at #24 to Blend lines 15, 17, 18. Compute #19 at group and local thread `(0,0,0)` mapped to Fill lines 32–34. These are fixture observations; instruction counts and debug mappings vary by compiler and driver.

1. Extend [ReplayDetail](src/main/kotlin/slanglsp/renderdoc/ReplayDetail.kt), [RenderDocProtocol](src/main/kotlin/slanglsp/renderdoc/RenderDocProtocol.kt) and [Python helpers](src/main/resources/renderdoc) together. Use typed detail queries for capabilities, pixel/thread traces and disassembly. Keep serialized worker access through `RenderDocRuntime` and `ReplaySession`. Add explicit limits on elapsed time, steps, variables, text and total bytes below the 8 MiB reply ceiling. Mark truncated data.
2. Validate trust, revision, API, debuggability, event, stage and selected invocation. For pixels select a contributing draw, render-target coordinates, sample and primitive when required. An input texture coordinate alone cannot identify the fragment invocation. For compute validate group and local thread against dispatch and group dimensions.
3. In the worker call `DebugPixel` or `DebugThread`, collect bounded batches via `ContinueDebug`, copy available source mappings and variable changes and call `FreeTrace` in `finally`. Release resources on every normal failure. On a hung native call use existing timeout/process cleanup. Step through the resulting bounded trace locally; never retain a live trace between UI actions.
4. Show the selected event and invocation, step controls, current line and available variables in the inspector. Resolve source only with exact identity and valid line mappings. Open read-only captured source or disassembly/reflection for missing or changed source. Mark optimized-out values unavailable. Clear highlights on close, edit or capture change. Never inject values from a different event.
5. Keep wire protocol and persisted analysis versions distinct. Change `PROTOCOL` in Kotlin, `VERSION` in `worker.py` and development scripts together for breaking wire changes. Bump `ANALYSIS_VERSION` in `FrameAnalysis.kt` and the exported `version` in `analysis.py` when persisted extraction semantics change (baseline 12). Test old cache rejection, malformed replies, unsupported replay and worker restart.

**Exit checks:** Test bounded decoding and cleanup with fake workers; then run the three supported requests on a real capture. Check #39 without source information, cancellation, changed files, wrong subresource, invalid thread, multiple primitives and replay timeout. Verify no debug job starts through ordinary highlighting, graph selection or documentation.

## 9. Release

### 9.1 Performance gates

Measure each affected part as it lands. Use `benchmarkGpu` for distributions and deterministic tests for work counts. Record SDK, JDK, OS, CPU, fixture size, warm-up, sample count, median, P95/P99, allocations and retained heap. Separate cold index build, warm lookup, edit-to-publication delay and UI work. Compare the same revision of the fixtures on the same host.

| Earlier measurement | Median | P95 |
|---|---:|---:|
| Five-file parse and join | 0.160 ms | 0.173 ms |
| Join 1,000 synthetic edges | 1.44 ms | 1.66 ms |
| Join 10,000 synthetic edges | 8.23 ms | 17.32 ms |
| Cached IDE resource lookup | 1.66 µs | 5.83 µs |
| Cached runtime IDE lookup | 0.56 µs | 1.61 µs |

These are historical microbenchmarks of the smaller implementation. Synthetic joins exclude parsing, PSI and rendering. Treat the following as proposed P95 budgets for added analysis work, excluding queue delay and unrelated platform activity:

| Operation | Budget |
|---|---:|
| Cached resource lookup / typical immediate UI work | 10 µs / 1 ms |
| Local analysis, typical / large shader | 5 ms / 20 ms |
| Gutter processing per typical file / cached documentation enrichment | 5 ms / 5 ms |
| Cached popup preparation / background incremental join | 10 ms / 20 ms |

Measure retained static-analysis heap separately from replay caches: initial targets under 5/20/60 MiB at 50/500/2,000 shaders. Include irrelevant C++ headers, high fan-out, repeated edits, many captures and cancellation. Coalesce expensive local updates after roughly 150–250 ms of quiet where the platform does not already schedule them. Invalidate stale information immediately. Bound detailed caches by weight. Do not retain project-wide PSI, token lists, formatted HTML or transitive paths.

Fail ordinary tests for unexpected project scans, unrelated re-extraction, duplicate joins on cache hits, eager destination resolution, or compiler/replay starts during typing. Investigate sustained timing regressions with profiling before adding infrastructure. Avoid wall-clock pass/fail thresholds on shared CI runners.

### 9.2 Final acceptance checklist

- [ ] Run the four acceptance inputs in sequence and in reverse. Verify unsaved edits, imported-source edits, undo, host rebinds, capture replacement and loss of trust. Test without a compiler, without RenderDoc, with RenderDoc alone and with matching captures.
- [ ] Exercise the editor in an actual IDEA sandbox and the supported CLion sandbox. Check light, dark and high-contrast themes; narrow layouts; 100%, 150% and 200% UI scaling; independent graph zoom; icon alignment, hit targets, speed search, keyboard focus, accessible names and localized text. Review rendered samples and live behavior separately.
- [ ] Recheck conservative history, exact consumer selection, wipe values on both sides, Vulkan remapping, more than eight visible buffer previews, mesh/ray statistics and pinned/unpinned pixel cancellation.
- [ ] Run focused tests, `check`, real replay and benchmarks for the shipped scope. Inspect changed Kotlin and plugin registrations. Check Python helpers and `git diff --check`. Review added files separately. Record executed, skipped and failed tests by OS and capability.
- [ ] Run strict compatibility verification for the exact release candidate, collect OS matrix results, `buildSrc` tests, distribution, Qodana, benchmark and hardware reports. Confirm SDK baseline and no ignored verifier failures.
- [ ] Update README, settings descriptions, inspection help, supported inference patterns, limitations and developer commands. Remove obsolete icons, duplicate registrations, temporary switches and stale fixtures. Each visible action must have a tested destination and a tested unavailable state.

### Platform references

Use the pinned SDK for signatures and extension availability. Check JetBrains [UI guidelines](https://plugins.jetbrains.com/docs/intellij/ui-guidelines-welcome.html), [icons](https://plugins.jetbrains.com/docs/intellij/icons-style.html), [line markers](https://plugins.jetbrains.com/docs/intellij/line-marker-provider.html), [popups](https://plugins.jetbrains.com/docs/intellij/popups.html), [inlay hints and Code Vision](https://plugins.jetbrains.com/docs/intellij/inlay-hints.html) and the [threading model](https://plugins.jetbrains.com/docs/intellij/threading-model.html). Code Vision is experimental; keep its compatibility checks separate from the core analysis tests.
