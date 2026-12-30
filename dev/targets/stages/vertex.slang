struct VertexOutput
{
    [[vk::location(2)]] float2 uv : TEXCOORD2;
    float4 position : SV_Position;
};

[shader("vertex")]
VertexOutput main(uint id : SV_VertexID)
{
    VertexOutput result;
    result.uv = float2((id << 1) & 2, id & 2);
    result.position = float4(result.uv * 2.0 - 1.0, 0.0, 1.0);
    return result;
}
