package slanglsp.editor.inspections.unused

import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.command.undo.UndoManager
import com.intellij.openapi.editor.colors.CodeInsightColors
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.openapi.ui.TestDialog
import com.intellij.openapi.ui.TestDialogManager
import com.intellij.openapi.util.Computable
import com.intellij.openapi.util.Disposer
import com.intellij.psi.PsiFile
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.runInEdtAndWait
import com.intellij.ui.UiInterceptors
import java.nio.file.Path
import org.junit.jupiter.api.Assertions
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import slanglsp.TestDependencies
import slanglsp.analysis.DocumentSymbolRequests
import slanglsp.editor.AnnotationRecorder
import slanglsp.editor.NativeServerSupport
import slanglsp.editor.inspections.naming.InconsistentNamingInspection
import slanglsp.settings.project.ProjectSettings

internal class UnusedSymbolsTest {
    @Test
    @Timeout(90)
    fun updatesUnopenedModuleFilesTransitivelyAndUndoesAllEditsTogether() {
        val fixture = NativeServerSupport.isolatedFixture("MultiFileUnusedInput")
        runInEdtAndWait { fixture.setUp() }
        try {
            val primary = """
                module parameters;
                __include functions;
                int next() { return 5; }
                void unsafeCaller() { unsafe(next()); }
            """.trimIndent()
            val functions = """
                implementing parameters;
                __include "deep_calls.slang";
                void unsafe(int ignored) {}
            """.trimIndent()
            val deep = """
                implementing "parameters";
                void deepCaller() { unsafe(4); }
            """.trimIndent()
            lateinit var declaration: PsiFile
            lateinit var root: PsiFile
            lateinit var nested: PsiFile
            runInEdtAndWait {
                fixture.enableInspections(UnusedSymbolsInspection())
                NativeServerSupport.configure(fixture, TestDependencies.slangd()) {
                    root = fixture.addFileToProject("parameters.slang", primary)
                    declaration = fixture.addFileToProject("functions.slang", functions)
                    nested = fixture.addFileToProject("deep_calls.slang", deep)
                    root.virtualFile.parent.path
                }
                fixture.configureFromExistingVirtualFile(declaration.virtualFile)
                FileEditorManager.getInstance(fixture.project).openFile(declaration.virtualFile, true)
            }
            NativeServerSupport.awaitLiveSymbols(declaration)
            val annotator = UnusedSymbolsAnnotator()
            val input = runReadActionBlocking { checkNotNull(annotator.collectForEditor(declaration)) }
            val result = ProgressManager.getInstance().runProcess(
                Computable { annotator.doAnnotate(input) }, EmptyProgressIndicator(),
            )
            runInEdtAndWait {
                val holder = AnnotationRecorder()
                annotator.apply(declaration, checkNotNull(result), holder.holder())
                val fileDocuments = FileDocumentManager.getInstance()
                val rootDocument = checkNotNull(fileDocuments.getDocument(root.virtualFile))
                val nestedDocument = checkNotNull(fileDocuments.getDocument(nested.virtualFile))
                val editors = FileEditorManager.getInstance(fixture.project)
                Assertions.assertFalse(editors.isFileOpen(root.virtualFile))
                Assertions.assertFalse(editors.isFileOpen(nested.virtualFile))

                val unsafe = holder.single { it.message == "Parameter 'ignored' is never used" }
                val disposable = Disposer.newDisposable()
                try {
                    var conflicts: List<String>? = null
                    UiInterceptors.registerPossible(
                        disposable,
                        object : UiInterceptors.UiInterceptor<ParameterConflictsDialog>(ParameterConflictsDialog::class.java) {
                            override fun doIntercept(dialog: ParameterConflictsDialog) {
                                Assertions.assertEquals("Change Signature", dialog.title)
                                Assertions.assertTrue(dialog.isOKActionEnabled)
                                Assertions.assertEquals(functions, fixture.editor.document.text)
                                Assertions.assertEquals(primary, rootDocument.text)
                                Assertions.assertEquals(deep, nestedDocument.text)
                                conflicts = dialog.conflictDescriptions
                                dialog.doOKAction()
                            }
                        },
                    )
                    unsafe.quickFixes.single().quickFix.invoke(fixture.project, fixture.editor, declaration)
                    PlatformTestUtil.waitWithEventsDispatching("cross-file side-effect conflict", { conflicts != null }, 30)
                    Assertions.assertEquals(listOf("Expression may have side effects"), conflicts)
                } finally {
                    Disposer.dispose(disposable)
                }

                PlatformTestUtil.waitWithEventsDispatching("multi-file signature change", {
                    fixture.editor.document.text == functions.replace("unsafe(int ignored)", "unsafe()") &&
                        rootDocument.text == primary.replace("unsafe(next())", "unsafe()") &&
                        nestedDocument.text == deep.replace("unsafe(4)", "unsafe()")
                }, 30)
                val previous = TestDialogManager.setTestDialog(TestDialog.OK)
                try {
                    UndoManager.getInstance(fixture.project).undo(editors.getSelectedEditor(declaration.virtualFile))
                } finally {
                    TestDialogManager.setTestDialog(previous)
                }
                Assertions.assertEquals(functions, fixture.editor.document.text)
                Assertions.assertEquals(primary, rootDocument.text)
                Assertions.assertEquals(deep, nestedDocument.text)
                Assertions.assertFalse(editors.isFileOpen(root.virtualFile))
                Assertions.assertFalse(editors.isFileOpen(nested.virtualFile))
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
    @Timeout(90)
    fun removesUnusedInputAndItsVerifiedArgumentsInOneUndoableEdit() {
        val fixture = NativeServerSupport.isolatedFixture("UnusedInput")
        runInEdtAndWait { fixture.setUp() }
        try {
            val code = """
                module parameters;
                func helper(used : int, unused : int) -> int { return used; }
                int caller() { return helper(1, 2) + helper(3, 4); }
                int next() { return 1; }
                void sideEffect(int ignored) {}
                void otherCaller() { sideEffect(next()); }
            """.trimIndent()
            lateinit var file: PsiFile
            runInEdtAndWait {
                fixture.enableInspections(UnusedSymbolsInspection())
                NativeServerSupport.configure(fixture, TestDependencies.slangd()) {
                    file = fixture.addFileToProject("parameters.slang", code)
                    file.virtualFile.parent.path
                }
                fixture.configureFromExistingVirtualFile(file.virtualFile)
                FileEditorManager.getInstance(fixture.project).openFile(file.virtualFile, true)
            }
            NativeServerSupport.awaitLiveSymbols(file)
            val annotator = UnusedSymbolsAnnotator()
            val input = runReadActionBlocking { checkNotNull(annotator.collectForEditor(file)) }
            val result = ProgressManager.getInstance().runProcess(
                Computable { annotator.doAnnotate(input) },
                EmptyProgressIndicator(),
            )
            val symbols = runReadActionBlocking {
                DocumentSymbolRequests.get(file, input.document, input.stamp, batch = false)
            }.get()
            Assertions.assertTrue(result?.unused?.any { it.kind == "parameter" } == true) { "$result; $symbols" }
            runInEdtAndWait {
                val holder = AnnotationRecorder()
                annotator.apply(file, checkNotNull(result), holder.holder())
                val unsafe = holder.single { it.message == "Parameter 'ignored' is never used" }
                val dialogRegistration = Disposer.newDisposable()
                try {
                    var conflicts: List<String>? = null
                    UiInterceptors.registerPossible(
                        dialogRegistration,
                        object : UiInterceptors.UiInterceptor<ParameterConflictsDialog>(ParameterConflictsDialog::class.java) {
                            override fun doIntercept(dialog: ParameterConflictsDialog) {
                                conflicts = dialog.conflictDescriptions
                                dialog.doCancelAction()
                            }
                        },
                    )
                    unsafe.quickFixes.single().quickFix.invoke(fixture.project, fixture.editor, file)
                    PlatformTestUtil.waitWithEventsDispatching("side-effect conflict", { conflicts != null }, 30)
                    Assertions.assertEquals(listOf("Expression may have side effects"), conflicts)
                    Assertions.assertEquals(code, fixture.editor.document.text)
                } finally {
                    Disposer.dispose(dialogRegistration)
                }
                val warning = holder.single { it.message == "Parameter 'unused' is never used" }
                val fix = warning.quickFixes.single().quickFix
                Assertions.assertEquals("Remove unused parameter", fix.text)
                fix.invoke(fixture.project, fixture.editor, file)
                val expected = code.replace(", unused : int", "").replace("helper(1, 2)", "helper(1)")
                    .replace("helper(3, 4)", "helper(3)")
                PlatformTestUtil.waitWithEventsDispatching(
                    "signature and calls are updated",
                    { fixture.editor.document.text == expected },
                    30,
                )
                UndoManager.getInstance(fixture.project)
                    .undo(FileEditorManager.getInstance(fixture.project).getSelectedEditor(file.virtualFile))
                Assertions.assertEquals(code, fixture.editor.document.text)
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
    @Timeout(90)
    @Throws(Exception::class)
    fun findsUnusedDeclarationsUsingNativeServer() {
        val executable = TestDependencies.slangd()
        val fixture = NativeServerSupport.isolatedFixture("UnusedSymbols")
        runInEdtAndWait { fixture.setUp() }

        try {
            val file = arrayOfNulls<PsiFile>(1)
            runInEdtAndWait {
                fixture.enableInspections(UnusedSymbolsInspection(), InconsistentNamingInspection())
                ModuleRootModificationUtil.addContentRoot(fixture.module, fixture.tempDirPath)
                val settings = ProjectSettings.getInstance(fixture.project).getState()
                settings.explicitSlangdLocation = Path.of(executable).parent.toString()
                settings.useLocalVcpkgSlangd = false
                file[0] =
                    fixture.addFileToProject(
                        "unused.slang",
                        """
                        public struct PrimaryHitGpu { public uint flags; }
                        struct UsedType { float field; }
                        float unusedGlobal;
                        public float unusedPublicGlobal;
                        extern float external;
                        public float unusedPublicFunction() { return 0; }
                        public struct ImportedType { float field; }
                        float unusedFunction() { float unusedLocal; float usedLocal = 1; return usedLocal; }
                        UsedType usedFunction() { UsedType value; return value; }
                        [shader("compute")]
                        [numthreads(1,1,1)]
                        void main() { usedFunction(); }
                        void accum(uint32_t* src, uint32_t src_count, uint32_t* dst)
                        {
                            uint32_t total = 0;
                            uint32_t unusedCounter;
                            for (uint32_t i = 0; i < src_count; i++)
                                total += src[i];
                            *dst = total;
                        }
                        [shader("compute")]
                        void pointerMain(uniform uint32_t* src, uniform uint32_t src_count, uniform uint32_t* dst)
                        {
                            uint32_t total = 0;
                            uint32_t unusedEntryCounter;
                            for (uint32_t i = 0; i < src_count; i++)
                                total += src[i];
                            *dst = total;
                        }
                        
                        """
                            .trimIndent())
                fixture.addFileToProject(
                    "consumer.slang",
                    """
                        import unused;
                        ImportedType imported;
                        
                        """
                        .trimIndent())
                settings.additionalIncludePaths = mutableListOf(file[0]!!.virtualFile.parent.path)
                ProjectSettings.getInstance(fixture.project).loadState(settings)
                NativeServerSupport.enable(fixture.project)
                FileDocumentManager.getInstance().saveAllDocuments()
            }

            val annotator = UnusedSymbolsAnnotator()
            val input = runReadActionBlocking { annotator.collectInformation(file[0]!!) }
            Assertions.assertNotNull(input)

            ProgressManager.getInstance()
                .runProcess(
                    {
                        val result = annotator.doAnnotate(checkNotNull(input))
                        Assertions.assertNotNull(result)
                        Assertions.assertNull(result!!.failure, "Batch analysis must work before the file is opened")
                        val names = result.unused.map(UnusedSymbolsAnnotator.Candidate::name)
                        Assertions.assertTrue(
                            names.containsAll(
                                mutableListOf<String?>(
                                    "PrimaryHitGpu",
                                    "unusedGlobal",
                                    "unusedFunction",
                                    "unusedLocal",
                                    "unusedPublicGlobal",
                                    "unusedPublicFunction",
                                    "unusedCounter",
                                    "unusedEntryCounter")),
                            names.toString())
                        for (name in
                            mutableListOf<String?>(
                                "UsedType",
                                "ImportedType",
                                "usedFunction",
                                "usedLocal",
                                "external",
                                "main",
                                "value",
                                "total",
                                "i",
                                "pointerMain")) {
                            Assertions.assertFalse(names.contains(name), "$name in $names")
                        }
                    },
                    EmptyProgressIndicator())

            runInEdtAndWait {
                fixture.configureFromExistingVirtualFile(file[0]!!.virtualFile)
                FileEditorManager.getInstance(fixture.project).openFile(file[0]!!.virtualFile, true)
            }
            NativeServerSupport.awaitLiveSymbols(file[0]!!)
            runInEdtAndWait {
                val offset = checkNotNull(input).text.indexOf("PrimaryHitGpu")
                val struct =
                    fixture.doHighlighting().first { highlight ->
                        highlight.startOffset == offset && highlight.description?.contains("PrimaryHitGpu") == true
                    }
                Assertions.assertEquals(CodeInsightColors.NOT_USED_ELEMENT_ATTRIBUTES, struct.forcedTextAttributesKey)
            }
            val removalInput = runReadActionBlocking { annotator.collectForEditor(file[0]!!) }
            val removal = arrayOfNulls<UnusedSymbolsAnnotator.Result>(1)
            ProgressManager.getInstance()
                .runProcess({ removal[0] = annotator.doAnnotate(checkNotNull(removalInput)) }, EmptyProgressIndicator())
            Assertions.assertNotNull(removal[0])
            runInEdtAndWait {
                val holder = AnnotationRecorder()
                annotator.apply(file[0]!!, removal[0], holder.holder())
                val offset = removalInput!!.text.indexOf("unusedFunction")
                val warning = holder.first { it.startOffset == offset }
                Assertions.assertEquals("Function 'unusedFunction' is never used", warning.message)
                val fix = warning.quickFixes.first().quickFix
                Assertions.assertEquals("Remove unused function", fix.text)
                Assertions.assertEquals("Remove Unused Declaration", fix.familyName)
                Assertions.assertTrue(fix.isAvailable(fixture.project, fixture.editor, file[0]))
                fix.invoke(fixture.project, fixture.editor, file[0])
                PlatformTestUtil.waitWithEventsDispatching(
                    "Remove unused function", { !fixture.editor.document.text.contains("float unusedFunction()") }, 30)
                Assertions.assertFalse(fixture.editor.document.text.contains("float unusedLocal;"))
                Assertions.assertTrue(fixture.editor.document.text.contains("UsedType usedFunction()"))
                UndoManager.getInstance(fixture.project)
                    .undo(FileEditorManager.getInstance(fixture.project).getSelectedEditor(file[0]!!.virtualFile))
                Assertions.assertEquals(removalInput.text, fixture.editor.document.text)
                Assertions.assertFalse(
                    fix.isAvailable(fixture.project, fixture.editor, file[0]),
                    "A stale removal fix must not mutate a changed document")
            }
        } finally {
            try {
                NativeServerSupport.stop(fixture.project)
            } finally {
                runInEdtAndWait { fixture.tearDown() }
            }
        }
    }
}
