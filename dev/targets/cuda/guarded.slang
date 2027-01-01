struct Tile
{
    float scale;
    float4 tint;
    float weight;
};

RWStructuredBuffer<Tile> tiles;
struct Settings { float scale; float weight; };
ConstantBuffer<Settings> settings;
struct Material { float4 color; };
ConstantBuffer<Material> material;

groupshared uint arrivals;

[shader("compute")]
[numthreads(2, 1, 1)]
void main(uint index : SV_GroupIndex)
{
    if (index == 0) arrivals = 0;
    GroupMemoryBarrierWithGroupSync();
    InterlockedAdd(arrivals, 1);
    GroupMemoryBarrierWithGroupSync();
    if (settings.weight == 0) return;
    float2x2 colors = float2x2(material.color.x, material.color.y, material.color.z, material.color.w);
    float delta = float(index) * 16;
    tiles[index].scale = float(half(settings.scale)) + delta;
    tiles[index].tint = float4(colors[0], colors[1]) + delta;
    tiles[index].weight = settings.weight + delta + float(arrivals);
}
