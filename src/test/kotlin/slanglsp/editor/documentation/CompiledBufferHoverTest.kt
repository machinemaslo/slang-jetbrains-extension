package slanglsp.editor.documentation

import com.intellij.testFramework.LightVirtualFile
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import slanglsp.SlangBundle.message
import slanglsp.analysis.DiskRevision
import slanglsp.build.CompilationEvidence
import slanglsp.build.CompilerEntry
import slanglsp.build.MatrixLayout
import slanglsp.build.ShaderResult
import slanglsp.build.ShaderTarget
import slanglsp.build.ShaderVariant
import slanglsp.build.ValidationOutcome
import slanglsp.build.validation.ValidationReport
import slanglsp.build.validation.ValidationState
import slanglsp.gpu.connections.ResourceDeclaration
import slanglsp.gpu.model.Address
import slanglsp.build.engine.CompilerSdk
import slanglsp.gpu.validation.PipelineArtifact
import slanglsp.gpu.validation.bufferLayout
import slanglsp.gpu.validation.buffers.BufferRecord
import slanglsp.gpu.validation.changes
import slanglsp.gpu.validation.directx.DirectXBufferLayouts
import slanglsp.gpu.validation.spirv.CompiledInterface
import slanglsp.renderdoc.Binding
import slanglsp.renderdoc.BufferField
import slanglsp.renderdoc.ShaderModule
import slanglsp.settings.project.ProjectSettings

@Tag("fast")
@Tag("gpu")
internal class CompiledBufferHoverTest {
    private val file = LightVirtualFile("main.slang")
    private val target = ShaderTarget(file, "main", "compute", 0)
    private val declaration = ResourceDeclaration("tiles", 0, "StructuredBuffer", "Tile", null)
    private val settings = ProjectSettings.State()
    private val binding = Binding(
        name = "tiles", kind = "storage", space = 0, slot = 1, stride = 32,
        resourceKind = "Buffer", resourceType = "StructuredBuffer",
        fields = listOf(BufferField("gain", 0, "Float"), BufferField("tint", 16, "Float", columns = 4)),
    )
    private val packed = binding.copy(
        stride = 20, fields = listOf(binding.fields.first(), binding.fields.last().copy(offset = 4)),
    )
    private val spirv = PipelineArtifact.Spirv(CompiledInterface(ShaderModule(bindings = listOf(binding))))
    private val layout = checkNotNull(spirv.bufferLayout(declaration))
    private val active = report(ShaderVariant(), spirv)
    private val dxil = report(
        ShaderVariant(name = "DX", target = "dxil", profile = "sm_6_6"),
        PipelineArtifact.Buffers(DirectXBufferLayouts(mapOf("tiles" to record(packed)), emptyMap())),
    )
    private val cpp = report(
        ShaderVariant(name = "CPU", target = "cpp", profile = ""),
        PipelineArtifact.Cpp(mapOf("tiles" to record(packed.copy(stride = 32)))),
    )

    private fun record(value: Binding) = checkNotNull(BufferRecord.create(value))

    private fun report(variant: ShaderVariant, artifact: PipelineArtifact) = ValidationReport(
        target, variant, ValidationState.PASSED,
        ShaderResult(ValidationOutcome.COMPILED, emptyList(), inputs = setOf(file), completeInputs = true, shaderInterface = artifact),
        setOf(file), explicit = true,
    )

    private fun evidence(report: ValidationReport, digest: String = "same", conditional: Boolean = false): CompilationEvidence {
        val time = FileTime.fromMillis(1)
        val revision = DiskRevision(DiskRevision.Kind.FILE, null, 10, time, time, null)
        val result = checkNotNull(report.result)
        return CompilationEvidence(
            CompilerEntry(report.target.file.path, report.target.entry, report.target.stage, report.variant),
            settings.sourceAnalysisSettings(report.variant), CompilerSdk(Path.of("slangd"), Path.of("sdk"), revision),
            result.inputs.associateWith { digest }, checkNotNull(result.shaderInterface), conditionalInputs = conditional,
        )
    }

    private fun changes(vararg peers: ValidationReport, invalidated: ValidationReport? = null) =
        layout.changes(active, listOf(active, *peers), declaration, evidence(active)) {
            if (it === invalidated) null else evidence(it)
        }

    @Test
    fun skipsDifferentContentConditionalDeclarationsAndValidatorProducts() {
        for (peer in listOf(evidence(dxil, "changed"), evidence(dxil, conditional = true))) {
            assertTrue(layout.changes(active, listOf(dxil), declaration, evidence(active)) { peer }.isEmpty())
        }
        assertNull(PipelineArtifact.Spirv(spirv.module, validatorProduct = true).bufferLayout(declaration))
        assertNull(spirv.bufferLayout(ResourceDeclaration("tiles", 0, "RWStructuredBuffer", "Tile", null)))
    }

    @Test
    fun showsCompiledStrideAndFirstOffsetDifferenceEvenWhenStridesMatch() {
        val changes = changes(dxil, cpp)
        assertEquals(listOf("C++", "DXIL"), changes.map { it.layout.target })
        assertEquals(listOf(4L, 4L), changes.map { it.layout.record.offsets()["tint"] })
        val properties = layout.properties(changes)
        assertTrue(properties.all { it.bytes })
        assertEquals(
            listOf(
                message("documentation.shader.target.stride", "SPIR-V") to "32",
                message("documentation.shader.target.offset", "SPIR-V", "tint") to "16",
                message("documentation.shader.target.offset", "C++", "tint") to "4",
                message("documentation.shader.target.stride", "DXIL") to "20",
                message("documentation.shader.target.offset", "DXIL", "tint") to "4",
            ),
            properties.map { it.label to it.value },
        )
    }

    @Test
    fun skipsStaleAmbiguousAndUnrelatedBuilds() {
        assertTrue(changes(dxil, invalidated = dxil).isEmpty())
        assertTrue(changes(dxil, dxil.copy(variant = dxil.variant.copy(name = "Second"))).isEmpty())
        val result = checkNotNull(dxil.result)
        val excluded = listOf(
            dxil.copy(state = ValidationState.STALE),
            dxil.copy(target = target.copy(file = LightVirtualFile("other.slang"))),
            dxil.copy(target = target.copy(entry = "other")),
            dxil.copy(target = target.copy(stage = "vertex")),
            dxil.copy(result = result.copy(inputs = result.inputs + LightVirtualFile("other.slangh"))),
            dxil.copy(variant = dxil.variant.copy(defines = listOf("FOO"))),
            dxil.copy(variant = dxil.variant.copy(includePaths = listOf("lib"))),
            dxil.copy(variant = dxil.variant.copy(matrixLayout = MatrixLayout.ROW_MAJOR)),
        )
        for (peer in excluded) assertTrue(changes(peer).isEmpty(), peer.toString())
        val mismatch = ResourceDeclaration("tiles", 0, "StructuredBuffer", "Tile", Address.Vulkan(0, 2, 0))
        assertNull(spirv.bufferLayout(mismatch))
        val bindings = listOf(binding, binding.copy(slot = 2), binding.copy(slot = 2, name = "alias"))
        val ambiguous = PipelineArtifact.Spirv(CompiledInterface(ShaderModule(bindings = bindings)))
        assertNull(ambiguous.bufferLayout(declaration))
    }

    @Test
    fun comparesMoreThanOneChangedField() {
        val a = record(binding.copy(fields = listOf(BufferField("x", 0, "Float"), BufferField("y", 16, "Float"))))
        val b = record(binding.copy(fields = listOf(BufferField("x", 4, "Float"), BufferField("y", 8, "Float"))))
        assertEquals(listOf("x", "y"), a.layoutChange(b)?.fields)
    }

    @Test
    fun comparesOnlyEquivalentFieldsAndRetainsArrayStrideWitnesses() {
        assertNull(layout.record.layoutChange(record(binding)))
        assertNull(layout.record.layoutChange(record(packed.copy(fields = packed.fields.take(1)))))
        val values = BufferField("values", 0, "Float", elements = 2, arrayStride = 8)
        val array = record(binding.copy(fields = listOf(values)))
        val peer = record(binding.copy(fields = listOf(values.copy(arrayStride = 4))))
        assertEquals("values[1]", array.layoutChange(peer)?.field)
    }
}
