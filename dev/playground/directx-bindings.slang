struct ToneMapSettings
{
    float exposure;
};

Texture2D<float4> sourceImage : register(t0, space1);
SamplerState imageSampler : register(s0, space1);
RWTexture2D<float4> destinationImage : register(u0, space1);
ConstantBuffer<ToneMapSettings> settings : register(b0, space1);

[shader("compute")]
[numthreads(8, 8, 1)]
void toneMapDirectX(uint3 id : SV_DispatchThreadID)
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
