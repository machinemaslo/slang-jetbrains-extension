struct VertexOutput
{
    float4 position : SV_Position;
    float4 color : SV_Position; // Change the second semantic to COLOR0.
};

[shader("vertex")]
VertexOutput drawVertex(float4 position : POSITION)
{
    return VertexOutput(position, float4(1, 0, 0, 1));
}
