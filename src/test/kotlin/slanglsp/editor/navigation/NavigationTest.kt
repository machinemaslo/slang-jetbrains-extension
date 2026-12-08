package slanglsp.editor.navigation

import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.ActionUiKind
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.IdeActions
import com.intellij.openapi.actionSystem.ex.ActionUtil
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.event.CaretEvent
import com.intellij.openapi.editor.event.CaretListener
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.ex.IdeDocumentHistory
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.LocalSearchScope
import com.intellij.testFramework.runInEdtAndWait
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.usageView.UsageInfo
import com.intellij.util.Processor
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import slanglsp.TestDependencies
import slanglsp.editor.NativeServerSupport
import slanglsp.editor.documentation.BuiltinHoverDocumentation
import slanglsp.editor.documentation.NativeHoverDocumentation
import slanglsp.editor.navigation.UsageSearch.process
import slanglsp.server.BuiltinFiles
import slanglsp.server.BuiltinFiles.BuiltinFile
import slanglsp.server.nativeclient.runningSlangClient
import slanglsp.settings.project.ProjectSettings

internal class NavigationTest {
    @Test
    @Timeout(90)
    fun moduleReferencesNavigateToThePrimaryFile() {
        val fixture = NativeServerSupport.isolatedFixture("ModuleNavigation")
        runInEdtAndWait { fixture.setUp() }

        try {
            lateinit var primary: PsiFile
            lateinit var sources: List<PsiFile>
            runInEdtAndWait {
                NativeServerSupport.configure(fixture, TestDependencies.slangd()) {
                    primary = fixture.addFileToProject(
                        "materials.slang",
                        "module materials;\n__include surface;\n__include lighting;\n",
                    )
                    sources = listOf(
                        fixture.addFileToProject("surface.slang", "implementing materials;\nfloat gloss = 0;\n"),
                        fixture.addFileToProject("lighting.slang", "implementing /* primary */ \"materials\";\nfloat shine = 0;\n"),
                        fixture.addFileToProject("main.slang", "import materials;\nfloat other = 0;\n"),
                    )
                    primary.virtualFile.parent.path
                }
            }

            val editors = FileEditorManager.getInstance(fixture.project)
            for (file in sources) {
                runInEdtAndWait { editors.openFile(file.virtualFile, true) }
                NativeServerSupport.awaitLiveSymbols(file)

                runInEdtAndWait {
                    val editor = checkNotNull(editors.selectedTextEditor)
                    val offset = editor.document.text.indexOf("materials") + 1
                    editor.caretModel.moveToOffset(offset)
                    val source = checkNotNull(file.findElementAt(offset))
                    val targets = SymbolDeclarationHandler().getGotoDeclarationTargets(source, offset, editor)
                    Assertions.assertTrue(targets?.singleOrNull() is DeferredNavigationTarget, file.name)

                    invokeGotoDeclaration(editor, file)
                    PlatformTestUtil.waitWithEventsDispatching(
                        "Go to Declaration from ${file.name} opens the primary module",
                        { editors.selectedFiles.firstOrNull() == primary.virtualFile },
                        10,
                    )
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
    @EnabledOnOs(OS.LINUX, OS.MAC)
    @Timeout(60)
    fun reusesBindingsForOtherCallsAndRechecksExternalIncludePrecedence(@TempDir temp: Path) {
        val fixture = NativeServerSupport.isolatedFixture("CompilerBindingCache")
        val preferred = Files.createDirectory(temp.resolve("preferred"))
        val defaults = Files.createDirectory(temp.resolve("defaults"))
        val header = Files.writeString(defaults.resolve("argument.h"), "#define ARGUMENT 1\n")
        val source = """
            #include <argument.h>
            int convert_value(int n) { return n; }
            float convert_value(float n) { return n; }
            float first() { return convert_value(ARGUMENT); }
            float second() { return convert_value(ARGUMENT); }
        """.trimIndent()
        lateinit var file: PsiFile
        runInEdtAndWait { fixture.setUp() }

        try {
            runInEdtAndWait {
                NativeServerSupport.configure(fixture, TestDependencies.slangd()) {
                    file = fixture.addFileToProject("consumer.slang", source)
                    fixture.tempDirPath
                }
                val settings = ProjectSettings.getInstance(fixture.project)
                val includes = mutableListOf<String?>(preferred.toString(), defaults.toString())
                settings.loadState(settings.state.copy(additionalIncludePaths = includes))
            }

            val name = "convert_value"
            val virtualFile = file.virtualFile
            val document = runReadActionBlocking { checkNotNull(PsiDocumentManager.getInstance(fixture.project).getDocument(file)) }
            val text = document.immutableCharSequence
            val first = source.indexOf("convert_value(ARGUMENT)")
            val second = source.lastIndexOf("convert_value(ARGUMENT)")
            val integer = CompilerBindingProbe.Site(virtualFile, source.indexOf(name))
            val floating = CompilerBindingProbe.Site(virtualFile, source.indexOf("float convert_value") + "float ".length)
            val cache = fixture.project.service<CompilerBindingCache>()
            val key = CompilerBindingCache.Key(virtualFile, name)
            fun resolve(offset: Int) =
                CompilerBindingProbe.resolveUse(fixture.project, CompilerBindingProbe.Site(virtualFile, offset), text, name)

            Assertions.assertEquals(integer, resolve(first))
            Assertions.assertEquals(integer, cache.find(key, second, text), "One compile confirms both call sites")

            Files.writeString(header, "#define ARGUMENT 2.5\n")
            Assertions.assertNull(cache.find(key, second, text))
            Assertions.assertEquals(floating, resolve(second))
            Assertions.assertEquals(floating, cache.find(key, first, text))

            Files.writeString(preferred.resolve("argument.h"), "#define ARGUMENT 3\n")
            Assertions.assertNull(cache.find(key, first, text))
            Assertions.assertEquals(integer, resolve(first))
            Assertions.assertEquals(integer, cache.find(key, second, text))

            runInEdtAndWait {
                WriteCommandAction.runWriteCommandAction(fixture.project) {
                    document.insertString(document.textLength, "\n// Unsaved change")
                }
            }
            Assertions.assertNull(cache.find(key, first, text), "Live edits must invalidate the cache before PSI commits")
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
    fun goesToCompilerConfirmedDeclarationsFromConstructorAndIfLetBodies() {
        val fixture = NativeServerSupport.isolatedFixture("CompilerDeclarationNavigation")
        val functions = "public int convert_value(int n) { return n; }\npublic float convert_value(float n) { return n; }\n"
        val constructor = """
            import converters;
            struct Result {
                int count;
                __init(int n) { count = convert_value(n); }
            }
        """.trimIndent()
        val conditional = """
            interface IRecord { int identity(); }
            struct Record : IRecord {
                int identity() { return 1; }
                int read_value(int n) { return n; }
            }
            int read(IRecord value, int index) {
                if (let record = value as Record) {
                    return record.read_value(index);
                }
                return 0;
            }
        """.trimIndent()
        lateinit var converters: PsiFile
        lateinit var consumer: PsiFile
        lateinit var record: PsiFile
        runInEdtAndWait { fixture.setUp() }

        try {
            runInEdtAndWait {
                NativeServerSupport.configure(fixture, TestDependencies.slangd()) {
                    converters = fixture.addFileToProject("converters.slang", functions)
                    consumer = fixture.addFileToProject("consumer.slang", constructor)
                    record = fixture.addFileToProject("record.slang", conditional)
                    fixture.tempDirPath
                }
            }

            val editors = FileEditorManager.getInstance(fixture.project)
            fun assertNavigation(from: PsiFile, callOffset: Int, to: PsiFile, declarationOffset: Int) {
                runInEdtAndWait { editors.openFile(from.virtualFile, true) }
                NativeServerSupport.awaitLiveSymbols(from)
                runInEdtAndWait {
                    val editor = checkNotNull(editors.selectedTextEditor)
                    editor.caretModel.moveToOffset(callOffset)
                    invokeGotoDeclaration(editor, from)
                    PlatformTestUtil.waitWithEventsDispatching(
                        "Go to Declaration reaches the compiler-confirmed identifier",
                        {
                            editors.selectedFiles.firstOrNull() == to.virtualFile &&
                                editors.selectedTextEditor?.caretModel?.offset == declarationOffset
                        },
                        10,
                    )
                }
            }

            assertNavigation(consumer, constructor.indexOf("convert_value") + 3, converters, functions.indexOf("convert_value"))
            assertNavigation(record, conditional.lastIndexOf("read_value") + 3, record, conditional.indexOf("read_value"))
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
    fun builtinNavigationAndIndexedUsagesIncludeUnsavedEditsButExcludeShadowedNames() {
        val executable = TestDependencies.slangd()
        val fixture = NativeServerSupport.isolatedFixture("SlangNavigationTest")
        runInEdtAndWait { fixture.setUp() }

        try {
            val code =
                """
                    public float sharedValue = 1;
                    float shadow() { float sharedValue = 2; return sharedValue; }
                    float useGlobal() { return sharedValue + sin(1.0); }
                    StructuredBuffer<float> values;
                    RWStructuredBuffer<float> writableValues;
                    
                    """
                    .trimIndent()
            val files = arrayOfNulls<PsiFile>(2)
            runInEdtAndWait {
                NativeServerSupport.configure(fixture, executable) {
                    val main = fixture.addFileToProject("main.slang", code)
                    files[0] = main
                    files[1] = fixture.addFileToProject("edited.slang", "import main;\nfloat edited() { return 0; }\n")

                    for (i in 0..24) {
                        fixture.addFileToProject("unrelated$i.slang", "// sharedValue\nfloat other = 0;\n")
                    }
                    main.virtualFile.parent.path
                }
                FileDocumentManager.getInstance().saveAllDocuments()
                val document = PsiDocumentManager.getInstance(fixture.project).getDocument(files[1]!!)
                Assertions.assertNotNull(document)
                WriteCommandAction.runWriteCommandAction(fixture.project) {
                    val zero = document!!.text.indexOf("0;")
                    document.replaceString(zero, zero + 1, "sharedValue")
                    PsiDocumentManager.getInstance(fixture.project).commitDocument(document)
                }
            }
            lateinit var editor: Editor
            runInEdtAndWait {
                val editors = FileEditorManager.getInstance(fixture.project)
                editors.openFile(files[0]!!.virtualFile, true)
                PlatformTestUtil.waitWithEventsDispatching("slangd starts", { runningSlangClient(fixture.project) != null }, 15)
                editor = checkNotNull(editors.selectedTextEditor)
            }
            val source = checkNotNull(files[0])
            fun hoverAt(symbol: String): String? =
                NativeServerSupport.awaitResult { NativeHoverDocumentation.html(source, code.indexOf(symbol)) }

            val firstHover = hoverAt("sharedValue")
            Assertions.assertNotNull(firstHover, "Documentation must be available before any navigation request")
            Assertions.assertTrue(firstHover!!.contains("sharedValue"), firstHover)
            val scope = GlobalSearchScope.projectScope(fixture.project)
            val candidates = IndexedSourceFiles.withWord(fixture.project, scope, "sharedValue")
            Assertions.assertEquals(2, candidates.size, "Comment-only files must not become search candidates")
            Assertions.assertTrue(candidates.contains(files[1]!!.virtualFile), "Unsaved occurrence must be included")
            val declaration = runReadActionBlocking { files[0]!!.findElementAt(code.indexOf("sharedValue")) }
            val usages = ArrayList<UsageInfo?>()
            ProgressManager.getInstance()
                .runProcess(
                    {
                        Assertions.assertTrue(
                            process(
                                declaration,
                                scope,
                                Processor { usage: UsageInfo? ->
                                    usages.add(usage)
                                    true
                                }))
                    },
                    EmptyProgressIndicator())
            Assertions.assertEquals(2, usages.size, "Only the global use and the unsaved imported use should match")
            Assertions.assertTrue(usages.any { it?.file === files[1] })
            Assertions.assertTrue(
                usages.any { usage ->
                    usage != null &&
                        usage.file === files[0] &&
                        usage.navigationOffset == code.lastIndexOf("sharedValue")
                })
            val localOffset = code.lastIndexOf("sharedValue")
            val localScope = runReadActionBlocking {
                LocalSearchScope(checkNotNull(files[0]!!.findElementAt(localOffset)))
            }
            val localUsages = mutableListOf<Int>()
            ProgressManager.getInstance().runProcess({
                Assertions.assertTrue(process(declaration, localScope) { usage ->
                    localUsages.add(checkNotNull(usage).navigationOffset)
                })
            }, EmptyProgressIndicator())
            Assertions.assertEquals(listOf(localOffset), localUsages)

            val localDeclaration = code.indexOf("sharedValue = 2")
            val localUsage = code.indexOf("return sharedValue") + "return ".length
            val globalUsage = code.lastIndexOf("sharedValue")
            val doc = runReadActionBlocking { checkNotNull(PsiDocumentManager.getInstance(fixture.project).getDocument(source)) }
            val offsets = List(19) { if (it % 2 == 0) localUsage else globalUsage }

            // Both the live client and the verification server must deliver more than one
            // window in source order and stop delivering as soon as the consumer says so.
            ProgressManager.getInstance().runProcess({
                for (verify in listOf(false, true)) {
                    val received = mutableListOf<Int>()
                    Assertions.assertTrue(UsageSearch.processDefinitions(source, doc, offsets, verify, check = {}) { offset, locations ->
                        val target = locations.single().range.start
                        val expected = if (offset == localUsage) localDeclaration else code.indexOf("sharedValue")
                        Assertions.assertEquals(expected, doc.getLineStartOffset(target.line) + target.character)
                        received.add(offset)
                        true
                    })
                    Assertions.assertEquals(offsets, received)
                    received.clear()
                    Assertions.assertFalse(UsageSearch.processDefinitions(source, doc, offsets, verify, check = {}) { offset, _ ->
                        received.add(offset)
                        false
                    })
                    Assertions.assertEquals(offsets.take(1), received)
                }
            }, EmptyProgressIndicator())

            val edited = checkNotNull(files[1])
            val documents = PsiDocumentManager.getInstance(fixture.project)
            val editedDoc = runReadActionBlocking { checkNotNull(documents.getDocument(edited)) }
            val unsavedName = "onlyUnsaved"
            runInEdtAndWait {
                WriteCommandAction.runWriteCommandAction(fixture.project) {
                    doc.insertString(doc.textLength, "\npublic float $unsavedName = 3;\n")
                    editedDoc.insertString(editedDoc.textLength, "\nfloat twice() { return $unsavedName + $unsavedName; }\n")
                    documents.commitDocument(doc)
                    documents.commitDocument(editedDoc)
                }
            }
            val visited = mutableListOf<VirtualFile>()
            Assertions.assertTrue(
                IndexedSourceFiles.processWordCandidates(
                    fixture.project, setOf(unsavedName), source.virtualFile, IndexedSourceFiles.WordPostings(), visited::add,
                ),
            )
            Assertions.assertEquals(listOf(edited.virtualFile), visited)
            // After an early stop, a different file gets a fresh window that sees unsaved imported code.
            ProgressManager.getInstance().runProcess({
                val editedText = editedDoc.immutableCharSequence
                val editedOffsets = listOf(editedText.indexOf(unsavedName), editedText.lastIndexOf(unsavedName))
                val declarationOffset = doc.immutableCharSequence.indexOf(unsavedName)
                val completed = UsageSearch.processDefinitions(edited, editedDoc, editedOffsets, verify = true, check = {}) { _, locations ->
                    val location = locations.single()
                    Assertions.assertEquals(source.virtualFile.toNioPath().toUri(), URI.create(location.uri))
                    val target = location.range.start
                    Assertions.assertEquals(declarationOffset, doc.getLineStartOffset(target.line) + target.character)
                    true
                }
                Assertions.assertTrue(completed)
            }, EmptyProgressIndicator())

            // A local with one reference should navigate directly, without a usage chooser.
            val navigated = CountDownLatch(1)
            val caretListener: CaretListener =
                object : CaretListener {
                    override fun caretPositionChanged(event: CaretEvent) {
                        if (editor.caretModel.offset == localUsage) {
                            Assertions.assertFalse(
                                JBPopupFactory.getInstance().isPopupActive,
                                "Single-usage navigation must not open a chooser")
                            navigated.countDown()
                        }
                    }
                }

            runInEdtAndWait {
                editor.caretModel.moveToOffset(localDeclaration)
                editor.caretModel.addCaretListener(caretListener)
                invokeGotoDeclaration(editor, files[0]!!)
            }

            try {
                Assertions.assertTrue(navigated.await(10, TimeUnit.SECONDS), "Single usage should be opened directly")
            } finally {
                runInEdtAndWait { editor.caretModel.removeCaretListener(caretListener) }
            }

            val builtin = runReadActionBlocking {
                val source = files[0]!!.findElementAt(code.indexOf("sin("))
                Assertions.assertNotNull(source)
                SymbolDeclarationHandler().definitions(source!!, code.indexOf("sin("))
            }
            Assertions.assertTrue(builtin.isNotEmpty(), "sin must navigate into the standard library")
            val file = builtin[0].containingFile.virtualFile
            Assertions.assertInstanceOf<BuiltinFile?>(BuiltinFile::class.java, file)
            Assertions.assertFalse(file!!.isWritable)
            val connectsBuiltinFile = checkNotNull(runningSlangClient(fixture.project)).descriptor.isSupportedFile(file)
            Assertions.assertFalse(connectsBuiltinFile)
            val service = fixture.project.getService(BuiltinFiles::class.java)
            Assertions.assertSame(file, service.resolve((file as BuiltinFile).uri().toString()))
            Assertions.assertTrue(
                runReadActionBlocking {
                    builtin[0].text.contains("sin")
                })

            // Quick Documentation still uses LSP after declaration navigation is deferred.
            val bufferDocs = hoverAt("StructuredBuffer")
            Assertions.assertNotNull(bufferDocs)
            Assertions.assertTrue(bufferDocs!!.contains("read-only structured buffer"), bufferDocs)
            Assertions.assertTrue(bufferDocs.contains("The element type of the buffer"), bufferDocs)
            val writableBufferDocs = hoverAt("RWStructuredBuffer")
            Assertions.assertNotNull(writableBufferDocs)
            Assertions.assertTrue(writableBufferDocs!!.contains("mutable structured buffer"), writableBufferDocs)
            fun hasSection(heading: String): Boolean =
                Regex("""class="section"[^>]*><p>${Regex.escape(heading)}:</p>""").containsMatchIn(writableBufferDocs)

            Assertions.assertTrue(hasSection("Params"), writableBufferDocs)
            Assertions.assertTrue(writableBufferDocs.contains("<b>T</b> — The element type"), writableBufferDocs)
            Assertions.assertTrue(writableBufferDocs.contains("<b>L</b> — The memory layout"), writableBufferDocs)
            Assertions.assertTrue(hasSection("Remarks"), writableBufferDocs)
            Assertions.assertTrue(hasSection("See also"), writableBufferDocs)
            Assertions.assertFalse(writableBufferDocs.contains("@category"), writableBufferDocs)
            Assertions.assertFalse(writableBufferDocs.substringBefore("<div class=\"bottom\">").contains("font-family:"), writableBufferDocs)
            val sineDocs = hoverAt("sin(")
            Assertions.assertNotNull(sineDocs)
            Assertions.assertTrue(sineDocs!!.contains("The angle in radians"), sineDocs)

            runReadActionBlocking {
                val offset = code.indexOf("sin(")
                val source = checkNotNull(files[0]!!.findElementAt(offset))
                val targets = SymbolDeclarationHandler().getGotoDeclarationTargets(source, offset, editor)
                val link = Assertions.assertInstanceOf(DeferredNavigationTarget::class.java, targets?.singleOrNull())
                Assertions.assertTrue(link.canNavigate())
                Assertions.assertEquals("sin", link.text, "The Ctrl-hover target must expose only the local token")
            }

            val documented =
                "```\nstruct StructuredBuffer<T>\n```\n\nServer-provided explanation.\n\nDefined in core(21016)\n"
            Assertions.assertEquals(documented, BuiltinHoverDocumentation.enrich(fixture.project, documented))

            runInEdtAndWait {
                editor.caretModel.moveToOffset(code.indexOf("sin("))
                val history = IdeDocumentHistory.getInstance(fixture.project)
                history.clearHistory()
                invokeGotoDeclaration(editor, files[0]!!)
                val editors = FileEditorManager.getInstance(fixture.project)
                PlatformTestUtil.waitWithEventsDispatching(
                    "Go to Declaration opens the resolved builtin rather than the link placeholder",
                    { editors.selectedFiles.contains(file) },
                    10,
                )
                Assertions.assertEquals(builtin[0].textOffset, editors.selectedTextEditor?.caretModel?.offset)
                Assertions.assertTrue(history.isBackAvailable, "Deferred navigation must preserve the IDE's Back action")
                history.back()
                Assertions.assertEquals(files[0]!!.virtualFile, editors.selectedFiles.firstOrNull())
                Assertions.assertEquals(code.indexOf("sin("), editors.selectedTextEditor?.caretModel?.offset)
            }
        } finally {
            try {
                NativeServerSupport.stop(fixture.project)
            } finally {
                runInEdtAndWait { fixture.tearDown() }
            }
        }
    }

    private fun invokeGotoDeclaration(editor: Editor, file: PsiFile) {
        val action = ActionManager.getInstance().getAction(IdeActions.ACTION_GOTO_DECLARATION)
        val context = SimpleDataContext.builder()
            .add(CommonDataKeys.PROJECT, file.project)
            .add(CommonDataKeys.EDITOR, editor)
            .add(CommonDataKeys.PSI_FILE, file)
            .build()
        val event = AnActionEvent.createEvent(action, context, null, ActionPlaces.UNKNOWN, ActionUiKind.NONE, null)
        Assertions.assertFalse(ActionUtil.performAction(action, event).isIgnored, "Go to Declaration must execute")
    }
}
