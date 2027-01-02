package slanglsp.gpu.validation.directx

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import slanglsp.gpu.model.Address
import slanglsp.gpu.validation.buffers.BufferDifference

@Tag("fast")
@Tag("gpu")
internal class DirectXBufferLayoutsTest {
    // Slang 2026.24.2 -> DXIL cs_6_5 -> DXC -dumpbin, with whitespace condensed.
    private val body = $$"""
        ; {
        ;   struct struct.Item_0
        ;   {
        ;       float x_0;           ; Offset: 0
        ;       struct struct.Inner_0
        ;       {
        ;           float3 value_0;  ; Offset: 4
        ;           int index_0;     ; Offset: 16
        ;       } inner_0;           ; Offset: 4
        ;       float tail_0_0;      ; Offset: 20
        ;   } $Element;         ; Offset: 0 Size: 24
        ; }
    """.trimIndent()

    private val dump = """
        ; Buffer Definitions:
        ;
        ; Resource bind info for items_0_0
        BODY
        ; Resource bind info for results_0
        BODY
        ; Resource Bindings:
        ;
        ; Name Type Format Dim ID HLSL Bind Count
        ; items_0_0 texture struct r/o T0 t2,space4 1
        ; results_0 UAV struct r/w U0 u3 1
        ;
        target datalayout = "e"
    """.trimIndent().replace("BODY", body)

    @Test
    fun registerSpaceAndKindDisambiguateSlots() {
        assertEquals(Address.Register('t', 4, 2, 0), directXBufferLayouts(dump).register("items_0_0"))
        val collision = dump.replace("u3 1", "t2,space4 1")
        assertNull(directXBufferLayouts(collision).record("items_0_0"))
        assertNull(directXBufferLayouts(dump.replace("u3 1", "t1,space4 2")).record("items_0_0"))
        assertNull(directXBufferLayouts(dump.replace("u3 1", "t0,space4 unbounded")).record("items_0_0"))
        assertNull(directXBufferLayouts(dump.replace("t2,space4", "t2,space9999999999")).record("items_0_0"))
        assertNull(directXBufferLayouts(dump.replace("t2,space4", "u2,space4")).record("items_0_0"))
    }

    @Test
    fun structuredBuffersUseAbsoluteOffsetsAndOneSlangSuffix() {
        val layouts = directXBufferLayouts(dump.replace("\n", "\r\n"), slangNames = true)
        val reader = checkNotNull(layouts.record("items_0"))
        val writer = checkNotNull(layouts.record("results"))
        assertEquals(24L, reader.stride)
        assertEquals(4, reader.fieldOffset("inner.value"))
        assertEquals(16, reader.fieldOffset("inner.index"))
        assertEquals(20, reader.fieldOffset("tail_0"))
        assertNull(reader.fieldOffset("tail"))
        assertNull(layouts.record("items"))
        assertNull(writer.difference(reader))
        val changed = directXBufferLayouts(dump.replaceFirst("int index", "uint index"), slangNames = true)
        assertTrue(writer.difference(checkNotNull(changed.record("items_0"))) is BufferDifference.Type)
    }

    @Test
    fun unsupportedOrAmbiguousEvidenceDoesNotProducePartialRecords() {
        val invalid = listOf(
            dump.replace("float3 value_0", "float value_0[4]"),
            dump.replace("float3", "min16float3"),
            dump.replace("Offset: 16", "Offset: 12"),
            dump.replace("Offset: 16", "Offset: 2147483648"),
            dump.replace("tail_0_0", "x_0"),
            dump.replace("Size: 24", "Size: 20"),
            dump.replace("items_0_0 texture", "other texture"),
            dump.replace("results_0 UAV", "items_0_0 UAV"),
            dump.replace("results_0\n", "items_0_0\n"),
            dump.substringBefore("Resource Bindings:"),
            dump.substringAfter("; Resource Bindings:"),
        )
        for (text in invalid) {
            assertNull(directXBufferLayouts(text).record("items_0_0"), text)
        }
    }

    @Test
    fun constantBufferUnwrapsOnlyTheResourceAndReportsExplicitBases() {
        val text = """
            ; Buffer Definitions:
            ; cbuffer Settings_0
            ; {
            ;   struct Settings_0
            ;   {
            ;       struct struct.SLANG_ParameterGroup_Settings_0
            ;       {
            ;           float s_0;                    ; Offset: 0
            ;           float4 tint_0;                ; Offset: 16
            ;           column_major float3x3 mat_0;  ; Offset: 32
            ;           struct struct.Item_0
            ;           {
            ;               float3 pos_0;             ; Offset: 80
            ;               int id_0;                 ; Offset: 92
            ;               float2 uv_0;              ; Offset: 96
            ;           } nested_0;                   ; Offset: 80
            ;           float xs_0[2];                ; Offset: 112
            ;       } Settings_0;                     ; Offset: 0
            ;   } Settings_0;                         ; Offset: 0 Size: 132
            ; }
            ; Resource Bindings:
            ; Settings_0 cbuffer NA NA CB1 cb1 1
        """.trimIndent()
        val layouts = directXBufferLayouts(text, slangNames = true)
        assertEquals(
            mapOf("s" to 0, "tint" to 16, "mat" to 32, "nested.pos" to 80, "nested.id" to 92, "nested.uv" to 96, "xs" to 112),
            layouts.constantOffsets("Settings"),
        )
        assertNull(layouts.record("Settings"))
        assertNull(directXBufferLayouts(text.replace("Size: 132", "Size: 112")).constantOffsets("Settings_0"))
    }
}
