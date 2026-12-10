module color_packing;

StructuredBuffer<float4> linearColors;
RWStructuredBuffer<uint> packedColors;
RWStructuredBuffer<float4> decodedColors;

[shader("compute")]
[numthreads(64, 1, 1)]
void packColors(uint3 id : SV_DispatchThreadID)
{
    uint count;
    uint stride;
    linearColors.GetDimensions(count, stride);
    if (id.x >= count)
        return;

    packedColors[id.x] = packUnorm4x8(saturate(linearColors[id.x]));
    decodedColors[id.x] = unpackUnorm4x8ToFloat(packedColors[id.x]);
}
