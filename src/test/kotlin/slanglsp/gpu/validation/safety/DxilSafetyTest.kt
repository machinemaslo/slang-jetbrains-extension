package slanglsp.gpu.validation.safety

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test

@Tag("fast")
@Tag("gpu")
internal class DxilSafetyTest {
    // Container headers only. Exercise the decoder independently of DXV's bitcode validation.
    private fun container(): ByteArray {
        val data = ByteBuffer.allocate(140).order(ByteOrder.LITTLE_ENDIAN)
        data.put("DXBC".encodeToByteArray())
        data.position(20)
        data.putInt(1).putInt(data.capacity()).putInt(2).putInt(40).putInt(104)
        data.put("PSV0".encodeToByteArray()).putInt(56).putInt(48)
        data.putInt(76, 5).putInt(88, 64).putInt(92, 1).putInt(96, 1)
        data.position(104)
        data.put("DXIL".encodeToByteArray()).putInt(28).putInt(0x50066).putInt(7)
        data.put("DXIL".encodeToByteArray()).putInt(0x106).putInt(16).putInt(4).putInt(0xDEC04342.toInt())
        return data.array()
    }

    private val listing = """
        ; NumThreads=(64,1,1)
        @values = internal unnamed_addr addrspace(3) global [32 x i32] zeroinitializer, align 4
        define void @main() {
          %1 = call i32 @dx.op.flattenedThreadIdInGroup.i32(i32 96)
          %2 = icmp ult i32 %1, 64
          br i1 %2, label %3, label %5
        ; <label>:3 ; preds = %0
          %4 = getelementptr [32 x i32], [32 x i32] addrspace(3)* @values, i32 0, i32 %1
          store i32 %1, i32 addrspace(3)* %4, align 4
          br label %5
        ; <label>:5 ; preds = %3, %0
          ret void
        }
    """.trimIndent()

    @Test
    fun rejectsBrokenContainersAndContradictoryStages() {
        val bytes = container()
        for (length in bytes.indices) assertNull(dxilSafety(bytes.copyOf(length), "main", listing, ""))
        for (offset in listOf(0, 20, 24, 28, 32, 36, 44, 48, 76, 88, 92, 96, 108, 112, 120, 136)) {
            val corrupt = bytes.copyOf()
            ByteBuffer.wrap(corrupt).order(ByteOrder.LITTLE_ENDIAN).putInt(offset, Int.MAX_VALUE)
            assertNull(dxilSafety(corrupt, "main", listing, ""), "offset $offset")
        }
    }

    @Test
    fun requiresReachableMemoryOperationAndMatchingProgram() {
        val bytes = container()
        val result = checkNotNull(dxilSafety(bytes, "main", listing, ""))
        assertEquals(128L, result.sharedBytes)
        assertEquals(Hazard.BOUNDS, result.findings.single().kind)
        assertEquals(-1, result.findings.single().offset)
        for (control in listOf(
            listing.replace("i32 %1, 64", "i32 %1, 32"),
            listing.replace("64,1,1", "32,1,1"),
            listing.replace("@main", "@other"),
            listing.replace("addrspace(3)* %4", "addrspace(3)* %42"),
            listing.replace("label %3", "label %99"),
            listing.replace("icmp ult", "icmp slt"),
            listing.replace("store i32", "atomicrmw i32"),
            listing.lineSequence().filterNot { "store i32" in it }.joinToString("\n"),
            listing.substringBefore("ret void"),
        )) {
            val unknown = checkNotNull(dxilSafety(bytes, "main", control, ""))
            assertEquals(GroupSize(64, 1, 1), unknown.dimensions)
            assertTrue(unknown.findings.isEmpty(), control)
        }
    }
}
