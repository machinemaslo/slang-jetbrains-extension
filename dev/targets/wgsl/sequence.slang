[[vk::binding(0, 0)]]
RWStructuredBuffer<uint> values;

[shader("compute")]
[numthreads(4, 1, 1)]
void main(uint3 id : SV_DispatchThreadID)
{
    values[id.x] = 7u + 3u * id.x;
}
