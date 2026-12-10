module wave_reduction;

// https://docs.shader-slang.org/en/latest/external/core-module-reference/global-decls/wave.html
// For SPIR-V, enable spvGroupNonUniform, spvGroupNonUniformBallot, and spvGroupNonUniformArithmetic.
StructuredBuffer<float> samples;
RWStructuredBuffer<float4> waveResults;

[shader("compute")]
[numthreads(64, 1, 1)]
void waveReductionMain(uint3 id : SV_DispatchThreadID)
{
    uint count;
    uint stride;
    samples.GetDimensions(count, stride);
    if (id.x >= count)
        return;

    let value = samples[id.x];
    let total = WaveActiveSum(value);
    let prefix = WavePrefixSum(value);
    let first = WaveReadLaneFirst(value);
    let lane = WaveGetLaneIndex();
    waveResults[id.x] = float4(total, prefix, first, float(lane));
}
