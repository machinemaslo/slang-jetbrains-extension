struct Tile
{
    float scale;
    float4 tint;
    float weight;
};

[[vk::binding(2, 2)]]
StructuredBuffer<Tile> tiles;

[[vk::binding(1, 2)]]
Texture2D<float4> light;

[shader("fragment")]
float4 main(float4 position : SV_Position) : SV_Target
{
    Tile tile = tiles[0];
    return light.Load(int3(int2(position.xy), 0)) * tile.weight + tile.tint * tile.scale;
}
