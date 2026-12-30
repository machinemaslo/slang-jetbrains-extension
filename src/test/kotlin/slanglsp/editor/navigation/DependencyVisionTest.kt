package slanglsp.editor.navigation

import com.intellij.codeInsight.codeVision.ui.model.ClickableTextCodeVisionEntry
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import com.intellij.psi.SmartPointerManager
import com.intellij.testFramework.DumbModeTestUtils
import com.intellij.testFramework.IndexingTestUtil
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.runInEdtAndWait
import com.intellij.usages.UsageViewManager
import com.intellij.util.indexing.FileBasedIndex
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import slanglsp.SlangBundle.message
import slanglsp.editor.NativeServerSupport
import slanglsp.editor.navigation.shaders.shaderIndex
import slanglsp.language.dependencies.ShaderDependencies
import slanglsp.language.filePresentation
import slanglsp.replaceAllText

@Tag("platform")
internal class DependencyVisionTest {
    @Test
    fun playgroundHeaderNavigatesToTheIncludeAndReachesMainTransitively() {
        val fixture = NativeServerSupport.isolatedFixture("PlaygroundDependencies")
        runInEdtAndWait { fixture.setUp() }
        try {
            val names = listOf("main.slang", "lighting.slang", "lighting-options.slangh")
            val files = names.associateWith { Files.readString(Path.of("dev/playground", it)) }
            val sources = mutableMapOf<String, PsiFile>()
            runInEdtAndWait {
                NativeServerSupport.disable(fixture.project)
                ModuleRootModificationUtil.addContentRoot(fixture.module, fixture.tempDirPath)
                for ((name, text) in files) {
                    sources[name] = fixture.addFileToProject(name, text)
                }
            }
            IndexingTestUtil.waitUntilIndexesAreReady(fixture.project)
            val header = sources.getValue("lighting-options.slangh")
            val manager = FileEditorManager.getInstance(fixture.project)
            lateinit var editor: Editor
            runInEdtAndWait {
                manager.openFile(header.virtualFile, true)
                editor = checkNotNull(manager.selectedTextEditor)
            }
            runReadActionBlocking {
                val direct = ShaderDependencies.directImporters(header).single()
                assertEquals("lighting.slang", direct.file.name)
                assertEquals(files.getValue("lighting.slang").indexOf(header.name), direct.offset)
                assertEquals(header.name.length, direct.length)
                val affected = ShaderDependencies.affectedFiles(header)
                assertEquals(setOf("lighting.slang", "main.slang"), affected.map { it.name }.toSet())
                val main = sources.getValue("main.slang")
                val entries = filePresentation(main).entryPoints
                assertEquals(listOf("main", "previewFragment"), entries.map { it.name })
                val postings = FileBasedIndex.getInstance().getFileData(shaderIndex, main.virtualFile, fixture.project)
                assertEquals(entries.map { it.offset }, postings.getValue(main.name).map { it.offset })
                assertEquals("previewFragment", postings.getValue("fragment").single().name)
                assertEquals("main", postings.getValue("compute").single().name)
            }
            val hint = runReadActionBlocking { DependencyVision().computeForEditor(editor, header).single().second }
            assertEquals("1 Dependent File", hint.longPresentation)
            runInEdtAndWait { (hint as ClickableTextCodeVisionEntry).onClick(editor) }
            val expected = files.getValue("lighting.slang").indexOf(header.name)
            val destination = NativeServerSupport.awaitResult {
                var position: Int? = null
                runInEdtAndWait {
                    val selected = manager.selectedTextEditor
                    if (selected?.virtualFile == sources.getValue("lighting.slang").virtualFile) {
                        position = selected.caretModel.offset
                    }
                }
                position
            }
            assertEquals(expected, destination)
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }

    @Test
    fun showsDirectFilesAndRefreshesUsageOffsetsAfterEdits() {
        val fixture = NativeServerSupport.isolatedFixture("DependencyVision")
        runInEdtAndWait { fixture.setUp() }
        val project = fixture.project
        val documents = PsiDocumentManager.getInstance(project)
        val factory = EditorFactory.getInstance()
        var created: Editor? = null
        try {
            lateinit var source: PsiFile
            lateinit var other: PsiFile
            val first = "module effects;\nimport common;"
            val second = "import common;"
            runInEdtAndWait {
                NativeServerSupport.disable(project)
                ModuleRootModificationUtil.addContentRoot(fixture.module, fixture.tempDirPath)
                source = fixture.addFileToProject("common.slang", "// shared code\nmodule common;\n")
                fixture.addFileToProject("effects.slang", first)
                other = fixture.addFileToProject("lighting.slang", second)
                fixture.addFileToProject("indirect.slang", "import effects;")
                created = factory.createEditor(checkNotNull(documents.getDocument(source)), project)
            }
            IndexingTestUtil.waitUntilIndexesAreReady(project)
            val editor = checkNotNull(created)
            val vision = DependencyVision()
            DumbModeTestUtils.runInDumbModeSynchronously(project) {
                runReadActionBlocking {
                    assertTrue(vision.computeForEditor(editor, source).isEmpty())
                    assertTrue(ShaderDependencies.affectedFiles(source).isEmpty())
                }
            }
            val pointer = runReadActionBlocking {
                val (range, entry) = vision.computeForEditor(editor, source).single()
                assertEquals("module", range.substring(source.text))
                assertEquals(message("vision.dependents", 2), entry.longPresentation)
                SmartPointerManager.createPointer(source)
            }
            val searcher = dependentUsages(pointer)
            fun hits() = buildList {
                searcher.generate {
                    val row = it as UsagePositionPresentation
                    add(runReadActionBlocking { row.file?.name to row.navigationOffset })
                }
            }.toMap()
            val expected = mapOf("effects.slang" to first.indexOf("common"), "lighting.slang" to second.indexOf("common"))
            assertEquals(expected, hits())
            val hint = runReadActionBlocking { vision.computeForEditor(editor, source).single().second }
            runInEdtAndWait {
                val views = UsageViewManager.getInstance(project)
                (hint as ClickableTextCodeVisionEntry).onClick(editor)
                PlatformTestUtil.waitWithEventsDispatching(
                    "Direct dependents appear in Find", { views.selectedUsageView?.isSearchInProgress == false }, 10,
                )
                val view = checkNotNull(views.selectedUsageView)
                try {
                    assertEquals(message("dependencies.results", source.name), view.presentation.tabText)
                    assertEquals(expected, view.usages.associate {
                        val row = it as UsagePositionPresentation
                        row.file?.name to row.navigationOffset
                    })
                } finally {
                    view.close()
                }
            }

            fun edit(text: String) {
                runInEdtAndWait {
                    val document = checkNotNull(documents.getDocument(other))
                    WriteCommandAction.runWriteCommandAction(project) { document.replaceAllText(text) }
                    assertEquals(expected - "lighting.slang", hits())
                    documents.commitDocument(document)
                }
            }
            edit("\n\n$second")
            assertEquals(second.indexOf("common") + 2, hits()["lighting.slang"])
            edit("$second\n$second")
            runReadActionBlocking {
                assertEquals(3, ShaderDependencies.directImporters(source).size)
                assertEquals("2 Dependent Files", vision.computeForEditor(editor, source).single().second.longPresentation)
            }
            edit("// $second")
            assertEquals(expected - "lighting.slang", hits())
            runReadActionBlocking {
                val entry = vision.computeForEditor(editor, source).single().second
                assertEquals(message("vision.dependents", 1), entry.longPresentation)
                assertTrue(ShaderDependencies.directImporters(other).isEmpty())
            }
        } finally {
            runInEdtAndWait {
                created?.let(factory::releaseEditor)
                fixture.tearDown()
            }
        }
    }
}
