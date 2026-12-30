package slanglsp.gpu.validation.spirv

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import slanglsp.gpu.validation.buffers.BufferDifference
import slanglsp.gpu.validation.buffers.BufferRecord
import slanglsp.renderdoc.Region

@Tag("fast")
@Tag("gpu")
internal class StructuredArrayTest {
    private fun record(
        length: Int = 4,
        stride: Int = 4,
        constant: Int = 43,
        lengthType: Int = 2,
        element: Int = 3,
        decoration: Int = 6,
        offset: Int = 0,
        innerOffset: Int = 0,
        innerType: Int = 3,
    ): BufferRecord? {
        val words = intArrayOf(
            0x07230203, 0x10500, 0, 15, 0,
            0x6000f, 5, 1, 0x6e69616d, 0, 11, // main
            0x70005, 9, 0x75727453, 0x72757463, 0x75426465, 0x72656666, 0, // StructuredBuffer
            0x30005, 11, 0x62, // b
            0x40006, 7, 0, 0x78, // x
            0x40006, 14, 0, 0x79, // y
            0x50048, 14, 0, 35, innerOffset,
            0x40047, 11, 33, 0,
            0x40047, 11, 34, 0,
            0x50048, 9, 0, 35, 0,
            0x40047, 8, 6, 16, // record stride
            0x50048, 7, 0, 35, offset,
            0x40047, 5, decoration, stride,
            0x40015, 2, 32, 0, // uint
            0x30016, 3, 32, // float
            (4 shl 16) or constant, lengthType, 4, length,
            0x4001c, 6, 3, 4, // nested array candidate
            0x3001e, 14, innerType,
            0x4001c, 5, element, 4,
            0x3001e, 7, 5, // record
            0x3001d, 8, 7, // runtime array
            0x3001e, 9, 8, // block
            0x40020, 10, 12, 9,
            0x4003b, 10, 11, 12,
            0x50036, 12, 1, 0, 13,
        )
        val bytes = ByteBuffer.allocate(words.size * Int.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        bytes.asIntBuffer().put(words)
        return compiledInterface(bytes.array(), "main", "compute")?.record("b")
    }

    @Test
    fun rejectsUnprovenLengthsNestedArraysAndInvalidExtents() {
        assertNull(record(constant = 50)) // OpSpecConstant
        assertNull(record(lengthType = 3))
        assertNull(record(length = 0))
        assertNull(record(length = 65))
        assertNull(record(element = 6))
        assertNull(record(decoration = 0))
        assertNull(record(length = 1, stride = 2))
        assertNull(record(length = 2, stride = 6))
        assertNull(record(length = 2, stride = 12))
        assertNull(record(stride = 1 shl 30))
        assertNull(record(offset = 4))
    }

    @Test
    fun checksRecordArrayElementBoundariesAndPadding() {
        val packed = checkNotNull(record(element = 14))
        val spaced = checkNotNull(record(element = 14, stride = 8, length = 2))
        val padding = spaced.difference(packed) as BufferDifference.Padding
        assertEquals("x[1].y", padding.field)
        assertEquals(4L, padding.offset)
        assertNull(record(element = 14, length = 2, innerOffset = 4))
        assertNull(record(element = 14, length = 1, innerType = 5)) // array/record cycle
        assertNull(record(element = 14, length = 2, stride = 1 shl 30))
    }

    @Test
    fun comparesOnlyOccupiedLanesAndIdentifiesDisplacedElements() {
        val packed = checkNotNull(record())
        val spaced = checkNotNull(record(length = 2, stride = 8))
        assertNull(packed.difference(packed))
        val padding = spaced.difference(packed) as BufferDifference.Padding
        assertEquals(4L, padding.offset)
        val mismatch = packed.difference(spaced) as BufferDifference.Offset
        assertEquals("x[1]", mismatch.reader.name)
        assertEquals(4, mismatch.writer.offset)
        assertEquals(8, mismatch.reader.offset)
        assertEquals("x[2]", mismatch.actual)
        assertNull(packed.difference(spaced, Region(size = 4)))
        assertNull(spaced.difference(packed, Region(offset = 4, size = 4)))
        val second = packed.difference(spaced, Region(offset = 24, size = 4)) as BufferDifference.Offset
        assertEquals("x[2]", second.actual)
    }
}
