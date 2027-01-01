package slanglsp.gpu.validation.source

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import slanglsp.gpu.validation.PipelineEntry
import slanglsp.gpu.validation.PipelineLink

@Tag("fast")
@Tag("gpu")
internal class SourceInterfaceTest {
    // Slang 2026.22, -entry vs/fs -target wgsl/metal -line-directive-mode none.
    // The vertex shader reads a constant buffer; the fragment shader loads a texture at the same WebGPU address.
    private val vertex = """
        struct B_std140_0
        {
            @align(16) f_0 : vec4<f32>,
        };
        @binding(1) @group(0) var<uniform> b_0 : B_std140_0;
        struct V_0
        {
            @builtin(position) p_0 : vec4<f32>,
            @location(3) uv_0 : vec3<f32>,
        };
        @vertex
        fn vs(@builtin(vertex_index) id_0 : u32) -> V_0
        {
            var v_0 : V_0;
            v_0.p_0 = b_0.f_0;
            v_0.uv_0 = vec3<f32>(vec3<u32>(id_0));
            return v_0;
        }
    """.trimIndent()

    private val fragment = """
        @binding(1) @group(0) var tex_0 : texture_2d<f32>;
        struct pixelOutput_0
        {
            @location(0) output_0 : vec4<f32>,
        };
        struct pixelInput_0
        {
            @location(3) uv_0 : vec2<f32>,
        };
        @fragment
        fn fs( _S1 : pixelInput_0) -> pixelOutput_0
        {
            var _S2 : vec3<i32> = vec3<i32>(vec2<i32>(_S1.uv_0), i32(0));
            var _S3 : pixelOutput_0 = pixelOutput_0( (textureLoad((tex_0), ((_S2)).xy, ((_S2)).z)) );
            return _S3;
        }
    """.trimIndent()

    private val header = """
        #include <metal_stdlib>
        #include <metal_math>
        #include <metal_texture>
        using namespace metal;
    """.trimIndent() + "\n"

    private val metalVertex = header + """
        struct vs_Result_0
        {
            float4 p_0 [[position]];
            float2 uv_0 [[user(TEXCOORD_3)]];
        };
        struct V_0
        {
            float4 p_1;
            float2 uv_1;
        };
        [[vertex]] vs_Result_0 vs(uint id_0 [[vertex_id]], texture2d<float, access::sample> tex_0 [[texture(0)]])
        {
            thread V_0 v_0;
            int3 _S1 = int3(int(0)) ;
            (&v_0)->p_1 = ((tex_0).read(vec<uint,2>(((_S1)).xy), uint(((_S1)).z)));
            (&v_0)->uv_1 = float2(uint2(id_0) );
            thread vs_Result_0 _S2;
            (&_S2)->p_0 = v_0.p_1;
            (&_S2)->uv_0 = v_0.uv_1;
            return _S2;
        }
    """.trimIndent()

    private val metalFragment = header + """
        struct pixelOutput_0
        {
            float4 output_0 [[color(0)]];
        };
        struct pixelInput_0
        {
            float2 uv_0 [[user(TEXCOORD_3)]];
        };
        [[fragment]] pixelOutput_0 fs(pixelInput_0 _S1 [[stage_in]], texture2d<float, access::sample> tex_0 [[texture(0)]])
        {
            int3 _S2 = int3(int2(_S1.uv_0), int(0));
            pixelOutput_0 _S3 = { ((tex_0).read(vec<uint,2>(((_S2)).xy), uint(((_S2)).z))) };
            return _S3;
        }
    """.trimIndent()

    // Slang 2026.22: ConstantBuffer<Data> and StructuredBuffer<float4> / StructuredBuffer<uint4>.
    private val bufferVertex = header + """
        struct vs_Result_0
        {
            float4 p_0 [[position]];
            float2 uv_0 [[user(TEXCOORD_3)]];
        };
        struct Data_0
        {
            float a_0;
            uint b_0;
            float2 c_0;
            float4 f_0;
        };
        struct KernelContext_0
        {
            Data_0 constant* constants_0;
            packed_float4 device* data_0;
        };
        struct V_0
        {
            float4 p_1;
            float2 uv_1;
        };
        [[vertex]] vs_Result_0 vs(uint id_0 [[vertex_id]], Data_0 constant* constants_1 [[buffer(0)]], packed_float4 device* data_1 [[buffer(1)]])
        {
            thread KernelContext_0 kernelContext_0;
            (&kernelContext_0)->constants_0 = constants_1;
            (&kernelContext_0)->data_0 = data_1;
            thread V_0 v_0;
            (&v_0)->p_1 = constants_1->f_0 + float4(*(data_1+id_0)) ;
            (&v_0)->uv_1 = constants_1->c_0;
            thread vs_Result_0 _S1;
            (&_S1)->p_0 = v_0.p_1;
            (&_S1)->uv_0 = v_0.uv_1;
            return _S1;
        }
    """.trimIndent()

    private val bufferFragment = header + """
        struct pixelOutput_0
        {
            float4 output_0 [[color(0)]];
        };
        struct pixelInput_0
        {
            float2 uv_0 [[user(TEXCOORD_3)]];
        };
        struct Data_0
        {
            float4 pad_0;
            float4 pad2_0;
            uint4 f_0;
        };
        struct KernelContext_0
        {
            Data_0 constant* constants_0;
            packed_uint4 device* data_0;
        };
        [[fragment]] pixelOutput_0 fs(pixelInput_0 _S1 [[stage_in]], Data_0 constant* constants_1 [[buffer(0)]], packed_uint4 device* data_1 [[buffer(1)]])
        {
            thread KernelContext_0 kernelContext_0;
            (&kernelContext_0)->constants_0 = constants_1;
            (&kernelContext_0)->data_0 = data_1;
            pixelOutput_0 _S2 = { float4(constants_1->f_0 + uint4(*(data_1+uint(_S1.uv_0.x))) ) };
            return _S2;
        }
    """.trimIndent()

    private fun link(shared: Boolean = false) = PipelineLink(
        "draw", PipelineEntry("v.slang", "vs"), PipelineEntry("f.slang", "fs"), null, null, shared,
    )

    private fun output(text: String, target: String = "wgsl") =
        checkNotNull(sourceInterface(text.encodeToByteArray(), target, "vs", "vertex"))

    private fun input(text: String, target: String = "wgsl") =
        checkNotNull(sourceInterface(text.encodeToByteArray(), target, "fs", "pixel"))

    @Test
    fun comparesWebGpuLocationsAndActiveBindingsIndependently() {
        val vs = output(vertex)
        val fs = input(fragment)
        val problems = vs.problems(fs, link())
        assertEquals(2, problems.size)
        assertTrue(problems.first().contains("vec3<f32>"))
        assertTrue(problems.last().contains("@group(0) @binding(1)"))
        assertTrue(fs.problems(vs, link()).isEmpty())
        val compatible = fragment.replace("vec2<f32>", "vec3<f32>").replace("@group(0)", "@group(1)")
        assertTrue(vs.problems(input(compatible), link()).isEmpty())
        assertEquals(1, vs.problems(input(compatible.replace("@location(3)", "@location(2)")), link()).size)
        assertTrue(input(fragment.replace("(tex_0)", "(tex_01)")).resources.isEmpty())
    }

    @Test
    fun metalUsesUserAttributesAndSeparateArgumentTables() {
        val vs = output(metalVertex, "metal")
        val fs = input(metalFragment.replace("struct pixelInput", "#line 3 \"core\"\nstruct pixelInput"), "metal")
        assertTrue(vs.problems(fs, link(true)).isEmpty())
        assertTrue(vs.problems(input(fragment), link(true)).isEmpty())
        val changed = input(metalFragment.replace("texture2d", "texture3d"), "metal")
        assertTrue(vs.problems(changed, link()).isEmpty())
        assertTrue(vs.problems(changed, link(true)).single().contains("texture(0)"))
        val missing = input(metalFragment.replace("TEXCOORD_3", "COLOR"), "metal")
        assertTrue(vs.problems(missing, link()).single().contains("user(COLOR)"))
        val wider = input(metalFragment.replace("float2 uv", "float3 uv"), "metal")
        assertTrue(vs.problems(wider, link()).single().contains("float3"))
    }

    @Test
    fun comparesOnlyDirectlyAccessedSharedMetalBufferViews() {
        val vs = output(bufferVertex, "metal")
        val fs = input(bufferFragment, "metal")
        assertTrue(vs.problems(fs, link()).isEmpty())
        val mismatch = vs.problems(fs, link(true)).single()
        assertTrue(mismatch.contains("buffer(0)->f_0"))
        assertTrue(mismatch.contains("float4 @ +16 B"))
        assertTrue(mismatch.contains("uint4 @ +32 B"))
        val shifted = bufferFragment.replace("uint4", "float4")
        assertTrue(vs.problems(input(shifted, "metal"), link(true)).single().contains("+32 B"))
        val aligned = shifted.replace("float4 pad2_0;", "")
        assertTrue(vs.problems(input(aligned, "metal"), link(true)).isEmpty())
        val changed = aligned.replace("float4 f_0;", "uint4 f_0;")
        assertTrue(vs.problems(input(changed, "metal"), link(true)).single().contains("uint4 @ +16 B"))
        val device = input(bufferFragment.replace("buffer(0)", "buffer(2)"), "metal")
        assertTrue(vs.problems(device, link(true)).single().contains("buffer(1)[]"))
        for (uncertain in listOf(
            shifted.replace("float4 pad_0;", "float3 pad_0;"),
            shifted.replace("float4 pad_0;", "float pad_0[4];"),
            shifted.replace("float4 pad_0;", "float4 pad2_0;"),
            shifted.replace("constants_1->f_0", "constants_1->pad_0"),
            shifted.replace("f_0", "other_0"),
        )) {
            assertTrue(vs.problems(input(uncertain, "metal"), link(true)).isEmpty())
        }
        val duplicate = bufferFragment.replace("buffer(1)", "buffer(0)")
        assertNull(sourceInterface(duplicate.encodeToByteArray(), "metal", "fs", "pixel"))
    }

    @Test
    fun comparesPackedDeviceFieldsOnlyWhenDirectlyIndexed() {
        // Slang emits packed vectors for StructuredBuffer<Data>, with 4-byte alignment.
        val vertexRecord = bufferVertex.replace("constant*", "device*")
            .replace("float2 c_0;", "packed_float2 c_0;")
            .replace("float4 f_0;", "packed_float4 f_0;")
            .replace("constants_1->", "constants_1[id_0].")
        val fragmentRecord = bufferFragment.replace("constant*", "device*")
            .replace("float4 pad_0;", "packed_float3 d_0;")
            .replace("float4 pad2_0;", "float e_0;")
            .replace("uint4 f_0;", "packed_float4 f_0;")
            .replace("constants_1->", "constants_1[int(0)].")
            .replace("buffer(1)", "buffer(2)")
        val vs = output(vertexRecord, "metal")
        assertTrue(vs.problems(input(fragmentRecord, "metal"), link(true)).isEmpty())
        val shifted = fragmentRecord.replace("float e_0;", "")
        val problem = vs.problems(input(shifted, "metal"), link(true)).single()
        assertTrue(problem.contains("buffer(0)[].f_0"))
        assertTrue(problem.contains("float4 @ +12 B"))
        val inactive = shifted.replace("constants_1[int(0)].f_0", "float4(0)")
        assertTrue(vs.problems(input(inactive, "metal"), link(true)).isEmpty())
    }

    @Test
    fun metalSamplerAndTextureDoNotAliasEachOtherOrBuffers() {
        val vs = output(bufferVertex, "metal")
        val sampled = metalFragment
            .replace("[[texture(0)]]", "[[texture(0)]], sampler samp_1 [[sampler(0)]]")
            .replace(".read(vec<uint,2>(((_S2)).xy), uint(((_S2)).z))", ".sample((samp_1), (_S1.uv_0))")
        val fs = input(sampled, "metal")
        assertEquals("sampler", fs.resources[Binding("sampler", "0")])
        assertEquals("texture2d<float>", fs.resources[Binding("texture", "0")])
        assertTrue(vs.problems(fs, link(true)).isEmpty())
        assertTrue(output(metalVertex, "metal").problems(fs, link(true)).isEmpty())
    }

    @Test
    fun rejectsUncertainDeclarationsAndIncompleteOrOversizedModules() {
        val field = "@location(3) uv_0 : vec2<f32>,"
        for (text in listOf(
            fragment + "\n" + fragment,
            fragment.dropLast(1),
            fragment.replace(field, "$field\n${field.replace("uv_0", "other")}"),
            fragment.replace("vec2<f32>", "Unknown"),
            fragment.replace("location(3)", "location(2147483648)"),
            fragment.replace("_S1.uv_0", "_S1.other"),
            fragment.replace("@fragment", "/* @fragment */"),
            fragment.replace("fn fs", "fn other"),
            fragment.replace("var _S2", "let tex_0 = 0;\nvar _S2"),
            fragment.replace("@fragment", "@vertex"),
            fragment.replace("pixelInput_0)", "missing)"),
            "@binding(1) @group(0) var other : sampler;\n$fragment",
            " ".repeat(4097) + fragment,
            "\n".repeat(262144) + fragment,
        )) {
            assertNull(sourceInterface(text.encodeToByteArray(), "wgsl", "fs", "fragment"))
        }
        for (text in listOf(
            metalFragment.replace("user(", "attribute("),
            metalFragment.replace("[[fragment]]", "#if 0\n[[fragment]]"),
            metalFragment.replace("[[stage_in]]", "[[position]]"),
            metalFragment.replace("access::sample", "access::unknown"),
            metalFragment.replace("[[stage_in]]", "[[stage_in]], sampler tex_0 [[sampler(0)]]"),
            metalFragment.replace("[[stage_in]]", "[[stage_in]], sampler a [[sampler(0)]], sampler b [[sampler(0)]]"),
        )) {
            assertNull(sourceInterface(text.encodeToByteArray(), "metal", "fs", "fragment"))
        }
        assertNull(sourceInterface(vertex.encodeToByteArray(), "metal", "vs", "vertex"))
        assertNull(sourceInterface(vertex.encodeToByteArray(), "wgsl", "vs", "compute"))
        assertNull(sourceInterface(vertex.encodeToByteArray(), "glsl", "vs", "vertex"))
    }
}
