package slanglsp.gpu.validation.directx

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import slanglsp.gpu.validation.PipelineArtifact
import slanglsp.gpu.validation.PipelineEntry
import slanglsp.gpu.validation.PipelineLink
import slanglsp.gpu.validation.problems

@Tag("fast")
@Tag("gpu")
internal class DirectXInterfaceTest {
    // Signature payloads emitted by DXC for vs_6_0 and ps_6_0. TEXCOORD2 shares a
    // vertex register with COLOR; the pixel shader reads only uv.xxzw and ignores COLOR.
    private val outputs = (
        "03000000 08000000 " +
            "00000000 68000000 00000000 01000000 03000000 00000000 0f000000 00000000 " +
            "00000000 74000000 02000000 00000000 03000000 01000000 030c0000 00000000 " +
            "00000000 7d000000 00000000 00000000 03000000 01000000 0c030000 00000000 " +
            "53565f50 6f736974 696f6e00 54455843 4f4f5244 00434f4c 4f520000"
        ).replace(" ", "").hexToByteArray()

    private val inputs = (
        "02000000 08000000 " +
            "00000000 48000000 02000000 00000000 03000000 00000000 0f0d0000 00000000 " +
            "00000000 51000000 00000000 00000000 03000000 01000000 03000000 00000000 " +
            "54455843 4f4f5244 00434f4c 4f520000"
        ).replace(" ", "").hexToByteArray()

    private fun words(vararg values: Int): ByteArray {
        val data = ByteBuffer.allocate(values.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        data.asIntBuffer().put(values)
        return data.array()
    }

    // Only the program header and bitcode magic are needed to establish the stage.
    private fun container(vararg parts: Pair<String, ByteArray>): ByteArray {
        val header = 32 + 4 * parts.size
        val size = header + parts.sumOf { 8 + it.second.size }
        val data = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
        data.put("DXBC".encodeToByteArray())
        data.position(20).putInt(1).putInt(size).putInt(parts.size)
        data.position(header)
        for ((i, part) in parts.withIndex()) {
            data.putInt(32 + 4 * i, data.position())
            data.put(part.first.encodeToByteArray()).putInt(part.second.size).put(part.second)
        }
        return data.array()
    }

    private fun program(version: Int) = words(version, 7, 0x4c495844, 0x100 + (version and 15), 16, 4, 0xDEC04342.toInt())

    // Linux DXC 1.10, -Qstrip_reflect. vs_6_2 -enable-16bit-types writes
    // float16_t2, int16_t, uint16_t and float. ps_6_2 reads the corresponding
    // min16 types and float. DXC packs AUX differently in the two signatures.
    private val names = "SV_Position\u0000TEXCOORD\u0000COLOR\u0000UV\u0000AUX\u0000\u0000\u0000".encodeToByteArray()
    private val nativeOutputs = words(
        5, 8,
        0, 168, 0, 1, 3, 0, 15, 0,
        0, 180, 1, 0, 6, 1, 0xc03, 0,
        0, 189, 0, 0, 5, 2, 0xe01, 0,
        0, 195, 0, 0, 4, 2, 0xd02, 0,
        0, 198, 0, 0, 3, 3, 0xe01, 0,
    ) + names
    private val minimumInputs = words(
        5, 8,
        0, 168, 0, 1, 3, 0, 15, 0,
        0, 180, 1, 0, 6, 1, 0x103, 1,
        0, 198, 0, 0, 3, 1, 0x404, 0,
        0, 189, 0, 0, 5, 2, 0x101, 4,
        0, 195, 0, 0, 4, 2, 0x202, 5,
    ) + names

    private fun nativeVertex() = checkNotNull(
        directXInterface(
            container("SFI0" to words(0x40000, 0), "OSG1" to nativeOutputs, "DXIL" to program(0x10062)),
            "vertex",
        )
    )

    private fun minimumPixel() = checkNotNull(
        directXInterface(
            container("SFI0" to words(0x10, 0), "ISG1" to minimumInputs, "DXIL" to program(0x62)),
            "pixel",
        )
    )

    @Test
    fun comparesOnlyKnownShaderModels() {
        val shader = nativeVertex()
        assertEquals("sm_6_2", shader.higherProfile("sm_6_0"))
        assertNull(shader.higherProfile("sm_6_2"))
        assertNull(shader.higherProfile("sm_6_8"))
        assertNull(shader.higherProfile(""))
    }

    @Test
    fun distinguishesNativeAndMinimumPrecisionWithoutWarningAboutPrecisionAlone() {
        val source = nativeVertex()
        val target = minimumPixel()
        assertEquals(
            listOf("float16_t.xy", "int16_t.x", "uint16_t.y", "float.x"),
            source.fields.values.map { it.describe() },
        )
        assertEquals(
            listOf("min16float.x", "float.z", "min16int.x", "min16uint.y"),
            target.fields.values.map { it.describe() },
        )
        assertNull(source.firstConflict(target))
        minimumInputs[56] = 3 // Full-precision float
        minimumInputs[68] = 0
        assertNull(source.firstConflict(minimumPixel()))
    }

    @Test
    fun checksSixteenBitLanesAndNumericFamiliesOnlyForUsedInputs() {
        nativeOutputs[65] = 13 // TEXCOORD1.x never written
        val source = nativeVertex()
        val conflict = checkNotNull(source.firstConflict(minimumPixel()))
        assertEquals("float16_t.y", conflict.provided)
        assertEquals("min16float.x", conflict.required)
        minimumInputs[65] = 2
        assertNull(source.firstConflict(minimumPixel()))
        minimumInputs[120] = 4 // COLOR now reads min16uint
        minimumInputs[132] = 5
        val mismatch = checkNotNull(source.firstConflict(minimumPixel()))
        assertEquals("int16_t.x", mismatch.provided)
        assertEquals("min16uint.x", mismatch.required)
        minimumInputs[129] = 0
        assertNull(source.firstConflict(minimumPixel()))
    }

    @Test
    fun requiresConsistentShaderModelFeatureFlagsAndPrecisionCodes() {
        val signature = "OSG1" to nativeOutputs
        val code = "DXIL" to program(0x10062)
        val native = "SFI0" to words(0x40000, 0)
        assertNull(directXInterface(container(signature, code), "vertex"))
        assertNull(directXInterface(container(signature, code, native, native), "vertex"))
        assertNull(directXInterface(container(signature, "DXIL" to program(0x10061), native), "vertex"))
        for (flags in listOf(words(0x40000), words(0x40010, 0), words(0x10, 0))) {
            assertNull(directXInterface(container(signature, code, "SFI0" to flags), "vertex"))
        }
        minimumInputs[68] = 5 // uint precision on a float field
        val invalid = container("ISG1" to minimumInputs, "DXIL" to program(0x62), "SFI0" to words(0x10, 0))
        assertNull(directXInterface(invalid, "pixel"))
    }

    private fun vertex() = checkNotNull(
        directXInterface(container("OSG1" to outputs, "DXIL" to program(0x10060)), "vertex")
    )

    private fun fragment() = checkNotNull(
        directXInterface(container("DXIL" to program(0x60), "ISG1" to inputs), "fragment")
    )

    // Linux DXC vs_6_0: SamplerState s0 and Texture2D t0[3], both in space2.
    private val vertexPsv = words(
        60, 1, 0, 0, 0, 0, -1, 1, 0x1000101, 1, 0, 0, 0, 10, 0, 0,
        2, 24, 1, 2, 0, 0, 14, 0, 3, 2, 0, 2, 2, 0,
        16, 0x58455400, 0x524f4f43, 0x616d0044, 0x6e69, 1, 0, 16,
        1, 0, 0x440001, 3, 0, 0, 0x3440001, 0x403, 15, 15, 0, 0,
    )

    private fun producer(vararg parts: ByteArray) = checkNotNull(
        directXInterface(
            container("OSG1" to outputs, "DXIL" to program(0x10060), *parts.map { "PSV0" to it }.toTypedArray()),
            "vertex",
        )
    )

    private fun consumer(vararg records: ByteArray): DirectXInterface {
        val header = words(60, 0, 0, 0, 0, 0, -1, 0, 0x1000101, 1, 0, 0, 0, 10, 0, 0, records.size, 24)
        val tables = words(
            16, 0x58455400, 0x524f4f43, 0x616d0044, 0x6e69, 1, 0, 16,
            1, 0, 0x440001, 0x203, 0, 0, 0x10440001, 3, 15, 15, 15, 0,
        )
        val psv = records.fold(header) { bytes, record -> bytes + record } + tables
        val code = container("ISG1" to inputs, "PSV0" to psv, "DXIL" to program(0x60))
        return checkNotNull(directXInterface(code, "pixel"))
    }

    @Test
    fun comparesOnlySharedSlotsWithinARegisterNamespace() {
        val source = producer(vertexPsv)
        val sampler = words(1, 2, 0, 0, 14, 0)
        val texture = words(3, 2, 0, 0, 2, 0)
        assertEquals(0..2, source.descriptors.single { it.register == 't' }.indices)
        assertNull(source.descriptorConflict(consumer(sampler, texture)))
        assertNull(source.descriptorConflict(consumer(words(3, 3, 0, 0, 4, 0))))
        assertNull(source.descriptorConflict(consumer(words(3, 2, 3, 4, 4, 0))))
        assertNull(source.descriptorConflict(consumer(words(6, 2, 0, 0, 4, 0))))
        val target = consumer(texture, words(3, 2, 2, 4, 4, 0))
        val conflict = checkNotNull(source.descriptorConflict(target))
        assertEquals("t2, space2", conflict.address)
        assertEquals("Texture2D", conflict.provided)
        assertEquals("Texture3D", conflict.required)
        assertNull(target.descriptorConflict(source))
    }

    @Test
    fun usesIntactValidationDataWithStrippedReflectionAndNoPixelInputs() {
        // DXC -Qstrip_reflect omits STAT but retains PSV0 and an eight-byte ISG1.
        val psv = words(
            60, 0, 0, 0, 0, 0, -1, 0, 0x100, 1, 0, 0, 0, 1, 0, 0,
            1, 24, 3, 2, 0, 0, 4, 0,
            8, 0x69616d00, 0x6e, 1, 0, 16, 0, 0, 0x10440001, 3,
        )
        val code = container("ISG1" to words(0, 8), "PSV0" to psv, "DXIL" to program(0x60))
        val target = checkNotNull(directXInterface(code, "fragment"))
        val source = producer(vertexPsv)
        assertNull(source.firstConflict(target))
        assertEquals("Texture3D", source.descriptorConflict(target)?.required)
        val vertex = PipelineArtifact.DirectX(source)
        val pixel = PipelineArtifact.DirectX(target)
        fun warnings(shared: Boolean) = PipelineLink(
            "draw", PipelineEntry("a.slang", "vs"), PipelineEntry("b.slang", "fs"), sharedRegisters = shared,
        ).problems(vertex, pixel)
        assertEquals(emptyList<String>(), warnings(false))
        val warning = warnings(true).single()
        assertTrue("t0, space2" in warning && "Texture3D" in warning && "Texture2D" in warning)
    }

    @Test
    fun skipsMissingAmbiguousAndUnsupportedResourcesWithoutLosingSignatures() {
        val source = producer(vertexPsv)
        val raw = words(4, 2, 0, 0, 11, 0)
        val target = consumer(raw)
        assertEquals("ByteAddressBuffer", source.descriptorConflict(target)?.required)
        assertNull(source.descriptorConflict(consumer(raw, raw)))
        assertNull(producer(vertexPsv, vertexPsv).descriptorConflict(target))
        assertNull(vertex().descriptorConflict(target))
        for (length in vertexPsv.indices step 4) {
            assertNull(producer(vertexPsv.copyOf(length)).descriptorConflict(target))
        }
        for ((word, value) in listOf(0 to 36, 7 to 0, 16 to Int.MAX_VALUE, 17 to 16, 26 to 3, 27 to -1, 28 to 12)) {
            val copy = vertexPsv.copyOf()
            ByteBuffer.wrap(copy).order(ByteOrder.LITTLE_ENDIAN).putInt(word * 4, value)
            val invalid = producer(copy)
            assertNull(invalid.descriptorConflict(target), "word $word")
            assertEquals("TEXCOORD", invalid.firstConflict(target)?.semantic)
        }
    }

    @Test
    fun comparesOnlyReadAndWrittenLanes() {
        val conflict = checkNotNull(vertex().firstConflict(fragment()))
        assertEquals("TEXCOORD", conflict.semantic)
        assertEquals(2, conflict.index)
        assertEquals("float.xy", conflict.provided)
        assertEquals("float.xzw", conflict.required)
        inputs[33] = 1
        assertNull(vertex().firstConflict(fragment()))
        outputs[65] = 13 // x is never written
        assertEquals("float.y", vertex().firstConflict(fragment())?.provided)
    }

    @Test
    fun distinguishesMissingSemanticsFromTypeMismatches() {
        inputs[72] = 't'.code.toByte()
        inputs[33] = 3
        inputs[24] = 1
        val conflict = checkNotNull(vertex().firstConflict(fragment()))
        assertEquals("uint.xy", conflict.required)
        assertEquals("float.xy", conflict.provided)
        inputs[16] = 3
        val missing = checkNotNull(vertex().firstConflict(fragment()))
        assertEquals(3, missing.index)
        assertNull(missing.provided)
        assertNull(fragment().firstConflict(vertex()))
    }

    @Test
    fun skipsSystemValuesAndUnreadInputs() {
        val position = words(1, 8, 0, 40, 0, 1, 3, 0, 15, 0) + "SV_Position\u0000".encodeToByteArray()
        val code = container("OSG1" to position, "DXIL" to program(0x10060))
        val producer = checkNotNull(directXInterface(code, "vertex"))
        val missing = checkNotNull(producer.firstConflict(fragment()))
        assertEquals("TEXCOORD", missing.semantic)
        assertNull(missing.provided)
        inputs[33] = 0
        assertNull(producer.firstConflict(fragment()))
    }

    @Test
    fun decodesLegacySignaturesWithoutStreamOrPrecision() {
        val name = "UV\u0000\u0000".encodeToByteArray()
        val output = words(1, 8, 32, 0, 0, 2, 0, 0xc03) + name
        val input = words(1, 8, 32, 0, 0, 3, 0, 0x103) + name
        val vs = container("SHDR" to words(0x10040, 3, 0x100003e), "OSGN" to output)
        val ps = container("SHEX" to words(0x50, 3, 0x100003e), "ISGN" to input)
        val producer = checkNotNull(directXInterface(vs, "vertex"))
        val consumer = checkNotNull(directXInterface(ps, "pixel"))
        assertEquals("int.xy", producer.firstConflict(consumer)?.provided)
        assertNull(producer.firstConflict(fragment()))
    }

    @Test
    fun rejectsAmbiguousOrUnsupportedFields() {
        fun decode() = directXInterface(container("ISG1" to inputs, "DXIL" to program(0x60)), "fragment")
        for ((offset, value) in listOf(0 to 0, 0 to 127, 8 to 1, 12 to 2, 24 to 6, 36 to 1, 60 to 0, 80 to 1)) {
            val original = inputs[offset]
            inputs[offset] = value.toByte()
            assertNull(decode(), "offset $offset")
            inputs[offset] = original
        }
        inputs[44] = 72
        inputs[48] = 2
        assertNull(decode())
    }

    @Test
    fun rejectsWrongStagesDuplicatePartsAndCorruptExtents() {
        val signature = "OSG1" to outputs
        val code = "DXIL" to program(0x10060)
        assertNull(directXInterface(container(signature, code, code), "vertex"))
        assertNull(directXInterface(container(signature, signature, code), "vertex"))
        assertNull(directXInterface(container(signature, "DXIL" to program(0x60)), "vertex"))
        val bytes = container(signature, code)
        for (length in bytes.indices) {
            assertNull(directXInterface(bytes.copyOf(length), "vertex"))
        }
        for (offset in listOf(28, 32, 36, 44, 48, 60)) {
            val copy = bytes.copyOf()
            ByteBuffer.wrap(copy).order(ByteOrder.LITTLE_ENDIAN).putInt(offset, Int.MAX_VALUE)
            assertNull(directXInterface(copy, "vertex"))
        }
    }
}
