package slanglsp.server.nativeclient

import com.intellij.codeInsight.CodeInsightSettings
import com.intellij.codeInsight.daemon.impl.DaemonCodeAnalyzerEx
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
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.impl.DocumentMarkupModel
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.util.text.StringUtil
import com.intellij.platform.lsp.api.LspClientManager
import com.intellij.platform.lsp.api.getClients
import com.intellij.platform.lsp.api.stopClients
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
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import org.eclipse.lsp4j.CompletionParams
import org.eclipse.lsp4j.SemanticTokensParams
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.Isolated
import slanglsp.TestDependencies
import slanglsp.analysis.DocumentSymbolRequests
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
import slanglsp.replaceAllText
import slanglsp.settings.project.ProjectSettings

@Isolated
internal class SlangNativeLspTest {
    @Test
    fun keepsUnchangedWarningsWhenAnotherFileOpensAndClearsGenuineResults() {
        val fixture = NativeServerSupport.isolatedFixture("SlangDiagnosticContinuity")
        val source = """
            #ifndef HIDE_WARNING
            #warning "first shader warning"
            #endif
            float first() { return 1.0; }
        """.trimIndent()
        lateinit var file: PsiFile
        lateinit var other: PsiFile
        lateinit var document: Document
        runInEdtAndWait { fixture.setUp() }
        try {
            runInEdtAndWait {
                NativeServerSupport.configure(fixture, TestDependencies.slangd())
                file = fixture.addFileToProject("first.slang", source)
                other = fixture.addFileToProject("second.slang", "#warning \"second shader warning\"\nfloat second() { return 2.0; }")
                FileEditorManager.getInstance(fixture.project).openFile(file.virtualFile, true)
                fixture.configureFromExistingVirtualFile(file.virtualFile)
                document = fixture.editor.document
            }
            NativeServerSupport.awaitLiveSymbols(file)

            runInEdtAndWait {
                fun hasWarning(document: Document, message: String): Boolean =
                    !DaemonCodeAnalyzerEx.processHighlights(document, fixture.project, null, 0, document.textLength) {
                        it.description?.contains(message) != true
                    }

                PlatformTestUtil.waitWithEventsDispatching(
                    "the first warning is shown",
                    { fixture.doHighlighting().any { it.description?.contains("first shader warning") == true } },
                    10,
                )
                val editor = FileEditorManager.getInstance(fixture.project)
                editor.openFile(other.virtualFile, true)
                val otherDocument = checkNotNull(PsiDocumentManager.getInstance(fixture.project).getDocument(other))
                PlatformTestUtil.waitWithEventsDispatching(
                    "the server has published diagnostics for the newly opened file",
                    { hasWarning(otherDocument, "second shader warning") },
                    10,
                )
                assertTrue(hasWarning(document, "first shader warning"), "Opening another file must not erase the first warning")

                val stamp = document.modificationStamp
                val settings = ProjectSettings.getInstance(fixture.project)
                settings.setState(settings.state.copy(predefinedMacros = mutableListOf("HIDE_WARNING=1")))
                ServerSettings.notifySettingsChanged(fixture.project)
                PlatformTestUtil.waitWithEventsDispatching(
                    "a fresh analysis clears the first warning even though the document is unchanged",
                    { !hasWarning(document, "first shader warning") },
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
                val colors = semanticMarks().map { highlight ->
                    TextRange(highlight.startOffset, highlight.endOffset) to highlight.textAttributesKey
                }.toMap()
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
            assertStructure(file, listOf("Material", "evaluate", "importedOnly", "shade"), "roughness")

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
            val callHover = NativeHoverDocumentation.html(file, callOffset)
            assertTrue(callHover?.contains("evaluate") == true, callHover)
            val builtinHover = checkNotNull(NativeHoverDocumentation.page(file, source.indexOf("sin(")))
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
                    editor.document.insertString(emptyArgument, "m")
                }
                PsiDocumentManager.getInstance(fixture.project).commitDocument(editor.document)
            }
            assertTrue(requestSymbols().get(12, TimeUnit.SECONDS)?.any { it.name == "draft" } == true)
            assertParameterInfo(file, editor, emptyArgument, "evaluateSurface", "material", "The input surface.")

            runInEdtAndWait {
                val documents = PsiDocumentManager.getInstance(fixture.project)
                val document = checkNotNull(documents.getDocument(file))

                WriteCommandAction.runWriteCommandAction(fixture.project) {
                    document.replaceAllText("struct Updated { float value; };\n")
                }

                documents.commitDocument(document)
            }

            assertEquals(listOf("Updated"), requestSymbols().get(12, TimeUnit.SECONDS)?.map { it.name })
            assertStructure(file, listOf("Updated"), "value")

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
            runInEdtAndWait {
                LspClientManager.getInstance(fixture.project).stopClients<SlangLspProvider>()
                fixture.tearDown()
            }
        }
    }

    private fun assertStructure(file: PsiFile, declarations: List<String>, member: String) {
        runReadActionBlocking {
            val builder = LanguageStructureViewBuilder.getInstance().getStructureViewBuilder(file)
            check(builder is TreeBasedStructureViewBuilder) { "No Structure view for ${file.name}" }
            val model = builder.createStructureViewModel(null)
            try {
                val children = model.root.children
                assertEquals(declarations, children.map { it.presentation.presentableText })
                assertEquals(listOf(member), children.first().children.map { it.presentation.presentableText })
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
