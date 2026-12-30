package slanglsp.server.nativeclient

import com.intellij.codeInsight.CodeInsightSettings
import com.intellij.codeInsight.daemon.impl.DaemonCodeAnalyzerEx
import com.intellij.codeInsight.daemon.impl.HighlightInfo
import com.intellij.codeInsight.daemon.impl.analysis.FileHighlightingSetting
import com.intellij.codeInsight.daemon.impl.analysis.HighlightingSettingsPerFile
import com.intellij.codeInsight.hint.ShowParameterInfoHandler
import com.intellij.codeInsight.lookup.CharFilter
import com.intellij.codeInsight.lookup.LookupElementPresentation
import com.intellij.ide.structureView.TreeBasedStructureViewBuilder
import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.lang.LanguageStructureViewBuilder
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.lang.parameterInfo.CreateParameterInfoContext
import com.intellij.lang.parameterInfo.ParameterInfoHandler
import com.intellij.lang.parameterInfo.ParameterInfoUIContext
import com.intellij.lang.parameterInfo.UpdateParameterInfoContext
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.EditorKind
import com.intellij.openapi.editor.colors.CodeInsightColors
import com.intellij.openapi.editor.ex.MarkupModelEx
import com.intellij.openapi.editor.ex.RangeHighlighterEx
import com.intellij.openapi.editor.impl.DocumentMarkupModel
import com.intellij.openapi.editor.impl.event.MarkupModelListener
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.editor.markup.HighlighterTargetArea
import com.intellij.openapi.editor.markup.MarkupEditorFilter
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.SystemInfo
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.lsp.api.LspClientManager
import com.intellij.platform.lsp.api.LspServerNotificationsHandler
import com.intellij.platform.lsp.api.getClients
import com.intellij.platform.lsp.util.getLsp4jPosition
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.search.LocalSearchScope
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.runInEdtAndWait
import com.intellij.ui.JBColor
import com.intellij.usageView.UsageInfo
import com.intellij.util.Processor
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.eclipse.lsp4j.CompletionParams
import org.eclipse.lsp4j.Diagnostic
import org.eclipse.lsp4j.PublishDiagnosticsParams
import org.eclipse.lsp4j.SemanticTokensParams
import org.jetbrains.annotations.NonNls
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.Isolated
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import slanglsp.TestDependencies
import slanglsp.analysis.DocumentSymbolRequests
import slanglsp.analysis.EditorIncludeInputs
import slanglsp.discovery.ExecutableLocator
import slanglsp.editor.AnnotationRecorder
import slanglsp.editor.NativeServerSupport
import slanglsp.editor.completion.CompletionCommitCharacters
import slanglsp.editor.completion.CompletionPresentation
import slanglsp.editor.completion.completionDocumentationHtml
import slanglsp.editor.documentation.CallParameterInfo
import slanglsp.editor.documentation.NativeHoverDocumentation
import slanglsp.editor.inspections.unused.UnusedSymbolsAnnotator
import slanglsp.editor.inspections.unused.UnusedSymbolsInspection
import slanglsp.editor.navigation.SymbolDeclarationHandler
import slanglsp.editor.navigation.UsageSearch
import slanglsp.editor.rename.RenamePlan
import slanglsp.server.ServerSettings
import slanglsp.editor.rename.VerifiedRenameHandler
import slanglsp.highlighting.SyntaxColors
import slanglsp.highlighting.semanticColor
import slanglsp.language.SlangLexer
import slanglsp.replaceAllText
import slanglsp.settings.project.ProjectSettings

@Isolated
internal class SlangNativeLspTest {
    @Test
    fun showsLiveDiagnosticsWithoutShowingRestoredWarningAndUnusedMarkupOnOpen() {
        val fixture = NativeServerSupport.isolatedFixture("SlangOpeningDiagnostics")
        runInEdtAndWait {
            fixture.setUp()
            try {
                val file = fixture.addFileToProject("opened.slang", "float unusedValue;")
                val editor = checkNotNull(FileEditorManager.getInstance(fixture.project).openTextEditor(
                    OpenFileDescriptor(fixture.project, file.virtualFile), true,
                ))
                val model = DocumentMarkupModel.forDocument(editor.document, fixture.project, true)
                val warning = model.addRangeHighlighter(
                    CodeInsightColors.WARNINGS_ATTRIBUTES, 0, 5, HighlighterLayer.WARNING, HighlighterTargetArea.EXACT_RANGE,
                )
                val unused = model.addRangeHighlighter(
                    CodeInsightColors.NOT_USED_ELEMENT_ATTRIBUTES, 6, 17,
                    HighlighterLayer.WEAK_WARNING, HighlighterTargetArea.EXACT_RANGE,
                )
                val color = model.addRangeHighlighter(
                    SyntaxColors.VARIABLE, 6, 17, HighlighterLayer.ADDITIONAL_SYNTAX, HighlighterTargetArea.EXACT_RANGE,
                )
                assertFalse(warning.editorFilter.avaliableIn(editor), "Restored warning must not flash on open")
                assertFalse(unused.editorFilter.avaliableIn(editor), "Restored unused mark must not flash on open")
                assertTrue(color.editorFilter.avaliableIn(editor), "Semantic color must remain visible without a tooltip")

                warning.errorStripeTooltip = "A live warning"
                unused.errorStripeTooltip = "A live unused symbol"
                assertTrue(warning.editorFilter.avaliableIn(editor), "A live warning can reuse the same marker")
                assertTrue(unused.editorFilter.avaliableIn(editor), "A live unused result can reuse the same marker")
                assertNotSame(MarkupEditorFilter.EMPTY, warning.editorFilter, "Live warnings should stay out of the disk cache")
                assertNotSame(MarkupEditorFilter.EMPTY, unused.editorFilter, "Live unused marks should stay out of the disk cache")
                assertSame(MarkupEditorFilter.EMPTY, color.editorFilter, "Unrelated markup keeps its original filter")
            } finally {
                fixture.tearDown()
            }
        }
    }

    @Test
    fun rechecksTheEditedBufferBeforeForwardingAPendingDiagnosticClear() {
        val fixture = NativeServerSupport.isolatedFixture("SlangPendingDiagnosticClear")
        val scope = CoroutineScope(Dispatchers.Default)
        val release = CompletableDeferred<Unit>()
        lateinit var file: PsiFile
        runInEdtAndWait { fixture.setUp() }
        try {
            runInEdtAndWait {
                NativeServerSupport.configure(fixture, TestDependencies.slangd())
                file = fixture.addFileToProject("shader.slang", "float main() { return 1.0; }\n")
                FileEditorManager.getInstance(fixture.project).openFile(file.virtualFile, true)
                fixture.configureFromExistingVirtualFile(file.virtualFile)
            }
            NativeServerSupport.awaitLiveSymbols(file)
            val acquired = CompletableDeferred<Unit>()
            scope.launch {
                fixture.project.service<BackgroundLspRequests>().refresh {
                    acquired.complete(Unit)
                    release.await()
                }
            }
            runBlocking { withTimeout(10.seconds) { acquired.await() } }

            runInEdtAndWait {
                val client = checkNotNull(runningSlangClient(fixture.project))
                val cleared = AtomicBoolean()
                val recorder = testContext<LspServerNotificationsHandler> { _, method, arguments ->
                    if (method.name == "publishDiagnostics" && (arguments?.first() as PublishDiagnosticsParams).diagnostics.isEmpty()) {
                        cleared.set(true)
                    }
                    null
                }
                val diagnostics = DiagnosticNotifications(fixture.project, scope)
                try {
                    val listener = diagnostics.wrap(client.descriptor, recorder)
                    val uri = client.getDocumentIdentifier(file.virtualFile).uri
                    listener.publishDiagnostics(PublishDiagnosticsParams(uri, listOf(Diagnostic().apply { message = "warning" })))
                    listener.publishDiagnostics(PublishDiagnosticsParams(uri, emptyList()))
                    val document = fixture.editor.document
                    WriteCommandAction.runWriteCommandAction(fixture.project) {
                        document.insertString(document.textLength, "// edit while the clear is pending\n")
                    }
                    PsiDocumentManager.getInstance(fixture.project).commitDocument(document)

                    val edited = TimeSource.Monotonic.markNow()
                    PlatformTestUtil.waitWithEventsDispatching(
                        "wait past the initial diagnostic grace period",
                        { edited.elapsedNow() >= 1.seconds },
                        5,
                    )
                    assertFalse(cleared.get(), "An edit cannot turn an unconfirmed report into a clear")
                    release.complete(Unit)
                    PlatformTestUtil.waitWithEventsDispatching("the current buffer is confirmed clear", cleared::get, 10)
                } finally {
                    Disposer.dispose(diagnostics)
                }
            }
        } finally {
            scope.cancel()
            try {
                NativeServerSupport.stop(fixture.project)
            } finally {
                runInEdtAndWait { fixture.tearDown() }
            }
        }
    }

    enum class HeaderEdit {
        SAVED_LOCAL, SAVED_SEARCH_PATH, CREATED_SEARCH_PATH, SAVED_EXTERNAL, UNSAVED_EXTERNAL, UNSAVED_EXTERNAL_CASE_ALIAS
    }

    @ParameterizedTest
    @EnumSource(HeaderEdit::class)
    fun refreshesSemanticColorsAndHoverWhenAHeaderChanges(edit: HeaderEdit, @TempDir outside: Path) {
        val caseAlias = edit == HeaderEdit.UNSAVED_EXTERNAL_CASE_ALIAS
        val unsaved = edit == HeaderEdit.UNSAVED_EXTERNAL || caseAlias
        if (caseAlias) assumeTrue(SystemInfo.isWindows, "Requires the Windows slangd path lookup")

        val fixture = NativeServerSupport.isolatedFixture("SlangHeaderColors")
        val definition = "float4 chooseColor(float oldParameter) { return oldParameter; }\n"
        val replacement = "typedef float4 chooseColor;\n"
        val createsHeader = edit == HeaderEdit.CREATED_SEARCH_PATH
        lateinit var header: VirtualFile
        lateinit var source: String
        lateinit var file: PsiFile
        runInEdtAndWait { fixture.setUp() }
        try {
            runInEdtAndWait {
                NativeServerSupport.configure(fixture, TestDependencies.slangd()) {
                    if (edit == HeaderEdit.SAVED_SEARCH_PATH || createsHeader) outside.toString() else fixture.tempDirPath
                }
                val operand = if (edit == HeaderEdit.SAVED_LOCAL || createsHeader) {
                    header = fixture.addFileToProject("selection.slangh", definition).virtualFile
                    if (createsHeader) {
                        checkNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(outside))
                        "<${header.name}>"
                    } else {
                        "\"${header.name}\""
                    }
                } else {
                    val name = if (unsaved) "selection.slangh" else "selection.h"
                    val path = Files.writeString(outside.resolve(name), definition)
                    header = checkNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path))
                    val include = if (caseAlias) {
                        // Resolve the same file with a different spelling from its editor URI.
                        val alternate = path.resolveSibling("Selection.slangh")
                        assumeTrue(Files.isRegularFile(alternate), "Requires a case-insensitive directory")
                        alternate
                    } else {
                        path
                    }
                    if (edit == HeaderEdit.SAVED_SEARCH_PATH) "<$name>" else "\"${include.toString().replace('\\', '/')}\""
                }
                source = "#include $operand\nfloat4 shader() { return chooseColor(1.0); }\n"
                file = fixture.addFileToProject("shader.slang", source)
                FileEditorManager.getInstance(fixture.project).openFile(file.virtualFile, true)
                fixture.configureFromExistingVirtualFile(file.virtualFile)
            }
            NativeServerSupport.awaitLiveSymbols(file)

            val document = runReadActionBlocking { checkNotNull(PsiDocumentManager.getInstance(fixture.project).getDocument(file)) }
            val stamp = document.modificationStamp
            val start = source.indexOf("chooseColor")
            fun color() = DocumentMarkupModel.forDocument(document, fixture.project, false).allHighlighters.firstOrNull {
                it.layer == HighlighterLayer.ADDITIONAL_SYNTAX && it.startOffset == start
            }?.textAttributesKey

            runInEdtAndWait {
                PlatformTestUtil.waitWithEventsDispatching("the header function is colored", { color() == SyntaxColors.FUNCTION }, 10)
            }
            val shadow = outside.resolve(header.name)
            if (createsHeader) {
                runReadActionBlocking {
                    val includes = fixture.project.service<EditorIncludeInputs>()
                    assertTrue(includes.watches(shadow), "The missing external header can be created later")
                    assertNull(includes.select(file.virtualFile, document).snapshotPaths, "An empty search directory should keep live analysis")
                }
            }
            checkNotNull(NativeServerSupport.awaitResult {
                NativeHoverDocumentation.html(file, start)?.takeIf { "oldParameter" in it }
            }) { "The original function signature should appear in hover" }
            runInEdtAndWait {
                if (unsaved) {
                    val editors = FileEditorManager.getInstance(fixture.project)
                    val headerEditor = checkNotNull(editors.openTextEditor(OpenFileDescriptor(fixture.project, header), true))
                    WriteCommandAction.runWriteCommandAction(fixture.project) {
                        headerEditor.document.replaceAllText(replacement)
                    }
                    PsiDocumentManager.getInstance(fixture.project).commitDocument(headerEditor.document)
                    editors.openFile(file.virtualFile, true)
                    assertTrue(FileDocumentManager.getInstance().isDocumentUnsaved(headerEditor.document))
                } else if (createsHeader) {
                    Files.writeString(shadow, replacement)
                    checkNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(shadow))
                } else {
                    WriteCommandAction.runWriteCommandAction(fixture.project) {
                        header.setBinaryContent(replacement.encodeToByteArray())
                    }
                }
                PlatformTestUtil.waitWithEventsDispatching("the usage is recolored as a type", { color() == SyntaxColors.TYPE_NAME }, 10)
                assertEquals(stamp, document.modificationStamp, "The editor buffer was not edited to trigger a refresh")
            }
            val hover = checkNotNull(NativeHoverDocumentation.html(file, start))
            assertTrue("typedef" in hover && "oldParameter" !in hover, "Hover should describe the updated header: $hover")
        } finally {
            try {
                NativeServerSupport.stop(fixture.project)
            } finally {
                runInEdtAndWait { fixture.tearDown() }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun keepsUnchangedWarningsWhenAnotherFileOpensAndClearsGenuineResults(editFirst: Boolean) {
        val fixture = NativeServerSupport.isolatedFixture("SlangDiagnosticContinuity")
        val firstWarning = "First shader warning"
        val secondWarning = "Second shader warning"
        val unusedLocal = "unusedLocal"
        val source = """
            #ifndef HIDE_WARNING
            #warning "$firstWarning"
            #endif
            float first() { float $unusedLocal = 0.0; return 1.0; }
        """.trimIndent()
        lateinit var file: PsiFile
        lateinit var other: PsiFile
        lateinit var document: Document
        runInEdtAndWait { fixture.setUp() }
        try {
            runInEdtAndWait {
                NativeServerSupport.configure(fixture, TestDependencies.slangd())
                fixture.enableInspections(UnusedSymbolsInspection())
                file = fixture.addFileToProject("first.slang", source)
                other = fixture.addFileToProject("second.slang", "#warning \"$secondWarning\"\nfloat second() { return 2.0; }")
                FileEditorManager.getInstance(fixture.project).openFile(file.virtualFile, true)
                fixture.configureFromExistingVirtualFile(file.virtualFile)
                document = fixture.editor.document
            }
            NativeServerSupport.awaitLiveSymbols(file)

            runInEdtAndWait {
                fun hasHighlight(document: Document, @NonNls fragment: String): Boolean =
                    !DaemonCodeAnalyzerEx.processHighlights(document, fixture.project, null, 0, document.textLength) {
                        it.description?.contains(fragment) != true
                    }

                PlatformTestUtil.waitWithEventsDispatching(
                    "the first warning and unused local are shown",
                    {
                        val descriptions = fixture.doHighlighting().mapNotNull { it.description }
                        descriptions.any { firstWarning in it } && descriptions.any { unusedLocal in it }
                    },
                    10,
                )
                if (editFirst) {
                    WriteCommandAction.runWriteCommandAction(fixture.project) {
                        document.insertString(document.textLength, "\n// This edit leaves the warning unchanged.\n")
                    }
                    PsiDocumentManager.getInstance(fixture.project).commitDocument(document)
                    val settled = TimeSource.Monotonic.markNow()
                    PlatformTestUtil.waitWithEventsDispatching(
                        "wait for the edited shader to be analyzed without changing its diagnostics",
                        { settled.elapsedNow() >= 2.seconds },
                        5,
                    )
                    assertTrue(hasHighlight(document, firstWarning))
                }
                val messages = listOf(firstWarning, unusedLocal)
                val model = DocumentMarkupModel.forDocument(document, fixture.project, false) as MarkupModelEx
                val missing = mutableSetOf<String>()
                val watch = Disposer.newCheckedDisposable(fixture.testRootDisposable)
                model.addMarkupModelListener(watch, object : MarkupModelListener {
                    override fun beforeRemoved(highlighter: RangeHighlighterEx) {
                        val description = HighlightInfo.fromRangeHighlighter(highlighter)?.description ?: return
                        val message = messages.firstOrNull { it in description } ?: return
                        // Removing and replacing a marker in one EDT turn doesn't produce a visible gap.
                        ApplicationManager.getApplication().invokeLater {
                            if (!watch.isDisposed && !hasHighlight(document, message)) missing.add(message)
                        }
                    }
                })
                val editor = FileEditorManager.getInstance(fixture.project)
                val revision = fixture.project.service<LiveSourceRevisions>().sourceRevision()
                editor.openFile(other.virtualFile, true)
                val otherDocument = checkNotNull(PsiDocumentManager.getInstance(fixture.project).getDocument(other))
                PlatformTestUtil.waitWithEventsDispatching(
                    "the server has published diagnostics for the newly opened file",
                    { hasHighlight(otherDocument, secondWarning) },
                    10,
                )
                editor.openFile(file.virtualFile, true)
                val settling = TimeSource.Monotonic.markNow()
                PlatformTestUtil.waitWithEventsDispatching(
                    "wait through slangd's diagnostic republish interval",
                    { settling.elapsedNow() >= 2.seconds },
                    5,
                )
                Disposer.dispose(watch)
                assertTrue(missing.isEmpty(), "Existing highlights disappeared: $missing")
                assertTrue(messages.all { hasHighlight(document, it) }, "Opening another file must preserve existing highlights")
                assertEquals(revision, fixture.project.service<LiveSourceRevisions>().sourceRevision())

                val stamp = document.modificationStamp
                val settings = ProjectSettings.getInstance(fixture.project)
                settings.setState(settings.state.copy(predefinedMacros = mutableListOf("HIDE_WARNING=1")))
                ServerSettings.notifySettingsChanged(fixture.project)
                PlatformTestUtil.waitWithEventsDispatching(
                    "a fresh analysis clears the first warning even though the document is unchanged",
                    { !hasHighlight(document, firstWarning) },
                    10,
                )
                assertEquals(stamp, document.modificationStamp)
            }
        } finally {
            try {
                NativeServerSupport.stop(fixture.project)
            } finally {
                runInEdtAndWait { fixture.tearDown() }
            }
        }
    }

    @Test
    fun anchorsExperimentalExtensionDiagnosticOnItsKeyword() {
        val fixture = NativeServerSupport.isolatedFixture("SlangExperimentalExtensionDiagnostic")
        val source = """
            float square(float x) { return x * x; }
            __func_extension __apply(square)(float x) -> float { return x; }
        """.trimIndent()
        lateinit var file: PsiFile
        runInEdtAndWait { fixture.setUp() }
        try {
            runInEdtAndWait {
                NativeServerSupport.configure(fixture, TestDependencies.slangd())
                file = fixture.addFileToProject("experimental.slang", source)
                FileEditorManager.getInstance(fixture.project).openFile(file.virtualFile, true)
                fixture.configureFromExistingVirtualFile(file.virtualFile)
            }
            NativeServerSupport.awaitLiveSymbols(file)

            runInEdtAndWait {
                var warningRange: TextRange? = null
                PlatformTestUtil.waitWithEventsDispatching(
                    "slangd publishes the experimental extension warning",
                    {
                        warningRange = fixture.doHighlighting().singleOrNull {
                            it.description?.contains("'-experimental-feature' is enabled") == true
                        }?.let { TextRange(it.startOffset, it.endOffset) }
                        warningRange != null
                    },
                    10,
                )
                val keyword = "__func_extension"
                assertEquals(TextRange.from(source.indexOf(keyword), keyword.length), warningRange)
            }
        } finally {
            try {
                NativeServerSupport.stop(fixture.project)
            } finally {
                runInEdtAndWait { fixture.tearDown() }
            }
        }
    }

    @Test
    fun colorsNewFilesInCommitDiffBeforeOpeningAnEditor() {
        val fixture = NativeServerSupport.isolatedFixture("SlangDiffColors")
        val source = "struct Ray { float value; __init(float x) { value = x; } };"
        runInEdtAndWait { fixture.setUp() }
        try {
            runInEdtAndWait {
                NativeServerSupport.configure(fixture, TestDependencies.slangd())
                val file = fixture.addFileToProject("ray.slang", source).virtualFile
                val document = checkNotNull(FileDocumentManager.getInstance().getDocument(file))
                val factory = EditorFactory.getInstance()
                val editor = factory.createEditor(document, fixture.project, file, true, EditorKind.DIFF)
                val model = DocumentMarkupModel.forDocument(document, fixture.project, true)
                fun hasConstructor() = model.allHighlighters.any {
                    it.startOffset == source.indexOf("__init") && it.textAttributesKey == SyntaxColors.FUNCTION
                }
                try {
                    assertEquals(SlangLexer.FUNCTION, editor.highlighter.createIterator(source.indexOf("__init")).tokenType)
                    PlatformTestUtil.waitWithEventsDispatching("semantic constructor color", ::hasConstructor, 15)
                    assertFalse(FileEditorManager.getInstance(fixture.project).isFileOpen(file))
                } finally {
                    factory.releaseEditor(editor)
                }
                assertFalse(hasConstructor())
            }
        } finally {
            try {
                NativeServerSupport.stop(fixture.project)
            } finally {
                runInEdtAndWait { fixture.tearDown() }
            }
        }
    }

    @Test
    fun colorsFieldsAndKeepsPunctuationOutsideSemanticNames() {
        val fixture = NativeServerSupport.isolatedFixture("SlangSemanticColors")
        val source = """
            struct Material { float roughness; };

            [Differentiable]
            float squaredLength(float2 position) { return dot(position, position); }

            namespace Overrides { float bwd_diff(float x) { return x; } }

            float shade(Material material)
            {
                let roughness = material.roughness;
                var gradient = diffPair(float2(1.0, 0.0));
                bwd_diff(squaredLength)(gradient, 1.0);
                __bwd_diff(squaredLength)(gradient, 1.0);
                return roughness + gradient.d.x + Overrides::bwd_diff(1.0);
            }
        """.trimIndent()
        lateinit var file: PsiFile
        runInEdtAndWait { fixture.setUp() }
        try {
            runInEdtAndWait {
                NativeServerSupport.configure(fixture, TestDependencies.slangd())
                file = fixture.addFileToProject("colors.slang", source)
                FileEditorManager.getInstance(fixture.project).openFile(file.virtualFile, true)
                fixture.configureFromExistingVirtualFile(file.virtualFile)
                val field = fixture.editor.highlighter.createIterator(source.indexOf("roughness"))
                assertEquals(SlangLexer.FIELD, field.tokenType, "The field should have its final color on first paint")
                val memberOffset = source.indexOf("material.roughness") + "material.".length
                val member = fixture.editor.highlighter.createIterator(memberOffset)
                assertEquals(SlangLexer.FIELD, member.tokenType, "Member access should have its field color on first paint")
            }
            NativeServerSupport.awaitLiveSymbols(file)
            val document = runReadActionBlocking { checkNotNull(PsiDocumentManager.getInstance(fixture.project).getDocument(file)) }

            runInEdtAndWait {
                fun semanticMarks() = DocumentMarkupModel.forDocument(document, fixture.project, false).allHighlighters
                    .filter { it.layer == HighlighterLayer.ADDITIONAL_SYNTAX }

                val field = "roughness"
                val fieldStart = source.indexOf(field)
                fun declaredField(offset: Int) = semanticMarks().firstOrNull {
                    it.startOffset == offset && it.endOffset == offset + field.length && it.textAttributesKey == SyntaxColors.FIELD
                }
                PlatformTestUtil.waitWithEventsDispatching("semantic field colors are applied", { declaredField(fieldStart) != null }, 10)
                val initial = declaredField(fieldStart)
                val colors = semanticMarks().associate { highlight ->
                    TextRange(highlight.startOffset, highlight.endOffset) to highlight.textAttributesKey
                }
                fun colorAt(offset: Int, name: String) = colors[TextRange.from(offset, name.length)]

                assertEquals(SyntaxColors.FIELD, colorAt(source.indexOf(field), field))
                assertEquals(SyntaxColors.FIELD, colorAt(source.indexOf(".$field") + 1, field))
                assertEquals(SyntaxColors.VARIABLE, colorAt(source.indexOf("let $field") + "let ".length, field))

                val name = "squaredLength"
                assertEquals(SyntaxColors.FUNCTION, colorAt(source.indexOf(name), name))
                assertEquals(SyntaxColors.TYPE_NAME, colorAt(source.indexOf("float2"), "float2"))
                assertEquals(SyntaxColors.PARAMETER, colorAt(source.indexOf("position"), "position"))
                for (keyword in listOf("bwd_diff", "__bwd_diff")) {
                    val start = source.indexOf("$keyword(squaredLength)")
                    assertFalse(colors.keys.any { start in it.startOffset until it.endOffset }, "$keyword must retain its syntax color")
                }
                assertEquals(SyntaxColors.FUNCTION, colorAt(source.lastIndexOf(name), name))
                assertEquals(SyntaxColors.FUNCTION, colorAt(source.lastIndexOf("bwd_diff"), "bwd_diff"))
                for (char in "[]()") {
                    val offset = source.indexOf(char)
                    assertFalse(colors.keys.any { offset in it.startOffset until it.endOffset }, "Semantic color at $offset")
                }
                repeat(12) {
                    DaemonCodeAnalyzerEx.getInstanceEx(fixture.project).restart(file, "Repeated unchanged pass")
                    fixture.doHighlighting()
                }
                assertSame(initial, declaredField(fieldStart))

                val levels = HighlightingSettingsPerFile.getInstance(fixture.project)
                levels.setHighlightingSettingForRoot(file, FileHighlightingSetting.SKIP_INSPECTION)
                assertTrue(semanticMarks().isEmpty(), "The syntax-only setting must remove semantic colors")
                levels.setHighlightingSettingForRoot(file, FileHighlightingSetting.FORCE_HIGHLIGHTING)
                PlatformTestUtil.waitWithEventsDispatching("semantic colors are reenabled", { declaredField(fieldStart) != null }, 10)

                val comment = "// edit\n"
                repeat(12) {
                    WriteCommandAction.runWriteCommandAction(fixture.project) {
                        document.insertString(0, comment)
                    }
                }
                assertTrue(semanticMarks().isEmpty(), "Old colors must not paint shifted source")
                PlatformTestUtil.waitWithEventsDispatching(
                    "semantic field colors refresh after the edit burst",
                    { declaredField(12 * comment.length + fieldStart) != null },
                    10,
                )
            }
        } finally {
            try {
                NativeServerSupport.stop(fixture.project)
            } finally {
                runInEdtAndWait { fixture.tearDown() }
            }
        }
    }

    @Test
    fun honorsTheIdeCommitCharacterSettingForServerMemberCompletions() {
        val fixture = NativeServerSupport.isolatedFixture("SlangCommitCharacters")
        runInEdtAndWait { fixture.setUp() }
        try {
            lateinit var file: PsiFile
            runInEdtAndWait {
                NativeServerSupport.configure(fixture, TestDependencies.slangd()) {
                    file = fixture.addFileToProject(
                        "members.slang",
                        """
                        struct Material { float roughness; float roundness; };
                        float shade(Material material) { return material.ro<caret> + 1.0; }
                        """.trimIndent(),
                    )
                    file.virtualFile.parent.path
                }
                FileEditorManager.getInstance(fixture.project).openFile(file.virtualFile, true)
            }
            NativeServerSupport.awaitLiveSymbols(file)

            runInEdtAndWait {
                fixture.configureFromExistingVirtualFile(file.virtualFile)
                val member = fixture.completeBasic().orEmpty().single { it.lookupString == "roughness" }
                val lookup = fixture.lookup
                lookup.currentItem = member
                val editorSettings = CodeInsightSettings.getInstance()
                val original = editorSettings.isSelectAutopopupSuggestionsByChars
                val filter = CompletionCommitCharacters()
                try {
                    editorSettings.isSelectAutopopupSuggestionsByChars = false
                    assertEquals(CharFilter.Result.HIDE_LOOKUP, filter.acceptChar(';', 2, lookup))
                    editorSettings.isSelectAutopopupSuggestionsByChars = true
                    assertEquals(CharFilter.Result.SELECT_ITEM_AND_FINISH_LOOKUP, filter.acceptChar(';', 2, lookup))
                    assertEquals(CharFilter.Result.HIDE_LOOKUP, filter.acceptChar(' ', 2, lookup))
                } finally {
                    editorSettings.isSelectAutopopupSuggestionsByChars = original
                }
            }
        } finally {
            try {
                NativeServerSupport.stop(fixture.project)
            } finally {
                runInEdtAndWait { fixture.tearDown() }
            }
        }
    }

    @Test
    fun supportsNativeEditorFeaturesIncludingVerifiedRenameAndUnusedWarnings() {
        val fixture = NativeServerSupport.isolatedFixture("SlangNativeLsp")
        val executable = TestDependencies.slangd()
        lateinit var file: PsiFile
        lateinit var consumer: PsiFile
        val consumerSource = "import material;\nfloat imported(Material m) { return evaluate(m) + importedOnly(); }\n"
        val source = """
            public struct Material { float roughness; };

            /**
             * \param material The input surface.
             * \param weight Scales the roughness.
             */
            public float evaluate(Material material, float weight = 1.0) { return material.roughness * weight; }

            public float importedOnly() { return 1; }

            float shade(Material material) { float unusedLocal = 0; return evaluate(material, sin(1.0)); }
        """.trimIndent()

        try {
            runInEdtAndWait {
                fixture.setUp()
                fixture.enableInspections(UnusedSymbolsInspection())
                TrustedProjects.setProjectTrusted(fixture.project, true)
                ModuleRootModificationUtil.addContentRoot(fixture.module, fixture.tempDirPath)

                val settings = ProjectSettings.getInstance(fixture.project)
                val state = settings.state
                state.explicitSlangdLocation = Path.of(executable).parent.toString()
                state.useLocalVcpkgSlangd = false
                settings.loadState(state)

                file = fixture.addFileToProject("material.slang", source)
                consumer = fixture.addFileToProject("consumer.slang", consumerSource)
                val editors = FileEditorManager.getInstance(fixture.project)
                editors.openFile(file.virtualFile, true)
                assertTrue(editors.isFileOpen(file.virtualFile))
            }

            fun requestSymbols() = runReadActionBlocking {
                val document = checkNotNull(PsiDocumentManager.getInstance(fixture.project).getDocument(file))
                DocumentSymbolRequests.get(file, document, document.modificationStamp, batch = false)
            }.thenApply { it?.nested }

            // The client can report Running before it has sent didOpen for the editor.
            val started = TimeSource.Monotonic.markNow()
            var symbols = requestSymbols().get(12, TimeUnit.SECONDS)
            while (symbols.isNullOrEmpty() && started.elapsedNow() < 10.seconds) {
                Thread.sleep(50)
                symbols = requestSymbols().get(12, TimeUnit.SECONDS)
            }

            val clients = LspClientManager.getInstance(fixture.project).getClients<SlangLspProvider>()
            assertEquals(
                listOf("Material", "evaluate", "importedOnly", "shade"),
                symbols?.map { it.name },
                "Native client states: ${clients.map { it.state }}",
            )
            assertEquals(listOf("roughness"), symbols?.first()?.children?.map { it.name })
            assertStructure(
                file,
                listOf(
                    "Material", "evaluate(Material material, float weight = 1.0)",
                    "importedOnly()", "shade(Material material)",
                ),
            )

            val editors = FileEditorManager.getInstance(fixture.project)
            val editor = runReadActionBlocking { checkNotNull(editors.selectedTextEditor) }
            val argumentOffset = source.lastIndexOf("evaluate(material,") + "evaluate(".length
            assertParameterInfo(
                file, editor, argumentOffset, "evaluate", "material", "The input surface.",
                nextArgument = source.indexOf("sin(1.0)"),
            )
            val builtinArgument = source.indexOf("sin(1.0)") + "sin(".length
            assertParameterInfo(file, editor, builtinArgument, "sin")
            val options = CodeInsightSettings.getInstance()
            val original = options.SHOW_FULL_SIGNATURES_IN_PARAMETER_INFO
            try {
                options.SHOW_FULL_SIGNATURES_IN_PARAMETER_INFO = true
                assertParameterInfo(file, editor, builtinArgument, "sin")
            } finally {
                options.SHOW_FULL_SIGNATURES_IN_PARAMETER_INFO = original
            }

            runReadActionBlocking {
                val requests = fixture.project.service<NativeSignatureRequests>()
                fun help(offset: Int) = checkNotNull(requests.inEditor(file.virtualFile, editor.document, offset, 2000))
                val builtin = help(builtinArgument)
                assertSame(builtin, help(builtinArgument))
                assertNotSame(builtin, help(argumentOffset))
                assertSame(builtin, help(builtinArgument))
                ServerSettings.invalidateAnalysis(fixture.project)
                assertNotSame(builtin, help(builtinArgument))
            }

            val client = checkNotNull(runningSlangClient(fixture.project))
            val active = checkNotNull(activeSlangServer(fixture.project))
            assertEquals(client.initializeResult?.serverInfo?.version, active.version)
            assertEquals(ExecutableLocator.Source.CONFIGURED, active.executable.source)
            assertEquals(Path.of(TestDependencies.slangd()).toRealPath(), Path.of(active.executable.path).toRealPath())
            val completionOffset = source.lastIndexOf("evaluate") + "eval".length
            val completion = client.sendRequestSync {
                it.textDocumentService.completion(
                    CompletionParams(client.getDocumentIdentifier(file.virtualFile), getLsp4jPosition(editor.document, completionOffset)),
                )
            }
            val completionItems = if (completion?.isLeft == true) completion.left else completion?.right?.items
            val item = checkNotNull(completionItems?.firstOrNull { it.label == "evaluate" })
            val resolved = checkNotNull(client.sendRequestSync { it.textDocumentService.resolveCompletionItem(item) })
            val lookup = LookupElementPresentation()
            CompletionPresentation().renderLookupElement(resolved, lookup)
            assertEquals("evaluate", lookup.itemText)
            assertEquals(resolved.labelDetails?.description ?: resolved.detail, lookup.typeText)
            assertEquals(resolved.labelDetails?.detail, lookup.tailText)
            val details = runReadActionBlocking { completionDocumentationHtml(fixture.project, resolved) }
            assertTrue(details?.contains("material") == true, details)
            assertTrue(details?.contains("float") == true, details)

            runInEdtAndWait {
                val cpp = fixture.addFileToProject("other.cpp", "int main() { return 0; }")
                assertFalse(client.descriptor.isSupportedFile(cpp.virtualFile))
            }
            assertEquals(SyntaxColors.FIELD, semanticColor("property"))
            val params = SemanticTokensParams(client.getDocumentIdentifier(file.virtualFile))
            val tokens = checkNotNull(client.sendRequestSync { it.textDocumentService.semanticTokensFull(params) })
            assertTrue(tokens.data.isNotEmpty())

            val typeHover = NativeHoverDocumentation.html(file, source.lastIndexOf("Material"))
            assertTrue(typeHover?.contains("Material") == true, typeHover)
            val callOffset = source.lastIndexOf("evaluate")
            val callHover = checkNotNull(NativeServerSupport.awaitResult {
                val page = NativeHoverDocumentation.page(file, callOffset) ?: return@awaitResult null
                page.takeIf { it === NativeHoverDocumentation.page(file, callOffset + 1) }
            })
            assertTrue("evaluate" in callHover.html, callHover.html)
            val builtin = checkNotNull(NativeHoverDocumentation.prepare(file, source.indexOf("sin(")))
            val initial = checkNotNull(builtin.preview)
            assertTrue("sin" in initial.html, initial.html)
            assertFalse("The angle in radians" in initial.html, initial.html)
            val builtinHover = checkNotNull(builtin.finish())
            assertTrue("The angle in radians" in builtinHover.html, builtinHover.html)
            assertEquals(
                "https://docs.shader-slang.org/en/latest/external/core-module-reference/global-decls/sin.html",
                builtinHover.externalUrl,
            )

            val call = runReadActionBlocking { checkNotNull(file.findElementAt(callOffset)) }
            val declarationOffset = source.indexOf("evaluate")
            val targets = SymbolDeclarationHandler().definitions(call, callOffset)
            assertEquals(listOf(declarationOffset), targets.map { it.textOffset })

            val declaration = runReadActionBlocking { file.findElementAt(declarationOffset) }
            val usages = mutableListOf<UsageInfo?>()
            assertTrue(UsageSearch.process(declaration, LocalSearchScope(file), Processor {
                usages.add(it)
                true
            }))
            assertEquals(listOf(callOffset), usages.map { it?.navigationOffset })

            val annotator = UnusedSymbolsAnnotator()
            val input = checkNotNull(runReadActionBlocking { annotator.collectForEditor(file) })
            val result = checkNotNull(annotator.doAnnotate(input))
            val unused = result.unused.map { it.name }
            assertTrue("shade" in unused, unused.toString())
            assertTrue("unusedLocal" in unused, unused.toString())
            assertTrue("evaluate" !in unused, unused.toString())
            assertTrue("importedOnly" !in unused, "A possible use in a closed file must suppress the warning")
            runReadActionBlocking {
                val annotations = AnnotationRecorder()
                annotator.apply(file, result, annotations.holder())
                val warning = annotations.single { it.startOffset == source.indexOf("unusedLocal") }
                assertEquals(HighlightSeverity.WEAK_WARNING, warning.severity)
            }

            val savedPlan = RenamePlan.collect(call, "evaluateSurface")
            assertEquals(3, savedPlan.usages().size, "Rename must find the reference in the unopened file")
            runInEdtAndWait {
                val editor = checkNotNull(FileEditorManager.getInstance(fixture.project).selectedTextEditor)
                editor.caretModel.moveToOffset(callOffset)
                val context = SimpleDataContext.builder()
                    .add(CommonDataKeys.PROJECT, fixture.project)
                    .add(CommonDataKeys.EDITOR, editor)
                    .add(CommonDataKeys.PSI_FILE, file)
                    .build()
                assertTrue(VerifiedRenameHandler().isAvailableOnDataContext(context))
            }

            val editedConsumer = "// Unsaved edit\n$consumerSource"
            runInEdtAndWait {
                val documents = PsiDocumentManager.getInstance(fixture.project)
                val document = checkNotNull(documents.getDocument(consumer))
                WriteCommandAction.runWriteCommandAction(fixture.project) {
                    document.replaceAllText(editedConsumer)
                }
                documents.commitDocument(document)
                assertTrue(FileDocumentManager.getInstance().isDocumentUnsaved(document))
            }

            val plan = RenamePlan.collect(call, "evaluateSurface")
            assertEquals(3, plan.usages().size)
            runInEdtAndWait {
                plan.apply()
                assertEquals(editedConsumer.replace("evaluate", "evaluateSurface"), consumer.text)
                assertFalse(FileEditorManager.getInstance(fixture.project).isFileOpen(consumer.virtualFile))
            }

            val draft = "\nvoid draft() { evaluateSurface(); }\n"
            var emptyArgument = -1
            runInEdtAndWait {
                val document = editor.document
                emptyArgument = document.textLength + draft.indexOf("evaluateSurface(") + "evaluateSurface(".length
                WriteCommandAction.runWriteCommandAction(fixture.project) {
                    document.insertString(document.textLength, draft)
                }
                PsiDocumentManager.getInstance(fixture.project).commitDocument(document)
            }
            assertTrue(requestSymbols().get(12, TimeUnit.SECONDS)?.any { it.name == "draft" } == true)
            assertParameterInfo(file, editor, emptyArgument, "evaluateSurface", "material", "The input surface.")

            runInEdtAndWait {
                WriteCommandAction.runWriteCommandAction(fixture.project) {
                    editor.document.insertString(emptyArgument, "mat")
                }
                PsiDocumentManager.getInstance(fixture.project).commitDocument(editor.document)
            }
            assertTrue(requestSymbols().get(12, TimeUnit.SECONDS)?.any { it.name == "draft" } == true)
            assertParameterInfo(file, editor, emptyArgument + 1, "evaluateSurface", "material", "The input surface.")

            runInEdtAndWait {
                val documents = PsiDocumentManager.getInstance(fixture.project)
                val document = checkNotNull(documents.getDocument(file))

                WriteCommandAction.runWriteCommandAction(fixture.project) {
                    document.replaceAllText("struct Updated { float value; };\n")
                }

                documents.commitDocument(document)
            }

            assertEquals(listOf("Updated"), requestSymbols().get(12, TimeUnit.SECONDS)?.map { it.name })
            assertStructure(file, listOf("Updated"))

            val unresolved = "void unresolvedCall() { unknown(1.0, par); }\n"
            var unresolvedOffset = -1
            runInEdtAndWait {
                val document = editor.document
                unresolvedOffset = document.textLength
                WriteCommandAction.runWriteCommandAction(fixture.project) { document.insertString(unresolvedOffset, unresolved) }
                PsiDocumentManager.getInstance(fixture.project).commitDocument(document)
            }
            assertTrue(requestSymbols().get(12, TimeUnit.SECONDS)?.any { it.name == "unresolvedCall" } == true)
            runReadActionBlocking {
                val requests = fixture.project.service<NativeSignatureRequests>()
                val argument = unresolvedOffset + unresolved.indexOf("par")
                val offset = argument + 1
                fun help(at: Int) = checkNotNull(requests.inEditor(file.virtualFile, editor.document, at, 2000))
                val empty = help(offset)
                assertTrue(empty.signatures.isNullOrEmpty())
                assertTrue(help(argument).signatures.isNullOrEmpty())
                assertSame(empty, help(offset))
                ServerSettings.invalidateAnalysis(fixture.project)
                assertNotSame(empty, help(offset))
            }
        } finally {
            try {
                NativeServerSupport.stop(fixture.project)
            } finally {
                runInEdtAndWait { fixture.tearDown() }
            }
        }
    }

    private fun assertStructure(file: PsiFile, declarations: List<String>) {
        runReadActionBlocking {
            val builder = LanguageStructureViewBuilder.getInstance().getStructureViewBuilder(file)
            check(builder is TreeBasedStructureViewBuilder) { "No Structure view for ${file.name}" }
            val model = builder.createStructureViewModel(null)
            try {
                val children = model.root.children
                assertEquals(declarations, children.map { it.presentation.presentableText })
                // The source outline shows methods; the server's document symbols also include fields.
                assertTrue(children.first().children.isEmpty())
            } finally {
                Disposer.dispose(model)
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun assertParameterInfo(
        file: PsiFile,
        editor: Editor,
        offset: Int,
        function: String,
        parameter: String? = null,
        description: String? = null,
        nextArgument: Int? = null,
    ) {
        var items = emptyArray<Any>()
        var hintShown = false
        var opening = -1
        val context = testContext<CreateParameterInfoContext> { _, method, args ->
            when (method.name) {
                "getFile" -> file
                "getProject" -> file.project
                "getEditor" -> editor
                "getOffset" -> offset
                "getParameterListStart" -> offset - 1
                "getItemsToShow" -> items
                "setItemsToShow" -> {
                    items = args!![0] as Array<Any>
                    null
                }
                "showHint" -> {
                    hintShown = true
                    opening = args!![1] as Int
                    null
                }
                else -> error("Unexpected parameter-info call: ${method.name}")
            }
        }

        runReadActionBlocking {
            val (handler, owner) = ShowParameterInfoHandler.getHandlers(file.project, file.language)
                .mapNotNull { candidate ->
                    val handler = candidate as ParameterInfoHandler<PsiElement, Any>
                    handler.findElementForParameterInfo(context)?.let { handler to it }
                }.single()
            handler.showParameterInfo(owner, context)
            assertTrue(hintShown)

            val documentation = mutableListOf<String>()
            val signatures = mutableListOf<Pair<String, String>>()
            var activeParameter = 0
            var descriptionRow = false
            val presentation = testContext<ParameterInfoUIContext> { _, method, args ->
                when (method.name) {
                    "getDefaultParameterColor" -> JBColor.WHITE
                    "setupUIComponentPresentation" -> {
                        val label = args!![0] as String
                        val start = args[1] as Int
                        val end = args[2] as Int
                        signatures.add(label to if (start >= 0) label.substring(start, end) else "")
                        label
                    }
                    "setUIComponentVisible" -> {
                        descriptionRow = args!![0] as Boolean
                        null
                    }
                    "setupRawUIComponentPresentation" -> {
                        val content = args!![0] as String
                        if (descriptionRow) {
                            documentation.add(content)
                            descriptionRow = false
                        } else {
                            val label = StringUtil.unescapeXmlEntities(StringUtil.removeHtmlTags(content))
                            val highlighted = content.substringAfter("<b>", "").substringBefore("</b>")
                            signatures.add(label to highlighted)
                        }
                        null
                    }
                    else -> error("Unexpected signature presentation call: ${method.name}")
                }
            }
            items.forEach { handler.updateUI(it, presentation) }
            val (label, highlighted) = signatures.first()
            val full = CodeInsightSettings.getInstance().SHOW_FULL_SIGNATURES_IN_PARAMETER_INFO
            assertEquals(full, label.contains(function), label)
            assertEquals(full, label.contains("->"), label)
            assertTrue(highlighted.isNotEmpty(), "No active parameter for $function: $label")
            if (function == "sin") {
                assertTrue(signatures.any { (text, _) -> text.contains("vector") }, signatures.toString())
                assertTrue(signatures.any { (text, _) -> text.contains("matrix") }, signatures.toString())
            }
            if (description != null) {
                assertTrue(highlighted.contains(checkNotNull(parameter)), highlighted)
                assertTrue(highlighted.contains("<span style="), highlighted)
                val docs = documentation.single()
                assertTrue(docs.contains("<b>$parameter</b>"), docs)
                assertTrue(docs.contains(description), docs)
                assertFalse(docs.contains("font-family:"), docs)
            }
            if (nextArgument != null) {
                val item = items.first() as CallParameterInfo.Item
                val rendered = item.state.presentation.signatures.first()
                val update = testContext<UpdateParameterInfoContext> { _, method, args ->
                    when (method.name) {
                        "getFile" -> file
                        "getProject" -> file.project
                        "getEditor" -> editor
                        "getOffset" -> nextArgument
                        "getParameterListStart" -> opening
                        "getObjectsToView" -> items
                        "setHighlightedParameter" -> null
                        "setCurrentParameter" -> {
                            activeParameter = args!![0] as Int
                            null
                        }
                        else -> error("Unexpected parameter update call: ${method.name}")
                    }
                }
                val updatedOwner = checkNotNull(handler.findElementForUpdatingParameterInfo(update))
                val updated = item.state.presentation.signatures.first()
                assertSame(rendered.coloredParameters, updated.coloredParameters)
                assertSame(rendered.parameters, updated.parameters)
                handler.updateParameterInfo(updatedOwner, update)
                signatures.clear()
                documentation.clear()
                items.forEach { handler.updateUI(it, presentation) }
                assertEquals(1, activeParameter)
                assertTrue(signatures.first().second.contains("weight"), signatures.toString())
                val docs = documentation.single()
                assertTrue(docs.contains("<b>weight</b>"), docs)
                assertTrue(docs.contains("Scales the roughness."), docs)
            }
        }
    }

    private inline fun <reified T> testContext(handler: InvocationHandler): T {
        val type = T::class.java
        return type.cast(Proxy.newProxyInstance(type.classLoader, arrayOf(type), handler))
    }
}
