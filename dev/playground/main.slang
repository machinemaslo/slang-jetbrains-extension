import lighting;

// Find Usages or Rename on shadeSurface: two entry points share lighting.slang.
// Intentional spelling mistakes: mispellled, ligthing, shaddow.
// Shader vocabulary: StructuredBuffer RWStructuredBuffer std430 std140 SPIR-V.
// Try Alt+Enter on sample_material and evaluate_material with naming inspections enabled.
struct sample_material
{
    float exposure;
    float roughness;
};

// Hover a resource to compare Vulkan set/binding and DirectX register/space.
[[vk::binding(0, 1)]] Texture2D<float4> sourceImage : register(t0, space2);
[[vk::binding(1, 1)]] SamplerState imageSampler : register(s0, space2);
[[vk::binding(2, 1)]] RWTexture2D<float4> destinationImage : register(u0, space2);
[[vk::binding(3, 1)]] ConstantBuffer<sample_material> settings : register(b0, space2);

/** Compress the exposed color into the display range. */
func evaluate_material(color: float3) -> float3
{
    let exposed = max(color, float3(0.0));
    return exposed / (1.0 + exposed);
}

[shader("compute")]
[numthreads(8, 8, 1)]
void main(uint3 id : SV_DispatchThreadID)
{
    uint2 dimensions;
    destinationImage.GetDimensions(dimensions.x, dimensions.y);
    if (any(id.xy >= dimensions))
        return;

    float unusedLocal = 42.0;
    float2 uv = (float2(id.xy) + 0.5) / float2(dimensions);
    float4 color = sourceImage.SampleLevel(imageSampler, uv, 0.0);
    float3 lit = shadeSurface(color.rgb, settings.roughness);
    destinationImage[id.xy] = float4(evaluate_material(lit * settings.exposure), color.a);
}

struct PreviewOutput
{
    float4 color : SV_Target;
};

[shader("fragment")]
func previewFragment(color: float3 : COLOR0) -> PreviewOutput
{
    var lit = shadeSurface(color, 0.5);
    return PreviewOutput(float4(evaluate_material(lit), 1.0));
}

// Use Reformat Code on this function, then Undo.
float badlyFormatted(float x){if(x>0){return x+1;}else{return -x;}}

// Check spelling inside strings, including immediately after an escape.
static const string message = "Hello\nmispellled shader";
