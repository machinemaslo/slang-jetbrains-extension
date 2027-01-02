package slanglsp.gpu.validation.spirv

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import slanglsp.renderdoc.Binding
import slanglsp.renderdoc.BufferField
import slanglsp.renderdoc.ShaderModule

@Tag("fast")
@Tag("gpu")
internal class CompiledBufferTest {
    private val binding = Binding(
        kind = "storage", name = "tiles", space = 0, slot = 0, stride = 32,
        resourceKind = "Buffer", resourceType = "RWStructuredBuffer",
        fields = listOf(
            BufferField("data[1].weight", 4, "Float"),
            BufferField("basis[0][1]", 8, "Float"),
            BufferField("values", 16, "UInt", elements = 2, arrayStride = 8),
        ),
    )

    private fun compiled(vararg bindings: Binding) = CompiledInterface(ShaderModule(bindings = bindings.toList()))

    @Test
    fun resolvesOnlyKnownFieldsAndInBoundsElements() {
        val module = compiled(binding)
        val record = checkNotNull(module.record("tiles"))
        assertEquals(32L, module.bufferStride(checkNotNull(module.bufferAddress("tiles"))))
        assertEquals(4, record.fieldOffset("data[1].weight"))
        assertEquals(8, record.fieldOffset("basis[0][1]"))
        assertEquals(24, record.fieldOffset("values[1]"))
        assertNull(record.fieldOffset("values[2]"))
        assertNull(record.fieldOffset("missing"))
    }

    @Test
    fun skipsAmbiguousAndIncompleteRecords() {
        assertNull(compiled(binding).record("input"))
        assertNull(compiled(binding, binding.copy(slot = 1)).record("tiles"))
        assertNull(compiled(binding, binding.copy(name = "alias")).record("tiles"))
        assertNull(compiled(binding.copy(fields = emptyList())).record("tiles"))
    }
}
