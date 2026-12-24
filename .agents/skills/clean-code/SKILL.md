---
name: clean-code
description: Prevent and fix Kotlin, coroutine, and IntelliJ Platform inspection warnings when writing, refactoring, or reviewing this plugin's production code and tests. Run before handing off changes.
---

# Clean Kotlin and IntelliJ code

Follow `code-style` for repository conventions. Apply these checks to changed code and its callers, including tests.

## While editing

- Use `val` and expression results (`if`, `when`, `try`). Remove unused receivers, redundant qualifiers and temporary initializers. Check state transitions before changing a variable captured by a callback.
- Handle nullable Java results at the boundary. Use `orEmpty()` for optional text and `checkNotNull` for required test state. Avoid `!!` and checks that silently skip assertions.
- Keep mutable arrays out of generated data-class equality. Group raw payloads in an ordinary class when identity matters. For value semantics, implement matching content equality and hashing and protect against mutation.
- Use `Duration` through the call chain: `delay(80.milliseconds)`, `withTimeout(5.seconds)`. Convert to numeric units only at APIs that require them.
- In `collectLatest` and other suspending callbacks, use `currentCoroutineContext().ensureActive()` before publishing results. Launch per-request children in a local `coroutineScope` so replacing the request cancels them.
- Move blocking file and process calls to `withContext(Dispatchers.IO)`. For a test dominated by blocking work, use `runBlocking(Dispatchers.IO)`. Keep Swing access on the EDT.
- Use `setToolTipText(HtmlChunk.text(value))` and a plain accessible name. Use `JBColor` or platform theme keys for UI colors. Preserve measured RGB values across themes. Use `UIUtil.createImage` for UI images; use `ImageUtil.createImage` with an identity scale for exact pixel buffers.
- Check quick fixes against the minimum IDE for experimental or internal APIs. Use `ProcessIOExecutorService.INSTANCE` for process streams. Use `appendRange` for slices; its final argument is an exclusive end index.

## Before handoff

1. Inspect every Kotlin file you touched, including new files and tests. In the JetBrains IDE bridge, run `get_file_problems --filePath <project-relative-path> --errorsOnly false --timeout 55000`. Retry if `timedOut` is true, even when `errors` is empty.
2. Review warnings and weak warnings. Fix the cause, then inspect the affected files again. Avoid blanket suppressions. For bundle warnings, trace dynamic keys and plugin XML registrations before deleting anything. Keep translations and placeholders aligned.
3. Compile, run affected tests and check `git diff --check`. Report remaining diagnostics and skipped or unavailable checks explicitly. A successful Gradle build alone does not establish a clean IDE inspection.
