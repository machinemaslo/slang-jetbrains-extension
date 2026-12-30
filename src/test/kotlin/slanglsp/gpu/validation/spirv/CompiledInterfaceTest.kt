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
    ): CompiledInterface? {
        val words = intArrayOf(
            0x07230203, 0x10500, 0, 8, 0,
            0x6000f, 0, 1, exported, 0, variable, // OpEntryPoint Vertex
            0x40047, 4, 30, 2, // Location 2
            *extra,
            0x30016, 2, 32, // float
            0x40020, 3, 3, 2, // Output pointer
            0x4003b, 3, 4, 3, // OpVariable
            0x50036, 5, 1, 0, 6, // OpFunction
        )
        val bytes = ByteBuffer.allocate(words.size * Int.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        bytes.asIntBuffer().put(words)
        return compiledInterface(bytes.array(), "draw", "vertex")
    }

    @Test
    fun acceptsTheRequestedEntryOrSlangsDefaultExport() {
        assertEquals("Float", decode()?.outputs?.get(2L)?.type)
        assertEquals("Float", decode(exported = 0x77617264)?.outputs?.get(2L)?.type) // draw
        assertNull(decode(exported = 0x74736574)) // test
    }

    @Test
    fun rejectsMissingVariablesAndContradictoryDeclarations() {
        assertNull(decode(variable = 7))
        assertNull(decode(extra = intArrayOf(0x40047, 4, 30, 3)))
        assertNull(decode(extra = intArrayOf(0x30016, 2, 16)))
        assertNull(decode(extra = intArrayOf(0x6000f, 0, 7, 0x77617264, 0, 4)))
        assertNull(decode(extra = intArrayOf(0)))
    }
}
