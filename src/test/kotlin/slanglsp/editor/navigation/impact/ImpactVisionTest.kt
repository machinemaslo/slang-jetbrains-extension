package slanglsp.editor.navigation.impact

import com.intellij.codeInsight.codeVision.ui.model.ClickableTextCodeVisionEntry
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.psi.PsiFile
import com.intellij.testFramework.DumbModeTestUtils
import com.intellij.testFramework.IndexingTestUtil
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.runInEdtAndWait
import com.intellij.usages.UsageViewManager
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import slanglsp.SlangBundle.message
import slanglsp.editor.NativeServerSupport
import slanglsp.editor.navigation.UsagePositionPresentation
import slanglsp.settings.project.ProjectSettings

@Tag("platform")
@Timeout(60)
internal class ImpactVisionTest {
    private val vision = ImpactVision()

    @Test
    fun comparesEffectiveInputs() {
        val analysis = ProjectSettings.State().sourceAnalysisSettings()
        assertTrue(analysis.sameSourceInputs(analysis.copy(inheritProjectSettings = false)))
        assertFalse(analysis.sameSourceInputs(analysis.copy(predefinedMacros = listOf("DEBUG"))))
        assertFalse(analysis.sameSourceInputs(analysis.copy(enableSearchingSubDirectoriesOfWorkspace = false)))
    }

    @Test
    fun headerShowsTransitiveEntriesWithoutServerAndNavigatesToSelectedShader() {
        val fixture = NativeServerSupport.isolatedFixture("ShaderFileImpact")
        runInEdtAndWait { fixture.setUp() }
        val project = fixture.project
        try {
            val text = """
                import lighting;
                [shader("fragment")] float draw() : SV_Target { return 1; }
                [shader("compute")] [numthreads(1, 1, 1)]
                void build() {}
                #ifdef EXTRA_PASS
                [shader("fragment")] float extra() : SV_Target { return 0; }
                #endif
            """.trimIndent()
            lateinit var header: PsiFile
            lateinit var caller: PsiFile
            lateinit var editor: Editor
            runInEdtAndWait {
                NativeServerSupport.disable(project)
                ModuleRootModificationUtil.addContentRoot(fixture.module, fixture.tempDirPath)
                header = fixture.addFileToProject("options.slangh", "// flags\n#define FLAG 1\n")
                fixture.addFileToProject("lighting.slang", "#include \"options.slangh\"\n")
                caller = fixture.addFileToProject("main.slang", text)
                fixture.configureFromExistingVirtualFile(header.virtualFile)
                editor = fixture.editor
            }
            IndexingTestUtil.waitUntilIndexesAreReady(project)
            DumbModeTestUtils.runInDumbModeSynchronously(project) {
                runReadActionBlocking { assertTrue(vision.computeForEditor(editor, header).isEmpty()) }
            }
            val analysis = project.service<ImpactAnalysis>()
            val snapshot = checkNotNull(NativeServerSupport.awaitResult {
                runReadActionBlocking {
                    analysis.snapshot(header, editor.document)?.takeIf { it.hint != null }
                }
            })
            val hint = checkNotNull(snapshot.hint)
            assertEquals(listOf("draw [fragment]", "build [compute]"), hint.items.map { it.presentableText })
            assertTrue(hint.items.last().locationString.endsWith("main.slang:4"))
            val entry = runReadActionBlocking { vision.computeForEditor(editor, header).single().second }
            assertEquals(message("vision.impact.file", 2), entry.longPresentation)
            runInEdtAndWait {
                (entry as ClickableTextCodeVisionEntry).onClick(editor)
                // Headless IntelliJ skips popup display. Exercise the same list step and final callback.
                val choices = ShaderChoices(hint, { analysis.current(header, editor.document, snapshot) }) {
                    analysis.showUsages(header, editor.document, snapshot)
                }
                assertTrue(choices.isSpeedSearchEnabled)
                assertFalse(choices.hasSubstep(choices.values.first()))
                val find = choices.values.last()
                assertEquals(message("vision.impact.find"), choices.getTextFor(find))
                choices.onChosen(find, true)
                checkNotNull(choices.finalRunnable).run()
                val views = UsageViewManager.getInstance(project)
                PlatformTestUtil.waitWithEventsDispatching(
                    "Entry points appear in Find", { views.selectedUsageView?.usages?.size == 2 }, 10,
                )
                val view = checkNotNull(views.selectedUsageView)
                try {
                    assertEquals(message("vision.impact.results", header.name), view.presentation.tabText)
                    assertEquals(setOf(text.indexOf("draw()"), text.indexOf("build()")), view.usages.map {
                        val usage = it as UsagePositionPresentation
                        assertEquals(caller.virtualFile, usage.file)
                        usage.navigationOffset
                    }.toSet())
                } finally {
                    view.close()
                }

                val selected = choices.values[1]
                assertTrue(choices.getTextFor(selected).startsWith("build [compute]"))
                assertTrue(choices.getTextFor(selected).endsWith("main.slang:4"))
                choices.onChosen(selected, true)
                checkNotNull(choices.finalRunnable).run()
            }
            assertEquals(text.indexOf("build"), awaitOffset(caller))
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }

    private fun awaitOffset(caller: PsiFile) = NativeServerSupport.awaitResult {
        var selected: Int? = null
        runInEdtAndWait {
            val destination = FileEditorManager.getInstance(caller.project).selectedTextEditor
            if (destination?.virtualFile == caller.virtualFile) selected = destination.caretModel.offset
        }
        selected
    }
}
