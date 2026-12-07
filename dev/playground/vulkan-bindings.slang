struct ToneMapSettings
{
    float exposure;
};

[[vk::binding(0, 1)]] Texture2D<float4> sourceImage;
[[vk::binding(1, 1)]] SamplerState imageSampler;
[[vk::binding(2, 1)]] RWTexture2D<float4> destinationImage;
[[vk::binding(3, 1)]] ConstantBuffer<ToneMapSettings> settings;

[shader("compute")]
[numthreads(8, 8, 1)]
void toneMapVulkan(uint3 id : SV_DispatchThreadID)
{
    uint2 dimensions;
    destinationImage.GetDimensions(dimensions.x, dimensions.y);
    if (any(id.xy >= dimensions))
        return;

    float2 uv = (float2(id.xy) + 0.5) / float2(dimensions);
    float4 color = sourceImage.SampleLevel(imageSampler, uv, 0.0);
    float3 exposed = max(color.rgb * settings.exposure, 0.0);
    destinationImage[id.xy] = float4(exposed / (1.0 + exposed), color.a);
}
