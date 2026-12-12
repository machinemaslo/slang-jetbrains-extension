# Encountered slangd bugs

## Bugs in slangd

### Stale analysis

- **Saving a closed header can leave analysis stale.** In `slangd` 2026.22, saving a header the server never opened as a document can leave its live workspace using the old contents. Semantic tokens and hover can still describe the old symbol.

### Diagnostics

- **Warnings disappear when another shader opens.** A workspace rebuild can publish an empty diagnostic list for an already-open shader that still has warnings.
- **The experimental-extension warning underlines the wrong token.** `slangd` anchors the disabled-feature warning on the target expression after `__func_extension`.

### Semantic highlighting

- **Struct fields are reported as variables.** Field declarations and accesses such as `material.roughness` can get the same color as locals.
- **Semantic colors spill onto brackets and other punctuation.** Some tokens span an entire declarator, and a function name can be reported as a type.

### Definitions and usages

- **Find Usages misses references inside constructors.** `slangd` can fail to resolve valid references inside a struct's `__init` body, such as a call to an imported function. Go to Declaration can fail at the call site, and rename can miss the call.
- **Go to Declaration on a field can jump to the cast's constructor.** In `transpose((float3x3)body.world_to_object)`, asking `slangd` for the definition of `world_to_object` returned the built-in matrix `__init` in `core.builtin` instead of the `float4x4` field. Rename treated the reference as unrelated.
- **Go to Declaration can fail inside `if (let ...)` bodies.** `slangd` can fail to resolve a method call on the value bound by `if (let ...)`.
- **Definition columns can shift across imports.** `slangd` can use the calling file's text to convert the target's column. The same declaration can be reported at different columns, sometimes landing on another overload. This still occurs in 2026.23.1.

### Hover and parameter info

- **Autodiff hover shows the wrong signature.** Hover over `fwd_diff` or `bwd_diff` can show an empty `() -> void` signature instead of the derivative's parameters and result.
- **Doxygen block margins leak into documentation replies.** Leading `*` characters can turn comment paragraphs and commands into Markdown bullets.

### Clang-Format

- **`_clang-format` is ignored.** `slangd` 2026.22 looks for `_clang_format` instead of the standard `_clang-format` filename.
- **Clang-Format errors look like a successful no-op.** `slangd` 2026.22 discards the formatter's exit status and stderr and can return an empty edit list for an invalid config.

## Related bug in slangc

- **JSON reflection can ignore an explicit buffer layout.** When a layout is specified as the second type argument of `RWStructuredBuffer`, `-reflection-json` can report the target's default field offsets even though the emitted SPIR-V uses the requested layout.

  I reproduced this with `slangc` 2026.22 and 2026.23.1:

  ```slang
  struct S { float a; float3 b; };
  RWStructuredBuffer<S, ScalarDataLayout> buf;

  [shader("compute")] [numthreads(1,1,1)]
  void main() { buf[0].a = 1; }
  ```

  ```sh
  slangc layout.slang -target spirv-asm -reflection-json layout.json -o layout.spv-asm
  ```

  The same invocation reports `b` at byte 16 and a struct size of 32 bytes in `parameters[0].type.resultType`, but emits `Offset 4` for `b` and `ArrayStride 16` for the buffer. A CPU-side writer using those JSON offsets would put `buf[0].b.x` where the shader expects `buf[1].a`.

## What I had to do in the plugin

### Stale analysis

- **Keep analysis in sync with headers.** I added watches for literal include paths and use a shared, fresh snapshot for highlighting, hover, and hover's definition lookups. The snapshot also includes unsaved header edits.

### Diagnostics

- **Keep warnings visible during a recheck.** The plugin holds the previous diagnostics while it rechecks the current buffer. It applies the clear if no warnings return.
- **Move the experimental-extension underline.** When the plugin can verify the keyword, it anchors the warning on `__func_extension`.

### Semantic highlighting

- **Recover field colors.** The plugin uses source tokens and declaration information to distinguish fields from local variables.
- **Repair token ranges and colors.** The plugin clips oversized tokens to the identifier and corrects the color when it can verify a function declaration.

### Definitions and usages

- **Recover constructor references and other unresolved uses with the compiler.** The plugin uses declaration-specific warnings from `slangc` on a temporary source snapshot to check which declaration each use binds to. The [constructor regression test](src/test/kotlin/slanglsp/editor/rename/RenameTest.kt#L362) checks that Find Usages and rename pick the right overload.
- **Double-check built-in definitions during rename.** Rename now asks `slangc` before ruling out a reference that `slangd` resolved to a built-in. The [matrix cast regression test](src/test/kotlin/slanglsp/editor/rename/RenameTest.kt#L45) starts rename from the field declaration, a constructor, and the cast.
- **Correct definition columns.** The plugin matches the identifier against the source line and uses the selected signature to distinguish overloads on the same line.

### Hover and parameter info

- **Recover autodiff signatures.** The plugin asks for signature help on the outer call, as in `bwd_diff(f)(...)`, and uses the matching derivative signature.
- **Clean up Doxygen block margins.** The plugin strips leading `*` margins when doing so recovers Doxygen commands, preserving ordinary Markdown lists.

### Clang-Format

- **Find the config and pass its path explicitly.** The plugin searches the source directory and its parents for `.clang-format` or `_clang-format`.
- **Surface invalid-config errors.** The plugin validates the config with `clang-format --dump-config` so it can report errors that `slangd` drops.

### Struct packing

- **Check explicit layouts against emitted SPIR-V.** The [packing tests](src/test/kotlin/slanglsp/editor/inspections/packing/BufferLayoutTest.kt) compare field offsets and array stride against `Offset` and `ArrayStride` in the assembly before and after repacking. I still use JSON reflection to check the compiler defaults.
