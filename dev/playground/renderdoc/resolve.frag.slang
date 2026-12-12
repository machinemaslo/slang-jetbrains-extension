struct ResolveOutput
{
    float4 sky : SV_Target0;
    float4 directEmission : SV_Target1;
};

[shader("fragment")]
func main(position: float4 : SV_Position) -> ResolveOutput
{
    let uv = position.xy / 256.0;
    let glow = saturate(1.0 - 3.0 * length(uv - 0.5));
    return ResolveOutput(float4(uv, 1.0, 1.0), float4(glow, uv.x, uv.y, 1.0));
}
