package slanglsp.build.engine

import com.intellij.testFramework.LightVirtualFile
import com.intellij.testFramework.runInEdtAndWait
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import slanglsp.SlangBundle.message
import slanglsp.analysis.DiskRevision
import slanglsp.build.ShaderResult
import slanglsp.build.ValidationOutcome
import slanglsp.build.ShaderTarget
import slanglsp.build.ShaderVariant
import slanglsp.build.targets.ShaderOutput
import slanglsp.editor.NativeServerSupport
import slanglsp.gpu.validation.PipelineArtifact
import slanglsp.gpu.validation.PipelineEntry
import slanglsp.gpu.validation.PipelineLink
import slanglsp.gpu.validation.problems

@EnabledOnOs(OS.LINUX)
internal class SourceValidatorInterfaceTest {
    @Test
    fun onlySuccessfulSourceChecksSupplyStageInterfaces(@TempDir root: Path) = runBlocking(Dispatchers.IO) {
        val fixture = NativeServerSupport.isolatedFixture("SourceValidatorInterface")
        runInEdtAndWait {
            fixture.setUp()
            NativeServerSupport.enable(fixture.project)
        }
        try {
            val link = PipelineLink("Draw", PipelineEntry("v.slang", "drawVS"), PipelineEntry("f.slang", "drawPS"))
            for (format in listOf(ShaderOutput.GLSL, ShaderOutput.HLSL)) {
                val glsl = format == ShaderOutput.GLSL
                val tool = checkNotNull(sourceTool(format))
                val product = if (glsl) "checked.spv" else "checked.dxil"
                val executable = Files.writeString(root.resolve(tool), "#!/bin/sh\necho run >> calls\ncp input.bin $product\n")
                assertTrue(executable.toFile().setExecutable(true))
                val revision = checkNotNull(DiskRevision.read(executable, followLinks = true))
                val checks = OutputChecks(mapOf(tool to CheckTool(executable, revision)))
                val variant = ShaderVariant(target = format.id, profile = "")

                fun build(vertex: Boolean, bytes: ByteArray): ShaderResult {
                    val directory = Files.createTempDirectory(root, "check")
                    Files.write(directory.resolve("input.bin"), bytes)
                    val source = Files.writeString(directory.resolve("shader.${format.suffix}"), "void main() {}")
                    val entry = if (vertex) link.producer else link.consumer
                    val stage = if (vertex) "vertex" else "fragment"
                    val target = ShaderTarget(LightVirtualFile(entry.path), entry.entry, stage, 0)
                    val compiled = ShaderResult(ValidationOutcome.COMPILED, emptyList(), output = source)
                    fun validate(plan: OutputChecks) = plan.checkOutput(
                        fixture.project, format, source, target, variant, compiled, reflect = vertex,
                    )

                    val result = validate(checks)
                    assertTrue(result.success && result.diagnostics.isEmpty(), result.log)
                    assertEquals(message("build.check.accepted", format.id, tool), result.checkSummary)
                    assertEquals(source, result.output)
                    assertEquals("void main() {}", Files.readString(source))
                    assertEquals(listOf("run"), Files.readAllLines(directory.resolve("calls")))
                    // A skipped check must ignore even a decodable product left in the directory.
                    val skipped = validate(OutputChecks(emptyMap()))
                    assertTrue(skipped.checkSkipped)
                    assertNull(skipped.shaderInterface)
                    Files.delete(directory.resolve(product))
                    return result
                }

                fun stage(vertex: Boolean, width: Int) = checkNotNull(
                    build(vertex, if (glsl) spirv(vertex, width) else dxil(vertex, width)).shaderInterface,
                )

                val producer = stage(true, 2)
                assertTrue(link.problems(producer, stage(false, 2)).isEmpty())
                val mismatch = stage(false, 3)
                val warning = link.problems(producer, mismatch).single()
                val expected = if (glsl) {
                    message("gpu.pipeline.stage", link.name, "2", "float3", link.producer.path, "float2")
                } else {
                    message("gpu.pipeline.semantic", link.name, "UV", "2", "float.xyz", link.producer.path, "float.xy")
                }
                assertEquals(expected, warning)
                val emitted = when (producer) {
                    is PipelineArtifact.Spirv -> PipelineArtifact.Spirv(producer.module)
                    is PipelineArtifact.DirectX -> PipelineArtifact.DirectX(producer.module)
                    else -> error("Unexpected interface for $format")
                }
                assertTrue(link.problems(emitted, mismatch).isEmpty())
                assertNull(build(true, byteArrayOf(1)).shaderInterface)
                assertNull(build(true, if (glsl) spirv(false, 2) else dxil(false, 2)).shaderInterface)
            }
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }

    private fun words(vararg values: Int): ByteArray {
        val data = ByteBuffer.allocate(values.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        data.asIntBuffer().put(values)
        return data.array()
    }

    // Declaration prefixes only: one float vector at location 2 or semantic UV2.
    private fun spirv(vertex: Boolean, width: Int): ByteArray {
        val storage = if (vertex) 3 else 1
        return words(
            0x07230203, 0x10500, 0, 8, 0,
            0x6000f, if (vertex) 0 else 4, 5, 0x6e69616d, 0, 4,
            0x40047, 4, 30, 2,
            0x30016, 1, 32,
            0x40017, 2, 1, width,
            0x40020, 3, storage, 2,
            0x4003b, 3, 4, storage,
            0x50036, 6, 5, 0, 7,
        )
    }

    private fun dxil(vertex: Boolean, width: Int): ByteArray {
        val mask = (1 shl width) - 1
        val used = if (vertex) 15 xor mask else mask
        return words(
            0x43425844, 0, 0, 0, 0, 1, 128, 2, 40, 92,
            if (vertex) 0x3147534f else 0x31475349, 44,
            1, 8, 0, 40, 2, 0, 3, 0, mask or (used shl 8), 0, 0x5655,
            0x4c495844, 28, if (vertex) 0x10066 else 0x66, 7, 0x4c495844, 0x106, 16, 4, 0xDEC04342.toInt(),
        )
    }
}
