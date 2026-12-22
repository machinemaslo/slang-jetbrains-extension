struct Tile
{
    float scale;
    float4 tint;
    float weight;
};

[[vk::binding(2, 2)]]
RWStructuredBuffer<Tile> tiles;

struct FillSettings
{
    float scale;
    float weight;
};

[[vk::push_constant]]
ConstantBuffer<FillSettings> settings;

struct Material
{
    float4 color;
};

[[vk::binding(3, 2)]]
ConstantBuffer<Material> material;

[shader("compute")]
[numthreads(1, 1, 1)]
void main()
{
    tiles[0].scale = settings.scale;
    tiles[0].tint = material.color;
    tiles[0].weight = settings.weight;
}
