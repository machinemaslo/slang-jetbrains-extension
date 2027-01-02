package slanglsp.build.engine

import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.util.SystemInfo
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
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import slanglsp.SlangBundle.message
import slanglsp.TestDependencies
import slanglsp.analysis.DiskRevision
import slanglsp.build.BuildOptions
import slanglsp.build.ShaderCompiler
import slanglsp.build.ShaderResult
import slanglsp.build.ShaderTarget
import slanglsp.build.ShaderVariant
import slanglsp.build.ValidationMode
import slanglsp.build.ValidationOutcome
import slanglsp.build.analysisSettings
import slanglsp.build.recordedVariant
import slanglsp.build.targets.ShaderOutput
import slanglsp.build.validation.ShaderValidation
import slanglsp.compiler.Compiler
import slanglsp.editor.NativeServerSupport
import slanglsp.gpu.validation.PipelineArtifact
import slanglsp.gpu.validation.PipelineEntry
import slanglsp.gpu.validation.PipelineLink
import slanglsp.gpu.validation.buffers.description
import slanglsp.gpu.validation.problems
import slanglsp.gpu.validation.record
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

    @Test
    fun recognizedTargetsAndAliasesMatchInstalledCompiler() = runBlocking(Dispatchers.IO) {
        val settings = analysisSettings(fixture.project, ShaderVariant())
        val compiler = Compiler.forProject(fixture.project, target.file.toNioPath(), settings)
        val command = GeneralCommandLine(compiler.executable.toString(), "-h", "target")
        val help = Compiler.run(command, null, 10.seconds.inWholeMilliseconds.toInt())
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
            "ptx" to "ptxas", "llvm-shader-ir" to "opt",
        )
        val unsupported = setOf("dxbc-asm", "metallib-asm", "slangvm")
        val selectable = ShaderOutput.entries.filterNot { it.frontendOnly }
        assertEquals(validators.keys + unsupported, selectable.map { it.id }.toSet())
        val checks = OutputChecks(emptyMap())
        for (format in selectable) {
            val source = when (format) {
                ShaderOutput.SPIRV_ASM -> "; Version: 1.5\n"
                ShaderOutput.PTX -> ".version 8.8\n.target sm_75\n"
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
        assertEquals(entry.toNioPath(), clean.source)
        assertFalse(Files.exists(scratch.resolve("inputs")))
        edit(header, "#warning edited\n")
        val staged = ShaderInputs(entry, paths, scratch, inputs)
        assertTrue(staged.source.startsWith(scratch))
        assertEquals("#warning edited\n", Files.readString(staged.source.resolveSibling(header.name)))
        assertFalse(Files.exists(staged.source.resolveSibling(unrelated.name)))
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
        val starts = Compiler.processStarts
        try {
            Files.writeString(path, SHADER.replace("dispatchMain", "differentOne"))
            Files.setLastModifiedTime(path, before)
            assertEquals(SHADER.length.toLong(), Files.size(path))
            val changed = compiler.compile(target, variant, validation = true)
            assertFalse(changed.success, changed.log)
            assertEquals(starts + 1, Compiler.processStarts)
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
        val failure = assertThrows(IOException::class.java) {
            runBlocking(Dispatchers.IO) { compileShader(fixture.project, target, ShaderVariant(), validation = true) }
        }
        assertTrue(header.path in failure.message.orEmpty(), failure.message)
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
            ShaderOutput.CUDA -> "$text\n__global__ void invalidKernel() { missingDeviceFunction(); }\n"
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
        val starts = Compiler.processStarts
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
        assertEquals(starts, Compiler.processStarts)
    }

    @Test
    @EnabledOnOs(OS.LINUX, OS.MAC)
    fun unrelatedEditsPreserveRunningSaveValidationAndDependentEditsStopIt(@TempDir sdk: Path) =
        runBlocking(Dispatchers.IO) {
            val process = Files.writeString(sdk.resolve("slangc"), $$$"""
                #!/bin/sh
                printf '%s\n' "$$" >> "$0.started"
                exec sleep 30
            """.trimIndent() + "\n")
            val server = Files.writeString(sdk.resolve("slangd"), "#!/bin/sh\nexit 1\n")
            assertTrue(process.toFile().setExecutable(true))
            assertTrue(server.toFile().setExecutable(true))
            lateinit var other: VirtualFile
            runInEdtAndWait {
                other = fixture.addFileToProject("other.slang", "// unrelated\n").virtualFile
                val settings = ProjectSettings.getInstance(fixture.project)
                settings.setState(settings.state.copy(
                    explicitSlangdLocation = sdk.toString(),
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
            val marker = sdk.resolve("slangc.started")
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
        val process = Files.writeString(sdk.resolve("slangc"), $$$"""
            #!/bin/sh
            printf '%s %s\n' "$$" "$PWD" >> "$0.started"
            exec sleep 30
        """.trimIndent() + "\n")
        val server = Files.writeString(sdk.resolve("slangd"), "#!/bin/sh\nexit 1\n")
        assertTrue(process.toFile().setExecutable(true))
        assertTrue(server.toFile().setExecutable(true))
        runInEdtAndWait {
            val settings = ProjectSettings.getInstance(fixture.project)
            settings.setState(settings.state.copy(explicitSlangdLocation = sdk.toString()))
        }
        val compiler = fixture.project.service<ShaderCompiler>()
        val marker = sdk.resolve("slangc.started")
        fun validate() = async { compiler.compile(target, ShaderVariant(), validation = true) }
        withTimeout(10.seconds) {
            val a = validate()
            val b = validate()
            while (!Files.exists(marker) || Files.size(marker) == 0L) delay(20.milliseconds)
            val (pid, scratch) = Files.readAllLines(marker).single().split(' ', limit = 2)
            val handle = ProcessHandle.of(pid.toLong()).orElseThrow()
            a.cancelAndJoin()
            assertTrue(b.isActive)
            assertTrue(handle.isAlive)
            b.cancelAndJoin()
            assertFalse(handle.isAlive)
            assertFalse(Files.exists(Path.of(scratch)))
            assertEquals(1, Files.readAllLines(marker).size)
            val retry = validate()
            while (Files.readAllLines(marker).size < 2) delay(20.milliseconds)
            retry.cancelAndJoin()
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX, OS.MAC)
    fun cancellationStopsCompilerAndDeletesScratch(@TempDir sdk: Path) = runBlocking(Dispatchers.IO) {
        val compiler = Files.writeString(sdk.resolve("slangc"), $$$"""
            #!/bin/sh
            printf '%s\n%s\n' "$$" "$PWD" > "$0.started"
            exec sleep 30
        """.trimIndent() + "\n")
        val server = Files.writeString(sdk.resolve("slangd"), "#!/bin/sh\nexit 1\n")
        assertTrue(compiler.toFile().setExecutable(true))
        assertTrue(server.toFile().setExecutable(true))
        runInEdtAndWait {
            val settings = ProjectSettings.getInstance(fixture.project)
            settings.setState(settings.state.copy(explicitSlangdLocation = sdk.toString()))
        }
        val job = launch { compileShader(fixture.project, target, ShaderVariant(), validation = false) }
        withTimeout(10.seconds) {
            val marker = sdk.resolve("slangc.started")
            while (!Files.exists(marker) || Files.readAllLines(marker).size < 2) delay(20.milliseconds)
            val (pid, scratch) = Files.readAllLines(marker)
            job.cancelAndJoin()
            assertFalse(ProcessHandle.of(pid.toLong()).filter(ProcessHandle::isAlive).isPresent)
            assertFalse(Files.exists(Path.of(scratch)))
        }
    }
}
