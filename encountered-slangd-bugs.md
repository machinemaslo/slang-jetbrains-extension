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

- **Uses in constructor and `if (let ...)` bodies can fail to resolve.** Valid references can be missed by navigation, Find Usages, and rename.
- **Definition columns can shift across imports.** The same declaration can be reported at different columns, sometimes landing on another overload.
- **A missing definition can come back as `{}`.** Some versions return an empty object, which is not a valid `textDocument/definition` result.

### Hover and parameter info

- **Autodiff hover shows the wrong signature.** Hover over `fwd_diff` or `bwd_diff` can show an empty `() -> void` signature instead of the derivative's parameters and result.
- **Signature help can disappear inside a partially typed argument.** A request at the caret can return no signatures even for a recognized call.
- **Doxygen block margins leak into documentation replies.** Leading `*` characters can turn comment paragraphs and commands into Markdown bullets.

### Clang-Format

- **`_clang-format` is ignored.** `slangd` 2026.22 looks for `_clang_format` instead of the standard `_clang-format` filename.
- **Clang-Format errors look like a successful no-op.** `slangd` 2026.22 discards the formatter's exit status and stderr and can return an empty edit list for an invalid config.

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

- **Verify unresolved uses with the compiler.** The plugin uses declaration-specific warnings from `slangc` on a temporary source snapshot to check which declaration each use binds to.
- **Correct definition columns.** The plugin matches the identifier against the source line and uses the selected signature to distinguish overloads on the same line.
- **Handle empty definition objects.** The plugin's background LSP client decodes `{}` as `null`.

### Hover and parameter info

- **Recover autodiff signatures.** The plugin asks for signature help on the outer call, as in `bwd_diff(f)(...)`, and uses the matching derivative signature.
- **Retry signature help for partial arguments.** If the caret request returns no signatures for a recognized call, the plugin retries at the start of the argument.
- **Clean up Doxygen block margins.** The plugin strips leading `*` margins when doing so recovers Doxygen commands, preserving ordinary Markdown lists.

### Clang-Format

- **Find the config and pass its path explicitly.** The plugin searches the source directory and its parents for `.clang-format` or `_clang-format`.
- **Surface invalid-config errors.** The plugin validates the config with `clang-format --dump-config` so it can report errors that `slangd` drops.
