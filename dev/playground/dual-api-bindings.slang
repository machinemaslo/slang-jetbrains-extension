// Hover outputValues to see both target-specific bindings in one popup.
[[vk::binding(3, 1)]]
RWStructuredBuffer<uint> outputValues : register(u0, space2);

[shader("compute")]
[numthreads(1, 1, 1)]
void clearValue(uint3 id : SV_DispatchThreadID)
{
    outputValues[id.x] = 0;
}
