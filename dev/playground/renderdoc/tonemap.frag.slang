[[vk::binding(1, 2)]]
Texture2D<float4> gDirectTexture;

[shader("fragment")]
float4 main(float4 position : SV_Position) : SV_Target
{
    float3 light = gDirectTexture.Load(int3(int2(position.xy), 0)).rgb;
    return float4(sqrt(light), 1.0);
}
