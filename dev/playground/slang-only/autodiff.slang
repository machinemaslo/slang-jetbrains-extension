module autodiff;

StructuredBuffer<float2> positions;
RWStructuredBuffer<float4> results;

[Differentiable]
float squaredLength(float2 position)
{
    return dot(position, position);
}

[shader("compute")]
[numthreads(64, 1, 1)]
void gradientMain(uint3 id : SV_DispatchThreadID)
{
    uint count;
    uint stride;
    positions.GetDimensions(count, stride);
    if (id.x >= count)
        return;

    let position = positions[id.x];
    let forward = fwd_diff(squaredLength)(diffPair(position, float2(1.0, 0.0)));

    var backward = diffPair(position);
    bwd_diff(squaredLength)(backward, 1.0);

    // Store the squared length, its x-direction derivative, and the full gradient.
    results[id.x] = float4(forward.p, forward.d, backward.d);
}
