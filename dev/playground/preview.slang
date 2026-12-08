import lighting;

static let kPreviewIntensity = 0.5;

/** Shades and tone maps a color for the material preview. */
func previewColor(color : float3) -> float3
{
    let linearColor = shadeSurface(color, kPreviewIntensity);
    var displayColor = max(linearColor, float3(0.0));
    displayColor /= float3(1.0) + displayColor;
    return displayColor;
}

struct PreviewOutput
{
    float4 color : SV_Target;
};

[shader("fragment")]
func previewFragment(color : float3 : COLOR0) -> PreviewOutput
{
    return PreviewOutput(float4(previewColor(color), 1.0));
}
