package slanglsp.build.ui

import com.intellij.analysis.problemsView.ProblemsCollector
import com.intellij.build.DefaultBuildDescriptor
import com.intellij.build.FilePosition
import com.intellij.build.events.BuildEvent
import com.intellij.build.events.FailureResult
import com.intellij.build.events.FileMessageEvent
import com.intellij.build.events.FinishBuildEvent
import com.intellij.build.events.FinishEvent
import com.intellij.build.events.MessageEvent
import com.intellij.build.events.OutputBuildEvent
import com.intellij.build.events.ProgressBuildEvent
import com.intellij.build.events.SkippedResult
import com.intellij.build.events.StartBuildEvent
import com.intellij.build.events.StartEvent
import com.intellij.build.events.SuccessResult
import com.intellij.codeInsight.daemon.LineMarkerInfo
import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.ActionUiKind
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.ex.ActionUtil
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.smartReadAction
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.openapi.wm.StatusBarWidgetFactory
import com.intellij.psi.PsiFile
import com.intellij.psi.SmartPointerManager
import com.intellij.testFramework.IndexingTestUtil
import com.intellij.testFramework.fixtures.CodeInsightTestFixture
import com.intellij.testFramework.runInEdtAndWait
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import slanglsp.SlangBundle.message
import slanglsp.build.BuildOptions
import slanglsp.build.ShaderBuildSettings
import slanglsp.build.ShaderDiagnostic
import slanglsp.build.ShaderResult
import slanglsp.build.ValidationOutcome
import slanglsp.build.ShaderTargets
import slanglsp.build.ShaderVariant
import slanglsp.build.validation.ShaderValidation
import slanglsp.build.validation.ValidationCoverage
import slanglsp.build.validation.ValidationProblems
import slanglsp.editor.NativeServerSupport
import slanglsp.settings.project.ProjectSettings

@Tag("platform")
internal class ShaderBuildUiTest {
    private lateinit var fixture: CodeInsightTestFixture
    private lateinit var source: PsiFile
    private lateinit var header: PsiFile
    private val project get() = fixture.project
    private val events = mutableListOf<BuildEvent>()

    @BeforeEach
    fun setUp() {
        fixture = NativeServerSupport.isolatedFixture("ShaderBuildUi")
        runInEdtAndWait {
            fixture.setUp()
            ModuleRootModificationUtil.addContentRoot(fixture.module, fixture.tempDirPath)
            TrustedProjects.setProjectTrusted(project, true)
            header = fixture.addFileToProject("lib.slangh", "// lib\nfloat value;")
            source = fixture.addFileToProject("main.slang", """
                #include "lib.slangh"
                void helper() {}
                [shader("vertex")][shader("pixel")] void draw() {}
                [shader("compute")] void dispatch() {}
            """.trimIndent())
        }
        IndexingTestUtil.waitUntilIndexesAreReady(project)
    }

    @AfterEach
    fun tearDown() {
        runInEdtAndWait { fixture.tearDown() }
    }

    private fun build() = ShaderBuild(project) { _, event -> events.add(event) }

    private suspend fun selectDraw() = smartReadAction(project) {
        val targets = ShaderTargets.declared(source).filter { it.entry == "draw" }
        val element = checkNotNull(source.findElementAt(targets.first().offset))
        SelectedEntry(SmartPointerManager.createPointer(element), targets)
    }

    @Test
    fun oneNativeMenuPerEntryAndBuildActionFromHeader() {
        runInEdtAndWait {
            val markers = mutableListOf<LineMarkerInfo<*>>()
            val leaves = listOf("helper", "draw", "dispatch").map {
                checkNotNull(source.findElementAt(source.text.indexOf(it)))
            }
            CompileMarkers().collectSlowLineMarkers(leaves, markers)
            assertEquals(listOf("draw", "dispatch"), markers.map { it.element?.text })
            val renderer = checkNotNull(markers.first().createGutterRenderer())
            assertNull(renderer.clickAction)
            val popup = renderer.popupMenuActions as DefaultActionGroup
            assertEquals(
                listOf(
                    message("build.ui.compile"), message("build.ui.configure"),
                    message("action.Slang.ValidateAllShaderVariants.text"),
                    message("action.Slang.CompileAffectedShaders.text"),
                    message("build.ui.compare.vertex"), message("build.ui.compare.fragment"),
                    message("action.Slang.ShaderBuildSettings.text"),
                ),
                popup.childActionsOrStubs.map { it.templatePresentation.text },
            )
            assertTrue(renderer.accessibleName.contains("vertex, fragment"))

            val manager = ActionManager.getInstance()
            val action = checkNotNull(manager.getAction("Slang.CompileAffectedShaders"))
            val menu = manager.getAction("BuildMenu") as DefaultActionGroup
            assertTrue(action in menu.getChildren(manager))
            assertTrue(manager.getAction("Slang.CompileCurrentShader") in menu.getChildren(manager))
            assertTrue(manager.getAction("Slang.ValidateAllShaderVariants") in menu.getChildren(manager))
            assertTrue(manager.getAction("Slang.ShaderBuildSettings") in menu.getChildren(manager))
            assertTrue(manager.getAction("Slang.ImportShaderVariant") in menu.getChildren(manager))
            val context = SimpleDataContext.builder()
                .add(CommonDataKeys.PROJECT, project)
                .add(CommonDataKeys.VIRTUAL_FILE, header.virtualFile)
                .build()
            val event = AnActionEvent.createEvent(action, context, null, ActionPlaces.UNKNOWN, ActionUiKind.NONE, null)
            ActionUtil.updateAction(action, event)
            assertTrue(event.presentation.isEnabledAndVisible)
            TrustedProjects.setProjectTrusted(project, false)
            ActionUtil.updateAction(action, event)
            assertFalse(event.presentation.isEnabled)
        }
        runBlocking {
            assertFalse(build().run(header.virtualFile, null, ShaderVariant()) { _, _ -> error("Untrusted project") })
        }
        assertTrue(events.isEmpty())
    }

    @Test
    fun widgetShowsIssuesAndOnlySwitchesToAnExistingConfiguration() {
        val options = BuildOptions()
        assertNull(configurationLabel(options, ValidationCoverage()))
        assertNull(configurationLabel(options, ValidationCoverage(passed = 1)))
        val label = message("build.ui.title", options.selected)
        assertEquals(message("build.ui.widget.unavailable", label), configurationLabel(options, ValidationCoverage(unavailable = 1)))
        assertEquals(message("build.ui.widget.incomplete", label), configurationLabel(options, ValidationCoverage(skipped = 1)))
        val other = ShaderVariant("Mobile", defines = listOf("MOBILE=1"))
        val choices = options.copy(variants = options.variants + other)
        assertEquals(label, configurationLabel(choices, ValidationCoverage(passed = 3)))
        runInEdtAndWait {
            val registered = StatusBarWidgetFactory.EP_NAME.extensionList.filterIsInstance<ShaderConfigurationWidgetFactory>()
            assertEquals("Slang.ShaderConfiguration", registered.single().id)
            val settings = project.service<ShaderBuildSettings>()
            settings.options = choices
            val action = SelectConfiguration(other)
            val context = SimpleDataContext.builder().add(CommonDataKeys.PROJECT, project).build()
            val event = AnActionEvent.createEvent(action, context, null, ActionPlaces.UNKNOWN, ActionUiKind.NONE, null)
            action.setSelected(event, true)
            assertTrue(action.isSelected(event))
            assertEquals(choices.copy(selected = other.name), settings.options)
            settings.options = options
            action.setSelected(event, true)
            assertEquals(options, settings.options)
        }
    }

    @Test
    fun currentShaderDoesNotCompileConsumersOfAHeader() = runBlocking {
        val request = ShaderBuildRequest(header.virtualFile, null, listOf(ShaderVariant()), currentOnly = true)
        assertFalse(build().run(request) { _, _ -> error("Unexpected consumer") })
        assertEquals(message("build.ui.empty"), events.filterIsInstance<MessageEvent>().single().message)
        val stages = mutableListOf<String>()
        assertTrue(build().run(request.copy(file = source.virtualFile)) { target, _ ->
            stages.add(target.stage)
            ShaderResult(ValidationOutcome.VERIFIED, emptyList())
        })
        assertEquals(listOf("vertex", "fragment", "compute"), stages)
    }

    @Test
    fun validationResolvesEachVariantWithoutSwitchingAndRerunsFailures() = runBlocking {
        val other = ShaderVariant("Mobile", defines = listOf("MOBILE=1"))
        val variants = listOf(ShaderVariant(), other)
        val settings = project.service<ShaderBuildSettings>()
        lateinit var guarded: PsiFile
        runInEdtAndWait {
            settings.options = BuildOptions(variants)
            guarded = fixture.addFileToProject("mobile.slang", """
                #ifdef MOBILE
                [shader("compute")] void mobile() {}
                #else
                [shader("compute")] void desktop() {}
                #endif
            """.trimIndent())
        }
        IndexingTestUtil.waitUntilIndexesAreReady(project)
        val analysis = ProjectSettings.getInstance(project).sourceAnalysisSettings()
        val request = ShaderBuildRequest(guarded.virtualFile, null, variants, validation = true)
        val calls = mutableListOf<Pair<String, String>>()
        assertFalse(build().run(request) { target, variant ->
            assertEquals(variants.first(), settings.options.active)
            assertTrue(analysis === ProjectSettings.getInstance(project).sourceAnalysisSettings())
            calls.add(variant.name to target.entry)
            if (variant == other) {
                ShaderResult(ValidationOutcome.SOURCE_ERROR, listOf(ShaderDiagnostic(target.file, 2, 1, "failure", true)))
            } else {
                ShaderResult(ValidationOutcome.VERIFIED, emptyList())
            }
        })
        assertEquals(listOf("Default" to "desktop", "Mobile" to "mobile"), calls)
        val root = events.first() as StartBuildEvent
        val groups = events.filterIsInstance<StartEvent>().filter { it.parentId == root.id }
        assertEquals(variants.map { message("build.ui.variant", it.name, it.target, it.profile) }, groups.map { it.message })
        assertTrue((events.last() as FinishBuildEvent).result is FailureResult)
        assertRerunVariants(root, variants, listOf(other))
        val history = project.service<ShaderValidation>()
        assertEquals(ValidationCoverage(passed = 1), history.coverage(guarded.virtualFile))
        assertEquals(variants.toSet(), history.results(guarded.virtualFile).map { it.variant }.toSet())
    }

    @Suppress("UnstableApiUsage") // Build toolbar action accessors are experimental in the 262 SDK.
    private fun assertRerunVariants(root: StartBuildEvent, all: List<ShaderVariant>, failed: List<ShaderVariant>) {
        val descriptor = root.buildDescriptor as DefaultBuildDescriptor
        assertEquals(all, (descriptor.restartActions.single() as RerunShaders).variants)
        assertEquals(failed, (descriptor.actions.single() as RerunShaders).variants)
    }

    @Test
    fun missingValidatorKeepsTheBuildUsableAndMarksPartialCoverage() = runBlocking {
        val request = ShaderBuildRequest(source.virtualFile, selectDraw(), listOf(ShaderVariant()), validation = true)
        val reason = message("build.check.missing", "spirv-val")
        assertTrue(build().run(request) { _, _ ->
            ShaderResult(ValidationOutcome.COMPILED, emptyList(), checkSummary = reason)
        })
        assertTrue(events.any { it.message == reason })
        assertEquals(message("build.ui.validate.partial"), (events.last() as FinishBuildEvent).message)
    }

    @Test
    fun gutterValidationIsLimitedToSelectedEntryAndUnavailableIsIncomplete() = runBlocking {
        val variants = listOf(ShaderVariant(), ShaderVariant("Mobile"))
        runInEdtAndWait { project.service<ShaderBuildSettings>().options = BuildOptions(variants) }
        val request = ShaderBuildRequest(source.virtualFile, selectDraw(), variants, validation = true)
        val calls = mutableListOf<Pair<String, String>>()
        assertFalse(build().run(request) { target, variant ->
            assertEquals("draw", target.entry)
            calls.add(variant.name to target.stage)
            ShaderResult(if (variant == variants.last()) ValidationOutcome.UNAVAILABLE else ValidationOutcome.VERIFIED, emptyList())
        })
        assertEquals(variants.flatMap { listOf(it.name to "vertex", it.name to "fragment") }, calls)
        assertEquals(message("build.ui.validate.incomplete"), (events.last() as FinishBuildEvent).message)
    }

    @Test
    fun headerValidationChecksConsumersUnderEachConfiguration() = runBlocking {
        val variants = listOf(ShaderVariant(), ShaderVariant("Mobile", defines = listOf("MOBILE=1")))
        runInEdtAndWait { project.service<ShaderBuildSettings>().options = BuildOptions(variants) }
        val request = ShaderBuildRequest(header.virtualFile, null, variants, validation = true)
        val calls = mutableListOf<Pair<String, String>>()
        assertTrue(build().run(request) { target, variant ->
            assertFalse(ApplicationManager.getApplication().isReadAccessAllowed)
            assertEquals(source.virtualFile, target.file)
            calls.add(variant.name to target.stage)
            ShaderResult(ValidationOutcome.VERIFIED, emptyList(), inputs = setOf(header.virtualFile, target.file))
        })
        assertEquals(variants.flatMap { variant ->
            listOf("vertex", "fragment", "compute").map { variant.name to it }
        }, calls)
        assertEquals(ValidationCoverage(passed = 3), project.service<ShaderValidation>().coverage(header.virtualFile))
        assertTrue((events.last() as FinishBuildEvent).result is SuccessResult)
        assertRerunVariants(events.first() as StartBuildEvent, variants, emptyList())
    }

    @Test
    fun validationRejectsAnEditDuringTheLastVariantAndSkipsInactiveBranches() = runBlocking {
        val variants = listOf(ShaderVariant(), ShaderVariant("Mobile", defines = listOf("MOBILE=1")))
        lateinit var guarded: PsiFile
        runInEdtAndWait {
            project.service<ShaderBuildSettings>().options = BuildOptions(variants)
            guarded = fixture.addFileToProject("changed.slang", """
                #ifdef MOBILE
                [shader("compute")] void mobile() {}
                #endif
            """.trimIndent())
        }
        IndexingTestUtil.waitUntilIndexesAreReady(project)
        val request = ShaderBuildRequest(guarded.virtualFile, null, variants, validation = true)
        assertFalse(build().run(request) { _, variant ->
            assertEquals(variants.last(), variant)
            runInEdtAndWait {
                WriteCommandAction.runWriteCommandAction(project) { guarded.fileDocument.insertString(0, "// edit\n") }
            }
            ShaderResult(ValidationOutcome.VERIFIED, emptyList())
        })
        val root = events.first() as StartBuildEvent
        val groups = events.filterIsInstance<FinishEvent>().filter { it.parentId == root.id }
        assertTrue(groups.first().result is SkippedResult)
        assertTrue(groups.last().result is FailureResult)
        assertEquals(message("build.ui.validate.incomplete"), (events.last() as FinishBuildEvent).message)
    }

    @Test
    fun validationStopsBeforeMixingRevisionsAcrossVariants() = runBlocking {
        val variants = listOf(ShaderVariant(), ShaderVariant("Mobile"))
        runInEdtAndWait { project.service<ShaderBuildSettings>().options = BuildOptions(variants) }
        val request = ShaderBuildRequest(source.virtualFile, null, variants, validation = true)
        var count = 0
        assertFalse(build().run(request) { target, variant ->
            assertEquals(variants.first(), variant)
            count++
            if (target.entry == "dispatch") {
                runInEdtAndWait {
                    WriteCommandAction.runWriteCommandAction(project) { header.fileDocument.insertString(0, "// edit\n") }
                }
            }
            ShaderResult(ValidationOutcome.VERIFIED, emptyList())
        })
        assertEquals(3, count)
        assertEquals(message("build.ui.validate.incomplete"), (events.last() as FinishBuildEvent).message)
    }

    @Test
    fun supersededValidationCannotReportSuccess() = runBlocking {
        val request = ShaderBuildRequest(source.virtualFile, null, listOf(ShaderVariant()), validation = true)
        val validation = project.service<ShaderValidation>()
        assertFalse(build().run(request) { target, variant ->
            val newer = validation.beginExplicit(target, variant)
            validation.finishExplicit(newer, ShaderResult(ValidationOutcome.VERIFIED, emptyList()))
            ShaderResult(ValidationOutcome.VERIFIED, emptyList())
        })
        assertEquals(message("build.ui.validate.incomplete"), (events.last() as FinishBuildEvent).message)
    }

    @Test
    fun unresolvedBranchPreventsValidationSuccessEvenWithAnActiveShader() = runBlocking {
        lateinit var guarded: PsiFile
        runInEdtAndWait {
            guarded = fixture.addFileToProject("unresolved.slang", """
                [shader("compute")] void active() {}
                #if BUILD_FEATURE(2)
                [shader("compute")] void uncertain() {}
                #endif
            """.trimIndent())
        }
        IndexingTestUtil.waitUntilIndexesAreReady(project)
        val request = ShaderBuildRequest(guarded.virtualFile, null, listOf(ShaderVariant()), validation = true)
        assertFalse(build().run(request) { target, _ ->
            assertEquals("active", target.entry)
            ShaderResult(ValidationOutcome.VERIFIED, emptyList())
        })
        assertTrue(events.filterIsInstance<MessageEvent>().any {
            it.kind == MessageEvent.Kind.WARNING && it.message.contains("uncertain")
        })
        assertEquals(1, project.service<ShaderValidation>().coverage(guarded.virtualFile).skipped)
        val finish = events.last() as FinishBuildEvent
        assertTrue(finish.result is FailureResult)
        assertEquals(message("build.ui.validate.incomplete"), finish.message)
    }

    @Test
    fun selectionFollowsAnUnsavedOffsetChangeAndRejectsAStageChange() = runBlocking {
        val selected = selectDraw()
        val variant = ShaderVariant(name = "Optimized", optimization = "-O2")
        runInEdtAndWait {
            project.service<ShaderBuildSettings>().options = BuildOptions(variants = listOf(ShaderVariant(), variant))
            WriteCommandAction.runWriteCommandAction(project) { source.fileDocument.insertString(0, "// shifted\n") }
        }
        val stages = mutableListOf<String>()
        val offset = smartReadAction(project) { source.fileDocument.text.indexOf("draw") }
        val success = build().run(source.virtualFile, selected, variant) { target, configuration ->
            assertEquals(offset, target.offset)
            assertEquals(variant, configuration)
            stages.add(target.stage)
            ShaderResult(ValidationOutcome.VERIFIED, emptyList())
        }
        assertTrue(success)
        assertEquals(listOf("vertex", "fragment"), stages)
        assertTrue((events.last() as FinishBuildEvent).result is SuccessResult)
        assertEquals(ShaderVariant(), project.service<ShaderBuildSettings>().options.active)
        runInEdtAndWait {
            val document = source.fileDocument
            val start = document.text.indexOf("vertex")
            WriteCommandAction.runWriteCommandAction(project) { document.replaceString(start, start + 6, "compute") }
        }
        events.clear()
        assertFalse(build().run(source.virtualFile, selected, variant) { _, _ -> error("Stale selection") })
        assertTrue((events.last() as FinishBuildEvent).result is FailureResult)
        assertEquals(message("build.ui.changed"), events.filterIsInstance<MessageEvent>().single().message)
    }

    @Test
    fun ambiguousNamesRemainSeparateForNavigationButCompileOncePerStage() = runBlocking {
        lateinit var duplicate: PsiFile
        runInEdtAndWait {
            duplicate = fixture.addFileToProject("duplicate.slang", """
                [shader("fragment")] float shade(float a : COLOR0) : SV_Target { return a; }
                [shader("fragment")] float shade(float2 b : COLOR0) : SV_Target { return b.x; }
            """.trimIndent())
        }
        IndexingTestUtil.waitUntilIndexesAreReady(project)
        smartReadAction(project) {
            val candidates = ShaderTargets.declared(duplicate)
            assertEquals(2, ShaderTargets.active(project, candidates).map { it.offset }.distinct().size)
            assertEquals("shade", ShaderTargets.builds(project, candidates).single().entry)
        }
    }

    @Test
    fun affectedBuildRequiresAnActiveTarget() = runBlocking {
        lateinit var guarded: PsiFile
        runInEdtAndWait {
            guarded = fixture.addFileToProject("guarded.slang", """
                #ifdef ENABLE_RENDER
                [shader("fragment")] void guarded() {}
                #endif
            """.trimIndent())
        }
        IndexingTestUtil.waitUntilIndexesAreReady(project)
        assertEquals("guarded", smartReadAction(project) { ShaderTargets.declared(guarded).single().entry })
        assertFalse(build().run(guarded.virtualFile, null, ShaderVariant()) { _, _ -> error("Inactive target") })
        assertEquals(message("build.ui.empty"), events.filterIsInstance<MessageEvent>().single().message)
        val variant = ShaderVariant(defines = listOf("ENABLE_RENDER=1"))
        runInEdtAndWait {
            project.service<ShaderBuildSettings>().options = BuildOptions(variants = listOf(variant))
        }
        val success = build().run(guarded.virtualFile, null, variant) { target, configuration ->
            assertEquals("guarded", target.entry)
            assertEquals(variant, configuration)
            ShaderResult(ValidationOutcome.VERIFIED, emptyList())
        }
        assertTrue(success)
    }

    @Test
    fun queuedStageIsRecheckedAfterAnEditDuringCompilation() = runBlocking {
        val stages = mutableListOf<String>()
        val success = build().run(source.virtualFile, selectDraw(), ShaderVariant()) { target, _ ->
            stages.add(target.stage)
            runInEdtAndWait {
                val document = source.fileDocument
                val start = document.text.indexOf("pixel")
                WriteCommandAction.runWriteCommandAction(project) { document.replaceString(start, start + 5, "compute") }
            }
            ShaderResult(ValidationOutcome.VERIFIED, emptyList())
        }
        assertFalse(success)
        assertEquals(listOf("vertex"), stages)
        assertEquals(message("build.ui.changed"), events.filterIsInstance<MessageEvent>().single().message)
    }

    @Test
    fun validationKeepsOneNavigableWarningRangePerShaderAndVariant() = runBlocking {
        val variants = listOf(ShaderVariant(), ShaderVariant("Mobile"))
        runInEdtAndWait { project.service<ShaderBuildSettings>().options = BuildOptions(variants) }
        val request = ShaderBuildRequest(source.virtualFile, selectDraw(), variants, validation = true)
        val issue = ShaderDiagnostic(header.virtualFile, 2, 7, "layout mismatch", false, 2, 12)
        assertTrue(build().run(request) { _, _ -> ShaderResult(ValidationOutcome.VERIFIED, listOf(issue, issue)) })
        val warnings = events.filterIsInstance<FileMessageEvent>()
        assertEquals(4, warnings.size)
        assertEquals(4, warnings.map { it.parentId }.distinct().size)
        for (warning in warnings) {
            assertEquals(MessageEvent.Kind.WARNING, warning.kind)
            assertEquals(FilePosition(header.virtualFile.toNioPath(), 1, 6, 1, 11), warning.filePosition)
            assertTrue(warning.getNavigatable(project)?.canNavigate() == true)
        }
        assertTrue((events.last() as FinishBuildEvent).result is SuccessResult)
        val collector = ProblemsCollector.getInstance(project)
        val rows = checkNotNull(NativeServerSupport.awaitResult {
            collector.getFileProblems(header.virtualFile).filter { it.provider is ValidationProblems }.takeIf { it.size == 2 }
        })
        for (variant in variants) {
            val row = rows.single { variant.name in it.text }
            assertTrue("vertex" in row.text && "fragment" in row.text)
        }
        val active = project.service<ShaderValidation>().diagnostics(header.virtualFile).single()
        assertEquals(issue, active.first)
        assertTrue(variants.first().name in active.second)
    }

    @Test
    fun affectedBuildGroupsDiagnosticsOutputAndSetupFailuresByShader(@TempDir temp: Path) = runBlocking(Dispatchers.IO) {
        val path = Files.writeString(temp.resolve("output.spv"), "output")
        val dependency = header.virtualFile
        val success = build().run(dependency, null, ShaderVariant()) { target, _ ->
            assertFalse(ApplicationManager.getApplication().isReadAccessAllowed)
            when (target.stage) {
                "vertex" -> ShaderResult(ValidationOutcome.SOURCE_ERROR, listOf(ShaderDiagnostic(dependency, 2, 7, "bad value", true)), log = "log")
                "fragment" -> throw IOException("setup")
                else -> ShaderResult(ValidationOutcome.VERIFIED, listOf(ShaderDiagnostic(null, 1, 1, "warning", false)), path)
            }
        }
        assertFalse(success)
        val root = events.first() as StartBuildEvent
        val starts = events.filterIsInstance<StartEvent>().filter { it.parentId == root.id }
        val ends = events.filterIsInstance<FinishEvent>().filter { it.parentId == root.id }
        assertEquals(3, starts.size)
        assertEquals(starts.map { it.id }, ends.map { it.id })
        assertTrue(ends.take(2).all { it.result is FailureResult })
        assertTrue(ends.last().result is SuccessResult)
        assertTrue((events.last() as FinishBuildEvent).result is FailureResult)
        assertEquals(listOf(1L, 2L, 3L), events.filterIsInstance<ProgressBuildEvent>().map { it.progress })
        val files = events.filterIsInstance<FileMessageEvent>()
        assertEquals(FilePosition(dependency.toNioPath(), 1, 6), files.first().filePosition)
        assertEquals(starts.first().id, files.first().parentId)
        assertEquals(path, files.last().filePosition.path)
        assertEquals(starts.last().id, files.last().parentId)
        assertTrue(files.all { it.getNavigatable(project)?.canNavigate() == true })
        assertTrue(events.filterIsInstance<OutputBuildEvent>().any { it.parentId == starts.first().id && it.message == "log\n" })
        assertTrue(events.filterIsInstance<MessageEvent>().any {
            it.parentId == starts[1].id && it.kind == MessageEvent.Kind.ERROR && it.message.contains("setup")
        })
        assertTrue(events.filterIsInstance<MessageEvent>().any { it.kind == MessageEvent.Kind.WARNING && it !is FileMessageEvent })
    }

    @Test
    fun unexpectedFailureShowsCauseInShaderAndBuildOutput() = runBlocking {
        val failure = IllegalArgumentException("service startup", NoClassDefFoundError("missing.ProblemsProvider"))
        try {
            build().run(source.virtualFile, null, ShaderVariant()) { _, _ -> throw failure }
            error("The underlying exception must reach the IDE log")
        } catch (caught: IllegalArgumentException) {
            assertEquals(failure.message, caught.message)
        }
        val root = events.first() as StartBuildEvent
        val child = events.filterIsInstance<StartEvent>().first { it.parentId == root.id }
        val issue = events.filterIsInstance<MessageEvent>().single { it.kind == MessageEvent.Kind.ERROR }
        assertEquals(child.id, issue.parentId)
        assertTrue("missing.ProblemsProvider" in issue.message)
        val output = events.filterIsInstance<OutputBuildEvent>().filter { "missing.ProblemsProvider" in it.message }
        assertEquals(listOf(root.id, child.id), output.map { it.parentId })
        assertTrue((events.last() as FinishBuildEvent).result is FailureResult)
    }

    @Test
    fun buildStopCancelsCompilerAndClosesBothNodes() = runBlocking {
        val job = launch {
            build().run(source.virtualFile, null, ShaderVariant()) { _, _ ->
                val descriptor = (events.first() as StartBuildEvent).buildDescriptor as DefaultBuildDescriptor
                checkNotNull(descriptor.processHandler).destroyProcess()
                awaitCancellation()
            }
        }
        withTimeout(10.seconds) { job.join() }
        assertTrue(job.isCancelled)
        val finishes = events.filterIsInstance<FinishEvent>()
        assertEquals(2, finishes.size)
        assertTrue(finishes.all { it.result is SkippedResult })
        assertTrue(finishes.last() is FinishBuildEvent)
    }
}
