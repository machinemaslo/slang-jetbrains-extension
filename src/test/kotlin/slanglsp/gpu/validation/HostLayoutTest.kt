package slanglsp.gpu.validation

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import slanglsp.gpu.validation.directx.DirectXInterface
import slanglsp.gpu.validation.spirv.CompiledInterface
import slanglsp.renderdoc.Binding
import slanglsp.renderdoc.BufferField
import slanglsp.renderdoc.ShaderModule

@Tag("fast")
@Tag("gpu")
internal class HostLayoutTest {
    private fun links(host: String) = pipelineLinks("""
        [{"name":"Tiles","writer":{"file":"a.slang","entry":"produce","buffer":"tiles"},
          "reader":{"file":"b.slang","entry":"consume","buffer":"input"},"host":$host}]
    """.trimIndent())

    private fun host(json: String) = checkNotNull(links(json).single().host)

    private val binding = Binding(
        kind = "storage", name = "tiles", space = 0, slot = 0, stride = 32,
        resourceKind = "Buffer", resourceType = "RWStructuredBuffer",
        fields = listOf(
            BufferField("data[1].weight", 4, "Float"),
            BufferField("basis[0][1]", 8, "Float"),
            BufferField("values", 16, "UInt", elements = 2, arrayStride = 8),
        ),
    )

    private fun artifact(vararg bindings: Binding) =
        PipelineArtifact.Spirv(CompiledInterface(ShaderModule(bindings = bindings.toList())))

    @Test
    fun checksOnlyProvenFieldsAndExplicitExpectations() {
        val layout = host("""{"stride":32,"offsets":{"data[1].weight":4,"basis[0][1]":8,"values[1]":24}}""")
        assertEquals(32, layout.stride)
        val module = artifact(binding)
        assertNull(layout.problem("Tiles", "tiles", module))
        val partial = host("""{"offsets":{"missing":0,"values[2]":0,"values[1]":20}}""")
        val issue = checkNotNull(partial.problem("Tiles", "tiles", module))
        assertTrue("values[1]" in issue && "20" in issue && "24" in issue, issue)
        val stride = checkNotNull(host("""{"stride":40}""").problem("Tiles", "tiles", module))
        assertTrue("tiles" in stride && "40" in stride && "32" in stride, stride)
    }

    @Test
    fun skipsAmbiguousIncompleteAndUnsupportedEvidence() {
        val layout = host("""{"stride":16}""")
        val directX = PipelineArtifact.DirectX(
            DirectXInterface(vertex = false, dxil = true, fields = emptyMap(), descriptors = emptyList()),
        )
        assertNull(layout.problem("Tiles", "tiles", directX))
        assertNull(layout.problem("Tiles", "input", artifact(binding)))
        assertNull(layout.problem("Tiles", "tiles", artifact(binding, binding.copy(slot = 1))))
        assertNull(layout.problem("Tiles", "tiles", artifact(binding, binding.copy(name = "alias"))))
        assertNull(layout.problem("Tiles", "tiles", artifact(binding.copy(fields = emptyList()))))
    }

    @Test
    fun rejectsMalformedAndAmbiguousContracts() {
        for (value in listOf(
            "null", "{}", "[]", """{"size":8}""", """{"stride":0}""", """{"stride":65537}""",
            """{"stride":"8"}""", """{"stride":8.1}""", """{"stride":4,"stride":8}""",
            """{"offsets":{}}""", """{"offsets":{"x":-1}}""", """{"offsets":{"x":4,"x":0}}""",
            """{"stride":8,"offsets":{"x":8}}""", """{"offsets":{"x..y":0}}""", """{"offsets":{"x[-1]":0}}""",
        )) {
            assertTrue(links(value).isEmpty(), value)
        }
        assertTrue(pipelineLinks("""
            [{"name":"Draw","vertex":{"file":"a","entry":"vs"},"fragment":{"file":"b","entry":"fs"},"host":{"stride":8}}]
        """.trimIndent()).isEmpty())
    }
}
