package slanglsp.build

import com.intellij.testFramework.LightVirtualFile
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import slanglsp.analysis.DiskRevision
import slanglsp.build.engine.CheckTool
import slanglsp.gpu.runtime.PreviewToolchain
import slanglsp.gpu.validation.PipelineArtifact
import slanglsp.gpu.validation.spirv.CompiledInterface
import slanglsp.renderdoc.ShaderModule
import slanglsp.settings.project.ProjectSettings

@Tag("fast")
@Tag("gpu")
internal class CompilationEvidenceTest {
    @Test
    fun downstreamIdentityRequiresOneAbsolutePathAndTracksChanges(@TempDir root: Path) {
        val library = Files.writeString(root.resolve(System.mapLibraryName("dxcompiler")), "first")
        val trace = "dxc path: $library"
        assertNull(downstreamCompiler("dxc path: not found", "dxil"))
        assertNull(downstreamCompiler("$trace\n$trace", "dxil"))
        val initial = checkNotNull(downstreamCompiler(trace, "dxil"))
        assertTrue(initial.current())
        Files.writeString(checkNotNull(initial.validatorPath), "validator")
        assertFalse(initial.current())
        val paired = checkNotNull(downstreamCompiler(trace, "dxil"))
        Files.writeString(library, "replacement")
        assertFalse(paired.current())
    }

    @Test
    fun downstreamReportsMustBelongToTheSelectedBackend(@TempDir root: Path) {
        val file = Files.writeString(root.resolve("compiler"), "original")
        for ((target, tool) in mapOf("ptx" to "nvrtc", "llvm-shader-ir" to "llvm", "metallib" to "metal", "spirv-asm" to "spirv-dis")) {
            val trace = "$tool path: $file"
            assertNull(downstreamCompiler(trace, "cpp"))
            assertNull(downstreamCompiler("$trace\n$trace", target))
            val identity = checkNotNull(downstreamCompiler(trace, target))
            assertTrue(identity.current())
            Files.writeString(file, "changed: $target")
            assertFalse(identity.current())
        }
    }

    @Test
    fun comparesDistinctTranslationUnitsOnlyWhenTheirSharedInputsAndEnvironmentAgree() {
        val header = LightVirtualFile("common.slangh")
        val vertex = LightVirtualFile("vertex.slang")
        val pixel = LightVirtualFile("pixel.slang")
        val time = FileTime.fromMillis(1)
        val revision = DiskRevision(DiskRevision.Kind.FILE, null, 10, time, time, null)
        val compiler = PreviewToolchain(Path.of("slangc"), revision, revision)
        val variant = ShaderVariant()
        val settings = ProjectSettings.State().sourceAnalysisSettings()
        val producer = CompilationEvidence(
            CompilerEntry(vertex.path, "vs", "vertex", variant), settings, compiler,
            mapOf(vertex to "vertex", header to "old"),
            PipelineArtifact.Spirv(CompiledInterface(ShaderModule(stage = "Vertex"))),
        )
        val fragment = PipelineArtifact.Spirv(CompiledInterface(ShaderModule(stage = "Pixel")))
        fun compare(
            shared: String = "old",
            tools: PreviewToolchain = compiler,
            recipe: ShaderVariant = variant,
            macros: List<String> = emptyList(),
            validators: Map<String, CheckTool> = emptyMap(),
        ) = producer.compatibleWith(CompilationEvidence(
            CompilerEntry(pixel.path, "fs", "fragment", recipe), settings.copy(predefinedMacros = macros), tools,
            mapOf(pixel to "pixel", header to shared), fragment, checkTools = validators,
        ))

        assertTrue(compare())
        assertFalse(compare(shared = "new"))
        assertFalse(compare(validators = mapOf("spirv-val" to CheckTool(Path.of("spirv-val"), revision))))
        assertFalse(compare(tools = compiler.copy(library = revision.copy(size = 11))))
        assertFalse(compare(recipe = variant.copy(matrixLayout = MatrixLayout.ROW_MAJOR)))
        assertFalse(compare(macros = listOf("QUALITY=1")))
    }
}
