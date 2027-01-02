package slanglsp.build.engine

import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.util.SystemInfo
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.IndexingTestUtil
import com.intellij.testFramework.fixtures.CodeInsightTestFixture
import com.intellij.testFramework.runInEdtAndWait
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import slanglsp.SlangBundle.message
import slanglsp.TestDependencies
import slanglsp.analysis.DiskRevision
import slanglsp.build.BuildOptions
import slanglsp.build.MatrixLayout
import slanglsp.build.ShaderBuildSettings
import slanglsp.build.ShaderCompiler
import slanglsp.build.ShaderResult
import slanglsp.build.ShaderTarget
import slanglsp.build.ShaderVariant
import slanglsp.build.ValidationMode
import slanglsp.build.ValidationOutcome
import slanglsp.build.analysisSettings
import slanglsp.build.debugComputeShader
import slanglsp.build.recordedVariant
import slanglsp.build.targets.ShaderOutput
import slanglsp.build.validation.ShaderValidation
import slanglsp.compiler.Compiler
import slanglsp.compiler.CompilerOracle
import slanglsp.compiler.CompilerSourceOverlay
import slanglsp.compiler.command
import slanglsp.compiler.siblingCompiler
import slanglsp.editor.NativeServerSupport
import slanglsp.gpu.validation.PipelineArtifact
import slanglsp.gpu.validation.PipelineEntry
import slanglsp.gpu.validation.PipelineLink
import slanglsp.gpu.validation.buffers.description
import slanglsp.gpu.validation.problems
import slanglsp.gpu.validation.record
import slanglsp.gpu.validation.safety.SourceLines
import slanglsp.gpu.validation.safety.computeSafety
import slanglsp.gpu.validation.spirv.CompiledInterface
import slanglsp.gpu.validation.spirv.compiledInterface
import slanglsp.gpu.validation.spirv.problems
import slanglsp.replaceAllText
import slanglsp.settings.project.ProjectSettings

private const val SHADER = """[shader("compute")] [numthreads(1, 1, 1)] void dispatchMain() {}"""

@Timeout(45)
internal class ShaderCompilationTest {
    private lateinit var fixture: CodeInsightTestFixture
    private lateinit var target: ShaderTarget

    @BeforeEach
    fun setUp() {
        fixture = NativeServerSupport.isolatedFixture("ShaderCompilation")
        runInEdtAndWait {
            fixture.setUp()
            NativeServerSupport.configure(fixture, TestDependencies.slangd()) {
                val file = fixture.addFileToProject("src/main.slang", SHADER).virtualFile
                target = ShaderTarget(file, "dispatchMain", "compute", SHADER.indexOf("dispatchMain"))
                fixture.tempDirPath
            }
            val settings = ProjectSettings.getInstance(fixture.project)
            settings.setState(settings.state.copy(
                enableSearchingSubDirectoriesOfWorkspace = false,
                predefinedMacros = mutableListOf("BASE=1", "MODE=0"),
            ))
        }
    }

    @AfterEach
    fun tearDown() {
        runInEdtAndWait { fixture.tearDown() }
    }

    private fun edit(file: VirtualFile, text: String) {
        runInEdtAndWait {
            val document = checkNotNull(FileDocumentManager.getInstance().getDocument(file))
            WriteCommandAction.runWriteCommandAction(fixture.project) { document.replaceAllText(text) }
        }
    }

    @ParameterizedTest
    @EnumSource(ShaderOutput::class, names = ["WGSL", "GLSL", "HLSL"])
    fun generatedComputeLimitsUseEachValidatedTarget(format: ShaderOutput) = runBlocking(Dispatchers.IO) {
        val project = fixture.project
        val compiler = project.service<ShaderCompiler>()
        val source = SHADER.replace("1, 1, 1", "8, 4, 2")
        edit(target.file, source)
        val tool = checkNotNull(sourceTool(format))
        org.junit.jupiter.api.Assumptions.assumeTrue(tool in outputChecks(project, format, false).tools, "Requires $tool")
        val variant = ShaderVariant(target = format.id, profile = "", maxGroupZ = 1, maxInvocations = 63)
        val result = compiler.compile(target, variant, validation = true)
        assertEquals(ValidationOutcome.VERIFIED, result.outcome, result.log)
        assertEquals(2, result.diagnostics.size, "${format.id}: ${result.log} ${result.diagnostics}")
        assertTrue(result.diagnostics.none { it.error })
    }

    @Test
    fun debugRowsDoNotConsumeTheWorkgroupBudget() = runBlocking(Dispatchers.IO) {
        val project = fixture.project
        org.junit.jupiter.api.Assumptions.assumeTrue("spirv-val" in outputChecks(project, ShaderOutput.SPIRV, true).tools)
        val compiler = project.service<ShaderCompiler>()
        val variant = ShaderVariant(debugInfo = "-g2", maxInvocations = 63, maxSharedBytes = 127)
        for (limit in listOf(64, 32)) {
            val source = debugComputeShader(limit)
            edit(target.file, source)
            val current = target.copy(offset = source.indexOf(target.entry))
            val result = compiler.compile(current, variant, validation = true)
            assertEquals(ValidationOutcome.VERIFIED, result.outcome, result.log)
            assertEquals(1, result.diagnostics.count { it.message == message("safety.total", 64, 63) }, result.log)
            assertEquals(1, result.diagnostics.count { it.message == message("safety.bytes", 128, 127) }, result.log)
            val issues = result.diagnostics.filter { it.code == "SPIRV_BOUNDS" }
            assertEquals(limit == 64, "32–63" in result.log, result.log)
            if (limit == 64) {
                assertEquals(2423, issues.single().line)
                assertEquals(17, issues.single().column)
            } else assertTrue(issues.isEmpty())
        }
    }

    @Test
    fun computeBoundsAcrossDebugAndOptimizationLevels() = runBlocking(Dispatchers.IO) {
        val project = fixture.project
        org.junit.jupiter.api.Assumptions.assumeTrue("spirv-val" in outputChecks(project, ShaderOutput.SPIRV, true).tools)
        val compiler = project.service<ShaderCompiler>()
        for (limit in listOf(64, 32)) {
            val source = """
                // Unicode: λ
                RWStructuredBuffer<uint> outputData;
                groupshared uint values[32];
                [shader("compute")] [numthreads(64, 1, 1)]
                void dispatchMain(uint i : SV_GroupIndex) {
                    if (i < $limit) values[i] = i + 1;
                    GroupMemoryBarrierWithGroupSync();
                    outputData[i] = values[i & 31];
                }
            """.trimIndent()
            edit(target.file, source)
            val current = target.copy(offset = source.indexOf("dispatchMain"))
            for (debug in slanglsp.build.debugLevels) {
                for (optimization in slanglsp.build.optimizationLevels) {
                    val variant = ShaderVariant(debugInfo = debug, optimization = optimization)
                    val result = compiler.compile(current, variant, validation = true)
                    val context = "$debug $optimization: ${result.log}"
                    assertEquals(ValidationOutcome.VERIFIED, result.outcome, context)
                    assertEquals(limit == 64, "32–63" in result.log, context)
                    for ((_, line, column) in result.diagnostics.filter { it.code == "SPIRV_BOUNDS" }) {
                        assertEquals(64, limit)
                        assertEquals(6, line)
                        assertEquals(17, column)
                    }
                }
            }
        }
    }

    @Test
    fun embeddedMacroPointsToTheDefinitionAndSameLineAccessIsUnambiguous() = runBlocking(Dispatchers.IO) {
        val project = fixture.project
        org.junit.jupiter.api.Assumptions.assumeTrue("spirv-val" in outputChecks(project, ShaderOutput.SPIRV, true).tools)
        val compiler = project.service<ShaderCompiler>()
        for (macro in listOf(false, true)) {
            val source = """
                ${if (macro) "#define WRITE(k) values[k] = k + 1" else ""}
                RWStructuredBuffer<uint> outputData;
                groupshared uint values[32];
                [shader("compute")] [numthreads(64,1,1)]
                void dispatchMain(uint i:SV_GroupIndex) {
                    if (i < 32) values[i] = 0; if (i < 64) ${if (macro) "WRITE(i)" else "values[i] = i + 1"};
                    GroupMemoryBarrierWithGroupSync();
                    outputData[i] = values[i & 31];
                }
            """.trimIndent()
            edit(target.file, source)
            val current = target.copy(offset = source.indexOf(target.entry))
            val result = compiler.compile(current, ShaderVariant(debugInfo = "-g2"), validation = true)
            assertEquals(ValidationOutcome.VERIFIED, result.outcome, result.log)
            val issue = checkNotNull(result.diagnostics.singleOrNull { it.code == "SPIRV_BOUNDS" }) { result.log }
            val line = if (macro) 1 else 6
            assertEquals(line, issue.line)
            assertEquals(source.lines()[line - 1].lastIndexOf("values") + 1, issue.column)
        }
    }

    @Test
    fun inlinedWorkgroupAccessUsesExactHeaderAndUnicodeColumn() = runBlocking(Dispatchers.IO) {
        val project = fixture.project
        org.junit.jupiter.api.Assumptions.assumeTrue("spirv-val" in outputChecks(project, ShaderOutput.SPIRV, true).tools)
        val source = """
            RWStructuredBuffer<uint> outputData;
            groupshared uint values[32];
            #include "write.slangh"
            [shader("compute")] [numthreads(64,1,1)]
            void dispatchMain(uint i:SV_GroupIndex) {
                writeValue(i);
                GroupMemoryBarrierWithGroupSync();
                outputData[i] = values[i & 31];
            }
        """.trimIndent()
        lateinit var header: VirtualFile
        runInEdtAndWait {
            header = fixture.addFileToProject("src/write.slangh", "void writeValue(uint i) {}").virtualFile
        }
        val code = "void writeValue(uint i){ /* λ🪐 */ values[i]=i+1; }"
        edit(header, code)
        edit(target.file, source)
        val current = target.copy(offset = source.indexOf(target.entry))
        val variant = ShaderVariant(debugInfo = "-g2", optimization = "-O3")
        val compiler = project.service<ShaderCompiler>()
        val result = compiler.compile(current, variant, validation = true)
        assertEquals(ValidationOutcome.VERIFIED, result.outcome, result.log)
        val issue = checkNotNull(result.diagnostics.singleOrNull { it.code == "SPIRV_BOUNDS" }) { result.log }
        assertEquals(header, issue.file)
        assertEquals(code.indexOf("values") + 1, issue.column)
        edit(header, code.replace("values[i]", "if (i < 32) values[i]"))
        val repaired = compiler.compile(current, variant, validation = true)
        assertEquals(ValidationOutcome.VERIFIED, repaired.outcome, repaired.log)
        assertFalse("32–63" in repaired.log)
    }

    @ParameterizedTest
    @EnumSource(ShaderOutput::class, names = ["HLSL", "DXIL"])
    fun dxilControlFlowAndConflictsUseActualOperations(format: ShaderOutput) = runBlocking(Dispatchers.IO) {
        val project = fixture.project
        val checks = outputChecks(project, format, true)
        org.junit.jupiter.api.Assumptions.assumeTrue("dxc" in checks.tools && (format == ShaderOutput.HLSL || "dxv" in checks.tools))
        val compiler = project.service<ShaderCompiler>()
        val variant = ShaderVariant(target = format.id, profile = "sm_6_6")
        val barrier = "GroupMemoryBarrierWithGroupSync();"
        for ((body, expected) in listOf(
            "if (i < 32) return; $barrier outputData[i] = i;" to message("safety.barrier", 32, 64),
            "values[i & 31] = i; outputData[i] = values[i & 31];" to message("safety.race", 0, 32),
            "if (i < 32) values[i] = i; $barrier outputData[i] = values[i & 31];" to null,
            "outputData[i] = 1u << i;" to null,
        )) {
            val source = """
                RWStructuredBuffer<uint> outputData;
                groupshared uint values[32];
                [shader("compute")] [numthreads(64,1,1)]
                void dispatchMain(uint i:SV_GroupIndex) { $body }
            """.trimIndent()
            edit(target.file, source)
            val result = compiler.compile(target.copy(offset = source.indexOf(target.entry)), variant, validation = true)
            assertEquals(ValidationOutcome.VERIFIED, result.outcome, result.log)
            if (expected == null) assertFalse("DXIL analysis:" in result.log, result.log)
            else assertTrue(expected in result.log, "$body: ${result.log}")
        }
    }

    @ParameterizedTest
    @EnumSource(ShaderOutput::class, names = ["SPIRV", "GLSL", "HLSL", "DXIL", "WGSL", "SPIRV_ASM"])
    fun artifactBoundsAndRepairAcrossBackends(format: ShaderOutput) = runBlocking(Dispatchers.IO) {
        val project = fixture.project
        val checks = outputChecks(project, format, true)
        val required = when (format) {
            ShaderOutput.DXIL -> setOf("dxc", "dxv")
            ShaderOutput.HLSL -> setOf("dxc")
            ShaderOutput.GLSL -> setOf("glslangValidator", "spirv-val")
            ShaderOutput.WGSL -> setOf("naga", "spirv-val")
            ShaderOutput.SPIRV_ASM -> setOf("spirv-as", "spirv-val")
            else -> setOf("spirv-val")
        }
        org.junit.jupiter.api.Assumptions.assumeTrue(checks.tools.keys.containsAll(required), "Requires $required")
        val compiler = project.service<ShaderCompiler>()
        val variant = ShaderVariant(
            target = format.id, profile = when (format) {
                ShaderOutput.DXIL -> "sm_6_6"
                ShaderOutput.SPIRV, ShaderOutput.SPIRV_ASM -> "spirv_1_5"
                else -> ""
            },
            debugInfo = if (format == ShaderOutput.SPIRV) "-g1" else "-g2", maxSharedBytes = 127, maxInvocations = 63,
        )
        for (limit in listOf(64, 32)) {
            val source = """
                RWStructuredBuffer<uint> outputData;
                groupshared uint values[32];
                [shader("compute")] [numthreads(64,1,1)]
                void dispatchMain(uint i : SV_GroupIndex) {
                    if (i < $limit) values[i] = i + 1;
                    GroupMemoryBarrierWithGroupSync();
                    outputData[i] = values[i & 31];
                }
            """.trimIndent()
            edit(target.file, source)
            val current = target.copy(offset = source.indexOf(target.entry))
            val result = compiler.compile(current, variant, validation = true)
            assertEquals(ValidationOutcome.VERIFIED, result.outcome, result.log)
            assertEquals(limit == 64, "32–63" in result.log, result.log)
            assertEquals(1, result.diagnostics.count { it.message == message("safety.total", 64, 63) })
            assertEquals(1, result.diagnostics.count { it.message == message("safety.bytes", 128, 127) }, result.log)
            val issues = result.diagnostics.filter { it.code?.endsWith("_BOUNDS") == true }
            if (limit == 32 || format == ShaderOutput.WGSL) assertTrue(issues.isEmpty())
            else {
                assertEquals(1, issues.size, result.log)
                assertEquals(5, issues.single().line)
                assertEquals(17, issues.single().column)
            }
        }
    }

    @Test
    fun validatedComputeSafetyTracksUnsavedEditsAndExactArtifacts() = runBlocking(Dispatchers.IO) {
        val project = fixture.project
        if ("spirv-val" !in outputChecks(project, ShaderOutput.SPIRV, true).tools) {
            org.junit.jupiter.api.Assumptions.abort<Unit>("Requires spirv-val")
        }
        val compiler = project.service<ShaderCompiler>()
        val source = """
            RWStructuredBuffer<uint> outputData;
            groupshared uint values[32];
            [shader("compute")] [numthreads(64, 1, 1)]
            void dispatchMain(uint i : SV_GroupIndex) {
                if (i < 64) values[i] = i + 1;
                GroupMemoryBarrierWithGroupSync();
                outputData[i] = values[i & 31];
            }
        """.trimIndent()
        target = target.copy(offset = source.indexOf("dispatchMain"))
        val variant = ShaderVariant(debugInfo = "-g2", maxGroupX = 32, maxInvocations = 32, maxSharedBytes = 127)
        edit(target.file, source)
        val result = compiler.compile(target, variant)
        val binary = checkNotNull(result.output) { result.log }
        try {
            assertEquals(ValidationOutcome.VERIFIED, result.outcome, result.log)
            assertTrue("32–63" in result.log, result.log)
            val issue = result.diagnostics.singleOrNull { it.code == "SPIRV_BOUNDS" }
            assertEquals(5, issue?.line, result.diagnostics.toString())
            assertEquals(17, issue?.column)
            assertEquals(23, issue?.endColumn)
            assertEquals(4, result.diagnostics.count { !it.error })
            val bytes = Files.readAllBytes(binary)
            val other = "/other/main.slang"
            val wrong = checkNotNull(computeSafety(bytes, target.entry, other, mapOf(other to SourceLines(source))))
            assertEquals(-1, wrong.findings.single().offset)
            assertTrue(wrong.limits(ShaderVariant()).isEmpty())
            assertNull(computeSafety(bytes.copyOf(bytes.size - 4).also { it[0] = 0 }, target.entry, ""))
        } finally {
            Files.deleteIfExists(binary)
        }
        val stripped = compiler.compile(target, ShaderVariant(), validation = true)
        assertTrue("32–63" in stripped.log, stripped.log)
        assertTrue(stripped.diagnostics.none { it.code == "SPIRV_BOUNDS" })
        edit(target.file, source.replace("i < 64", "i < 32"))
        val repaired = compiler.compile(target, variant.copy(maxGroupX = 64, maxInvocations = 64, maxSharedBytes = 128), validation = true)
        assertEquals(ValidationOutcome.VERIFIED, repaired.outcome, repaired.log)
        assertFalse("32–63" in repaired.log)
        assertTrue(repaired.diagnostics.isEmpty(), repaired.diagnostics.toString())
        for ((body, witness) in listOf(
            "outputData[i] = 12u / i;" to message("safety.division", "0"),
            "outputData[i] = 1u << i;" to message("safety.shift", "32–63"),
            "if (i < 32) return; GroupMemoryBarrierWithGroupSync(); outputData[i] = i;" to message("safety.barrier", 32, 64),
            "values[i & 31] = i; outputData[i] = values[i & 31];" to message("safety.race", 0, 32),
        )) {
            edit(target.file, source.substringBefore("if (i") + body + "\n}")
            val checked = compiler.compile(target, ShaderVariant(), validation = true)
            assertEquals(ValidationOutcome.VERIFIED, checked.outcome, checked.log)
            assertTrue(witness in checked.log, "$body: ${checked.log}")
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    @EnabledIfSystemProperty(named = "os.arch", matches = "amd64|x86_64")
    fun persistentCompilerMatchesFreshSessionsAcrossEditsAndRestarts() = runBlocking(Dispatchers.IO) {
        val project = fixture.project
        val host = Path.of(checkNotNull(System.getProperty("slang.test.worker")))
        val worker = CompilerWorker(project, host)
        val variant = ShaderVariant(defines = listOf("FACTOR=2"))
        lateinit var header: VirtualFile
        runInEdtAndWait {
            project.service<ShaderBuildSettings>().options = BuildOptions(validation = ValidationMode.OFF)
            header = fixture.addFileToProject("value.slangh", "#define VALUE 3\n").virtualFile
            FileDocumentManager.getInstance().saveAllDocuments()
        }
        edit(target.file, """
            #include "value.slangh"
            RWStructuredBuffer<uint> data;
            [shader("compute")] [numthreads(1,1,1)]
            void dispatchMain() { data[0] = VALUE * FACTOR; }
        """.trimIndent())
        suspend fun compare(options: ShaderVariant = variant): ShaderResult {
            project.service<ShaderCompiler>().worker.stop()
            val expected = compileShader(project, target, options, validation = true, reflect = true)
            val requests = worker.requests
            val actual = compileShader(project, target, options, validation = true, reflect = true, worker = worker)
            assertEquals(requests + 1, worker.requests)
            assertTrue(worker.process?.isAlive == true, "Worker was discarded during compilation")
            assertEquals(expected.outcome, actual.outcome)
            assertEquals(expected.diagnostics, actual.diagnostics)
            assertEquals(expected.outputDigest, actual.outputDigest)
            assertEquals(expected.inputs, actual.inputs)
            return actual
        }
        try {
            val first = compare()
            assertTrue(first.success && first.completeInputs && first.shaderInterface != null) { first.toString() }
            assertTrue(target.file.toNioPath().resolveSibling(header.name) in first.lookupMisses)
            val original = checkNotNull(worker.process)
            edit(header, "#define VALUE 7\n")
            val second = compare()
            assertTrue(second.success && second.outputDigest != first.outputDigest)
            edit(header, "#define VALUE unknown\n")
            assertEquals(ValidationOutcome.SOURCE_ERROR, compare().outcome)
            edit(header, "#define VALUE 3\n")
            assertEquals(first.outputDigest, compare().outputDigest)
            assertEquals(original, worker.process)
            original.destroyForcibly().waitFor()
            assertTrue(compare(variant.copy(optimization = "-O3", emitSpirvDirectly = true)).success)
            assertTrue(checkNotNull(worker.process).isAlive)
            val timed = CompilerWorker(project, host, 1.milliseconds)
            try {
                val failure = runCatching { compileShader(project, target, variant, validation = true, worker = timed) }
                assertTrue(failure.exceptionOrNull() is IOException)
                assertEquals(1, timed.requests)
                assertNull(timed.process)
            } finally {
                timed.stop(dispose = true)
            }
        } finally {
            worker.stop(dispose = true)
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    @EnabledIfSystemProperty(named = "os.arch", matches = "amd64|x86_64")
    fun workerProductsMatchSlangcAndCancellationReapsTheChild(@TempDir directory: Path) = runBlocking(Dispatchers.IO) {
        val host = Path.of(checkNotNull(System.getProperty("slang.test.worker")))
        val project = fixture.project
        val worker = CompilerWorker(project, host)
        val source = directory.resolve("matrix shader.slang")
        val shader = """
            struct Params { float2x3 matrix; };
            StructuredBuffer<Params> params;
            RWStructuredBuffer<float> values;
            [shader("compute")] [numthreads(1,1,1)]
            void main(uint3 tid : SV_DispatchThreadID) { values[tid.x] = params[tid.x].matrix[1][2]; }
        """.trimIndent()
        Files.writeString(source, shader)
        val compiler = Compiler.forProject(project, source)
        val formats = ShaderOutput.entries.filter { it.id in setOf("spirv", "hlsl", "glsl", "wgsl", "cuda", "cpp", "metal") }
        try {
            for (format in formats) {
                val configurations = mutableListOf(listOf("-O0"), listOf("-O3", "-g1", "-matrix-layout-row-major"))
                if (format == ShaderOutput.SPIRV) configurations.addAll(listOf(listOf("-g2"), listOf("-g3")))
                for (flags in configurations) {
                    val command = compiler.command(directory).withParameters(
                        "-enable-machine-readable-diagnostics", "-entry", "main", "-stage", "compute", "-target", format.id,
                    ).withParameters(flags)
                    if (format == ShaderOutput.SPIRV) command.addParameters("-profile", "spirv_1_5")
                    val output = directory.resolve("shader.${format.suffix}")
                    command.addParameters("-o", output.toString(), "--", source.toString())
                    val cli = CompilerOracle.run(command, null, 10000)
                    assertEquals(0, cli.exitCode, cli.stderr)
                    val expected = Files.readAllBytes(output)
                    Files.delete(output)
                    val reply = worker.compile(Path.of(TestDependencies.slangd()), command.parametersList.list, emptyMap())
                    assertEquals(cli.stderr, reply.diagnostics.stderr, format.id)
                    assertArrayEquals(expected, Files.readAllBytes(output), format.id)
                    assertEquals(setOf(source), reply.reads)
                }
            }
            worker.stop()
            val starts = worker.requests
            val job = launch { compileShader(project, target, ShaderVariant(), validation = true, worker = worker) }
            val process = withTimeout(5.seconds) {
                while (worker.process == null && job.isActive) delay(1.milliseconds)
                checkNotNull(worker.process)
            }
            job.cancelAndJoin()
            assertFalse(process.isAlive)
            assertEquals(starts + 1, worker.requests)
        } finally {
            worker.stop(dispose = true)
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    @EnabledIfSystemProperty(named = "os.arch", matches = "amd64|x86_64")
    fun workerRoutingAndDiagnosticParityAcrossAllTargets() = runBlocking(Dispatchers.IO) {
        val worker = CompilerWorker(fixture.project, Path.of(checkNotNull(System.getProperty("slang.test.worker"))))
        try {
            for (valid in listOf(true, false)) {
                if (!valid) edit(target.file, SHADER.replace("{}", "{ missingDispatch(); }"))
                for (format in ShaderOutput.entries) {
                    if (valid && !format.frontendOnly) continue
                    val profile = if (format == ShaderOutput.SPIRV) "spirv_1_5" else format.profiles.first()
                    val options = ShaderVariant(target = format.id, profile = profile)
                    val starts = worker.requests
                    val result = compileShader(fixture.project, target, options, validation = true, worker = worker)
                    assertEquals(starts + 1, worker.requests, format.id)
                    if (!valid) assertTrue(result.diagnostics.any { it.code == "E30015" && it.file == target.file }, format.id)
                    assertEquals(valid, result.success, format.id)
                    assertNull(result.output)
                }
            }
        } finally {
            worker.stop(dispose = true)
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    @EnabledIfSystemProperty(named = "os.arch", matches = "amd64|x86_64")
    fun workerInvalidatesOnShadowingAndStopsOnTrustRevocation() = runBlocking(Dispatchers.IO) {
        val project = fixture.project
        val compiler = project.service<ShaderCompiler>()
        compiler.awaitDependencies()
        val worker = CompilerWorker(project, Path.of(checkNotNull(System.getProperty("slang.test.worker"))))
        compiler.worker = worker
        runInEdtAndWait {
            project.service<ShaderBuildSettings>().options = BuildOptions(validation = ValidationMode.OFF)
            fixture.addFileToProject("value.slangh", "#define VALUE 1\n")
            FileDocumentManager.getInstance().saveAllDocuments()
        }
        edit(target.file, "#include \"value.slangh\"\n" + SHADER.replace("{}", "{ uint a = VALUE; }"))
        val variant = ShaderVariant()
        val result = compiler.compile(target, variant, validation = true)
        assertTrue(result.success && result.completeInputs, result.log)
        assertEquals(1, worker.requests)
        val child = checkNotNull(worker.process)
        compiler.compile(target, variant, validation = true)
        assertEquals(1, worker.requests)
        runInEdtAndWait {
            fixture.addFileToProject("src/value.slangh", "#define VALUE invalidName\n")
        }
        val shadowed = compiler.compile(target, variant, validation = true)
        assertEquals(ValidationOutcome.SOURCE_ERROR, shadowed.outcome, shadowed.log)
        assertEquals(2, worker.requests)
        assertEquals(child, worker.process)
        runInEdtAndWait { TrustedProjects.setProjectTrusted(project, false) }
        try {
            withTimeout(5.seconds) {
                while (child.isAlive) delay(10.milliseconds)
            }
            assertNull(worker.process)
            val denied = try {
                compiler.compile(target, variant, validation = true)
                false
            } catch (_: IOException) {
                true
            }
            assertTrue(denied)
            assertEquals(2, worker.requests)
        } finally {
            runInEdtAndWait { TrustedProjects.setProjectTrusted(project, true) }
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    @EnabledIfSystemProperty(named = "os.arch", matches = "amd64|x86_64")
    fun workerRejectsMalformedRepliesWithoutLaunchingSlangc(@TempDir directory: Path) = runBlocking(Dispatchers.IO) {
        val host = directory.resolve("worker")
        val marker = directory.resolve("started")
        val options = ShaderVariant()
        val project = fixture.project
        suspend fun reject(script: String) = withContext(Dispatchers.IO) {
            Files.deleteIfExists(marker)
            Files.writeString(host, "#!/bin/sh\ntouch started\n$script\n")
            check(host.toFile().setExecutable(true))
            val worker = CompilerWorker(project, host)
            try {
                val starts = worker.requests
                val result = runCatching { compileShader(project, target, options, validation = true, worker = worker) }
                assertTrue(result.exceptionOrNull() is IOException)
                assertEquals(starts + 1, worker.requests)
                assertTrue(Files.exists(marker))
                assertNull(worker.process)
            } finally {
                worker.stop(dispose = true)
            }
        }
        reject("exit 1")
        reject("""printf '\177\377\377\377'""")
        reject("""printf '\000\000\000\017SLG\003\000\000\000\0072026.22\000\000\000\010SLG\003\000\000\000\002'""")
    }

    @Test
    fun sdkUpdatesWorkWithoutACompilerExecutable(@TempDir directory: Path) = runBlocking(Dispatchers.IO) {
        val project = fixture.project
        val compiler = project.service<ShaderCompiler>()
        val server = Path.of(TestDependencies.slangd())
        val installations = mutableListOf(server)
        System.getProperty("slang.test.sdkRoots")?.split(java.io.File.pathSeparator)?.forEach {
            installations.add(Path.of(it).resolve("bin").resolve(if (SystemInfo.isWindows) "slangd.exe" else "slangd"))
        }
        val sdk = directory.resolve("sdk")
        Files.createDirectory(sdk)
        val localServer = sdk.resolve(server.fileName)
        val library = sdk.resolve(System.mapLibraryName("slang-compiler"))
        val starts = compiler.worker.requests
        for (installation in installations) {
            compiler.worker.stop()
            Files.copy(installation, localServer, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            Files.copy(compilerSdk(installation).path, library, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            runInEdtAndWait {
                val settings = ProjectSettings.getInstance(project)
                settings.setState(settings.state.copy(
                    explicitSlangdLocation = sdk.toString(), shaderBuilds = BuildOptions(validation = ValidationMode.OFF),
                ))
            }
            assertFalse(Files.exists(Compiler.siblingCompiler(localServer)))
            edit(target.file, "$SHADER\n// ${installation.parent.parent.fileName}\n")
            val variant = ShaderVariant(debugInfo = "-g2")
            val built = compiler.compile(target, variant)
            val output = checkNotNull(built.output) { built.log }
            try {
                assertTrue(built.success && built.completeInputs && built.shaderInterface != null, built.log)
                assertTrue(Files.size(output) > 20)
            } finally {
                Files.deleteIfExists(output)
            }
            val child = checkNotNull(compiler.worker.process)
            val source = Files.writeString(directory.resolve("checks.slang"), "// saved\n").toRealPath()
            val analysis = Compiler.forProject(project, source)
            val broken = analysis.analyze(source, 5000, snapshots = mapOf(source to "int f(){return unknownValue;}"))
            assertEquals(1, broken.exitCode)
            assertTrue("unknownValue" in broken.stderr, broken.stderr)
            val snapshots = mapOf(source to "module checks;\npublic interface Contract {}\npublic struct Foo : Contract {}\n")
            val expanded = analysis.analyze(source, 5000, CompilerOperation.PREPROCESS, snapshots = snapshots)
            assertTrue("Contract" in expanded.stdout && expanded.stderr.isEmpty(), expanded.stderr)
            for (operation in listOf(CompilerOperation.MODULE, CompilerOperation.WITNESSES)) {
                val depfile = source.resolveSibling("checks.d")
                val result = analysis.analyze(source, 5000, operation, snapshots = snapshots, depfile = depfile)
                assertEquals(0, result.exitCode, result.stderr)
                assertTrue(source in CompilerSourceOverlay.dependencies(depfile, source.parent))
                assertTrue(Files.size(directory.resolve("checks.slang-module")) > 0)
                assertEquals(operation == CompilerOperation.WITNESSES, "LOWER-TO-IR" in result.stderr)
            }
            assertEquals(0, analysis.analyze(source, 5000, snapshots = snapshots).exitCode)
            edit(target.file, SHADER.replace("{}", "{ broken(); }"))
            for (format in ShaderOutput.entries) {
                val options = ShaderVariant(target = format.id, profile = format.profiles.first())
                val error = compiler.compile(target, options, validation = true)
                assertTrue(error.diagnostics.any { it.file == target.file && it.code == "E30015" }) {
                    "$installation ${format.id}: ${error.log}"
                }
            }
            edit(target.file, "$SHADER\n")
            assertTrue(compiler.compile(target, variant, validation = true).success)
            assertEquals(child, compiler.worker.process)
            compiler.worker.stop()
            child.waitFor()
        }
        assertTrue(compiler.worker.requests > starts)
    }

    @Test
    fun recognizedTargetsAndAliasesMatchInstalledCompiler() = runBlocking(Dispatchers.IO) {
        val settings = analysisSettings(fixture.project, ShaderVariant())
        val compiler = Compiler.forProject(fixture.project, target.file.toNioPath(), settings)
        val command = GeneralCommandLine(Compiler.siblingCompiler(compiler.executable).toString(), "-h", "target")
        val help = CompilerOracle.run(command, null, 10.seconds.inWholeMilliseconds.toInt())
        assertEquals(0, help.exitCode, help.stderr)
        val names = help.stdout.lineSequence()
            .filter { it.startsWith("  ") && ':' in it }
            .map { it.substringBefore(':').trim().split(", ") }
            .toList()
        assertEquals(33, names.size, help.stdout)
        assertEquals(names.associate { it.first() to it.drop(1) }, ShaderOutput.entries.associate { it.id to it.aliases })
    }

    @Test
    fun everyTargetReportsSourceErrors() = runBlocking(Dispatchers.IO) {
        edit(target.file, SHADER.replace("{}", "{ missingDispatch(); }"))
        for (format in ShaderOutput.entries) {
            val profile = format.profiles.first()
            val variant = ShaderVariant(target = format.id, profile = profile)
            val result = compileShader(fixture.project, target, variant, validation = true)
            assertFalse(result.success, format.id)
            assertFalse(result.unavailable, result.log)
            assertNull(result.output)
            assertTrue(
                result.diagnostics.any { it.file == target.file && it.error && "missingDispatch" in it.message },
                "${format.id}: ${result.log}",
            )
        }
    }

    @Test
    fun frontendTargetsNeverPublishAnArtifact() = runBlocking(Dispatchers.IO) {
        for (format in ShaderOutput.entries.filter { it.frontendOnly }) {
            val variant = ShaderVariant(target = format.id, profile = "")
            val result = compileShader(fixture.project, target, variant, validation = false)
            assertTrue(result.success && result.frontendOnly && result.checkSkipped, "${format.id}: ${result.log}")
            assertEquals(message("build.check.frontend", format.id), result.checkSummary)
            assertNull(result.output)
            assertNull(result.shaderInterface)
        }
    }

    @Test
    fun eachSelectableOutputDistinguishesMissingValidatorsFromUnsupportedChecks(@TempDir directory: Path) {
        val validators = mapOf(
            "spirv" to "spirv-val", "spirv-asm" to "spirv-as", "dxil" to "dxv", "dxil-asm" to "dxa",
            "dxbc" to "fxc", "hlsl" to "dxc", "glsl" to "glslangValidator", "wgsl" to "naga",
            "metal" to "xcrun", "metallib" to "xcrun", "cpp" to "clang++", "cuda" to "nvcc",
            "ptx" to "ptxas", "llvm-shader-ir" to "opt", "hpp" to "clang++", "cuh" to "nvcc",
        )
        val unsupported = setOf("dxbc-asm", "metallib-asm", "slangvm")
        val selectable = ShaderOutput.entries.filterNot { it.frontendOnly }
        assertEquals(validators.keys + unsupported, selectable.map { it.id }.toSet())
        val checks = OutputChecks(emptyMap())
        for (format in selectable) {
            val source = when (format) {
                ShaderOutput.SPIRV_ASM -> "; Version: 1.5\n"
                ShaderOutput.PTX -> ".version 8.8\n.target sm_75\n"
                ShaderOutput.HPP, ShaderOutput.CUH -> "#pragma once\n\nstruct Record {};"
                else -> "void dispatchMain() {}"
            }
            val binary = Files.writeString(directory.resolve("shader.${format.suffix}"), source)
            val variant = ShaderVariant(target = format.id, profile = format.profiles.first())
            val result = checks.checkOutput(fixture.project, format, binary, target, variant, ShaderResult(ValidationOutcome.COMPILED, emptyList()), false)
            val expected = if (format.id in unsupported) {
                message("build.check.unsupported", format.id)
            } else {
                message("build.check.missing", validators.getValue(format.id))
            }
            assertEquals(expected, result.checkSummary, format.id)
            assertTrue(result.success && result.checkSkipped && result.diagnostics.isEmpty(), result.log)
        }
    }

    @Test
    fun assemblyStageChecksRejectOnlyUnambiguousMismatches(@TempDir directory: Path) {
        for ((format, listing) in mapOf(
            ShaderOutput.METALLIB_ASM to "shader: file format metallib\n!air.kernel = !{!1}",
            ShaderOutput.DXBC_ASM to "cs_5_0\ndcl_thread_group 1, 1, 1\nret",
        )) {
            val path = Files.writeString(directory.resolve(format.id), listing)
            val partial = checkAssemblyStage(path, format, "compute") as CheckOutcome.Skipped
            assertEquals(message("build.check.stage.only", "compute"), partial.reason)
            assertTrue(checkAssemblyStage(path, format, "vertex") is CheckOutcome.Rejected)
            Files.writeString(path, "$listing\n$listing")
            assertTrue(checkAssemblyStage(path, format, "vertex") is CheckOutcome.Skipped)
        }
    }

    @Test
    fun validatesRealVmFramingAndRejectsCorruptLengths() = runBlocking(Dispatchers.IO) {
        val result = compileShader(fixture.project, target, ShaderVariant(target = "slangvm", profile = ""), validation = false)
        val path = checkNotNull(result.output) { result.log }
        try {
            assertTrue(checkVmContainer(path) is CheckOutcome.Accepted)
            val bytes = Files.readAllBytes(path)
            bytes.fill(0, 32, 36)
            Files.write(path, bytes)
            assertTrue(checkVmContainer(path) is CheckOutcome.Rejected)
            bytes[4] = 101
            Files.write(path, bytes)
            assertTrue(checkVmContainer(path) is CheckOutcome.Skipped)
        } finally {
            Files.deleteIfExists(path)
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun unavailableMetalBackendFallsBackOnlyForValidation() = runBlocking(Dispatchers.IO) {
        val variant = ShaderVariant(target = "metallib", profile = "")
        val result = compileShader(fixture.project, target, variant, validation = true)
        assertTrue(result.success && result.frontendOnly && result.retryCheck, result.log)
        assertTrue(message("build.engine.missing.metal") in result.log, result.log)
        assertNull(result.output)
    }

    @Test
    fun exactRecipeExcludesProjectDefaultsAndAppliesMatrixLayout() = runBlocking(Dispatchers.IO) {
        val options = listOf("-entry", target.entry, "-target", "spirv", "-profile", "spirv_1_5",
            "-matrix-layout-column-major", "-emit-spirv-directly", "-g0", "-DMODE=2")
        val variant = checkNotNull(recordedVariant("Recorded", options, emptyList()))
        val source = target.file.toNioPath()
        val settings = analysisSettings(fixture.project, variant)
        val paths = Compiler.searchPaths(fixture.project, source, settings, listOf("unrelated"))
        assertTrue(paths.isEmpty())
        val compiler = Compiler.forProject(fixture.project, source, settings)
        val parameters = compiler.command(source.parent).parametersList.list
        assertTrue("-matrix-layout-column-major" in parameters)
        assertEquals(listOf("MODE=2"), compiler.macros)
        runInEdtAndWait {
            fixture.addFileToProject("src/adjacent.slangh", "#define ADJACENT 1\n")
            FileDocumentManager.getInstance().saveAllDocuments()
        }
        edit(target.file, "#include \"adjacent.slangh\"\n#if defined(BASE) || MODE != 2 || !ADJACENT\n#error wrong recipe\n#endif\n$SHADER")
        val result = compileShader(fixture.project, target, variant, validation = true)
        assertTrue(result.success, result.toString())
    }

    @Test
    fun exactRecipeStagesNestedLocalHeadersWithoutRecordedIncludePaths() = runBlocking(Dispatchers.IO) {
        val options = listOf("-entry", target.entry, "-target", "spirv", "-profile", "spirv_1_5")
        val variant = checkNotNull(recordedVariant("Recorded", options, emptyList()))
        val source = target.file.toNioPath()
        val settings = analysisSettings(fixture.project, variant)
        assertTrue(Compiler.searchPaths(fixture.project, source, settings).isEmpty())
        lateinit var bridge: VirtualFile
        lateinit var literal: VirtualFile
        lateinit var expanded: VirtualFile
        val stale = "#error stale header\n"
        runInEdtAndWait {
            val includes = "#include \"literal.slangh\"\n#define INNER \"expanded.slangh\"\n#include INNER\n"
            bridge = fixture.addFileToProject("src/local/bridge.slangh", includes).virtualFile
            literal = fixture.addFileToProject("src/local/literal.slangh", stale).virtualFile
            expanded = fixture.addFileToProject("src/local/expanded.slangh", stale).virtualFile
            FileDocumentManager.getInstance().saveAllDocuments()
        }
        edit(target.file, "#include \"local/bridge.slangh\"\n#if !FIRST || !SECOND\n#error missing headers\n#endif\n$SHADER")
        edit(literal, "#define FIRST 1\n")
        edit(expanded, "#define SECOND 1\n")
        val result = compileShader(fixture.project, target, variant, validation = true)
        assertTrue(result.success, result.toString())
        assertTrue(result.completeInputs, result.toString())
        assertEquals(setOf(target.file, bridge, literal, expanded), result.inputs)
        assertEquals(SHADER, Files.readString(source))
        assertEquals(stale, Files.readString(literal.toNioPath()))
        assertEquals(stale, Files.readString(expanded.toNioPath()))
    }

    @Test
    fun buildsUnsavedSourceAndNestedHeadersWithVariantAndProjectSettings() = runBlocking(Dispatchers.IO) {
        lateinit var bridge: VirtualFile
        lateinit var header: VirtualFile
        val saved = "#error stale header\n"
        runInEdtAndWait {
            bridge = fixture.addFileToProject("shared dir/bridge.slangh", "#include \"inner.slangh\"\n").virtualFile
            header = fixture.addFileToProject("shared dir/inner.slangh", saved).virtualFile
            fixture.addFileToProject("shared dir/inactive.slangh", "#error inactive\n")
            FileDocumentManager.getInstance().saveAllDocuments()
        }
        edit(target.file, "#include \"bridge.slangh\"\n$SHADER\n")
        edit(header, "#if BASE != 1 || MODE != 7\n#include \"inactive.slangh\"\n#endif\n#warning live\n")
        val variant = ShaderVariant(optimization = "-O2", defines = listOf("MODE=7"), includePaths = listOf(header.parent.path))
        val result = compileShader(fixture.project, target, variant, validation = false)
        val artifact = checkNotNull(result.output) { result.toString() }
        try {
            assertTrue(result.success, result.toString())
            assertTrue(artifact.startsWith(PathManager.getSystemDir()))
            assertTrue(artifact.toString().endsWith(".spv"))
            assertArrayEquals(byteArrayOf(3, 2, 35, 7), Files.newInputStream(artifact).use { it.readNBytes(4) })
            assertEquals(setOf(target.file, bridge, header), result.inputs)
            assertTrue(result.diagnostics.any { !it.error && it.file == header && "live" in it.message })
            assertEquals(SHADER, Files.readString(target.file.toNioPath()))
            assertEquals(saved, Files.readString(header.toNioPath()))
            val directory = target.file.toNioPath().parent
            assertEquals(listOf(target.file.toNioPath()), Files.list(directory).use { it.toList() })
        } finally {
            Files.deleteIfExists(artifact)
        }
    }

    @Test
    fun verifiedInputsSkipUnrelatedOverlaysButKeepEditedHeaders(@TempDir scratch: Path) = runBlocking(Dispatchers.IO) {
        lateinit var header: VirtualFile
        lateinit var entry: VirtualFile
        lateinit var unrelated: VirtualFile
        runInEdtAndWait {
            header = fixture.addFileToProject("src/used.slangh", "// header\n").virtualFile
            entry = fixture.addFileToProject("src/used.slang", "#include \"used.slangh\"\n$SHADER\n").virtualFile
            unrelated = fixture.addFileToProject("src/unrelated.slang", "// unrelated\n").virtualFile
            FileDocumentManager.getInstance().saveAllDocuments()
        }
        val inputs = setOf(entry, header)
        val paths = listOf(entry.parent.toNioPath())
        edit(unrelated, "#error unrelated\n")
        val clean = ShaderInputs(entry, paths, scratch, inputs)
        assertTrue(clean.snapshots.isEmpty())
        assertFalse(Files.exists(scratch.resolve("inputs")))
        edit(header, "#warning edited\n")
        val staged = ShaderInputs(entry, paths, scratch, inputs)
        assertEquals("#warning edited\n", staged.snapshots[header.toNioPath()])
        assertFalse(unrelated.toNioPath() in staged.snapshots)
    }

    @Test
    @EnabledOnOs(OS.LINUX, OS.MAC)
    fun compilerReplacementInvalidatesAnOtherwiseIdenticalArtifact(@TempDir sdk: Path) = runBlocking(Dispatchers.IO) {
        val real = compilerSdk(Path.of(TestDependencies.slangd())).path
        val executable = Files.copy(real, sdk.resolve(real.fileName))
        Files.copy(Path.of(TestDependencies.slangd()), sdk.resolve("slangd"))
        val tool = checkNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(executable))
        runInEdtAndWait {
            val settings = ProjectSettings.getInstance(fixture.project)
            settings.setState(settings.state.copy(explicitSlangdLocation = sdk.toString()))
        }
        val compiler = fixture.project.service<ShaderCompiler>()
        val variant = ShaderVariant()
        val first = compiler.compile(target, variant, validation = true)
        assertNotNull(compiler.currentEvidence(target, variant, first), first.log)
        Files.move(Files.copy(real, sdk.resolve("upgrade")), executable, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        tool.refresh(false, false)
        assertNull(compiler.currentEvidence(target, variant, first))
        val second = compiler.compile(target, variant, validation = true)
        assertNotNull(compiler.currentEvidence(target, variant, second), second.log)
        assertEquals(first.outputDigest, second.outputDigest)
        assertNull(compiler.currentEvidence(target, variant, first))
    }

    @Test
    fun sameLengthDiskEditWithRestoredTimestampInvalidatesValidation() = runBlocking(Dispatchers.IO) {
        val compiler = fixture.project.service<ShaderCompiler>()
        val variant = ShaderVariant()
        val path = target.file.toNioPath()
        runInEdtAndWait { FileDocumentManager.getInstance().saveAllDocuments() }
        val before = Files.getLastModifiedTime(path)
        val first = compiler.compile(target, variant, validation = true)
        assertTrue(first.success && first.completeInputs, first.log)
        val starts = compiler.worker.requests
        try {
            Files.writeString(path, SHADER.replace("dispatchMain", "differentOne"))
            Files.setLastModifiedTime(path, before)
            assertEquals(SHADER.length.toLong(), Files.size(path))
            val changed = compiler.compile(target, variant, validation = true)
            assertFalse(changed.success, changed.log)
            assertNull(compiler.currentEvidence(target, variant, first))
            assertEquals(starts + 1, compiler.worker.requests)
        } finally {
            Files.writeString(path, SHADER)
        }
    }

    @Test
    fun mapsEditedHeaderDiagnosticToOriginalUtf16Column() = runBlocking(Dispatchers.IO) {
        lateinit var header: VirtualFile
        runInEdtAndWait {
            header = fixture.addFileToProject("src/data.slangh", "int f() { return 1; }\n").virtualFile
        }
        edit(target.file, "#include \"data.slangh\"\n$SHADER\n")
        val bad = "int f() { /* é🌿 */ return missing; }"
        edit(header, "// header\n$bad\n")
        val result = compileShader(fixture.project, target, ShaderVariant(), validation = true)
        assertFalse(result.success)
        assertNull(result.output)
        val problem = result.diagnostics.single { it.error && "missing" in it.message }
        assertEquals(header, problem.file)
        assertEquals(2, problem.line)
        assertEquals(bad.indexOf("missing") + 1, problem.column)
        assertEquals(setOf(target.file, header), result.inputs)
        assertTrue("${header.path}:2:${problem.column}:" in result.log)
    }

    @Test
    fun macroIncludesUseUnsavedHeadersEvenWithSavedEntry() = runBlocking(Dispatchers.IO) {
        lateinit var entry: VirtualFile
        lateinit var header: VirtualFile
        runInEdtAndWait {
            header = fixture.addFileToProject("src/live.slangh", "#error stale\n").virtualFile
            val source = "#define HEADER \"live.slangh\"\n#include HEADER\n$SHADER\n"
            entry = fixture.addFileToProject("src/other.slang", source).virtualFile
            FileDocumentManager.getInstance().saveAllDocuments()
        }
        edit(header, "#warning live\n")
        val result = compileShader(fixture.project, target.copy(file = entry), ShaderVariant(), validation = true)
        assertTrue(result.success, result.toString())
        assertEquals(setOf(entry, header), result.inputs)
        assertTrue(result.diagnostics.any { it.file == header && "live" in it.message })
    }

    @Test
    fun absoluteIncludesCannotPublishStaleBinariesWhenTheyBypassTheOverlay() {
        lateinit var header: VirtualFile
        runInEdtAndWait {
            header = fixture.addFileToProject("src/absolute.slangh", "#define VALUE 3\n").virtualFile
            FileDocumentManager.getInstance().saveAllDocuments()
        }
        edit(target.file, "#include \"${header.path}\"\n$SHADER\n")
        edit(header, "#error edited\n")
        val result = runBlocking(Dispatchers.IO) { compileShader(fixture.project, target, ShaderVariant(), validation = true) }
        assertFalse(result.success)
        assertTrue(result.diagnostics.any { it.file == header && it.error })
    }

    @Test
    fun compiledPipelineUsesRealLocationsDescriptorsAndBufferOffsets() = runBlocking(Dispatchers.IO) {
        suspend fun reflect(stage: String, text: String): CompiledInterface {
            edit(target.file, text)
            val result = compileShader(fixture.project, target.copy(stage = stage), ShaderVariant(), validation = true, reflect = true)
            assertTrue(result.success, result.toString())
            assertNull(result.output)
            return (result.shaderInterface as PipelineArtifact.Spirv).module
        }
        val link = PipelineLink("Draw", PipelineEntry("a.slang", "dispatchMain"), PipelineEntry("b.slang", "dispatchMain"))
        val vertex = reflect("vertex", """
            struct Camera { float4 position; };
            [[vk::binding(0,1)]] ConstantBuffer<Camera> camera;
            struct Out { float4 position : SV_Position; float2 uv : TEXCOORD0; };
            [shader("vertex")] Out dispatchMain() { return {camera.position, float2(0,1)}; }
        """.trimIndent())
        val pixel = reflect("fragment", """
            [[vk::binding(0,1)]] Texture2D<float4> image;
            [shader("fragment")] float4 dispatchMain(float3 uv : TEXCOORD0) : SV_Target {
                return image.Load(int3(uv));
            }
        """.trimIndent())
        val issues = link.problems(vertex, pixel)
        assertEquals(2, issues.size, issues.toString())
        assertTrue(issues.any { "VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER" in it && "VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE" in it })
        assertTrue(issues.any { "float2" in it && "float3" in it })
        val record = "struct Tile { float scale; float4 tint; float weight; };"
        val writer = reflect("compute", """
            $record
            RWStructuredBuffer<Tile> tiles;
            [shader("compute")] [numthreads(1,1,1)] void dispatchMain() { tiles[0].weight = 1; }
        """.trimIndent())
        val read = """
            StructuredBuffer<Tile> tiles;
            [shader("fragment")] float dispatchMain() : SV_Target { return tiles[0].weight; }
        """.trimIndent()
        val reader = reflect("fragment", "$record\n$read")
        val output = checkNotNull(writer.record("tiles"))
        fun difference(input: CompiledInterface) = output.difference(checkNotNull(input.record("tiles")))
        assertNull(difference(reader))
        assertEquals(32L, checkNotNull(writer.descriptors.values.single()).offsets["weight"])
        // Slang 2026.22 JSON omits this explicit offset. The emitted decorations are authoritative.
        val explicit = reflect("fragment", """
            struct Tile { float scale; [[vk::offset(64)]] float4 tint; float weight; };
            $read
        """.trimIndent())
        val binding = checkNotNull(explicit.descriptors.values.single())
        assertEquals(64L, binding.offsets["tint"])
        assertEquals(80L, binding.offsets["weight"])
        assertEquals(96L, binding.stride)
        assertNotNull(difference(explicit))
        val unused = reflect("fragment", """
            struct Tile { float weight; float4 tint; float scale; };
            ${read.replace("tiles[0].weight", "tiles[0].tint.x")}
        """.trimIndent())
        val conflict = checkNotNull(difference(unused)).description()
        assertTrue("weight" in conflict && "scale" in conflict, conflict)
        assertFalse("accesses" in conflict || "this shader reads" in conflict, conflict)
        edit(target.file, """
            struct Tile { float scale; [[vk::offset(0)]] float4 tint; float weight; };
            $read
        """.trimIndent())
        val rejected = compileShader(
            fixture.project, target.copy(stage = "fragment"), ShaderVariant(), validation = true, reflect = true,
        )
        if ("spirv-val" in outputChecks(fixture.project, ShaderOutput.SPIRV, true).tools) {
            assertFalse(rejected.success, rejected.log)
            assertNull(rejected.shaderInterface)
            assertTrue(rejected.diagnostics.any { it.error && "overlap" in it.message }, rejected.log)
        } else {
            val overlap = (rejected.shaderInterface as PipelineArtifact.Spirv).module
            assertNull(overlap.record("tiles"))
        }
        val reordered = reflect("fragment", "struct Tile { float weight; float4 tint; float scale; };\n$read")
        assertNotNull(difference(reordered))
        assertNull(compiledInterface(ByteArray(24), "main", "vertex"))
    }

    @Test
    fun checksEmittedOutputBeforeSavingAndBeforeDiscardingIt() = runBlocking(Dispatchers.IO) {
        val source = """
            struct Tile { float scale; [[vk::offset(0)]] float4 tint; float weight; };
            StructuredBuffer<Tile> tiles;
            [shader("fragment")] float dispatchMain() : SV_Target { return tiles[0].weight; }
        """.trimIndent()
        edit(target.file, source)
        val shader = target.copy(stage = "fragment", offset = source.indexOf(target.entry))
        for (output in listOf(ShaderOutput.SPIRV, ShaderOutput.SPIRV_ASM)) {
            val variant = ShaderVariant(target = output.id)
            val checks = outputChecks(fixture.project, output, true)
            val missing = compileShader(fixture.project, shader, variant, validation = true, checks = OutputChecks(emptyMap()))
            assertTrue(missing.success)
            assertTrue("PATH" in missing.checkSummary)
            if ("spirv-val" !in checks.tools || output == ShaderOutput.SPIRV_ASM && "spirv-as" !in checks.tools) {
                assertFalse(System.getenv("SLANG_VERIFY_OUTPUT_TOOLS") == "1", "Missing validator for ${output.id}")
                continue
            }
            for (validation in listOf(true, false)) {
                val result = compileShader(fixture.project, shader, variant, validation, reflect = true, checks = checks)
                assertFalse(result.success, result.log)
                assertNull(result.output)
                assertNull(result.shaderInterface)
                val issue = result.diagnostics.single { it.error }
                assertEquals(shader.file, issue.file)
                assertEquals(3, issue.line)
                assertEquals(issue.column + shader.entry.length, issue.endColumn)
                assertTrue("spirv-val" in issue.message && "overlap" in issue.message, issue.message)
            }
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun distinguishesToolFailureFromRejectionAndDetectsReplacedValidators(@TempDir directory: Path) = runBlocking(Dispatchers.IO) {
        val executable = Files.writeString(directory.resolve("validator"), "#!/bin/sh\necho 'error: unsupported version' >&2\nexit 1\n")
        assertTrue(executable.toFile().setExecutable(true))
        fun checks(): OutputChecks {
            val revision = checkNotNull(DiskRevision.read(executable, followLinks = true))
            return OutputChecks(mapOf("validator" to CheckTool(executable, revision)))
        }
        val original = checks()
        val command = CheckCommand(emptyList(), Regex("error:"))
        val input = directory.resolve("input")
        val unsupported = original.verify(fixture.project, "validator", input, command)
        assertTrue(unsupported is CheckOutcome.Skipped && unsupported.retry)
        Files.writeString(executable, "#!/bin/sh\necho 'error: invalid module' >&2\nexit 1\n")
        assertTrue(original.verify(fixture.project, "validator", input, command) is CheckOutcome.Skipped)
        assertTrue(checks().verify(fixture.project, "validator", input, command) is CheckOutcome.Rejected)
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun assemblerDiagnosticsUseTheirActualExitConventions(@TempDir directory: Path) = runBlocking(Dispatchers.IO) {
        fun check(format: ShaderOutput, name: String, exit: Int, text: String): ShaderResult {
            val executable = Files.writeString(directory.resolve(name), "#!/bin/sh\necho '$text'\nexit $exit\n")
            assertTrue(executable.toFile().setExecutable(true))
            val revision = checkNotNull(DiskRevision.read(executable, followLinks = true))
            val checks = OutputChecks(mapOf(name to CheckTool(executable, revision)))
            val binary = Files.writeString(directory.resolve("shader.${format.suffix}"), "; Version: 1.5\n.target sm_75\n")
            return checks.checkOutput(
                fixture.project, format, binary, target, ShaderVariant(target = format.id), ShaderResult(ValidationOutcome.COMPILED, emptyList()), false,
            )
        }
        assertFalse(check(ShaderOutput.DXIL_ASM, "dxa", 0, "Assembly failed.").success)
        assertFalse(check(ShaderOutput.SPIRV_ASM, "spirv-as", 247, "error: 56: 1: Invalid Opcode name").success)
        val prefix = "ptxas shader.ptx, line 9; fatal   : "
        assertFalse(check(ShaderOutput.PTX, "ptxas", 255, prefix + "Parsing error").success)
        val unsupported = check(ShaderOutput.PTX, "ptxas", 255, prefix + "Unsupported .version 9.9")
        assertTrue(unsupported.success && unsupported.checkSkipped && unsupported.diagnostics.isEmpty())
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    @EnabledIfEnvironmentVariable(named = "SLANG_VERIFY_OUTPUT_TOOLS", matches = "1")
    @Timeout(120)
    fun installedToolchainChecksEverySupportedLinuxFixtureWithoutSkipping(@TempDir directory: Path) = runBlocking(Dispatchers.IO) {
        val source = """
            struct Tile { float scale; float4 tint; float weight; };
            RWStructuredBuffer<Tile> tiles;
            [shader("compute")] [numthreads(1,1,1)] void dispatchMain() { tiles[0].weight = 1; }
        """.trimIndent()
        edit(target.file, source)
        val shader = target.copy(offset = source.indexOf(target.entry))
        checkCudaOutput(shader, directory, ShaderOutput.CUDA, "nvcc")
        checkCudaOutput(shader, directory, ShaderOutput.CUH, "nvcc")
        checkCudaOutput(shader, directory, ShaderOutput.PTX, "ptxas")
        for ((format, tool) in mapOf(
            ShaderOutput.SPIRV to "spirv-val", ShaderOutput.SPIRV_ASM to "spirv-val",
            ShaderOutput.HLSL to "dxc", ShaderOutput.GLSL to "glslangValidator", ShaderOutput.WGSL to "naga",
            ShaderOutput.DXIL to "dxv", ShaderOutput.DXIL_ASM to "dxv",
            ShaderOutput.CPP to "clang++", ShaderOutput.LLVM_SHADER_IR to "opt",
        )) {
            val id = format.id
            val profile = when (id) {
                "spirv", "spirv-asm" -> "spirv_1_5"
                "dxil", "dxil-asm" -> "sm_6_6"
                else -> ""
            }
            val variant = ShaderVariant(target = id, profile = profile)
            val result = compileShader(fixture.project, shader, variant, validation = true, reflect = true)
            assertTrue(result.success && !result.checkSkipped, "$id: ${result.log}")
            assertEquals(message("build.check.accepted", id, tool), result.checkSummary)
            if (id == "cpp" || id.startsWith("dxil")) {
                val artifact = checkNotNull(result.shaderInterface) { result.log }
                val record = checkNotNull(artifact.record("tiles"))
                assertEquals(24L, record.stride, id)
                assertEquals(4, record.fieldOffset("tint"), id)
            }
            val damaged = when (format) {
                ShaderOutput.SPIRV -> "bad!"
                ShaderOutput.SPIRV_ASM -> "; Version: 1.5\nOpBogus"
                ShaderOutput.HLSL -> "[numthreads(1,1,1)] void dispatchMain() { missingCall(); }"
                ShaderOutput.GLSL -> "#version 450\nvoid main() { missingCall(); }"
                ShaderOutput.WGSL -> "@compute @workgroup_size(1) fn dispatchMain() { missingCall(); }"
                ShaderOutput.CPP -> "void dispatchMain() { missingCall(); }"
                ShaderOutput.LLVM_SHADER_IR -> """
                    define i32 @broken(i1 %condition) {
                      br i1 %condition, label %left, label %end
                    left:
                      %value = add i32 1, 2
                      br label %end
                    end:
                      ret i32 %value
                    }
                """.trimIndent()
                // Both DXIL forms exercise the host layout mismatch above.
                ShaderOutput.DXIL, ShaderOutput.DXIL_ASM -> continue
                else -> error(id)
            }
            val validator = if (format == ShaderOutput.SPIRV_ASM) "spirv-as" else tool
            val checks = outputChecks(fixture.project, format, reflect = true)
            checkRejection(shader, directory, format, variant, checks, validator, damaged)
        }
    }

    private suspend fun checkCudaOutput(
        shader: ShaderTarget,
        directory: Path,
        format: ShaderOutput,
        tool: String,
    ) = withContext(Dispatchers.IO) {
        val project = fixture.project
        val variant = ShaderVariant(target = format.id, profile = "")
        val compiler = Compiler.forProject(project, shader.file.toNioPath(), analysisSettings(project, variant))
        val checks = outputChecks(project, format, reflect = true, compiler = compiler.executable)
        val result = compileShader(project, shader, variant, validation = false, reflect = true, checks = checks)
        val artifact = checkNotNull(result.output) { result.log }
        val text = try {
            assertTrue(result.success && !result.checkSkipped, result.log)
            assertEquals(message("build.check.accepted", format.id, tool), result.checkSummary)
            Files.readString(artifact)
        } finally {
            Files.deleteIfExists(artifact)
        }
        val damaged = when (format) {
            ShaderOutput.CUDA, ShaderOutput.CUH -> "$text\n__global__ void invalidKernel() { missingDeviceFunction(); }\n"
            ShaderOutput.PTX -> text.replaceFirst("ret;", "invalid_instruction;")
            else -> error(format.id)
        }
        assertTrue(damaged != text, "Missing return instruction in ${format.id}")
        checkRejection(shader, directory, format, variant, checks, tool, damaged)
    }

    private fun checkRejection(
        shader: ShaderTarget,
        directory: Path,
        format: ShaderOutput,
        variant: ShaderVariant,
        checks: OutputChecks,
        tool: String,
        damaged: String,
    ) {
        val binary = Files.writeString(directory.resolve("shader.${format.suffix}"), damaged)
        val rejected = checks.checkOutput(fixture.project, format, binary, shader, variant, ShaderResult(ValidationOutcome.COMPILED, emptyList()), true)
        assertFalse(rejected.success || rejected.checkSkipped, rejected.log)
        assertNull(rejected.output)
        assertNull(rejected.shaderInterface)
        val issue = rejected.diagnostics.single()
        assertTrue(issue.error && tool in issue.message, rejected.log)
        assertEquals(shader.file, issue.file)
        assertEquals(3, issue.line)
        assertEquals(issue.column + shader.entry.length, issue.endColumn)
    }

    @Test
    fun arraysOfNestedRecordsUseTheEmittedElementStride() = runBlocking(Dispatchers.IO) {
        val source = """
            struct Inner { float2 c; uint b; };
            struct Tile { float base; Inner items[3]; float tail; };
            RWStructuredBuffer<Tile> tiles;
            [shader("compute")] [numthreads(1,1,1)]
            void dispatchMain() { tiles[0].items[2].b = 1; }
        """.trimIndent()
        val project = fixture.project
        edit(target.file, source)
        val current = target.copy(offset = source.indexOf(target.entry))
        for (variant in listOf(ShaderVariant(), ShaderVariant(target = "dxil", profile = "sm_6_6"), ShaderVariant(target = "cpp", profile = ""))) {
            if (variant.target == "dxil" && !outputChecks(project, ShaderOutput.DXIL, true).tools.keys.containsAll(listOf("dxv", "dxc"))) continue
            if (variant.target == "cpp" && "clang++" !in outputChecks(project, ShaderOutput.CPP, true).tools) continue
            val result = compileShader(project, current, variant, validation = true, reflect = true)
            val record = checkNotNull(result.shaderInterface?.record("tiles")) { "${variant.target} ${result.log}" }
            assertEquals(if (variant.target == "spirv") 48 else 36, record.fieldOffset("items[2].b"))
            assertEquals(if (variant.target == "spirv") 56 else 40, record.fieldOffset("tail"))
        }
    }

    @Test
    fun mixedWidthRecordsKeepPaddingAndScalarTypes() = runBlocking(Dispatchers.IO) {
        val source = """
            struct Data { half a; uint16_t b; double c; int64_t d; };
            StructuredBuffer<Data> src;
            RWStructuredBuffer<Data> dst;
            [shader("compute")] [numthreads(1,1,1)]
            void dispatchMain() { dst[0] = src[0]; }
        """.trimIndent()
        val project = fixture.project
        edit(target.file, source)
        val current = target.copy(offset = source.indexOf(target.entry))
        for (variant in listOf(ShaderVariant(), ShaderVariant(target = "dxil", profile = "sm_6_6"), ShaderVariant(target = "cpp", profile = ""))) {
            if (variant.target == "dxil" && !outputChecks(project, ShaderOutput.DXIL, true).tools.keys.containsAll(listOf("dxv", "dxc"))) continue
            if (variant.target == "cpp" && "clang++" !in outputChecks(project, ShaderOutput.CPP, true).tools) continue
            val result = compileShader(project, current, variant, validation = true, reflect = true)
            val record = checkNotNull(result.shaderInterface?.record("dst")) { "${variant.target} ${result.log}" }
            assertEquals(24L, record.stride)
            assertEquals(20L, record.occupiedBytes)
            assertEquals(0, record.member("a", "half")?.offset)
            assertEquals(2, record.member("b", "uint16_t")?.offset)
            assertEquals(8, record.member("c", "double")?.offset)
            assertEquals(16, record.member("d", "int64_t")?.offset)
        }
    }

    @Test
    fun nestedArrayAndMatrixOffsetsComeFromEachCompiler() = runBlocking(Dispatchers.IO) {
        val source = """
            struct Inner { float2 c; uint b; };
            struct Tile { Inner inner; float weights[3]; float3x2 m; float4 v; };
            RWStructuredBuffer<Tile> tiles;
            [shader("compute")] [numthreads(1,1,1)]
            void dispatchMain() { tiles[0].m[1][0] = 1; }
        """.trimIndent()
        val project = fixture.project
        val current = target.copy(offset = source.indexOf(target.entry))
        for (format in listOf(ShaderOutput.CPP, ShaderOutput.DXIL, ShaderOutput.SPIRV)) {
            val tools = outputChecks(project, format, true).tools
            if (format == ShaderOutput.DXIL && !tools.keys.containsAll(listOf("dxv", "dxc"))) continue
            if (format == ShaderOutput.CPP && "clang++" !in tools) continue
            val profile = when (format) {
                ShaderOutput.SPIRV -> "spirv_1_5"
                ShaderOutput.DXIL -> "sm_6_6"
                else -> ""
            }
            val array = format == ShaderOutput.SPIRV
            edit(target.file, if (array) source.replace("m;", "m[2];").replace(".m[1]", ".m[0][1]") else source)
            for (order in listOf(MatrixLayout.COLUMN_MAJOR, MatrixLayout.ROW_MAJOR)) {
                val variant = ShaderVariant(target = format.id, profile = profile, matrixLayout = order)
                val result = compileShader(project, current, variant, validation = true, reflect = true)
                val record = checkNotNull(result.shaderInterface?.record("tiles")) { "$format $order ${result.log}" }
                assertEquals(8, record.fieldOffset("inner.b"))
                assertEquals(if (array) 24 else 20, record.fieldOffset("weights[2]"))
                if (array) {
                    val first = checkNotNull(record.fieldOffset("m[0][0][0]"))
                    val next = checkNotNull(record.fieldOffset("m[1][0][0]"))
                    assertEquals(if (order == MatrixLayout.ROW_MAJOR) 24 else 32, next - first)
                } else {
                    assertEquals(64L, record.stride)
                    assertEquals(if (order == MatrixLayout.ROW_MAJOR) 32 else 28, record.fieldOffset("m[1][0]"))
                    assertEquals(48, record.fieldOffset("v"))
                }
            }
        }
    }

    @Test
    fun comparesNativeStructuredLayoutsWithTheHostWhenToolsAreAvailable() = runBlocking(Dispatchers.IO) {
        edit(target.file, """
            struct Tile { float scale; float4 tint; float weight; };
            RWStructuredBuffer<Tile> tiles;
            [shader("compute")] [numthreads(1,1,1)] void dispatchMain() { tiles[0].weight = 1; }
        """.trimIndent())
        for (format in listOf(ShaderOutput.DXIL, ShaderOutput.DXIL_ASM, ShaderOutput.CPP)) {
            val plan = outputChecks(fixture.project, format, true)
            if (format == ShaderOutput.DXIL && "dxc" !in plan.tools) continue
            if (format == ShaderOutput.DXIL_ASM && ("dxa" !in plan.tools || "dxv" !in plan.tools)) continue
            val variant = ShaderVariant(target = format.id, profile = if (format == ShaderOutput.CPP) "" else "sm_6_6")
            val result = compileShader(fixture.project, target, variant, validation = true, reflect = true)
            if (result.unavailable || format == ShaderOutput.CPP && result.checkSkipped) continue
            assertTrue(result.success, result.log)
            val artifact = checkNotNull(result.shaderInterface) { result.log }
            val record = checkNotNull(artifact.record("tiles"))
            assertEquals(24L, record.stride)
            assertEquals(4, record.fieldOffset("tint"))
        }
    }

    @Test
    fun warnsOnlyWhenEmittedSpirvExceedsTheExplicitProfile(@TempDir directory: Path) {
        val binary = directory.resolve("shader.spv")
        val checks = OutputChecks(emptyMap())
        fun warnings(minor: Int, profile: String): List<String> {
            Files.write(binary, byteArrayOf(3, 2, 35, 7, 0, minor.toByte(), 1, 0, 0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0))
            val result = checks.checkOutput(
                fixture.project, ShaderOutput.SPIRV, binary, target, ShaderVariant(profile = profile), ShaderResult(ValidationOutcome.COMPILED, emptyList()), false,
            )
            assertTrue(result.success)
            return result.diagnostics.map { it.message }
        }
        assertEquals(listOf(message("build.requirements.shader.model", "spirv_1_6", "spirv_1_5")), warnings(6, "spirv_1_5"))
        assertTrue(warnings(5, "spirv_1_5").isEmpty())
        assertTrue(warnings(6, "").isEmpty())
        assertTrue(warnings(7, "spirv_1_5").isEmpty())
    }

    @Test
    fun missingValidatorStillAllowsArtifactDecoding() = runBlocking(Dispatchers.IO) {
        val checks = OutputChecks(emptyMap())
        val result = compileShader(fixture.project, target, ShaderVariant(), validation = true, checks = checks)
        assertTrue(result.success, result.log)
        assertTrue(result.shaderInterface is PipelineArtifact.Spirv)
        assertTrue(result.checkSkipped)
        assertTrue(result.diagnostics.none { "OpCapability" in it.message })
    }

    @Test
    fun validationLinksTheRequestedEntryAndDiscardsTheBinary() = runBlocking(Dispatchers.IO) {
        val result = compileShader(fixture.project, target, ShaderVariant(), validation = true)
        assertTrue(result.success, result.toString())
        assertTrue(result.shaderInterface is PipelineArtifact.Spirv)
        assertNull(result.output)
        assertEquals(setOf(target.file), result.inputs)

        // -no-codegen accepts this prototype, but the SPIR-V linker needs its definition.
        edit(target.file, "float missing();\nRWStructuredBuffer<float> data;\n" +
            SHADER.replace("{}", "{ data[0] = missing(); }"))
        val failed = compileShader(fixture.project, target, ShaderVariant(), validation = true)
        assertFalse(failed.success)
        assertNull(failed.output)
        assertTrue(failed.diagnostics.any { it.error && "unresolved external" in it.message && it.file == target.file })
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun optionalWgslTranslationCannotOverrideSourceValidation(@TempDir directory: Path) = runBlocking(Dispatchers.IO) {
        val binary = Files.writeString(directory.resolve("shader.wgsl"), "@compute @workgroup_size(1, 1, 1) fn dispatchMain() {}")
        val calls = directory.resolve("calls")
        fun tool(name: String, script: String): CheckTool {
            val executable = Files.writeString(directory.resolve(name), "#!/bin/sh\necho $name \"$#\" >> calls\n$script\n")
            assertTrue(executable.toFile().setExecutable(true))
            return CheckTool(executable, checkNotNull(DiskRevision.read(executable, followLinks = true)))
        }
        val validator = tool("spirv-val", "echo 'error: line 1: invalid module' >&2\nexit 1")
        val variant = ShaderVariant(target = "wgsl", profile = "")
        fun validate(script: String, verify: Boolean, expected: List<String>, rejected: Boolean = false) {
            Files.deleteIfExists(calls)
            val tools = mutableMapOf("naga" to tool("naga", script))
            if (verify) tools["spirv-val"] = validator
            val result = OutputChecks(tools).checkOutput(
                fixture.project, ShaderOutput.WGSL, binary, target, variant,
                ShaderResult(ValidationOutcome.COMPILED, emptyList(), output = binary), reflect = false,
            )
            assertEquals(expected, Files.readAllLines(calls))
            assertEquals(if (rejected) ValidationOutcome.ARTIFACT_REJECTED else ValidationOutcome.VERIFIED, result.outcome, result.log)
            assertEquals(binary, result.output)
            assertNull(result.outputDigest)
            assertTrue(result.shaderInterface !is PipelineArtifact.Spirv)
            assertEquals(rejected, result.diagnostics.any { it.error })
        }
        validate("exit 0", false, listOf("naga 1"))
        validate("test \"$#\" = 1", true, listOf("naga 2", "naga 1"))
        validate("echo broken > checked.spv", true, listOf("naga 2", "spirv-val 1"))
        validate("echo 'error: unknown name\n  ┌─ shader.wgsl:1:32'\nexit 1", true, listOf("naga 2"), rejected = true)
    }

    @ParameterizedTest
    @EnabledOnOs(OS.LINUX)
    @EnumSource(ShaderOutput::class, names = ["WGSL", "GLSL"])
    fun optionalSpirvCheckPreservesThePrimaryVerdict(format: ShaderOutput, @TempDir directory: Path) = runBlocking(Dispatchers.IO) {
        val source = if (format == ShaderOutput.WGSL) {
            "@compute @workgroup_size(64, 1, 1) fn dispatchMain() {}"
        } else {
            "layout(local_size_x = 64, local_size_y = 1, local_size_z = 1) in;\nvoid main() {}"
        }
        val binary = Files.writeString(directory.resolve("shader.${format.suffix}"), source)
        val variant = ShaderVariant(target = format.id, profile = "", maxInvocations = 63)
        val primary = checkNotNull(sourceTool(format))
        fun tool(name: String, script: String): CheckTool {
            val path = Files.writeString(directory.resolve(name), "#!/bin/sh\n$script\n")
            assertTrue(path.toFile().setExecutable(true))
            return CheckTool(path, checkNotNull(DiskRevision.read(path, followLinks = true)))
        }
        val writer = tool(primary, "echo broken > checked.spv")
        for (transient in listOf(false, true)) {
            val script = if (transient) "exit 127" else "echo 'error: line 1: invalid module'\nexit 1"
            val checks = OutputChecks(mapOf(primary to writer, "spirv-val" to tool("spirv-val", script)))
            val result = checks.checkOutput(
                fixture.project, format, binary, target, variant, ShaderResult(ValidationOutcome.COMPILED, emptyList()), false,
            )
            assertEquals(ValidationOutcome.VERIFIED, result.outcome, result.log)
            assertEquals(message("build.check.accepted", format.id, primary), result.checkSummary)
            assertEquals(transient, result.retryCheck)
            assertEquals(message("safety.total", 64, 63), result.diagnostics.single().message)
            assertNull(result.outputDigest)
            assertTrue(result.shaderInterface !is PipelineArtifact.Spirv)
        }
    }

    @Test
    fun exportedHeadersContainDeclarationsAndKeepTheirOwnExtensions() = runBlocking(Dispatchers.IO) {
        val source = """
            __extern_cpp struct ScaleParams {
                __extern_cpp float factor;
                __extern_cpp uint count;
            };
            export __extern_cpp float scale(ScaleParams params, float value) {
                return params.count > 0 ? value * params.factor : 0.0f;
            }
            [shader("compute")] [numthreads(1,1,1)] void dispatchMain() {}
        """.trimIndent()
        edit(target.file, source)
        val shader = target.copy(offset = source.indexOf(target.entry))
        for (format in listOf(ShaderOutput.HPP, ShaderOutput.CUH)) {
            val variant = ShaderVariant(target = format.id, profile = "")
            val result = compileShader(fixture.project, shader, variant, validation = false)
            val path = checkNotNull(result.output) { result.log }
            try {
                assertTrue(path.toString().endsWith(".${format.id}"))
                val header = Files.readString(path)
                assertTrue(header.startsWith("#pragma once") && "struct ScaleParams" in header, header.take(500))
                assertTrue("float scale(ScaleParams" in header)
                assertEquals(format == ShaderOutput.CUH, "__device__ float scale" in header)
                assertNull(result.shaderInterface)
                if (format == ShaderOutput.HPP && "clang++" in outputChecks(fixture.project, format, false).tools) {
                    assertEquals(ValidationOutcome.VERIFIED, result.outcome, result.log)
                }
            } finally {
                Files.deleteIfExists(path)
            }
        }
    }

    @Test
    fun sourceBuildsUseCompilerDefaultsAndKeepTheirOwnExtensions() = runBlocking(Dispatchers.IO) {
        val outputs = mapOf(
            "glsl" to "glsl", "hlsl" to "hlsl", "metal" to "metal", "wgsl" to "wgsl",
            "cpp" to "cpp", "cuda" to "cu", "spirv-asm" to "spirv-asm",
        )
        for ((format, suffix) in outputs) {
            val variant = ShaderVariant(target = format, profile = "")
            val result = compileShader(fixture.project, target, variant, validation = false, reflect = true)
            val artifact = checkNotNull(result.output) { "$format: ${result.diagnostics}" }
            try {
                assertTrue(artifact.toString().endsWith(".$suffix"))
                assertTrue(Files.readString(artifact).isNotBlank())
                if (format == "spirv-asm" && "spirv-as" in outputChecks(fixture.project, ShaderOutput.SPIRV_ASM, true).tools) {
                    assertTrue(result.shaderInterface is PipelineArtifact.Spirv, result.log)
                } else assertNull(result.shaderInterface)
            } finally {
                Files.deleteIfExists(artifact)
            }
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun downstreamComputeBuildsKeepTheirOwnOutputsAndReportMissingTools() = runBlocking(Dispatchers.IO) {
        for ((format, suffix) in mapOf("llvm-shader-ir" to "ll", "ptx" to "ptx", "metallib" to "metallib")) {
            val variant = ShaderVariant(target = format, profile = "")
            val result = compileShader(fixture.project, target, variant, validation = false, reflect = true)
            assertNull(result.shaderInterface)
            if (!result.success) {
                assertTrue(result.unavailable, result.log)
                val tool = when (format) {
                    "ptx" -> "nvrtc"
                    "metallib" -> "metal"
                    else -> error(result.log)
                }
                assertTrue(result.log.contains(message("build.engine.missing.$tool")), result.log)
                continue
            }
            val artifact = checkNotNull(result.output)
            try {
                assertTrue(artifact.toString().endsWith(".$suffix"))
                assertTrue(checkNotNull(result.downstream).current())
                assertTrue(Files.size(artifact) > 0)
            } finally {
                Files.deleteIfExists(artifact)
            }
        }
    }

    @Test
    @EnabledOnOs(OS.MAC)
    @EnabledIfEnvironmentVariable(named = "SLANG_NATIVE_BUILD_TESTS", matches = "1")
    fun validatesMetalSourceAndLibraryWithXcode() = runBlocking(Dispatchers.IO) {
        for (format in listOf(ShaderOutput.METAL, ShaderOutput.METALLIB)) {
            val variant = ShaderVariant(target = format.id, profile = "")
            val result = compileShader(fixture.project, target, variant, validation = true)
            assertTrue(result.success && !result.checkSkipped, result.log)
            assertEquals(message("build.check.accepted", format.id, "xcrun"), result.checkSummary)
        }
    }

    @Test
    fun dxilBuildProducesADirectXContainerOrReportsMissingBackend() = runBlocking(Dispatchers.IO) {
        checkDirectXBuild(ShaderVariant(target = "dxil", profile = "sm_6_6"), "dxc")
    }

    @Test
    fun dxbcBuildProducesADirectXContainerOrReportsMissingBackend() = runBlocking(Dispatchers.IO) {
        checkDirectXBuild(ShaderVariant(target = "dxbc", profile = "sm_5_0"), "fxc")
    }

    private suspend fun checkDirectXBuild(variant: ShaderVariant, tool: String) {
        val result = compileShader(fixture.project, target, variant, validation = false)
        if (System.getenv("SLANG_NATIVE_BUILD_TESTS") == "1" && SystemInfo.isWindows) {
            assertTrue(result.success, result.log)
            if (variant.target == "dxbc") assertEquals(message("build.check.accepted", "dxbc", "fxc"), result.checkSummary)
        }
        if (result.success) {
            val artifact = checkNotNull(result.output)
            withContext(Dispatchers.IO) {
                try {
                    assertTrue(artifact.toString().endsWith(".${variant.target}"))
                    assertArrayEquals("DXBC".toByteArray(), Files.newInputStream(artifact).use { it.readNBytes(4) })
                } finally {
                    Files.deleteIfExists(artifact)
                }
            }
            suspend fun signature(stage: String, source: String): PipelineArtifact {
                edit(target.file, source)
                val compiled = compileShader(fixture.project, target.copy(stage = stage), variant, validation = true, reflect = true)
                assertTrue(compiled.success, compiled.toString())
                assertEquals(result.downstream, compiled.downstream)
                return checkNotNull(compiled.shaderInterface)
            }
            val link = PipelineLink("Draw", PipelineEntry("a.slang", "dispatchMain"), PipelineEntry("b.slang", "dispatchMain"))
            val vertex = signature("vertex", """
                struct Out { float4 position : SV_Position; float2 uv : TEXCOORD2; };
                [shader("vertex")] Out dispatchMain() { return {float4(0,0,0,1),float2(1,0)}; }
            """.trimIndent())
            val pixel = signature("fragment", """
                [shader("fragment")] float4 dispatchMain(float3 uv : TEXCOORD2) : SV_Target { return float4(uv,1); }
            """.trimIndent())
            assertTrue("TEXCOORD2" in link.problems(vertex, pixel).single())
            if (variant.target == "dxbc") return
            val textureVertex = signature("vertex", """
                Texture2D<float4> positions : register(t3, space2);
                [shader("vertex")] float4 dispatchMain() : SV_Position {
                    return positions.Load(int3(0,0,0));
                }
            """.trimIndent())
            val texturePixel = signature("fragment", """
                Texture3D<float4> colors : register(t3, space2);
                [shader("fragment")] float4 dispatchMain() : SV_Target {
                    return colors.Load(int4(0,0,0,0));
                }
            """.trimIndent())
            assertTrue(link.problems(textureVertex, texturePixel).isEmpty())
            val shared = PipelineLink("Draw", link.producer, link.consumer, sharedRegisters = true)
            val conflict = shared.problems(textureVertex, texturePixel).single()
            assertTrue("t3, space2" in conflict && "Texture2D" in conflict && "Texture3D" in conflict, conflict)
        } else {
            assertNull(result.output)
            assertTrue(result.diagnostics.any { it.error && tool in it.message.lowercase() }, result.toString())
        }
    }

    @Test
    fun rejectsUnsafeOptionsAndUntrustedProjectsBeforeLaunchingCompiler() {
        val starts = compilerRequests
        fun reject(candidate: ShaderTarget = target, variant: ShaderVariant = ShaderVariant()) {
            assertThrows(IOException::class.java) {
                runBlocking(Dispatchers.IO) { compileShader(fixture.project, candidate, variant, validation = false) }
            }
        }
        reject(target.copy(entry = "@options"))
        reject(target.copy(stage = "-o"))
        reject(variant = ShaderVariant(optimization = "-dump-intermediates"))
        runInEdtAndWait { NativeServerSupport.disable(fixture.project) }
        reject()
        assertEquals(starts, compilerRequests)
    }

    @Test
    @EnabledOnOs(OS.LINUX, OS.MAC)
    fun unrelatedEditsPreserveRunningSaveValidationAndDependentEditsStopIt(@TempDir sdk: Path) =
        runBlocking(Dispatchers.IO) {
            val process = Files.writeString(sdk.resolve("worker"), $$$"""
                #!/bin/sh
                printf '%s\n' "$$" >> "$0.started"
                exec sleep 30
            """.trimIndent() + "\n")
            assertTrue(process.toFile().setExecutable(true))
            fixture.project.service<ShaderCompiler>().worker = CompilerWorker(fixture.project, process)
            lateinit var other: VirtualFile
            runInEdtAndWait {
                other = fixture.addFileToProject("other.slang", "// unrelated\n").virtualFile
                val settings = ProjectSettings.getInstance(fixture.project)
                settings.setState(settings.state.copy(
                    shaderBuilds = BuildOptions(validation = ValidationMode.SAVE),
                ))
            }
            IndexingTestUtil.waitUntilIndexesAreReady(fixture.project)
            val validation = fixture.project.service<ShaderValidation>()
            edit(target.file, "$SHADER\n// saved\n")
            runInEdtAndWait {
                val manager = FileDocumentManager.getInstance()
                manager.saveDocument(checkNotNull(manager.getDocument(target.file)))
            }
            val marker = sdk.resolve("worker.started")
            withTimeout(10.seconds) {
                while (!Files.exists(marker) || Files.size(marker) == 0L) delay(20.milliseconds)
                val handle = ProcessHandle.of(Files.readAllLines(marker).single().toLong()).orElseThrow()
                edit(other, "// unrelated edit\n")
                assertTrue(handle.isAlive)
                assertEquals(1, validation.coverage(target.file).running)
                edit(target.file, "$SHADER\n// superseded\n")
                while (handle.isAlive) delay(20.milliseconds)
                assertEquals(1, validation.coverage(target.file).stale)
                assertEquals(1, Files.readAllLines(marker).size)
            }
        }

    @Test
    @EnabledOnOs(OS.LINUX, OS.MAC)
    fun cancellingOneConsumerKeepsSharedValidationAndLastCancellationCleansUp(@TempDir sdk: Path) = runBlocking(Dispatchers.IO) {
        val process = Files.writeString(sdk.resolve("worker"), $$$"""
            #!/bin/sh
            printf '%s\n' "$$" >> "$0.started"
            exec sleep 30
        """.trimIndent() + "\n")
        assertTrue(process.toFile().setExecutable(true))
        val compiler = fixture.project.service<ShaderCompiler>()
        compiler.worker = CompilerWorker(fixture.project, process)
        val marker = sdk.resolve("worker.started")
        fun validate() = async { compiler.compile(target, ShaderVariant(), validation = true) }
        withTimeout(10.seconds) {
            val a = validate()
            val b = validate()
            while (!Files.exists(marker) || Files.size(marker) == 0L) delay(20.milliseconds)
            val pid = Files.readAllLines(marker).single()
            val handle = ProcessHandle.of(pid.toLong()).orElseThrow()
            a.cancelAndJoin()
            assertTrue(b.isActive)
            assertTrue(handle.isAlive)
            b.cancelAndJoin()
            assertFalse(handle.isAlive)
            assertEquals(1, Files.readAllLines(marker).size)
            val retry = validate()
            while (Files.readAllLines(marker).size < 2) delay(20.milliseconds)
            retry.cancelAndJoin()
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX, OS.MAC)
    fun cancellationStopsCompilerAndDeletesScratch(@TempDir sdk: Path) = runBlocking(Dispatchers.IO) {
        val compiler = Files.writeString(sdk.resolve("worker"), $$$"""
            #!/bin/sh
            printf '%s\n' "$$" > "$0.started"
            exec sleep 30
        """.trimIndent() + "\n")
        assertTrue(compiler.toFile().setExecutable(true))
        fixture.project.service<ShaderCompiler>().worker = CompilerWorker(fixture.project, compiler)
        val root = Files.createDirectories(PathManager.getSystemDir().resolve("slang/build"))
        fun scratch() = Files.list(root).use { paths -> paths.filter { Files.isDirectory(it) }.toList().toSet() }
        val before = scratch()
        val job = launch { compileShader(fixture.project, target, ShaderVariant(), validation = false) }
        withTimeout(10.seconds) {
            val marker = sdk.resolve("worker.started")
            while (!Files.exists(marker) || Files.size(marker) == 0L) delay(20.milliseconds)
            val pid = Files.readAllLines(marker).single()
            val directory = (scratch() - before).single()
            job.cancelAndJoin()
            assertFalse(ProcessHandle.of(pid.toLong()).filter(ProcessHandle::isAlive).isPresent)
            assertFalse(Files.exists(directory))
        }
    }
}
