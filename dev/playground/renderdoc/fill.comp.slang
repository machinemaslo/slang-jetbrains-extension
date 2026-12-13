struct Tile
{
    float scale;
    float4 tint;
    float weight;
};

[[vk::binding(2, 2)]]
RWStructuredBuffer<Tile> tiles;

[shader("compute")]
[numthreads(1, 1, 1)]
void main()
{
    tiles[0].scale = 0.25;
    tiles[0].tint = float4(1, 0, 0, 1);
    tiles[0].weight = 0.5;
}
