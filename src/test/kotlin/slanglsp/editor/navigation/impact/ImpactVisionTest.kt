package slanglsp.editor.navigation.impact

import com.intellij.codeInsight.codeVision.ui.model.ClickableTextCodeVisionEntry
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import com.intellij.testFramework.DumbModeTestUtils
import com.intellij.testFramework.IndexingTestUtil
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.runInEdtAndWait
import com.intellij.usages.UsageViewManager
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import slanglsp.SlangBundle.message
import slanglsp.TestDependencies
import slanglsp.editor.NativeServerSupport
import slanglsp.editor.navigation.FunctionRedeclarations
import slanglsp.editor.navigation.UsagePositionPresentation
import slanglsp.replaceAllText
import slanglsp.settings.project.ProjectSettings

@Tag("platform")
@Timeout(60)
internal class ImpactVisionTest {
    private val vision = ImpactVision()

    @Test
    fun comparesEffectiveInputsAndSkipsIndirectAccesses() {
        val analysis = ProjectSettings.State().sourceAnalysisSettings()
        assertTrue(analysis.sameSourceInputs(analysis.copy(inheritProjectSettings = false)))
        assertFalse(analysis.sameSourceInputs(analysis.copy(predefinedMacros = listOf("DEBUG"))))
        assertFalse(analysis.sameSourceInputs(analysis.copy(enableSearchingSubDirectoriesOfWorkspace = false)))

        fun access(expression: String): DirectAccess? {
            val tokens = FunctionRedeclarations.tokenize("{ $expression; }")
            return directAccess(tokens, tokens.indexOfFirst { it.text == "data" }, FunctionRedeclarations.Scanner(tokens))
        }
        assertEquals(DirectAccess.WRITE, access("data[i] = value"))
        assertEquals(DirectAccess.READ, access("return value.data"))
        assertNull(access("update(data[i])"))
        assertNull(access("data[i] += 1"))
        assertNull(access("data == value"))
        assertNull(access("let address = &data"))
    }

    @Test
    fun playgroundKeepsFileHintButHidesDirectCallsFromBothEntries() {
        val fixture = NativeServerSupport.isolatedFixture("ShaderPlaygroundImpact")
        runInEdtAndWait { fixture.setUp() }
        val project = fixture.project
        try {
            val sources = listOf("main.slang", "lighting.slang", "lighting-options.slangh").associateWith {
                Files.readString(Path.of("dev/playground", it))
            }
            lateinit var lighting: PsiFile
            lateinit var editor: Editor
            runInEdtAndWait {
                NativeServerSupport.configure(fixture, TestDependencies.slangd()) {
                    val files = sources.mapValues { (name, text) -> fixture.addFileToProject(name, text) }
                    lighting = files.getValue("lighting.slang")
                    fixture.tempDirPath
                }
                fixture.configureFromExistingVirtualFile(lighting.virtualFile)
                editor = fixture.editor
            }
            IndexingTestUtil.waitUntilIndexesAreReady(project)
            NativeServerSupport.awaitLiveSymbols(lighting)
            val hint = awaitHints(editor, lighting).single()
            assertNull(hint.declaration)
            assertEquals(listOf("main [compute]", "previewFragment [fragment]"), hint.items.map { it.presentableText })
        } finally {
            try {
                NativeServerSupport.stop(project)
            } finally {
                runInEdtAndWait { fixture.tearDown() }
            }
        }
    }

    @Test
    fun verifiesOverloadsAndDeduplicatesPathsAcrossModules() {
        val fixture = NativeServerSupport.isolatedFixture("ShaderCallPaths")
        runInEdtAndWait { fixture.setUp() }
        val project = fixture.project
        try {
            val library = """
                module sharedMath;
                public float scaleValue(float x) { return x * 2.0; }
                public int scaleValue(int x) { return x * 3; }
                public float unused(float x) { return x; }
                public float orphan(float x) { return unused(x); }
                float localGain() { return 1.0; }
                [shader("fragment")]
                float localFragment() : SV_Target { return localGain(); }
            """.trimIndent()
            val shaders = """
                import sharedMath;
                import intermediate;
                [shader("fragment")]
                float color() : SV_Target { return twice() + scaleValue(2.0); }
                [shader("compute")] [numthreads(1, 1, 1)]
                void setup() { int i = scaleValue(1); }
                [shader("fragment")]
                float other() : SV_Target { return twice(); }
                [shader("fragment")]
                float separate() : SV_Target {
                #ifdef DISABLED
                    return unused(1.0);
                #else
                    return 0; // unused(1.0)
                #endif
                }
            """.trimIndent()
            lateinit var source: PsiFile
            lateinit var caller: PsiFile
            lateinit var editor: Editor
            runInEdtAndWait {
                NativeServerSupport.configure(fixture, TestDependencies.slangd()) {
                    source = fixture.addFileToProject("sharedMath.slang", library)
                    fixture.addFileToProject("intermediate.slang", """
                        module intermediate;
                        import sharedMath;
                        public float twice() { return scaleValue(1.0) + scaleValue(1.0); }
                    """.trimIndent())
                    caller = fixture.addFileToProject("shaders.slang", shaders)
                    fixture.tempDirPath
                }
                fixture.configureFromExistingVirtualFile(source.virtualFile)
                editor = fixture.editor
            }
            IndexingTestUtil.waitUntilIndexesAreReady(project)
            NativeServerSupport.awaitLiveSymbols(source)
            val hints = awaitHints(editor, source)
            assertEquals(listOf(null, "scaleValue"), hints.map { it.declaration })
            assertEquals(listOf("color", "setup", "other", "separate"), hints[0].items.map { it.name })
            assertEquals(library.indexOf("scaleValue(float"), hints[1].range.startOffset)
            assertEquals(listOf("color", "other"), hints[1].items.map { it.name })
            val paths = hints[1].paths.mapKeys { it.key.name }
            assertEquals(shaders.indexOf("scaleValue(2.0)"), paths.getValue("color").sites().single().offset)
            val indirect = paths.getValue("other").sites()
            assertEquals(listOf("twice", "scaleValue"), indirect.map { it.target })
            assertEquals(shaders.indexOf("twice();"), indirect.first().offset)
            assertEquals("intermediate.slang", indirect.last().file.name)
            assertEquals("public float twice() { return ".length + 1, indirect.last().column)
            val entries = runReadActionBlocking { vision.computeForEditor(editor, source) }
            assertEquals(message("vision.impact.function", 2), entries[1].second.longPresentation)
            val documents = PsiDocumentManager.getInstance(project)
            val analysis = project.service<ImpactAnalysis>()
            val snapshot = runReadActionBlocking { checkNotNull(analysis.snapshot(source, editor.document)) }
            runInEdtAndWait {
                val choices = ShaderChoices(hints[1], { analysis.current(source, editor.document, snapshot) }) {
                    analysis.showUsages(source, editor.document, snapshot, hints[1])
                }
                assertTrue(choices.hasSubstep(choices.values.first()))
                val find = choices.values.last()
                assertEquals(message("vision.impact.find"), choices.getTextFor(find))
                assertFalse(choices.hasSubstep(find))
                choices.onChosen(find, true)
                checkNotNull(choices.finalRunnable).run()
                val views = UsageViewManager.getInstance(project)
                PlatformTestUtil.waitWithEventsDispatching(
                    "Verified entry points appear in Find", { views.selectedUsageView?.usages?.size == 2 }, 10,
                )
                val view = checkNotNull(views.selectedUsageView)
                try {
                    assertEquals(message("vision.impact.results", "scaleValue"), view.presentation.tabText)
                    assertEquals(setOf(shaders.indexOf("color()"), shaders.indexOf("other()")), view.usages.map {
                        val usage = it as UsagePositionPresentation
                        assertEquals(caller.virtualFile, usage.file)
                        usage.navigationOffset
                    }.toSet())
                } finally {
                    view.close()
                }
                val direct = choices.onChosen(choices.values.first(), true) as PathChoices
                direct.onChosen(direct.values.last(), true)
                checkNotNull(direct.finalRunnable).run()
            }
            assertEquals(shaders.indexOf("scaleValue(2.0)"), awaitOffset(caller))
            runInEdtAndWait {
                fixture.configureFromExistingVirtualFile(source.virtualFile)
                val choices = ShaderChoices(hints[1], { analysis.current(source, editor.document, snapshot) }) {
                    error("Unexpected Find action")
                }
                val path = choices.onChosen(choices.values[1], false) as PathChoices
                assertTrue(path.isSpeedSearchEnabled)
                assertEquals(3, path.values.size)
                assertTrue(path.getTextFor(2).contains("intermediate.slang:3:"))
                path.onChosen(2, true)
                val document = checkNotNull(documents.getDocument(caller))
                WriteCommandAction.runWriteCommandAction(project) {
                    document.replaceAllText(shaders.replace("scaleValue(1)", "0").replace("return twice();", "return 0;"))
                }
                assertTrue(vision.computeForEditor(editor, source).isEmpty())
                (entries[1].second as ClickableTextCodeVisionEntry).onClick(editor)
                checkNotNull(path.finalRunnable).run()
                assertEquals(source.virtualFile, FileEditorManager.getInstance(project).selectedTextEditor?.virtualFile)
                documents.commitDocument(document)
            }
            // color still reaches scaleValue through twice, but also calls it directly.
            assertNull(awaitHints(editor, source).single().declaration)
        } finally {
            try {
                NativeServerSupport.stop(project)
            } finally {
                runInEdtAndWait { fixture.tearDown() }
            }
        }
    }

    @Test
    fun resolvesResourceTypeAndFieldReferencesWithoutFollowingSameNamedFields() {
        val fixture = NativeServerSupport.isolatedFixture("ShaderReferencePaths")
        runInEdtAndWait { fixture.setUp() }
        val project = fixture.project
        try {
            val text = """
                struct Material {
                    float strength;
                };
                struct Light {
                    float strength;
                };
                StructuredBuffer<Material> materials;
                float readMaterial() {
                    Material value = materials[0];
                    return value.strength;
                }
                [shader("fragment")]
                float draw() : SV_Target { return readMaterial(); }
                [shader("fragment")]
                float other() : SV_Target {
                    Light value = { 0.5 };
                    return value.strength;
                }
            """.trimIndent()
            lateinit var source: PsiFile
            lateinit var editor: Editor
            runInEdtAndWait {
                NativeServerSupport.configure(fixture, TestDependencies.slangd()) {
                    source = fixture.addFileToProject("material.slang", text)
                    fixture.tempDirPath
                }
                fixture.configureFromExistingVirtualFile(source.virtualFile)
                editor = fixture.editor
            }
            IndexingTestUtil.waitUntilIndexesAreReady(project)
            NativeServerSupport.awaitLiveSymbols(source)
            val hints = awaitHints(editor, source).associateBy { it.range.startOffset }
            fun verify(offset: Int, shader: String, reference: Int) {
                val hint = hints.getValue(offset)
                val item = hint.items.single()
                assertEquals(shader, item.name)
                assertEquals(reference, hint.paths.getValue(item).site.offset)
            }
            verify(text.indexOf("Material"), "draw", text.indexOf("Material value"))
            verify(text.indexOf("materials"), "draw", text.indexOf("materials["))
            verify(text.indexOf("strength"), "draw", text.indexOf("strength", text.indexOf("return")))
            assertEquals(DirectAccess.READ, hints.getValue(text.indexOf("strength")).paths.values.single().site.access)
            assertFalse(text.indexOf("strength", text.indexOf("Light")) in hints)
            assertFalse(text.indexOf("readMaterial") in hints)
        } finally {
            try {
                NativeServerSupport.stop(project)
            } finally {
                runInEdtAndWait { fixture.tearDown() }
            }
        }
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
            val hint = awaitHints(editor, header).single()
            assertEquals(listOf("draw [fragment]", "build [compute]"), hint.items.map { it.presentableText })
            assertTrue(hint.items.last().locationString.endsWith("main.slang:4"))
            val entry = runReadActionBlocking { vision.computeForEditor(editor, header).single().second }
            assertEquals(message("vision.impact.file", 2), entry.longPresentation)
            runInEdtAndWait {
                (entry as ClickableTextCodeVisionEntry).onClick(editor)
                // Headless IntelliJ skips popup display. Exercise the same list step and final callback.
                val choices = ShaderChoices(hint, { true }) { error("Unexpected Find action") }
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

    private fun awaitHints(editor: Editor, file: PsiFile): List<ImpactHint> = checkNotNull(NativeServerSupport.awaitResult {
        runReadActionBlocking {
            if (vision.computeForEditor(editor, file).isEmpty()) return@runReadActionBlocking null
            file.project.service<ImpactAnalysis>().snapshot(file, editor.document)?.hints
        }
    })
}
