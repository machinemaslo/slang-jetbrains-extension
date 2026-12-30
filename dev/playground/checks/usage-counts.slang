float curve(float x)
{
    return x / (1.0 + x);
}

float adjust(float x)
{
    return curve(x) + curve(x * 0.5);
}

[shader("fragment")]
float4 exposure(float4 position : SV_Position) : SV_Target
{
    float value = adjust(position.x);
    return float4(value, value, value, 1.0);
}
