package slanglsp.gpu.validation.cpu

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import slanglsp.gpu.validation.buffers.BufferDifference

@Tag("fast")
@Tag("gpu")
internal class CppBufferRecordsTest {
    // Slang 2026.22 C++ output, Clang 23 -fdump-record-layouts.
    private val globals = """
        *** Dumping AST Record Layout
                 0 | struct GlobalParams_0
                 0 |   struct StructuredBuffer<struct Item_0_0> items_0_0
                 0 |     struct Item_0_0 * data
                 8 |     size_t count
                16 |   struct RWStructuredBuffer<struct Item_0_0> results_0
                16 |     struct Item_0_0 * data
                24 |     size_t count
                   | [sizeof=32, dsize=32, align=8,
                   |  nvsize=32, nvalign=8]
    """.trimIndent()

    private val item = """
        *** Dumping AST Record Layout
                 0 | struct Item_0_0
                 0 |   int32_t index_0
                 4 |   uint32_t id_0
                 8 |   struct Vector<int, 2> pair_0
                 8 |     int x
                12 |     int y
                16 |   struct Vector<unsigned int, 3> pos_0
                16 |     unsigned int x
                20 |     unsigned int y
                24 |     unsigned int z
                28 |   struct Vector<float, 4> tint_0_0
                28 |     float x
                32 |     float y
                36 |     float z
                40 |     float w
                   | [sizeof=44, dsize=44, align=4,
                   |  nvsize=44, nvalign=4]
    """.trimIndent()

    @Test
    fun resolvesBothAccessModesAndRemovesOneSuffix() {
        val records = cppBufferRecords("$globals\n\n$item".replace("\n", "\r\n"))
        assertEquals(setOf("items_0", "results"), records.keys)
        val reader = records.getValue("items_0")
        assertEquals(44L, reader.stride)
        assertEquals(0, reader.fieldOffset("index"))
        assertEquals(4, reader.fieldOffset("id"))
        assertEquals(8, reader.fieldOffset("pair"))
        assertEquals(16, reader.fieldOffset("pos"))
        assertEquals(28, reader.fieldOffset("tint_0"))
        assertNull(reader.fieldOffset("tint"))
        assertNull(reader.fieldOffset("x"))
        assertNull(records.getValue("results").difference(reader))
        val changed = cppBufferRecords("${item.replace("uint32_t", "float")}\n$globals")
        val difference = reader.difference(changed.getValue("results")) as BufferDifference.Type
        assertEquals("UInt", difference.writer.scalar)
        assertEquals("Float", difference.reader.scalar)
    }

    @Test
    fun ignoresWrappersAndRequiresUniqueGlobalAndElementLayouts() {
        val wrapper = """
            *** Dumping AST Record Layout
                     0 | struct RWStructuredBuffer<struct Tile_0>
                     0 |   struct Tile_0 * data
                     8 |   size_t count
                       | [sizeof=16, dsize=16, align=8,
                       |  nvsize=16, nvalign=8]
        """.trimIndent()
        for (dump in listOf(wrapper, globals, item, "$item\n$item\n$globals", "$globals\n$item\n$globals")) {
            assertTrue(cppBufferRecords(dump).isEmpty(), dump)
        }
        val duplicate = globals.replace("results_0", "items_0_0")
        assertTrue(cppBufferRecords("$duplicate\n$item").isEmpty())
        val unknown = globals.replace("items_0_0", "items_0_1")
        assertEquals(setOf("results"), cppBufferRecords("$unknown\n$item").keys)
    }

    @Test
    fun rejectsIncompleteUnsupportedOrConflictingFieldsAndOversizedInput() {
        val invalid = listOf(
            item.dropLast(1),
            item.replace("index_0", "index_1"),
            item.replace("index_0", "id_0"),
            item.replace("uint32_t", "double"),
            item.replace("uint32_t", "float[1]"),
            item.replace("4 |   uint32_t", "0 |   uint32_t"),
            item.replace("4 |   uint32_t", "2147483648 |   uint32_t"),
            item.replace("20 |", "24 |"),
            item.replace("sizeof=44", "sizeof=40"),
            "$item\n" + "é".repeat(524288),
        )
        for ((index, layout) in invalid.withIndex()) {
            assertTrue(cppBufferRecords("$globals\n$layout").isEmpty(), "case $index")
        }
    }
}
