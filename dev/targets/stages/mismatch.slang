[shader("fragment")]
float4 main([[vk::location(2)]] float3 uv : TEXCOORD2) : SV_Target0
{
    return float4(uv, 1.0);
}
