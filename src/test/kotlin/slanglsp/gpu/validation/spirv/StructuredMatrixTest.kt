package slanglsp.gpu.validation.spirv

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import slanglsp.gpu.validation.buffers.BufferDifference
import slanglsp.gpu.validation.buffers.BufferRecord

@Tag("fast")
@Tag("gpu")
internal class StructuredMatrixTest {
    /** A nested float2x2 followed by a scalar, with independent member decorations. */
    private fun record(
        order: Int = 5,
        step: Int = 16,
        extra: IntArray = intArrayOf(),
        inner: Int = 5,
        tail: Int = 48,
        vector: Int = 3,
        offsetDecoration: Int = 35,
        strideDecoration: Int = 7,
    ): BufferRecord? {
        val words = intArrayOf(
            0x07230203, 0x10500, 0, 15, 0,
            0x6000f, 5, 1, 0x6e69616d, 0, 11,
            0x70005, 9, 0x75727453, 0x72757463, 0x75426465, 0x72656666, 0,
            0x30005, 11, 0x62,
            0x40006, 5, 0, 0x6d, // m
            0x40006, 7, 0, 0x69, // i
            0x40006, 7, 1, 0x78, // x
            0x40047, 11, 33, 0,
            0x40047, 11, 34, 0,
            0x50048, 9, 0, 35, 0,
            0x40047, 8, 6, 64,
            0x50048, 7, 0, 35, 16,
            0x50048, 7, 1, 35, tail,
            0x50048, 5, 0, offsetDecoration, 0,
            0x40048, 5, 0, order,
            0x50048, 5, 0, strideDecoration, step,
            *extra,
            0x30016, 2, 32,
            0x40017, 3, 2, 2,
            0x40018, 4, vector, 2,
            0x3001e, 5, 4,
            0x4001e, 7, inner, 2,
            0x3001d, 8, 7,
            0x3001e, 9, 8,
            0x40020, 10, 12, 9,
            0x4003b, 10, 11, 12,
            0x50036, 12, 1, 0, 13,
        )
        val bytes = ByteBuffer.allocate(words.size * Int.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        bytes.asIntBuffer().put(words)
        return compiledInterface(bytes.array(), "main", "compute")?.record("b")
    }

    @Test
    fun rejectsIncompleteContradictoryOrOverlappingLayouts() {
        assertNull(record(order = 0))
        assertNull(record(strideDecoration = 0))
        assertNull(record(step = 0))
        assertNull(record(step = 4))
        assertNull(record(step = 9))
        assertNull(record(step = 1 shl 30))
        assertNull(record(extra = intArrayOf(0x40048, 5, 0, 4)))
        assertNull(record(extra = intArrayOf(0x50048, 5, 0, 7, 16)))
        assertNull(record(extra = intArrayOf(0x40048, 7, 0, 5)))
        assertNull(record(offsetDecoration = 0))
        assertNull(record(inner = 7)) // cyclic type
        assertNull(record(vector = 2))
        assertNull(record(tail = 44)) // final vector's reserved padding
    }

    @Test
    fun comparesOnlyOccupiedWordsOfNestedMatrices() {
        val padded = checkNotNull(record())
        val packed = checkNotNull(record(step = 8))
        val padding = padded.difference(packed) as BufferDifference.Padding
        assertEquals("i.m[1][0]", padding.field)
        assertEquals(24L, padding.offset)
        val transpose = padded.difference(checkNotNull(record(order = 4))) as BufferDifference.Offset
        assertEquals("i.m[0][1]", transpose.reader.name)
        assertEquals("i.m[1][0]", transpose.actual)
    }
}
