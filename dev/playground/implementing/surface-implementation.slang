implementing surfaces;

namespace Preview
{
    float3 tint(float3 color)
    {
        return color * 0.75;
    }

    func tint(color: vector<float, 3>, amount: float) -> float3
    {
        return color * amount;
    }
}
