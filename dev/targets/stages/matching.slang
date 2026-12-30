[shader("fragment")]
float4 main([[vk::location(2)]] float2 uv : TEXCOORD2) : SV_Target0
{
    return float4(uv, 0.0, 1.0);
}
