// std430: 48 bytes per record. Move radius directly after center to get 32.
// Reordering changes the buffer ABI; keep any host declarations in sync.
struct Light
{
    float3 center;
    float3 color;
    float radius;
    float intensity;
};

StructuredBuffer<Light, Std430DataLayout> lights;

[shader("fragment")]
float4 readLight() : SV_Target
{
    Light light = lights[0];
    return float4(light.color * light.intensity, light.radius);
}
