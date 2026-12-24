package slanglsp.gpu.connections.index

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import slanglsp.analysis.captureText
import slanglsp.analysis.sourceDigest
import slanglsp.gpu.model.Access
import slanglsp.gpu.model.Address
import slanglsp.gpu.model.Attachment
import slanglsp.gpu.model.BoundSet
import slanglsp.gpu.model.DescriptorWrite
import slanglsp.gpu.model.Location
import slanglsp.gpu.model.Pipeline
import slanglsp.gpu.model.ShaderFact
import slanglsp.gpu.model.TraceFact
import slanglsp.gpu.model.Use

@Tag("gpu")
@Tag("fast")
internal class FactStorageTest {
    @Test
    fun roundTripsEveryTagAndUnknownElements() {
        val rows = buildList {
            val digest = sourceDigest("shader")
            add(Pipeline("shade", 2))
            add(Location(1, 0))
            add(Attachment("bloom", 0))
            add(BoundSet("set", 1, "post"))
            add(DescriptorWrite("bloom", 2, "set"))
            add(TraceFact("image", "post.slang", "post", digest, Address.Vulkan(1, 2, 0)))
            for (address in listOf(Address.Color(0, 1), Address.Vulkan(1, 2, null),
                Address.Register('u', 2, 1, 0), Address.PushConstants)) {
                add(ShaderFact("tex", "post", "fragment", "global", address, 6, digest,
                    Access.entries.mapIndexed { i, mode -> Use(i + 10, mode) }, 2))
            }
        }
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { FactStorage.save(it, rows) }
        val input = DataInputStream(ByteArrayInputStream(bytes.toByteArray()))
        assertEquals(rows, FactStorage.read(input))
        assertEquals(-1, input.read())
    }

    @Test
    fun rejectsInvalidLengthsAndTags() {
        for (bytes in listOf(byteArrayOf(-1, -1, -1, -1), byteArrayOf(127, 0, 0, 0), byteArrayOf(0, 0, 0, 1, 99))) {
            assertThrows(IOException::class.java) { FactStorage.read(DataInputStream(ByteArrayInputStream(bytes))) }
        }
        assertFalse(FactStorage.fits(listOf(Pipeline("x".repeat(4097), 1))))
    }

    @Test
    fun onlyCaptureMatchingNormalizesSourceBytes() {
        val debug = "\uFEFFline\r\n"
        assertEquals(sourceDigest("line\n"), sourceDigest(captureText(debug)))
        assertFalse(sourceDigest(debug) == sourceDigest("line\n"))
    }
}
