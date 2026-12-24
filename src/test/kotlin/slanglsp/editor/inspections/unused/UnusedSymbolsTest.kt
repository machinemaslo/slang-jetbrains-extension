package slanglsp.editor.inspections.unused

import com.intellij.analysis.AnalysisScope
import com.intellij.codeInspection.BatchQuickFix
import com.intellij.codeInspection.InspectionManager
import com.intellij.codeInspection.ex.GlobalInspectionContextEx
import com.intellij.modcommand.ModCommandExecutor
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.CustomizedDataContext
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.actionSystem.UiDataProvider
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.command.undo.UndoManager
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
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
import com.intellij.openapi.util.text.HtmlChunk
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import com.intellij.psi.util.PsiModificationTracker
import com.intellij.testFramework.IndexingTestUtil
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.runInEdtAndWait
import com.intellij.ui.SimpleColoredComponent
import com.intellij.ui.UiInterceptors
import com.intellij.usages.UsageGroup
import com.intellij.usages.UsageView
import com.intellij.usages.UsageViewManager
import com.intellij.util.ui.UIUtil
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import javax.swing.JLabel
import javax.swing.JTree
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.TreePath
import org.junit.jupiter.api.Assertions
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import slanglsp.TestDependencies
import slanglsp.analysis.DocumentSymbolRequests
import slanglsp.editor.AnnotationRecorder
import slanglsp.editor.NativeServerSupport
import slanglsp.editor.inspections.DeclarationFacts
import slanglsp.editor.inspections.naming.InconsistentNamingInspection
import slanglsp.editor.navigation.UsageCandidates
import slanglsp.editor.navigation.UsageSearch
import slanglsp.replaceAllText
import slanglsp.server.nativeclient.LiveSourceRevisions
import slanglsp.settings.project.ProjectSettings

internal class UnusedSymbolsTest {
    @Test
    @Timeout(60)
    fun analyzesAnUnchangedBufferAfterAQueuedProjectChange(@TempDir outsideProject: Path) {
        val fixture = NativeServerSupport.isolatedFixture("QueuedUnusedAnalysis")
        val annotator = UnusedSymbolsAnnotator()
        lateinit var file: PsiFile
        runInEdtAndWait { fixture.setUp() }
        try {
            runInEdtAndWait {
                fixture.enableInspections(UnusedSymbolsInspection())
                NativeServerSupport.configure(fixture, TestDependencies.slangd())
                file = fixture.addFileToProject("first.slang", "float unusedValue;")
                fixture.configureFromExistingVirtualFile(file.virtualFile)
                FileEditorManager.getInstance(fixture.project).openFile(file.virtualFile, true)
            }
            NativeServerSupport.awaitLiveSymbols(file)
            val queued = runReadActionBlocking { checkNotNull(annotator.collectForEditor(file)) }
            runInEdtAndWait {
                fixture.addFileToProject("other.slang", "float unrelated;")
            }
            Assertions.assertFalse(runReadActionBlocking { queued.source.isCurrent() }, "The queued input must outlive a project revision")
            Assertions.assertEquals(queued.stamp, queued.document.modificationStamp)
            val result = checkNotNull(annotator.doAnnotate(queued))
            Assertions.assertEquals(listOf("unusedValue"), result.unused.map { it.name })

            val revisions = fixture.project.service<LiveSourceRevisions>()
            val before = runReadActionBlocking { revisions.documentSymbolsRevision(file.virtualFile, queued.document) }
            val workspace = revisions.workspaceRevision()
            val outside = Files.writeString(outsideProject.resolve("unrelated.txt"), "not a shader input")
            runInEdtAndWait { checkNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(outside)) }
            IndexingTestUtil.waitUntilIndexesAreReady(fixture.project)
            val after = runReadActionBlocking { revisions.documentSymbolsRevision(file.virtualFile, queued.document) }
            Assertions.assertNotEquals(workspace, revisions.workspaceRevision())
            Assertions.assertEquals(before, after)
            Assertions.assertSame(result, annotator.doAnnotate(queued))

            runInEdtAndWait {
                WriteCommandAction.runWriteCommandAction(fixture.project) {
                    queued.document.replaceAllText("float changed;")
                }
                PsiDocumentManager.getInstance(fixture.project).commitDocument(queued.document)
            }
            Assertions.assertNull(annotator.doAnnotate(queued), "An edited buffer needs a new inspection pass")
        } finally {
            try {
                NativeServerSupport.stop(fixture.project)
            } finally {
                runInEdtAndWait { fixture.tearDown() }
            }
        }
    }

    @Test
    @Timeout(60)
    fun removesBothSelectedDeclarationsAfterTheFirstEditShiftsTheSecond() {
        val fixture = NativeServerSupport.isolatedFixture("UnusedRemovalBatch")
        val inspection = UnusedSymbolsInspection()
        lateinit var file: PsiFile
        runInEdtAndWait { fixture.setUp() }
        try {
            runInEdtAndWait {
                fixture.enableInspections(inspection)
                NativeServerSupport.configure(fixture, TestDependencies.slangd())
                file = fixture.addFileToProject("remove.slang", "float firstUnused;\nfloat secondUnused;\n")
                fixture.configureFromExistingVirtualFile(file.virtualFile)
                FileEditorManager.getInstance(fixture.project).openFile(file.virtualFile, true)
            }
            NativeServerSupport.awaitLiveSymbols(file)
            val project = fixture.project
            val manager = InspectionManager.getInstance(project)
            val reports = inspection.checkFile(file, manager.createNewGlobalContext(), manager)
            val problems = runReadActionBlocking {
                reports.filter { it.fixes?.any { fix -> fix is BatchQuickFix } == true }.sortedBy { it.psiElement.textOffset }
            }
            Assertions.assertEquals(2, problems.size)

            runInEdtAndWait {
                val fix = problems.first().fixes!!.filterIsInstance<BatchQuickFix>().single()
                var refreshed = false
                fix.applyFix(project, problems.toTypedArray(), mutableListOf()) { refreshed = true }
                val group = NotificationGroupManager.getInstance().getNotificationGroup("Batch quick fix")
                val message = HtmlChunk.text(ModCommandExecutor.Result.SUCCESS.message).toString()
                val success = group.createNotification(message, NotificationType.WARNING)
                success.notify(project)
                Assertions.assertTrue(success.isExpired)
                PlatformTestUtil.waitWithEventsDispatching("Both unused declarations removed", { refreshed }, 30)
                Assertions.assertTrue(fixture.editor.document.text.isBlank())
                val unrelated = group.createNotification(message, NotificationType.WARNING)
                try {
                    unrelated.notify(project)
                    Assertions.assertFalse(unrelated.isExpired)
                } finally {
                    unrelated.expire()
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
    @Timeout(60)
    fun resolvesOnlyAppliedRowsWhenAnotherRemovalIsNoLongerSafe() {
        val fixture = NativeServerSupport.isolatedFixture("PartialUnusedRemoval")
        val inspection = UnusedSymbolsInspection()
        lateinit var file: PsiFile
        runInEdtAndWait { fixture.setUp() }
        try {
            runInEdtAndWait {
                fixture.enableInspections(inspection)
                NativeServerSupport.configure(fixture, TestDependencies.slangd())
                file = fixture.addFileToProject("remove.slang", "float firstUnused;\nfloat secondUnused;\nfloat thirdUnused;\n")
                fixture.configureFromExistingVirtualFile(file.virtualFile)
                FileEditorManager.getInstance(fixture.project).openFile(file.virtualFile, true)
            }
            NativeServerSupport.awaitLiveSymbols(file)
            val project = fixture.project
            val manager = InspectionManager.getInstance(project)
            val context = manager.createNewGlobalContext() as GlobalInspectionContextEx
            runReadActionBlocking {
                context.currentScope = AnalysisScope(file)
                context.initializeTools(mutableListOf(), mutableListOf(), mutableListOf())
            }
            val problems = inspection.checkFile(file, context, manager).sortedBy { it.descriptionTemplate }
            Assertions.assertEquals(3, problems.size)
            val removed = problems.first()
            val retained = problems.drop(1)
            val presentation = runReadActionBlocking {
                val wrapper = context.tools.getValue(inspection.shortName).getEnabledTool(file)!!
                context.getPresentation(wrapper).also {
                    it.addProblemElement(checkNotNull(context.refManager.getReference(file)), *problems.toTypedArray())
                }
            }

            runInEdtAndWait {
                val document = fixture.editor.document
                WriteCommandAction.runWriteCommandAction(project) {
                    document.insertString(document.textLength, "float readRemaining() { return secondUnused + thirdUnused; }\n")
                }
                PsiDocumentManager.getInstance(project).commitDocument(document)

                val fix = removed.fixes!!.filterIsInstance<BatchQuickFix>().single()
                fix.applyFix(project, problems.toTypedArray(), mutableListOf()) {
                    error("The refresh callback would resolve the unapplied row")
                }
                PlatformTestUtil.waitWithEventsDispatching(
                    "Applied removal marked as resolved", { presentation.isProblemResolved(removed) }, 30,
                )
                Assertions.assertFalse(document.text.contains("firstUnused"))
                Assertions.assertTrue(document.text.contains("float secondUnused;"))
                Assertions.assertTrue(document.text.contains("float thirdUnused;"))
                Assertions.assertTrue(retained.none(presentation::isProblemResolved))

                val views = UsageViewManager.getInstance(project)
                PlatformTestUtil.waitWithEventsDispatching(
                    "Unapplied removal opens the native summary", { views.selectedUsageView != null }, 30,
                )
                val summary = checkNotNull(views.selectedUsageView)
                Assertions.assertEquals("Unresolved Slang Symbols", summary.presentation.tabText)
                Assertions.assertEquals(2, summary.usagesCount)
                Assertions.assertEquals(
                    setOf(document.text.indexOf("secondUnused"), document.text.indexOf("thirdUnused")),
                    summary.usages.map { it.navigationOffset }.toSet(),
                )
                Assertions.assertTrue(summary.usages.all { it.canNavigate() && it.canNavigateToSource() })
                val tree = checkNotNull(UIUtil.findComponentOfType(summary.component, JTree::class.java))
                val model = tree.model
                val root = model.root
                PlatformTestUtil.waitWithEventsDispatching(
                    "The native tree has one file group",
                    { model.getChildCount(root) == 1 && model.getChildCount(model.getChild(root, 0)) == 2 },
                    30,
                )
                val group = model.getChild(root, 0) as DefaultMutableTreeNode
                Assertions.assertEquals("remove.slang", (group.userObject as UsageGroup).presentableGroupText)
                val reason = "The fix could not be verified and applied."
                tree.expandPath(TreePath(group.path))
                val labels = List(group.childCount) { index ->
                    val node = group.getChildAt(index) as DefaultMutableTreeNode
                    val rowIndex = tree.getRowForPath(TreePath(node.path))
                    val rendered = tree.cellRenderer.getTreeCellRendererComponent(
                        tree, node, false, false, true, rowIndex, false,
                    ) as SimpleColoredComponent
                    rendered.getCharSequence(false).toString()
                }
                Assertions.assertTrue(labels.any { "secondUnused" in it }, labels.toString())
                Assertions.assertTrue(labels.any { "thirdUnused" in it }, labels.toString())
                Assertions.assertTrue(labels.none { reason in it }, labels.toString())
                Assertions.assertTrue(UIUtil.findComponentsOfType(summary.component, JLabel::class.java).any {
                    it.text == "Fixed: 1. Left unchanged: 2. $reason"
                })

                val row = group.getChildAt(0) as DefaultMutableTreeNode
                tree.selectionPath = TreePath(row.path)
                val panel = summary.component as UiDataProvider
                val previewData = CustomizedDataContext.withSnapshot(DataContext.EMPTY_CONTEXT) { sink ->
                    sink.uiDataSnapshot(panel)
                }
                val previewInfo = UsageView.USAGE_INFO_LIST_KEY.getData(previewData)?.singleOrNull()
                Assertions.assertEquals(file.virtualFile, previewInfo?.virtualFile, "The native preview needs the source UsageInfo")
                summary.close()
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
    @Timeout(60)
    fun verifiesManyNamesInAnUnopenedFileAndInvalidatesCachedResultsOnBufferEdits() {
        val fixture = NativeServerSupport.isolatedFixture("UnusedVerification")
        val names = (0..11).map { "checkedValue$it" }
        lateinit var library: PsiFile
        lateinit var consumer: PsiFile
        runInEdtAndWait { fixture.setUp() }
        try {
            runInEdtAndWait {
                fixture.enableInspections(UnusedSymbolsInspection())
                NativeServerSupport.configure(fixture, TestDependencies.slangd()) {
                    library = fixture.addFileToProject(
                        "library.slang", "module library;\n" + names.joinToString("\n") { "public float $it;" },
                    )
                    consumer = fixture.addFileToProject(
                        "consumer.slang",
                        "import library;\nfloat evaluate() { return ${names.take(9).joinToString(" + ")}; }\n",
                    )
                    fixture.tempDirPath
                }
                FileDocumentManager.getInstance().saveAllDocuments()
                fixture.configureFromExistingVirtualFile(library.virtualFile)
                FileEditorManager.getInstance(fixture.project).openFile(library.virtualFile, true)
                Assertions.assertFalse(FileEditorManager.getInstance(fixture.project).isFileOpen(consumer.virtualFile))
            }
            NativeServerSupport.awaitLiveSymbols(library)
            val annotator = UnusedSymbolsAnnotator()
            fun analyze(batch: Boolean = false): UnusedSymbolsAnnotator.Result {
                val input = runReadActionBlocking {
                    checkNotNull(if (batch) annotator.collectInformation(library) else annotator.collectForEditor(library))
                }
                return ProgressManager.getInstance().runProcess<UnusedSymbolsAnnotator.Result>({
                    checkNotNull(annotator.doAnnotate(input))
                }, EmptyProgressIndicator())
            }

            val initial = analyze()
            val initialUnused = names.drop(9).toSet()
            Assertions.assertEquals(initialUnused, initial.unused.map { it.name }.toSet())
            Assertions.assertSame(initial, analyze(), "Live analysis should reuse the result for this revision")
            repeat(2) {
                Assertions.assertEquals(initialUnused, analyze(batch = true).unused.map { it.name }.toSet())
            }
            val oldInput = runReadActionBlocking { checkNotNull(annotator.collectForEditor(library)) }
            runInEdtAndWait {
                val project = fixture.project
                val documents = PsiDocumentManager.getInstance(project)
                val document = checkNotNull(documents.getDocument(consumer))
                WriteCommandAction.runWriteCommandAction(project) {
                    val tracker = PsiModificationTracker.getInstance(project)
                    val psiStamp = tracker.modificationCount
                    val oldUse = document.text.indexOf(names[8])
                    document.replaceString(oldUse, oldUse + names[8].length, names[9])
                    Assertions.assertFalse(documents.isCommitted(document))
                    Assertions.assertEquals(psiStamp, tracker.modificationCount)
                    Assertions.assertFalse(initial.source.isCurrent(), "An uncommitted edit can change the target of a use")
                }
                documents.commitDocument(document)
            }
            Assertions.assertNull(annotator.doAnnotate(oldInput), "Stale input should complete without canceling the inspection queue")
            val updatedUnused = names.drop(10).toSet() + names[8]
            Assertions.assertEquals(updatedUnused, analyze().unused.map { it.name }.toSet())
            Assertions.assertEquals(updatedUnused, analyze(batch = true).unused.map { it.name }.toSet())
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
            val facts = DeclarationFacts.get(input, checkNotNull(symbols))
            val localInput = runReadActionBlocking { checkNotNull(annotator.collectForEditor(file)) }
            Assertions.assertSame(facts, DeclarationFacts.get(localInput, symbols))

            val batch = runReadActionBlocking { checkNotNull(annotator.collectInformation(file)) }
            val start = CyclicBarrier(2)
            val analyses = List(2) {
                CompletableFuture.supplyAsync {
                    start.await(5, TimeUnit.SECONDS)
                    ProgressManager.getInstance().runProcess(
                        Computable { UnusedSymbolsAnnotator().doAnnotate(batch) },
                        EmptyProgressIndicator(),
                    )
                }
            }
            val (firstBatch, secondBatch) = analyses.map { it.get(15, TimeUnit.SECONDS) }
            Assertions.assertNull(checkNotNull(firstBatch).failure)
            Assertions.assertSame(firstBatch, secondBatch)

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

                val cache = fixture.project.service<OpenUnusedAnalyses>()
                val editors = FileEditorManager.getInstance(fixture.project)
                val virtualFile = file.virtualFile
                val previous = checkNotNull(cache.slot(virtualFile))
                editors.closeFile(virtualFile)
                Assertions.assertNull(cache.slot(virtualFile))
                editors.openFile(virtualFile, true)
                Assertions.assertNotSame(previous, checkNotNull(cache.slot(virtualFile)))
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
                        public struct PageGridGPU { public uint pad0; public uint pad1; }
                        struct OtherGrid { uint pad0; uint pad1; }
                        uint readPad(OtherGrid grid) { return grid.pad0; }
                        struct FragmentOutputs {
                            float4 albedo : SV_Target0;
                            float4 emission /* attachment */ : SV_Target1;
                        }
                        [shader("fragment")]
                        FragmentOutputs draw() { return FragmentOutputs(float4(1), float4(2)); }
                        struct Ordinary { float4 emission; }
                        struct UsedType { float field; }
                        float unusedGlobal;
                        public float unusedPublicGlobal;
                        public float usedOnlyInBuffer;
                        public float alsoUsedOnlyInBuffer;
                        public float mentionedOnlyInComment;
                        extern float external;
                        public float unusedPublicFunction() { return 0; }
                        public struct ImportedType { float field; }
                        float unusedFunction() {
                            float unusedLocal;
                            float usedLocal = 1;
                            float sameName = 1;
                            return usedLocal + sameName;
                        }
                        UsedType usedFunction() { UsedType value; float sameName; return value; }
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
                val consumer = fixture.addFileToProject(
                    "consumer.slang",
                    """
                        import unused;
                        struct Camera { uint pad0; uint pad1; }
                        ImportedType imported;
                        
                        """
                        .trimIndent())
                settings.additionalIncludePaths = mutableListOf(file[0]!!.virtualFile.parent.path)
                ProjectSettings.getInstance(fixture.project).loadState(settings)
                NativeServerSupport.enable(fixture.project)
                FileDocumentManager.getInstance().saveAllDocuments()
                val documents = PsiDocumentManager.getInstance(fixture.project)
                val document = checkNotNull(documents.getDocument(consumer))
                WriteCommandAction.runWriteCommandAction(fixture.project) {
                    document.insertString(
                        document.textLength,
                        "\nfloat bufferUse() { return usedOnlyInBuffer + alsoUsedOnlyInBuffer; }\n// mentionedOnlyInComment\n",
                    )
                    documents.commitDocument(document)
                }
                Assertions.assertTrue(FileDocumentManager.getInstance().isDocumentUnsaved(document))
                Assertions.assertFalse(FileEditorManager.getInstance(fixture.project).isFileOpen(consumer.virtualFile))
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
                        Assertions.assertFalse("albedo" in names)
                        Assertions.assertEquals(
                            listOf(input.text.lastIndexOf("emission")),
                            result.unused.filter { it.name == "emission" }.map { it.range.startOffset },
                        )
                        val unusedPads = result.unused.filter { it.name == "pad0" || it.name == "pad1" }
                        Assertions.assertEquals(
                            setOf(input.text.indexOf("pad0"), input.text.indexOf("pad1"), input.text.lastIndexOf("pad1")),
                            unusedPads.mapTo(hashSetOf()) { it.range.startOffset },
                        )
                        val occurrences = UsageCandidates.find(input.text, "sameName")
                        Assertions.assertEquals(3, occurrences.size)
                        val declarations = listOf(occurrences.first(), occurrences.last())
                        val separate = declarations.filter { offset ->
                            UsageSearch.isUnused(runReadActionBlocking { input.file.findElementAt(offset) }, null, batch = true)
                        }
                        Assertions.assertFalse(occurrences.first() in separate)
                        Assertions.assertEquals(
                            separate,
                            result.unused.filter { it.name == "sameName" }.map { it.range.startOffset },
                            "Grouped checks must handle same-spelling declarations like independent checks",
                        )
                        Assertions.assertTrue(
                            names.containsAll(
                                mutableListOf<String?>(
                                    "PrimaryHitGpu",
                                    "unusedGlobal",
                                    "unusedFunction",
                                    "unusedLocal",
                                    "unusedPublicGlobal",
                                    "mentionedOnlyInComment",
                                    "unusedPublicFunction",
                                    "unusedCounter",
                                    "unusedEntryCounter")),
                            names.toString())
                        for (name in
                            mutableListOf<String?>(
                                "UsedType",
                                "ImportedType",
                                "usedOnlyInBuffer",
                                "alsoUsedOnlyInBuffer",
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
