package slanglsp.editor.inspections.diagnostics

import com.intellij.analysis.AnalysisScope
import com.intellij.codeInsight.CodeSmellInfo
import com.intellij.codeInspection.InspectionManager
import com.intellij.codeInspection.InspectionProfileEntry
import com.intellij.codeInspection.ex.GlobalInspectionContextBase
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.util.ProgressIndicatorBase
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.openapi.util.SystemInfo
import com.intellij.openapi.vcs.CodeSmellDetector
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiFileSystemItem
import com.intellij.testFramework.LightProjectDescriptor
import com.intellij.testFramework.fixtures.CodeInsightTestFixture
import com.intellij.testFramework.fixtures.IdeaTestFixtureFactory
import com.intellij.testFramework.fixtures.impl.TempDirTestFixtureImpl
import com.intellij.testFramework.runInEdtAndWait
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.time.Duration
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.jupiter.api.*
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import slanglsp.TestDependencies
import slanglsp.compiler.Compiler
import slanglsp.editor.NativeServerSupport
import slanglsp.editor.inspections.naming.InconsistentNamingInspection
import slanglsp.editor.inspections.naming.NamingAnnotator
import slanglsp.editor.inspections.unused.UnusedSymbolsAnnotator
import slanglsp.editor.inspections.unused.UnusedSymbolsInspection
import slanglsp.language.ModuleDirectives
import slanglsp.replaceAllText
import slanglsp.settings.project.ProjectSettings

@Timeout(40)
internal class BatchDiagnosticsTest {
    private var fixture: CodeInsightTestFixture? = null

    @BeforeEach
    @Throws(Exception::class)
    fun setUp() {
        val factory = IdeaTestFixtureFactory.getFixtureFactory()
        fixture =
            factory.createCodeInsightFixture(
                factory.createLightFixtureBuilder(LightProjectDescriptor(), "SlangBatchDiagnostics").getFixture(),
                TempDirTestFixtureImpl())
        runInEdtAndWait {
            fixture!!.setUp()
            ModuleRootModificationUtil.addContentRoot(fixture!!.module, fixture!!.tempDirPath)
            NativeServerSupport.disable(fixture!!.project)
            val state = ProjectSettings.getInstance(fixture!!.project).getState()
            state.explicitSlangdLocation = Path.of(TestDependencies.slangd()).parent.toString()
            state.useLocalVcpkgSlangd = false
            ProjectSettings.getInstance(fixture!!.project).loadState(state)
            fixture!!.enableInspections(BatchDiagnosticsInspection())
        }
    }

    @AfterEach
    @Throws(Exception::class)
    fun tearDown() {
        runInEdtAndWait { fixture!!.tearDown() }
    }

    @Test
    fun compilerRunnerExposesOutputWithoutParsingItAsDiagnostics() {
        val file = source("version.slang", "")
        val source = file.virtualFile.toNioPath()
        val compiler = Compiler.forProject(file.project, source)
        val output = Compiler.run(compiler.command(source.parent).withParameters("-version"), null, 5000)
        Assertions.assertEquals(0, output.exitCode, output.stderr)
        Assertions.assertTrue(output.stdout.isNotBlank() || output.stderr.isNotBlank())
    }

    @Test
    fun compilerRunnerStreamsStdoutWithoutRetainingIt() {
        val file = source("preprocess.slang", "")
        val source = file.virtualFile.toNioPath()
        val compiler = Compiler.forProject(file.project, source)
        val seen = StringBuilder()
        val output = Compiler.run(
            compiler.command(source.parent).withParameters("-E", "--", "-"),
            "int emitted;\n#warning keep stderr\n",
            5000,
            onStdout = { seen.append(it) },
        )
        Assertions.assertEquals(0, output.exitCode)
        Assertions.assertTrue(Regex("""int\s+emitted\s*;""").containsMatchIn(seen))
        Assertions.assertTrue("keep stderr" in output.stderr)
        Assertions.assertEquals("", output.stdout)
    }

    @Test
    fun diagnosticsKeepStreamOrderAndJoinASplitLine() {
        val stderr = "1\twarning\tshader.slang\t1\t2\t1\t3\twarning text\r\n" +
            "1\tspan\tshader.slang\t1\t2\t1\t3\t"
        val stdout = "detailed warning\n2\terror\tshader.slang\t3\t4\t3\t5\terror text\n"
        val problems = BatchDiagnostics.parse(stderr, stdout, exitCode = 1)

        Assertions.assertEquals(listOf("detailed warning", "error text"), problems.map { it.message })
        Assertions.assertEquals(listOf(HighlightSeverity.WARNING, HighlightSeverity.ERROR), problems.map { it.severity })
    }

    @Test
    fun nonzeroExitWithoutAnErrorKeepsTheRawOutput() {
        val stderr = "\n1\twarning\tshader.slang\t1\t2\t1\t3\tstderr warning\r"
        val stdout = "\n2\tnote\tshader.slang\t3\t4\t3\t5\tstdout note\n\n"
        val failure = Assertions.assertThrows(IOException::class.java) {
            BatchDiagnostics.parse(stderr, stdout, exitCode = 1)
        }

        Assertions.assertEquals((stderr + stdout).trim(), failure.message)
    }

    @Test
    fun commitCheckReportsMissingBraceInUnopenedFileAndClearsItAfterCorrection() {
        val file = source("broken.slang", "int f(int a){if(a > 0)\nreturn a;\nreturn 0;\n")
        Assertions.assertTimeout(Duration.ofSeconds(15)) {
            val errors = analyze(file)
            Assertions.assertTrue(
                errors.any { error ->
                    error.severity === HighlightSeverity.ERROR && error.description.contains("expected '}'")
                },
                errors.toString())
        }
        edit(file, "int f(int a){if(a > 0)\nreturn a;\nreturn 0;\n}\n")
        Assertions.assertTrue(analyze(file).isEmpty(), "Corrected documents must not retain cached errors")
    }

    @Test
    @Throws(Exception::class)
    fun multipleFilesUseUnsavedTextAndReportUnicodePositionWithoutSaving() {
        val good = source("good.slang", "int good(){return 0;}\n")
        val bad = source("bad.slang", "int bad(){return 0;}\n")
        val edited = "// first line 🙂\n\nint bad(){ /* é🙂 */ return missing; }\n"
        edit(bad, edited)
        val errors = analyze(good, bad)
        val missing = errors.first { it.description.contains("missing") }
        Assertions.assertEquals(HighlightSeverity.ERROR, missing.severity)
        Assertions.assertEquals(edited.indexOf("missing"), missing.textRange.startOffset)
        Assertions.assertEquals("int bad(){return 0;}\n", Files.readString(bad.virtualFile.toNioPath()))
        Assertions.assertFalse(errors.any { it.document.text.contains("int good") })
    }

    @Test
    fun inspectCodeUsesRegisteredPairedInspection() {
        val file = source("unknown.slang", "int f(){return unknown;}\n")
        val manager = InspectionManager.getInstance(fixture!!.project)
        val inspection = BatchDiagnosticsInspection()
        val problems = inspection.checkFile(file, manager.createNewGlobalContext(), manager)
        val problem = problems.first { it.descriptionTemplate.contains("unknown") }
        runReadActionBlocking {
            Assertions.assertTrue(inspection.getBatchSuppressActions(problem.psiElement).isEmpty())
        }
    }

    @Test
    fun projectMacrosAndIncludePathsAreUsed() {
        val include = source("headers/common.slang", "public int helper(){return VALUE;}\n")
        runInEdtAndWait {
            val state = ProjectSettings.getInstance(fixture!!.project).getState()
            state.additionalIncludePaths = mutableListOf(include.virtualFile.parent.path)
            state.predefinedMacros = mutableListOf("VALUE=7")
            ProjectSettings.getInstance(fixture!!.project).loadState(state)
        }
        val file = source("nested/main.slang", "import common;\nint f(){return helper();}\n")
        Assertions.assertTrue(analyze(file).isEmpty())
    }

    @Test
    fun dottedImportsResolveFromAnAncestorWithoutShaderFiles() {
        source("src/shader/shared/scene.slang", "module scene;\npublic struct PageGpu { public int count; }\n")
        source(
            "src/shader/page/common/ray_bounds.slang",
            "module ray_bounds;\nimport shared.scene;\npublic int count(PageGpu page) { return page.count; }\n",
        )
        val text = "module bounds;\nimport shared.scene;\nimport page.common.ray_bounds;\nint bounds(PageGpu page) { return count(page); }\n"
        val file = source("src/shader/page/common/bounds.slang", text)
        val errors = analyze(file)
        Assertions.assertTrue(errors.isEmpty(), errors.toString())

        val manager = InspectionManager.getInstance(file.project)
        val inspection = BatchDiagnosticsInspection()
        val problems = inspection.checkFile(file, manager.createNewGlobalContext(), manager)
        Assertions.assertTrue(problems.isEmpty(), problems.joinToString { it.descriptionTemplate })

        edit(file, text.replace("import shared.scene;", "import shared.absent;"))
        Assertions.assertTrue(analyze(file).any { it.description.contains("cannot open file 'shared/absent.slang'") })
    }

    @Test
    @Throws(Exception::class)
    fun missingCompilerIsReportedInsteadOfPassing() {
        val file = source("valid.slang", "int f(){return 0;}\n")
        val installation = Path.of(fixture!!.tempDirPath, "incomplete SDK")
        Files.createDirectories(installation)
        val server = installation.resolve(if (SystemInfo.isWindows) "slangd.exe" else "slangd")
        Files.writeString(server, "Discovery fixture; never executed.")
        Assertions.assertTrue(server.toFile().setExecutable(true))
        val settings = ProjectSettings.getInstance(file.project)
        val original = settings.getState()
        runInEdtAndWait {
            val state = settings.getState()
            state.explicitSlangdLocation = installation.toString()
            settings.loadState(state)
        }
        val errors = analyze(file)
        Assertions.assertTrue(
            errors.any { error ->
                error.severity === HighlightSeverity.ERROR && error.description.contains("Slang compiler not found")
            },
            errors.toString())

        val input = checkNotNull(runReadActionBlocking { BatchDiagnosticsAnnotator().collectInformation(file) })
        settings.loadState(original)
        val failure = Assertions.assertThrows(IOException::class.java) { BatchDiagnostics.check(input) }
        Assertions.assertTrue(failure.message.orEmpty().contains("Slang compiler not found"), failure.message)
    }

    @Test
    fun importedFileErrorsAreNotDropped() {
        source("dependency.slang", "public int helper(){return missing;}\n")
        val file = source("main.slang", "import dependency;\nint f(){return helper();}\n")
        Assertions.assertTrue(
            analyze(file).any { error ->
                error.severity === HighlightSeverity.ERROR && error.description.contains("missing")
            })
    }

    @Test
    fun implementationDiagnosticsUseThePrimaryModuleAndUnsavedSnapshots() {
        val header = "module materials;\n"
        val primary = source("shaders/materials.slang", header)
        val imports = "__include \"parts/bridge.slang\";\n"
        edit(primary, "$header#if 1\n$imports#endif\nfloat shared() { return 1; }\n")
        source("shaders/parts/bridge.slang", "implementing \"materials\";\n__include \"surface body.slang\";\n")
        val saved = "implementing materials;\nfloat evaluate() { return shared(); }\n"
        val file = source("shaders/parts/surface body.slang", saved)

        val clean = analyze(file)
        Assertions.assertTrue(clean.isEmpty()) { clean.joinToString("\n") { it.description } }

        val edited = saved.replace("shared()", "missing")
        edit(file, edited)
        val errors = analyze(file)
        val invalid = errors.single { it.description.contains("missing") }
        Assertions.assertEquals(edited.indexOf("missing"), invalid.textRange.startOffset)
        Assertions.assertEquals(saved, Files.readString(file.virtualFile.toNioPath()))

        edit(file, saved)
        edit(primary, "$header#if 0\n$imports#endif\nfloat shared() { return 1; }\n")
        val inactive = analyze(file)
        Assertions.assertTrue(inactive.any { it.description.contains("primary Slang module") }, inactive.toString())
        Assertions.assertFalse(inactive.any { it.description.contains("implementing is not allowed") }, inactive.toString())
    }

    @Test
    fun moduleDiscoverySharesSnapshotsAndRechecksMembership() {
        val primary = source("materials.slang", "module materials;\n__include left;\n__include right;\n")
        val left = source("left.slang", "implementing materials;\nint first() { return 1; }\n")
        val right = source("right.slang", "implementing materials;\nint second() { return 2; }\n")
        val detached = source("detached.slang", "implementing materials;\n")
        val alternate = source("other/materials.slang", "module other;\n")
        val dupeInclude = source("other/left.slang", "implementing materials;\n")
        val run = BatchDiagnostics.Run()
        val annotator = BatchDiagnosticsAnnotator()
        fun discover(file: PsiFile): BatchDiagnostics.PreparedModule? {
            val input = runReadActionBlocking { checkNotNull(annotator.collectInformation(file)) }
            return BatchDiagnostics.moduleFor(input, checkNotNull(ModuleDirectives.header(input.text)), run)
        }

        val initial = runReadActionBlocking {
            val prepared = checkNotNull(discover(left))
            Assertions.assertEquals(listOf(primary, left, right), prepared.sources.values.map { it.file })
            Assertions.assertSame(prepared, discover(primary))
            Assertions.assertSame(prepared, discover(right))
            Assertions.assertNull(discover(detached))
            prepared.checkCurrent(primary.project)
            prepared
        }

        val searchDirectories = listOf(primary.virtualFile.parent.toNioPath(), dupeInclude.virtualFile.parent.toNioPath())
        val observations = checkNotNull(initial.observations(searchDirectories, emptyList()))
        Assertions.assertSame(observations, initial.observations(searchDirectories.reversed(), emptyList()))
        Assertions.assertTrue(observations.accepts(searchDirectories.reversed()), "The adjacent staged source wins in either order")

        runInEdtAndWait {
            val documents = PsiDocumentManager.getInstance(primary.project)
            val document = checkNotNull(documents.getDocument(right))
            WriteCommandAction.runWriteCommandAction(primary.project) {
                document.insertString(document.textLength, "// An uncommitted edit\n")
                Assertions.assertFalse(documents.isCommitted(document))
            }
        }
        Assertions.assertThrows(IOException::class.java) {
            runReadActionBlocking { initial.checkCurrent(primary.project) }
        }
        // A pending PSI commit can change the revision between separate read actions.
        runReadActionBlocking {
            val edited = checkNotNull(discover(primary))
            Assertions.assertNotSame(initial, edited)
            Assertions.assertSame(edited, discover(left))
        }

        val settings = ProjectSettings.getInstance(primary.project)
        val originalSettings = settings.state
        val projectBase = Path.of(checkNotNull(primary.project.basePath))
        val relativeInclude = projectBase.relativize(dupeInclude.virtualFile.parent.toNioPath())
        runInEdtAndWait {
            settings.loadState(originalSettings.copy(additionalIncludePaths = mutableListOf(relativeInclude.toString())))
        }
        Assertions.assertNull(discover(primary), "A project-relative include that becomes ambiguous must invalidate discovery")
        runInEdtAndWait { settings.loadState(originalSettings) }
        Assertions.assertNotNull(discover(right))

        runInEdtAndWait {
            val documents = PsiDocumentManager.getInstance(primary.project)
            val document = checkNotNull(documents.getDocument(alternate))
            WriteCommandAction.runWriteCommandAction(primary.project) {
                document.replaceAllText("module materials;\n")
                Assertions.assertFalse(documents.isCommitted(document))
            }
        }
        Assertions.assertNull(discover(left), "An unsaved second primary must invalidate the cached lookup")
        Assertions.assertNull(discover(right), "The ambiguous primary applies to either implementation")
        Assertions.assertNotNull(discover(primary), "The primary itself doesn't require a filename lookup")
        edit(alternate, "module unrelated;\n")
        Assertions.assertNotNull(discover(left), "A new revision must clear the cached ambiguity")
    }

    @Test
    fun routesEachReportedPathOncePerScopeAndKeepsCompilerOrder() {
        val left = source("left.slang", "")
        val right = source("right.slang", "")
        val project = left.project
        val leftPath = left.virtualFile.toNioPath()
        val rightPath = right.virtualFile.toNioPath()
        fun problem(file: Path, message: String) =
            BatchDiagnosticsAnnotator.Problem(file.toString(), 1, 1, 1, 2, HighlightSeverity.WARNING, message)

        val output = BatchDiagnostics.ModuleOutput(
            listOf(
                problem(leftPath, "left one"),
                problem(rightPath, "right one"),
                problem(leftPath.resolveSibling("dependency.h"), "external"),
                problem(leftPath, "left two"),
            ),
            setOf(leftPath, rightPath),
            hasErrors = false,
        )
        val both = AnalysisScope(project, listOf(left.virtualFile, right.virtualFile))
        val onlyLeft = AnalysisScope(project, listOf(left.virtualFile))
        val checks = mutableMapOf<String, Int>()
        fun messages(path: Path, scope: AnalysisScope): List<String> = runReadActionBlocking {
            output.forFile(project, path, scope) { name ->
                checks.merge(name, 1, Int::plus)
                when (name) {
                    leftPath.toString() -> leftPath
                    rightPath.toString() -> rightPath.takeIf { scope === both }
                    else -> null
                }
            }.map(BatchDiagnosticsAnnotator.Problem::message)
        }

        Assertions.assertEquals(listOf("left one", "external", "left two"), messages(leftPath, both))
        Assertions.assertEquals(listOf("right one", "external"), messages(rightPath, both))
        Assertions.assertEquals(listOf(1, 1, 1), checks.values.toList())
        Assertions.assertEquals(listOf("left one", "right one", "external", "left two"), messages(leftPath, onlyLeft))
    }

    @Test
    @EnabledOnOs(OS.LINUX, OS.MAC)
    fun inspectCodeCompilesTheSharedSnapshotOnceAndReportsDiagnosticsInTheirFiles() {
        val primary = source("materials.slang", "module materials;\n__include \"parts/left.slang\";\n__include \"more/right.slang\";\n")
        val left = source(
            "parts/left.slang",
            "implementing materials;\n#ifndef HIDE_LEFT\n#warning left marker\n#endif\nint first() { return 1; }\n",
        )
        val right = source("more/right.slang", "implementing materials;\n#warning right marker\nint second() { return 2; }\n")
        val project = primary.project
        val (wrapper, invocations) = countingCompiler(primary)
        // Exercise an executable above the retry cache's hashing limit in a scoped inspection run.
        Files.writeString(wrapper, "# " + "x".repeat(2 * 1024 * 1024) + "\n", StandardOpenOption.APPEND)

        val tool = BatchDiagnosticsInspection()
        val manager = InspectionManager.getInstance(project)
        fun context(vararg files: PsiFile): GlobalInspectionContextBase {
            val scope = AnalysisScope(project, files.map { it.virtualFile })
            val context = object : GlobalInspectionContextBase(project) {
                override fun isToCheckFile(file: PsiFileSystemItem?, tool: InspectionProfileEntry): Boolean =
                    file != null && scope.contains(file)
            }
            context.currentScope = scope
            tool.initialize(context)
            return context
        }
        fun check(file: PsiFile, context: GlobalInspectionContextBase) = ProgressManager.getInstance().runProcess<List<String>>(
            { tool.checkFile(file, context, manager).map { it.descriptionTemplate } },
            ProgressIndicatorBase(),
        )

        val both = context(primary, left, right)
        Executors.newFixedThreadPool(2).use { executor ->
            val start = CyclicBarrier(2)
            val checks = listOf(left, right).map { file ->
                executor.submit<List<String>> {
                    start.await(5, TimeUnit.SECONDS)
                    check(file, both)
                }
            }
            val (leftProblems, rightProblems) = checks.map { it.get(15, TimeUnit.SECONDS) }
            Assertions.assertTrue(leftProblems.any { "left marker" in it }, leftProblems.toString())
            Assertions.assertTrue(rightProblems.any { "right marker" in it }, rightProblems.toString())
            Assertions.assertFalse(leftProblems.any { "right marker" in it }, leftProblems.toString())
            Assertions.assertFalse(rightProblems.any { "left marker" in it }, rightProblems.toString())
        }
        Assertions.assertTrue(check(primary, both).isEmpty())
        Assertions.assertEquals(1, Files.readAllLines(invocations).size)

        val onlyLeft = context(left)
        Assertions.assertTrue(check(left, onlyLeft).any { "right marker" in it && "right.slang" in it })
        Assertions.assertEquals(2, Files.readAllLines(invocations).size, "A new inspection must compile again")

        edit(right, "implementing materials;\nint second() { return missing; }\n")
        val errors = check(left, onlyLeft)
        Assertions.assertTrue(errors.any { "missing" in it }, errors.toString())
        Assertions.assertFalse(errors.any { "right marker" in it }, errors.toString())
        Assertions.assertEquals(3, Files.readAllLines(invocations).size, "An unsaved member edit must invalidate the result")

        runInEdtAndWait {
            val settings = ProjectSettings.getInstance(project)
            settings.loadState(settings.state.also { it.predefinedMacros = mutableListOf("HIDE_LEFT=1") })
        }
        val withMacro = check(left, onlyLeft)
        Assertions.assertTrue(withMacro.any { "missing" in it }, withMacro.toString())
        Assertions.assertFalse(withMacro.any { "left marker" in it }, withMacro.toString())
        Assertions.assertEquals(4, Files.readAllLines(invocations).size, "Compiler settings must be part of the shared key")

        val replacement = wrapper.resolveSibling("replacement")
        Files.writeString(replacement, Files.readString(wrapper).replace("compile >>", "updated >>"))
        Assertions.assertEquals(Files.size(wrapper), Files.size(replacement))
        Assertions.assertTrue(replacement.toFile().setExecutable(true))
        Files.setLastModifiedTime(replacement, Files.getLastModifiedTime(wrapper))
        Files.move(replacement, wrapper, StandardCopyOption.REPLACE_EXISTING)

        Assertions.assertTrue(check(left, onlyLeft).any { "missing" in it })
        Assertions.assertEquals(
            listOf("compile", "compile", "compile", "compile", "updated"), Files.readAllLines(invocations),
            "Replacing the compiler without a VFS refresh must invalidate the result",
        )
    }

    @Test
    @EnabledOnOs(OS.LINUX, OS.MAC)
    fun moduleCommandsKeepTheMemberDirectoryWhenItCanShadowAConfiguredInclude(@TempDir temporary: Path) {
        // Cache reuse requires unaliased include paths; macOS can place JUnit's temp dir under /var.
        val external = temporary.toRealPath()
        val primary = source(
            "materials.slang",
            """
            module materials;
            __include "parts/left.slang";
            __include "more/right.slang";
            #include <config.slangh>
            int choice() { return CONFIG_VALUE; }
            """.trimIndent(),
        )
        val left = source("parts/left.slang", "implementing materials;\n")
        val right = source("more/right.slang", "implementing materials;\n")
        val (_, invocations) = countingCompiler(primary)
        Files.writeString(external.resolve("config.slangh"), "#define CONFIG_VALUE 1\n")
        val shadow = left.virtualFile.parent.toNioPath().resolve("config.slangh")
        Files.writeString(shadow, "#define CONFIG_VALUE missingFromMemberInclude\n")
        runInEdtAndWait {
            val settings = ProjectSettings.getInstance(primary.project)
            settings.loadState(settings.state.copy(additionalIncludePaths = mutableListOf(external.toString())))
        }

        val annotator = BatchDiagnosticsAnnotator(BatchDiagnostics.Run(), null)
        fun check(file: PsiFile): List<BatchDiagnosticsAnnotator.Problem> {
            val input = runReadActionBlocking { checkNotNull(annotator.collectInformation(file)) }
            val result = annotator.doAnnotate(input)
            Assertions.assertNull(result.failure)
            return result.problems
        }

        Assertions.assertTrue(check(primary).isEmpty())
        Assertions.assertTrue(check(right).isEmpty())
        Assertions.assertEquals(1, Files.readAllLines(invocations).size)
        Assertions.assertTrue(check(left).any { "missingFromMemberInclude" in it.message })
        Assertions.assertEquals(2, Files.readAllLines(invocations).size)

        for (index in 0..<3) {
            Files.createFile(right.virtualFile.parent.toNioPath().resolve("unrelated-$index"))
            Assertions.assertTrue(check(primary).isEmpty())
            Assertions.assertTrue(check(left).any { "missingFromMemberInclude" in it.message })
        }
        Assertions.assertEquals(2, Files.readAllLines(invocations).size, "Unrelated directory entries must not discard either reply")

        Files.delete(shadow)
        Assertions.assertTrue(check(left).isEmpty(), "An unrefreshed include removal must change the shared result")
        Assertions.assertEquals(3, Files.readAllLines(invocations).size)

        Files.writeString(shadow, "#define CONFIG_VALUE missingFromNewMemberInclude\n")
        Assertions.assertTrue(check(left).any { "missingFromNewMemberInclude" in it.message })
        Assertions.assertEquals(4, Files.readAllLines(invocations).size, "A previously missing candidate must be checked again")
    }

    @Test
    @EnabledOnOs(OS.LINUX, OS.MAC)
    fun largeSearchPathSharesTheCompileAndRechecksNewShadows(@TempDir temporary: Path) {
        val external = temporary.toRealPath()
        val memberPaths = List(8) { "part$it/source.slang" }
        val includes = memberPaths.joinToString("\n") { "__include \"$it\";" }
        val header = "audit-options.slangh"
        val primary = source(
            "large_paths.slang",
            "module large_paths;\n$includes\n#include <$header>\npublic int choice() { return CONFIG_VALUE; }\n",
        )
        val members = memberPaths.mapIndexed { index, path ->
            source(path, "implementing large_paths;\npublic int member$index() { return $index; }\n")
        }
        val (_, invocations) = countingCompiler(primary)
        val empty = List(260) { Files.createDirectory(external.resolve("empty-$it")) }
        val defaults = Files.createDirectory(external.resolve("defaults"))
        Files.writeString(defaults.resolve(header), "#define CONFIG_VALUE 1\n")
        val shadowed = Files.createDirectory(external.resolve("shadowed"))
        Files.writeString(shadowed.resolve(header), "/*" + "x".repeat(2200 * 1024) + "*/\n#error shadowed header\n")
        val settings = ProjectSettings.getInstance(primary.project)
        runInEdtAndWait {
            val paths = (empty + listOf(defaults, shadowed)).mapTo(mutableListOf<String?>(), Path::toString)
            settings.loadState(settings.state.copy(additionalIncludePaths = paths))
        }

        val annotator = BatchDiagnosticsAnnotator(BatchDiagnostics.Run(), null)
        fun check(file: PsiFile): List<BatchDiagnosticsAnnotator.Problem> {
            val input = runReadActionBlocking { checkNotNull(annotator.collectInformation(file)) }
            val result = annotator.doAnnotate(input)
            Assertions.assertNull(result.failure)
            return result.problems
        }

        for (file in listOf(primary) + members) {
            val problems = check(file)
            Assertions.assertTrue(problems.isEmpty(), "${file.name}: $problems")
        }
        Assertions.assertEquals(1, Files.readAllLines(invocations).size)

        Files.writeString(empty.first().resolve(header), "#define CONFIG_VALUE missingFromNewShadow\n")
        Assertions.assertTrue(check(members.last()).any { "missingFromNewShadow" in it.message })
        Assertions.assertTrue(check(primary).any { "missingFromNewShadow" in it.message })
        Assertions.assertEquals(2, Files.readAllLines(invocations).size)

        Files.delete(empty.first().resolve(header))
        Files.delete(defaults.resolve(header))
        Assertions.assertTrue(check(primary).any { "shadowed header" in it.message })
        Assertions.assertTrue(check(members.last()).any { "shadowed header" in it.message })
        Assertions.assertEquals(4, Files.readAllLines(invocations).size, "A selected header beyond the inventory budget needs fresh checks")
    }

    @Test
    @EnabledOnOs(OS.LINUX, OS.MAC)
    fun commitCompilerRetriesRevalidateSourceSettingsExecutableAndUnrefreshedDependencies(@TempDir temporary: Path) {
        val external = temporary.toRealPath()
        val original = "import support;\nint f() { return helper() + OPTION; }\n"
        val file = source("root.slang", original)
        val (wrapper, invocations) = countingCompiler(file)
        val preferred = Files.createDirectory(external.resolve("preferred"))
        val fallback = Files.createDirectory(external.resolve("fallback"))
        Files.writeString(fallback.resolve("support.slang"), "#include \"values.slangh\"\npublic int helper() { return VALUE; }\n")
        val values = Files.writeString(fallback.resolve("values.slangh"), "#define VALUE 0\n")
        runInEdtAndWait {
            val settings = ProjectSettings.getInstance(file.project)
            settings.loadState(settings.state.copy(
                additionalIncludePaths = mutableListOf(preferred.toString(), fallback.toString()),
                predefinedMacros = mutableListOf("OPTION=1"),
            ))
        }

        Assertions.assertTrue(analyze(file).isEmpty())
        Assertions.assertTrue(analyze(file).isEmpty())
        Assertions.assertEquals(1, Files.readAllLines(invocations).size)

        Files.writeString(values, "#define VALUE missingFromHeader\n")
        Assertions.assertTrue(analyze(file).any { "missingFromHeader" in it.description })
        Assertions.assertTrue(analyze(file).any { "missingFromHeader" in it.description })
        Assertions.assertEquals(2, Files.readAllLines(invocations).size)

        Files.writeString(preferred.resolve("support.slang"), "public int helper() { return 7; }\n")
        Assertions.assertTrue(analyze(file).isEmpty(), "A new preferred disk candidate must supersede the old import")
        Assertions.assertEquals(3, Files.readAllLines(invocations).size)

        edit(file, original.replace("helper()", "missingFromEditor"))
        Assertions.assertTrue(analyze(file).any { "missingFromEditor" in it.description })
        Assertions.assertEquals(4, Files.readAllLines(invocations).size)
        edit(file, original)
        Assertions.assertTrue(analyze(file).isEmpty())
        Assertions.assertEquals(4, Files.readAllLines(invocations).size, "Identical compiler input can have a new document stamp")

        runInEdtAndWait {
            val settings = ProjectSettings.getInstance(file.project)
            settings.loadState(settings.state.copy(predefinedMacros = mutableListOf()))
        }
        Assertions.assertTrue(analyze(file).any { "OPTION" in it.description })
        Assertions.assertEquals(5, Files.readAllLines(invocations).size)

        val displacedCompiler = wrapper.resolveSibling("displaced")
        Files.move(wrapper, displacedCompiler)
        Assertions.assertTrue(analyze(file).any { "Slang compiler not found" in it.description })
        Files.writeString(wrapper, Files.readString(displacedCompiler).replace("compile >>", "updated >>"))
        Assertions.assertTrue(wrapper.toFile().setExecutable(true))
        Assertions.assertTrue(analyze(file).any { "OPTION" in it.description })
        Assertions.assertEquals("updated", Files.readAllLines(invocations).last())
    }

    @Test
    fun warningSeverityIsPreserved() {
        val file = source("warning.slang", "#warning review this\nint f(){return 0;}\n")
        val warnings = analyze(file)
        Assertions.assertTrue(
            warnings.any { warning ->
                warning.severity === HighlightSeverity.WARNING && warning.description.contains("review this")
            },
            warnings.toString())
    }

    @Test
    fun editorHighlightingDoesNotLaunchBatchCompiler() {
        val file = source("editor.slang", "int f(){return 0;}\n")
        runInEdtAndWait {
            fixture!!.configureFromExistingVirtualFile(file.virtualFile)
            Assertions.assertNull(BatchDiagnosticsAnnotator().collectInformation(file, fixture!!.editor, false))
        }
    }

    @Test
    fun unavailableServerIsNotReportedAsSuccessfulBatchAnalysis() {
        runInEdtAndWait {
            fixture!!.enableInspections(InconsistentNamingInspection(), UnusedSymbolsInspection())
        }
        val file = source("names.slang", "int BadName(int BadParameter){return BadParameter;}\n")
        val naming = NamingAnnotator()
        val unused = UnusedSymbolsAnnotator()
        val namingInput = runReadActionBlocking { naming.collectInformation(file) }
        val unusedInput = runReadActionBlocking { unused.collectInformation(file) }
        Assertions.assertNotNull(namingInput)
        Assertions.assertNotNull(unusedInput)
        Assertions.assertTimeout(Duration.ofSeconds(1)) {
            Assertions.assertNotNull(checkNotNull(naming.doAnnotate(checkNotNull(namingInput))).failure)
            Assertions.assertNotNull(checkNotNull(unused.doAnnotate(checkNotNull(unusedInput))).failure)
        }
    }

    @Test
    fun cancelledBatchDoesNotReportSuccess() {
        val file = source("cancel.slang", "int f(){return 0;}\n")
        val input = runReadActionBlocking { BatchDiagnosticsAnnotator().collectInformation(file) }
        val indicator = ProgressIndicatorBase()
        indicator.cancel()
        Assertions.assertThrows<ProcessCanceledException?>(ProcessCanceledException::class.java) {
            ProgressManager.getInstance()
                .runProcess<BatchDiagnosticsAnnotator.Result>(
                    { BatchDiagnosticsAnnotator().doAnnotate(checkNotNull(input)) }, indicator)
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun streamsCompilerInputWithTheSameUtf8Bytes() {
        val path = Path.of(fixture!!.tempDirPath, "stdin.bin")
        val command = GeneralCommandLine("/bin/sh").withParameters("-c", "cat > \"$1\"", "capture-stdin", path.toString())
        val source = "a".repeat(8191) + "🧪\n\uD800" + "é".repeat(12_000)

        Assertions.assertEquals(0, Compiler.run(command, source, 5000).exitCode)
        Assertions.assertArrayEquals(source.toByteArray(Charsets.UTF_8), Files.readAllBytes(path))
        Assertions.assertEquals(0, Compiler.run(command, null, 5000).exitCode)
        Assertions.assertEquals(0L, Files.size(path))
    }

    @Test
    @Throws(Exception::class)
    fun unresponsiveCompilerTimesOutAndIsTerminated() {
        val marker = Path.of(fixture!!.tempDirPath, "timeout.pid")
        val failure = Assertions.assertThrows(IOException::class.java) { Compiler.run(unresponsiveCompiler(marker), "", 2000) }
        Assertions.assertTrue(failure.message!!.contains("timed out"), failure.message)
        assertProcessStopped(marker)
    }

    @Test
    @Throws(Exception::class)
    fun cancellingRunningCompilerTerminatesIt() {
        val marker = Path.of(fixture!!.tempDirPath, "cancel.pid")
        val command: GeneralCommandLine = unresponsiveCompiler(marker)
        val indicator = ProgressIndicatorBase()
        Executors.newSingleThreadExecutor().use { executor ->
            val task = executor.submit {
                ProgressManager.getInstance()
                    .runProcess(
                        {
                            try {
                                Compiler.run(command, "", 10000)
                            } catch (cancelled: ProcessCanceledException) {
                                throw cancelled
                            } catch (failure: Exception) {
                                throw RuntimeException(failure)
                            }
                        },
                        indicator)
            }
            try {
                Assertions.assertTimeoutPreemptively(Duration.ofSeconds(5)) {
                    // The child writes its PID to disk; wait only until it is safe to cancel it.
                    while (!Files.exists(marker) || Files.size(marker) == 0L) {
                        Thread.sleep(10)
                    }
                }
            } finally {
                indicator.cancel()
            }
            val failure = Assertions.assertThrows(ExecutionException::class.java) { task.get(5, TimeUnit.SECONDS) }
            Assertions.assertInstanceOf<ProcessCanceledException?>(ProcessCanceledException::class.java, failure.cause)
        }
        assertProcessStopped(marker)
    }

    private fun source(name: String, text: String): PsiFile {
        val result = AtomicReference<PsiFile>()
        runInEdtAndWait {
            result.set(fixture!!.addFileToProject(name, text))
        }
        return result.get()
    }

    private fun edit(file: PsiFile, text: String) {
        runInEdtAndWait {
            val manager = PsiDocumentManager.getInstance(fixture!!.project)
            val document = checkNotNull(manager.getDocument(file))
            WriteCommandAction.runWriteCommandAction(fixture!!.project) { document.replaceAllText(text) }
            manager.commitAllDocuments()
        }
    }

    private fun analyze(vararg files: PsiFile): MutableList<CodeSmellInfo> {
        val result = AtomicReference<MutableList<CodeSmellInfo>>()
        ProgressManager.getInstance()
            .runProcess(
                {
                    result.set(
                        CodeSmellDetector.getInstance(fixture!!.project).findCodeSmells(files.map { it.virtualFile }))
                },
                ProgressIndicatorBase())
        return result.get()
    }

    private fun countingCompiler(file: PsiFile): Pair<Path, Path> {
        val project = file.project
        val compiler = Compiler.forProject(project, file.virtualFile.toNioPath()).executable
        val installation = Files.createDirectory(Path.of(fixture!!.tempDirPath, "counting-sdk"))
        val invocations = installation.resolve("invocations.txt")
        fun quoted(path: Path) = "'" + path.toString().replace("'", "'\"'\"'") + "'"
        val wrapper = Files.writeString(
            installation.resolve("slangc"),
            "#!/bin/sh\nprintf '%s\\n' compile >> ${quoted(invocations)}\nexec ${quoted(compiler)} \"$@\"\n",
        )
        val server = Files.writeString(installation.resolve("slangd"), "Discovery fixture; never executed.")
        Assertions.assertTrue(wrapper.toFile().setExecutable(true))
        Assertions.assertTrue(server.toFile().setExecutable(true))
        runInEdtAndWait {
            val settings = ProjectSettings.getInstance(project)
            settings.loadState(settings.state.copy(explicitSlangdLocation = installation.toString()))
        }
        return wrapper to invocations
    }

    companion object {
        private fun unresponsiveCompiler(marker: Path): GeneralCommandLine {
            val java =
                Path.of(System.getProperty("java.home"), "bin", if (SystemInfo.isWindows) "java.exe" else "java")
                    .toString()
            val classpath =
                listOf(UnresponsiveDiagnosticProcess::class.java, Unit::class.java).joinToString(File.pathSeparator) {
                    type ->
                    checkNotNull(PathManager.getJarPathForClass(type)) { "No classpath entry for ${type.name}" }
                }
            return GeneralCommandLine(
                java, "-cp", classpath, UnresponsiveDiagnosticProcess::class.java.getName(), marker.toString())
        }

        @Throws(Exception::class)
        private fun assertProcessStopped(marker: Path) {
            Assertions.assertTrue(Files.exists(marker), "Test subprocess must actually start")
            val pid = Files.readString(marker).toLong()
            val process = ProcessHandle.of(pid)
            if (process.isPresent) {
                process.get().onExit().get(5, TimeUnit.SECONDS)
            }
        }
    }
}
