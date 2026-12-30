// Four intentional findings. Try the suggested edits one at a time.
float coverage(int samples)
{
    float ratio = samples / 4; // Use 4.0 to preserve the fractional part.
    return ratio;
}

float3 direction()
{
    return normalize(float3(0)); // Try float3(0, 1, 0).
}

bool isBright(float x)
{
    return saturate(x) > 1.0; // Use >= to include the upper bound.
}

float intensity(float distance)
{
    float attenuation = saturate(distance);
    attenuation = 1.0; // Remove this assignment to keep the computed value.
    return attenuation;
}

[shader("fragment")]
float4 shade(float4 position : SV_Position) : SV_Target
{
    float light = isBright(position.x) ? intensity(position.y) : coverage(3);
    return float4(direction() * light, 1.0);
}
