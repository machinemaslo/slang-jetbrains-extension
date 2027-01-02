package slanglsp.gpu.validation.spirv

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test

@Tag("fast")
@Tag("gpu")
internal class CompiledInterfaceTest {
    /** Only the declaration prefix read by the decoder, with a single float vertex output. */
    private fun decode(
        exported: Int = 0x6e69616d, // main
        variable: Int = 4,
        extra: IntArray = intArrayOf(),
        target: Int = 2,
        location: Int = 2,
    ): CompiledInterface? {
        val words = intArrayOf(
            0x07230203, 0x10500, 0, 32, 0,
            0x6000f, 0, 1, exported, 0, variable, // OpEntryPoint Vertex
            0x40047, 4, 30, location,
            0x30016, 2, 32, // float
            *extra,
            0x40020, 3, 3, target, // Output pointer
            0x4003b, 3, 4, 3, // OpVariable
            0x50036, 5, 1, 0, 6, // OpFunction
        )
        val bytes = ByteBuffer.allocate(words.size * Int.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        bytes.asIntBuffer().put(words)
        return compiledInterface(bytes.array(), "draw", "vertex")
    }

    @Test
    fun boundsArrayExpansionAndRejectsUnprovenShapes() {
        fun matrixArray(
            length: Int,
            location: Int = 2,
            element: Int = 11,
            columns: Int = 2,
            constant: Int = 0x4002b,
        ) = checkNotNull(decode(target = 12, location = location, extra = intArrayOf(
            0x40015, 8, 32, 0,
            constant, 8, 9, length,
            0x40017, 10, 2, 3,
            0x40018, 11, 10, columns,
            0x4001c, 12, element, 9,
        ))).outputs

        val supported = matrixArray(32)
        assertEquals(3, supported[65]?.components)
        assertNull(supported[66])
        for (length in listOf(-1, 0, 33, Int.MAX_VALUE)) assertNull(matrixArray(length)[2])
        assertNull(matrixArray(1, element = 12)[2])
        assertNull(matrixArray(1, columns = 5)[2])
        assertNull(matrixArray(1, constant = 0x40032)[2]) // OpSpecConstant
        assertNull(matrixArray(1, location = Int.MAX_VALUE)[Int.MAX_VALUE.toLong()])
    }

    @Test
    fun acceptsTheRequestedEntryOrSlangsDefaultExport() {
        assertEquals("Float", decode()?.outputs?.get(2L)?.type)
        assertEquals("Float", decode(exported = 0x77617264)?.outputs?.get(2L)?.type) // draw
        assertNull(decode(exported = 0x74736574)) // test
    }

    @Test
    fun repeatedLocalNamesMustAgree() {
        fun named(second: Int) = decode(extra = intArrayOf(0x30005, 7, 120, 0x30005, 7, second))
        assertEquals("Float", named(120)?.outputs?.get(2L)?.type)
        assertNull(named(121))
    }

    @Test
    fun rejectsMissingVariablesAndContradictoryDeclarations() {
        assertNull(decode(variable = 7))
        assertNull(decode(extra = intArrayOf(0x40047, 4, 30, 3)))
        assertNull(decode(extra = intArrayOf(0x30047, 4, 30)))
        assertNull(decode(extra = intArrayOf(0x4003b, 3, 2, 3)))
        assertNull(decode(extra = intArrayOf(0x30016, 32, 32)))
        assertNull(decode(extra = intArrayOf(0x3003b, 3, 7)))
        assertNull(decode(extra = intArrayOf(0x30016, 2, 16)))
        assertNull(decode(extra = intArrayOf(0x6000f, 0, 7, 0x77617264, 0, 4)))
        assertNull(decode(extra = intArrayOf(0)))
    }
}
