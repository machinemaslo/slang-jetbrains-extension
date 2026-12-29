package slanglsp.renderdoc

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import slanglsp.editor.navigation.gpu.boundLayout
import slanglsp.editor.navigation.gpu.bufferLayout
import slanglsp.editor.navigation.gpu.hexRows

@Tag("gpu")
@Tag("fast")
internal class BufferLayoutTest {
    @Test
    fun constantBlocksRespectAlignmentAndRawOffsets() {
        val binding = Binding(kind = "constant", stride = 4, fields = listOf(BufferField("scale", 0, "Float")))
        assertNull(binding.boundLayout(0, 3))
        val layout = checkNotNull(binding.boundLayout(0, 256))
        val bytes = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putFloat(0.25f).array()
        assertEquals(listOf("0", "0.25"), layout.decode(bytes, 0).single())
        assertEquals(listOf("0x900", "01 ff"), hexRows(byteArrayOf(1, -1), 2304).single())
    }

    @Test
    fun matrixStrideAndLayoutAmbiguity() {
        val member = BufferField("transform", 0, "SInt", rows = 2, columns = 2, matrixStride = 16, rowMajor = false)
        val reflected = Binding(stride = 32, fields = listOf(member))
        val layout = checkNotNull(bufferLayout(reflected, 32, 64))
        val bytes = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN)
        bytes.putInt(0, 1).putInt(4, 3).putInt(16, 2).putInt(20, 4)
        assertEquals(listOf("9", "1, 2, 3, 4"), layout.decode(bytes.array(), 9).single())
        val after = bytes.array().clone()
        after[8] = 5 // Padding is not a field change.
        assertEquals(layout.decode(bytes.array(), 9), layout.compare(bytes.array(), after, 9))
        after[16] = 7
        assertEquals(listOf("9", "1, 2, 3, 4 → 1, 7, 3, 4"), layout.compare(bytes.array(), after, 9).single())
        assertNull(bufferLayout(reflected.copy(fields = listOf(member, member)), 32, 64))
        assertNull(bufferLayout(reflected.copy(fields = emptyList()), 32, 64))
        assertNull(bufferLayout(reflected, 16, 64))
    }
}
